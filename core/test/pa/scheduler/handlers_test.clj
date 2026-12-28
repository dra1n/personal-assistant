(ns pa.scheduler.handlers-test
  (:require [clojure.test :refer [deftest is testing]]
            [pa.runtime.registry :as registry]
            [pa.scheduler.handlers]
            [pa.state.db :as db])
  (:import [java.time Instant]))

(defn- handler [event-type]
  (:fn (registry/get-handler event-type)))

(defn- base-db [] db/initial-db)

(defn- task [id] {:task/id id :task/type :reminder/due :task/payload {} :task/fire-at 0})

;; ---------------------------------------------------------------------------
;; Task lifecycle handlers
;; ---------------------------------------------------------------------------

(deftest tasks-loaded-sets-scheduled
  (testing ":tasks/loaded replaces :tasks/scheduled with the given list"
    (let [tasks [(task "a") (task "b")]
          fx    ((handler :tasks/loaded) {:db (base-db) :event {:tasks tasks}})]
      (is (= tasks (get-in fx [:db :tasks/scheduled]))))))

(deftest task-advanced-updates-fire-at
  (testing ":task/advanced replaces the task in-place with the updated version"
    (let [original (assoc (task "r") :task/fire-at 1000)
          advanced (assoc original :task/fire-at 2000)
          db       (assoc (base-db) :tasks/scheduled [original])
          fx       ((handler :task/advanced) {:db db :event {:task advanced}})]
      (is (= 1 (count (get-in fx [:db :tasks/scheduled]))))
      (is (= 2000 (get-in fx [:db :tasks/scheduled 0 :task/fire-at]))))))

(deftest task-completed-removes-from-scheduled
  (testing ":task/completed removes the task just like cancel"
    (let [db (assoc (base-db) :tasks/scheduled [(task "done") (task "pending")])
          fx ((handler :task/completed) {:db db :event {:task/id "done"}})]
      (is (= 1 (count (get-in fx [:db :tasks/scheduled]))))
      (is (= "pending" (:task/id (first (get-in fx [:db :tasks/scheduled]))))))))

;; ---------------------------------------------------------------------------
;; Reminder fired handler
;; ---------------------------------------------------------------------------

(deftest reminder-due-adds-notification
  (testing ":reminder/due adds a notification to :notifications/pending"
    (let [event {:event/type   :reminder/due
                 :task/id      "task-1"
                 :task/payload {:text "Buy milk"}}
          fx    ((handler :reminder/due) {:db (base-db) :event event})]
      (is (= 1 (count (get-in fx [:db :notifications/pending]))))
      (let [n (first (get-in fx [:db :notifications/pending]))]
        (is (= "task-1" (:id n)))
        (is (= :reminder (:type n)))
        (is (= {:text "Buy milk"} (:payload n)))))))

(deftest reminder-due-accumulates-notifications
  (testing ":reminder/due accumulates rather than overwrites"
    (let [fire! (fn [db task-id text]
                  (let [event {:event/type   :reminder/due
                               :task/id      task-id
                               :task/payload {:text text}}]
                    (:db ((handler :reminder/due) {:db db :event event}))))
          db1   (fire! (base-db) "task-1" "Buy milk")
          db2   (fire! db1       "task-2" "Call dentist")]
      (is (= 2 (count (:notifications/pending db2))))
      (is (= #{"task-1" "task-2"} (set (map :id (:notifications/pending db2))))))))

(deftest reminder-due-emits-tap
  (testing ":reminder/due emits a :tap effect with the notification"
    (let [event {:event/type   :reminder/due
                 :task/id      "task-1"
                 :task/payload {:text "Stand up"}}
          fx    ((handler :reminder/due) {:db (base-db) :event event})]
      (is (contains? fx :tap))
      (is (= "task-1" (get-in fx [:tap :reminder/due :id]))))))

;; ---------------------------------------------------------------------------
;; Reminder creation handler
;; ---------------------------------------------------------------------------

(def ^:private fixed-now (Instant/ofEpochMilli 1000000000000))

(deftest reminder-create-emits-task-schedule
  (testing ":reminder/create emits :task/schedule with correct type, payload, and fire-at"
    (let [fire-at (+ (.toEpochMilli fixed-now) 60000)
          fx      ((handler :reminder/create)
                   {:db (base-db) :now fixed-now :event {:text "buy milk" :fire-at fire-at}})]
      (is (= :reminder/due (get-in fx [:task/schedule :type])))
      (is (= {:text "buy milk"} (get-in fx [:task/schedule :payload])))
      (is (= fire-at (get-in fx [:task/schedule :fire-at]))))))

(deftest reminder-create-rejects-past-fire-at
  (testing ":reminder/create does not emit :task/schedule when fire-at is in the past"
    (let [fx ((handler :reminder/create)
              {:db (base-db) :now fixed-now :event {:text "old" :fire-at 1}})]
      (is (not (contains? fx :task/schedule))))))

(deftest reminder-create-rejects-missing-fire-at
  (testing ":reminder/create does not emit :task/schedule when fire-at is absent"
    (let [fx ((handler :reminder/create)
              {:db (base-db) :now fixed-now :event {:text "no time"}})]
      (is (not (contains? fx :task/schedule))))))

;; ---------------------------------------------------------------------------
;; Scheduling command handlers
;; ---------------------------------------------------------------------------

(deftest task-schedule-returns-write-effect-and-updates-db
  (testing ":task/schedule returns :task/write effect and registers task in db"
    (let [spec {:type :reminder/due :fire-at 9999 :payload {:text "hi"}}
          fx   ((handler :task/schedule) {:db (base-db) :event {:spec spec}})]
      (is (map? (:task/write fx)))
      (is (= :reminder/due (get-in fx [:task/write :task/type])))
      (is (= 9999 (get-in fx [:task/write :task/fire-at])))
      (is (= 1 (count (get-in fx [:db :tasks/scheduled])))))))

(deftest task-schedule-does-not-touch-disk
  (testing ":task/schedule is pure — no disk I/O, only effect descriptors"
    (let [spec {:type :reminder/due :fire-at 0 :payload {}}
          fx   ((handler :task/schedule) {:db (base-db) :event {:spec spec}})]
      (is (contains? fx :task/write))
      (is (contains? fx :db))
      (is (= 2 (count fx))))))

(deftest task-cancel-returns-delete-effect-and-updates-db
  (testing ":task/cancel returns :task/delete effect and removes task from db"
    (let [db (assoc (base-db) :tasks/scheduled [(task "gone") (task "keep")])
          fx ((handler :task/cancel) {:db db :event {:task/id "gone"}})]
      (is (= "gone" (:task/delete fx)))
      (is (= 1 (count (get-in fx [:db :tasks/scheduled]))))
      (is (= "keep" (:task/id (first (get-in fx [:db :tasks/scheduled]))))))))

(deftest periodic-reflection-returns-run-effect
  (testing ":scheduler/periodic-reflection returns only a :reflection/run effect"
    (let [fx ((handler :scheduler/periodic-reflection) {:db (base-db)})]
      (is (= {:reflection/run {}} fx)))))

;; ---------------------------------------------------------------------------
;; What is kept on disk
;; ---------------------------------------------------------------------------

(deftest a-reminder-is-saved-and-knows-when-it-was-due
  (let [note {:id "t1" :type :reminder :due-at 5 :payload {:text "x"}}
        fx   ((handler :reminder/due) {:db (base-db) :event {:task/id "t1" :task/fire-at 5 :task/payload {:text "x"}}})]
    (is (= note (:notification/write fx)))
    (is (= [note] (get-in fx [:db :notifications/pending])))
    (is (= 1 (count (get-in ((handler :notifications/loaded) {:db (:db fx) :event {:notifications [note]}})
                            [:db :notifications/pending])))
        "one that is already pending is not added again")))

(deftest only-pending-reminders-are-deleted
  (let [db      (assoc (base-db) :notifications/pending [{:id "r1" :type :reminder}
                                                         {:id "n1" :type :command/error}
                                                         {:id "r2" :type :reminder}])
        deleted (fn [event] (:notification/delete ((handler (:event/type event)) {:db db :event event})))]
    (is (= ["r1" "r2"] (deleted {:event/type :notifications/clear})))
    (is (= ["r2"] (deleted {:event/type :notification/dismiss :notification/id "r2"})))
    (is (nil? (deleted {:event/type :notification/dismiss :notification/id "n1"})) "never saved")
    (is (nil? (deleted {:event/type :notification/dismiss :notification/id "../config"})))))

;; ---------------------------------------------------------------------------
;; Popups
;; ---------------------------------------------------------------------------

(deftest a-reminder-is-shown-when-it-comes-due-only
  (let [fx ((handler :reminder/due) {:db (base-db) :event {:task/id "t1" :task/payload {:text "x"}}})]
    (is (= "t1" (get-in fx [:popup/show :id])))
    (is (= [:db] (keys ((handler :notifications/loaded)
                        {:db (base-db) :event {:notifications [(:popup/show fx)]}}))))))

(deftest the-popups-of-dismissed-reminders-are-removed
  (let [db      (assoc (base-db) :notifications/pending [{:id "r1" :type :reminder}
                                                         {:id "n1" :type :command/error}])
        removed (fn [event] (:popup/remove ((handler (:event/type event)) {:db db :event event})))]
    (is (= ["r1"] (removed {:event/type :notifications/clear})))
    (is (= ["r1"] (removed {:event/type :notification/dismiss :notification/id "r1"})))
    (is (nil? (removed {:event/type :notification/dismiss :notification/id "n1"})))))

(deftest snoozing-schedules-the-same-reminder-again
  (let [db     (assoc (base-db) :notifications/pending [{:id "r1" :type :reminder :due-at 5 :payload {:text "x"}}
                                                        {:id "n1" :type :command/error}])
        snooze (fn [id] ((handler :notification/snooze)
                         {:db db :now fixed-now :event {:notification/id id :delay-ms 600000}}))
        fx     (snooze "r1")
        task   {:task/id          "r1"
                :task/type        :reminder/due
                :task/payload     {:text "x"}
                :task/fire-at     (+ (.toEpochMilli fixed-now) 600000)
                :task/interval-ms nil}]
    (is (= task (:task/write fx)))
    (is (= [task] (get-in fx [:db :tasks/scheduled])))
    (is (= {:event/type :notification/dismiss :notification/id "r1"} (:dispatch fx))
        "by an event, which is handled once the task is on disk")
    (is (nil? (:notification/delete fx)))
    (is (nil? (snooze "n1")) "not a reminder")
    (is (nil? (snooze "gone")) "no longer pending")))
