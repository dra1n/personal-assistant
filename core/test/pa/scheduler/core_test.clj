(ns pa.scheduler.core-test
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is use-fixtures]]
            [pa.wait :refer [eventually stop-dispatcher!]]
            [integrant.core :as ig]
            [pa.runtime.dispatcher]
            [pa.scheduler.core]
            [pa.scheduler.handlers]
            [pa.scheduler.tasks :as tasks]
            [pa.state.db :as db]
            [pa.state.queries :as queries]
            [pa.state.transitions :as tr]
            [pa.storage.notifications :as notifications]))

;; ---------------------------------------------------------------------------
;; Fixtures
;; ---------------------------------------------------------------------------

(def ^:dynamic *root* nil)

(defn- delete-dir! [f]
  (when (.isDirectory f)
    (doseq [child (.listFiles f)]
      (delete-dir! child)))
  (.delete f))

(defn- with-tmp-dir [f]
  (let [tmp  (java.nio.file.Files/createTempDirectory
              "pa-scheduler-core-test-" (make-array java.nio.file.attribute.FileAttribute 0))
        root (str tmp)]
    (doseq [d ["tasks/scheduled" "tasks/completed" "memory/daily" "system"]]
      (.mkdirs (io/file root d)))
    (binding [*root* root]
      (try (f) (finally (delete-dir! (io/file root)))))))

(use-fixtures :each
  with-tmp-dir
  (fn [f] (reset! db/db db/initial-db) (f)))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- past-task [type payload]
  (tasks/make-task {:type    type
                    :fire-at (- (System/currentTimeMillis) 5000)
                    :payload payload}))

(defn- future-task [type payload ms-ahead]
  (tasks/make-task {:type    type
                    :fire-at (+ (System/currentTimeMillis) ms-ahead)
                    :payload payload}))

(defn- make-dispatcher
  "Mock dispatcher that collects dispatched events. Also processes :tasks/loaded
  and :task/advanced so that db/db answers the ticker's due-tasks query."
  []
  (let [dispatched (atom [])]
    {:dispatch! (fn [event]
                  (swap! dispatched conj event)
                  (case (:event/type event)
                    :tasks/loaded  (swap! db/db tr/load-scheduled-tasks (:tasks event))
                    :task/advanced (swap! db/db tr/replace-scheduled-task (:task event))
                    nil))
     :dispatched dispatched}))

(defn- start! [root dispatched & {:keys [tick-ch-fn]}]
  (ig/init-key :pa/scheduler
               (cond-> {:fs         {:root root}
                        :dispatcher {:dispatch! (:dispatch! dispatched)}}
                 tick-ch-fn (assoc :tick-ch-fn tick-ch-fn))))

;; ---------------------------------------------------------------------------
;; Catch-up on init
;; ---------------------------------------------------------------------------

(deftest catch-up-fires-overdue-task-on-init
  (let [task (past-task :reminder/due {:text "overdue"})
        _    (tasks/write-task! *root* task)
        d    (make-dispatcher)
        s    (start! *root* d :tick-ch-fn (constantly (async/chan)))]
    (ig/halt-key! :pa/scheduler s)
    (is (some #(= :reminder/due (:event/type %)) @(:dispatched d))
        ":reminder/due dispatched via catch-up")))

(deftest catch-up-does-not-fire-future-task
  (let [task (future-task :reminder/due {:text "not yet"} 999999)
        _    (tasks/write-task! *root* task)
        d    (make-dispatcher)
        s    (start! *root* d :tick-ch-fn (constantly (async/chan)))]
    (ig/halt-key! :pa/scheduler s)
    (is (not (some #(= :reminder/due (:event/type %)) @(:dispatched d)))
        ":reminder/due not dispatched for future task")))

;; ---------------------------------------------------------------------------
;; Ticker fires due tasks
;; ---------------------------------------------------------------------------

(deftest ticker-fires-due-task-on-tick
  (let [task    (future-task :reminder/due {:text "ticker"} 50)
        _       (tasks/write-task! *root* task)
        tick-ch (async/chan 1)
        d       (make-dispatcher)
        s       (start! *root* d :tick-ch-fn (constantly tick-ch))]
    ;; wait for fire-at to pass, then trigger a tick
    (Thread/sleep 80)
    (async/put! tick-ch :tick)
    (is (eventually #(some (comp #{:reminder/due} :event/type) @(:dispatched d)))
        ":reminder/due dispatched after tick when task becomes due")
    (ig/halt-key! :pa/scheduler s)))

(deftest ticker-does-not-fire-task-before-due
  (let [task    (future-task :reminder/due {:text "not yet"} 999999)
        _       (tasks/write-task! *root* task)
        tick-ch (async/chan 1)
        d       (make-dispatcher)
        s       (start! *root* d :tick-ch-fn (constantly tick-ch))]
    (async/put! tick-ch :tick)
    (Thread/sleep 50)
    (ig/halt-key! :pa/scheduler s)
    (is (not (some #(= :reminder/due (:event/type %)) @(:dispatched d)))
        ":reminder/due not dispatched when task is not yet due")))

;; ---------------------------------------------------------------------------
;; Reminder task end-to-end: EDN on disk → dispatch + file lifecycle
;; ---------------------------------------------------------------------------

(deftest reminder-task-dispatched-and-moved-to-completed
  (let [task (past-task :reminder/due {:text "e2e reminder"})
        _    (tasks/write-task! *root* task)
        d    (make-dispatcher)
        s    (start! *root* d :tick-ch-fn (constantly (async/chan)))]
    (ig/halt-key! :pa/scheduler s)
    (is (some #(= :reminder/due (:event/type %)) @(:dispatched d))
        ":reminder/due dispatched")
    (is (.exists (io/file *root* "tasks/scheduled" (str (:task/id task) ".edn")))
        "its file is not touched before the reminder has been handled")
    (is (= [:reminder/due :task/completed]
           (filter #{:reminder/due :task/completed} (map :event/type @(:dispatched d)))))))

;; ---------------------------------------------------------------------------
;; A fired reminder outlives the process
;; ---------------------------------------------------------------------------

(defn- with-process
  "Calls f with dispatch!, in what amounts to a new process on *root*."
  [f]
  (reset! db/db db/initial-db)
  (let [dispatcher (ig/init-key :pa.runtime/dispatcher {:config {:env :test}})
        scheduler  (ig/init-key :pa/scheduler {:fs         {:root *root*}
                                               :dispatcher dispatcher
                                               :tick-ch-fn (constantly (async/chan))})]
    (try (f (:dispatch! dispatcher))
         (finally (ig/halt-key! :pa/scheduler scheduler)
                  (stop-dispatcher! dispatcher)))))

(defn- pending [] (queries/notifications (db/current-db)))
(defn- files [dir] (vec (.list (io/file *root* dir))))

(deftest a-fired-reminder-stays-until-it-is-dismissed
  (.mkdirs (io/file *root* "notifications"))
  (let [task (past-task :reminder/due {:text "stretch"})
        id   (:task/id task)]
    (tasks/write-task! *root* task)
    (with-process
      (fn [_]
        (is (eventually #(= [(str id ".edn")] (files "tasks/completed"))))
        (is (= [] (files "tasks/scheduled")))
        (is (= [{:id id :type :reminder :due-at (:task/fire-at task) :payload {:text "stretch"}}]
               (pending)))))
    (with-process
      (fn [dispatch!]
        (is (eventually #(= [id] (map :id (pending)))) "the next process has it")
        (dispatch! {:event/type :notification/dismiss :notification/id id})
        (is (eventually #(empty? (files "notifications"))))))
    (with-process
      (fn [dispatch!]
        (dispatch! {:event/type :test/marker})
        (is (eventually #(some (comp #{:test/marker} :event/type) (:events/recent (db/current-db)))))
        (is (empty? (pending)) "and once dismissed, no other does")))))

(deftest a-crash-before-the-task-is-completed-fires-it-again-once
  (.mkdirs (io/file *root* "notifications"))
  (let [task (past-task :reminder/due {:text "stretch"})]
    (tasks/write-task! *root* task)
    (notifications/write! *root* {:id (:task/id task) :type :reminder :payload {:text "stretch"}})
    (with-process
      (fn [_]
        (is (eventually #(seq (files "tasks/completed"))))
        (is (= [(:task/id task)] (map :id (pending))))))))

(deftest a-snoozed-reminder-comes-back
  (.mkdirs (io/file *root* "notifications"))
  (let [task (past-task :reminder/due {:text "stretch"})
        id   (:task/id task)]
    (tasks/write-task! *root* task)
    (with-process
      (fn [dispatch!]
        (is (eventually #(seq (files "tasks/completed"))))
        (dispatch! {:event/type :notification/snooze :notification/id id :delay-ms 1})
        (is (eventually #(empty? (files "notifications"))))
        (is (= [(str id ".edn")] (files "tasks/scheduled")))
        (is (empty? (pending)))))
    (with-process
      (fn [_]
        (is (eventually #(= [id] (map :id (pending)))) "in the next process too")
        (is (eventually #(empty? (files "tasks/scheduled"))))))))

(deftest a-damaged-task-file-does-not-stop-the-others
  (spit (io/file *root* "tasks/scheduled/torn.edn") "")
  (tasks/write-task! *root* (past-task :reminder/due {:text "good"}))
  (let [d (make-dispatcher)]
    (ig/halt-key! :pa/scheduler (start! *root* d :tick-ch-fn (constantly (async/chan))))
    (is (= 1 (count (filter #(= :reminder/due (:event/type %)) @(:dispatched d)))))))

;; ---------------------------------------------------------------------------
;; Long-running behavior
;; ---------------------------------------------------------------------------

(defn- fired [d type]
  (count (filter #(= type (:event/type %)) @(:dispatched d))))

(deftest a-long-overdue-repeating-task-fires-once
  (let [day     86400000
        task    (tasks/make-task {:type        :scheduler/periodic-reflection
                                  :fire-at     (- (System/currentTimeMillis) (* 30 day))
                                  :interval-ms day})
        _       (tasks/write-task! *root* task)
        tick-ch (async/chan)
        d       (make-dispatcher)
        s       (start! *root* d :tick-ch-fn (constantly tick-ch))]
    ;; Unbuffered: each put returns once the ticker is back for another tick, so
    ;; the last one proves the ones before it were handled.
    (dotimes [_ 4] (async/>!! tick-ch :tick))
    (ig/halt-key! :pa/scheduler s)
    (is (= 1 (fired d :scheduler/periodic-reflection)))))

(deftest a-failing-task-does-not-stop-the-ticker
  (let [tick-ch (async/chan)
        d       (make-dispatcher)
        s       (start! *root* d :tick-ch-fn (constantly tick-ch))
        bad     (assoc (past-task :reminder/due {:text "bad"}) :task/interval-ms "not a number")
        good    (past-task :reminder/due {:text "good"})]
    (swap! db/db tr/load-scheduled-tasks [bad good])
    (async/>!! tick-ch :tick)
    (is (true? (async/alt!! [[tick-ch :tick]] true (async/timeout 2000) false))
        "still ticking")
    (ig/halt-key! :pa/scheduler s)
    (is (some #(= "good" (get-in % [:task/payload :text])) @(:dispatched d)))))
