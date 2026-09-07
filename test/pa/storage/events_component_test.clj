(ns pa.storage.events-component-test
  "The :storage/events component: lazy session creation, the mutable active
  path, and the guarantee that scheduler events never reach a session log."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.core :as ig]
            [pa.runtime.registry :as registry]
            [pa.scheduler.handlers]
            [pa.storage.events :as events]
            [pa.storage.session :as session]))

(def ^:dynamic *store* nil)
(def ^:dynamic *root* nil)

(defn- delete-tree! [^java.io.File f]
  (when (.isDirectory f)
    (run! delete-tree! (.listFiles f)))
  (.delete f))

(defn- with-store [f]
  (let [home (.toFile (java.nio.file.Files/createTempDirectory
                       "pa-events-component-"
                       (make-array java.nio.file.attribute.FileAttribute 0)))]
    (.mkdirs (io/file home "events"))
    (binding [*root*  (str (io/file home "events"))
              *store* (ig/init-key :storage/events {:fs {:root (str home)}})]
      (try (f) (finally (delete-tree! home))))))

(use-fixtures :each with-store)

(defn- session-dirs []
  (vec (.listFiles (io/file *root*))))

(defn- user-message [text]
  {:event/type :user/message :event/id (random-uuid) :content text})

;; ---------------------------------------------------------------------------
;; Lazy creation
;; ---------------------------------------------------------------------------

(deftest starting-the-component-creates-no-session
  (testing "connecting creates nothing — an idle client leaves no directory to
            garbage-collect"
    (is (empty? (session-dirs)))
    (is (nil? ((:current *store*))))
    (is (nil? ((:path-fn *store*))))))

(deftest the-first-event-creates-exactly-one-session
  ((:append-event! *store*) (user-message "hello"))
  (is (= 1 (count (session-dirs))))
  (is (= 1 (count (session/provisional-dirs *root*))))
  (testing "and later events reuse it"
    ((:append-event! *store*) (user-message "again"))
    ((:append-event! *store*) {:event/type :assistant/response :content "hi"})
    (is (= 1 (count (session-dirs))))))

(deftest a-new-session-is-provisional
  ((:append-event! *store*) (user-message "hello"))
  (let [current ((:current *store*))]
    (is (session/provisional? current))
    (is (= (session/events-path (:session/dir current)) ((:path-fn *store*))))))

;; ---------------------------------------------------------------------------
;; Round-trip through the component
;; ---------------------------------------------------------------------------

(deftest events-round-trip-through-the-active-session
  (let [e1 (user-message "first")
        e2 {:event/type :assistant/response :event/id (random-uuid) :content "second"}]
    ((:append-event! *store*) e1)
    ((:append-event! *store*) e2)
    (let [loaded (events/load-events ((:path-fn *store*)))]
      (is (= 2 (count loaded)))
      (is (= ["first" "second"] (mapv #(or (:content %) (:text %)) loaded))))))

(deftest round-trip-survives-the-rename-that-saving-is
  (testing "append into a provisional session, rename it, and load-events from
            the renamed directory returns the same events"
    (let [e1 (user-message "before the rename")
          e2 {:event/type :assistant/response :event/id (random-uuid) :content "also before"}]
      ((:append-event! *store*) e1)
      ((:append-event! *store*) e2)
      (let [before (events/load-events ((:path-fn *store*)))
            live   (:session/dir ((:current *store*)))
            saved  (str (io/file *root* "2026-09-04T14-32-before-the-rename"))]
        (.renameTo (io/file live) (io/file saved))
        (is (= before (events/load-events (session/events-path saved))))
        (is (= 2 (count before)))))))

;; ---------------------------------------------------------------------------
;; The active path is mutable — the seam /load and /new will use
;; ---------------------------------------------------------------------------

(deftest switch!-redirects-later-appends
  ((:append-event! *store*) (user-message "in the first session"))
  (let [first-session ((:current *store*))
        second-dir    (str (session/unique-dir *root* "2026-09-04T14-32-second"))]
    (.mkdirs (io/file second-dir))
    (spit (session/events-path second-dir) "")
    ((:switch! *store*) (session/load-session second-dir))
    ((:append-event! *store*) (user-message "in the second session"))
    (is (= 1 (count (events/load-events (session/events-path (:session/dir first-session)))))
        "the outgoing session is left exactly as it was")
    (is (= ["in the second session"]
           (mapv :content (events/load-events (session/events-path second-dir)))))))

(deftest switch!-to-nil-reopens-a-fresh-session-on-the-next-event
  ((:append-event! *store*) (user-message "first session"))
  (let [first-dir (:session/dir ((:current *store*)))]
    ((:switch! *store*) nil)
    (is (nil? ((:path-fn *store*))))
    ((:append-event! *store*) (user-message "second session"))
    (is (not= first-dir (:session/dir ((:current *store*)))))
    (is (= 2 (count (session-dirs))))))

;; ---------------------------------------------------------------------------
;; Message count
;; ---------------------------------------------------------------------------

(deftest message-count-tracks-turns-as-they-append
  ((:append-event! *store*) (user-message "one"))
  ((:append-event! *store*) {:event/type :assistant/tool-call :tool-calls [{:id "a"}]})
  ((:append-event! *store*) {:event/type :tool/result :tool/call-id "a"})
  ((:append-event! *store*) {:event/type :assistant/response :content "two"})
  (is (= 2 (:session/message-count ((:current *store*))))
      "a tool call and its result are part of a turn, not turns of their own"))

;; ---------------------------------------------------------------------------
;; Scheduler events are excluded by construction
;;
;; The guarantee is not a filter on the way in — it is that no scheduler handler
;; ever emits :event/store, so no scheduler event reaches :append-event! at all.
;; Assert it at the handlers, where it can actually be broken. The behavioural
;; end of this (a live session's events.edn is byte-identical across a fired
;; reminder) lands with the dispatcher tests.
;; ---------------------------------------------------------------------------

(def ^:private scheduler-events
  [{:event/type :reminder/create :text "stand up" :fire-at 4102444800000}
   {:event/type :reminder/due :task/id "t1" :task/payload {:text "stand up"}}
   {:event/type :task/schedule :spec {:type :reminder/due :payload {} :fire-at 4102444800000}}
   {:event/type :task/cancel :task/id "t1"}
   {:event/type :scheduler/periodic-reflection}
   {:event/type :scheduler/consolidate-wisdom}
   {:event/type :tasks/loaded :tasks []}
   {:event/type :task/advanced :task {:task/id "t1"}}
   {:event/type :task/completed :task/id "t1"}])

(deftest no-scheduler-handler-emits-event-store
  (doseq [event scheduler-events]
    (let [entry   (registry/get-handler (:event/type event))
          effects ((:fn entry) {:db  {:tasks/scheduled [] :ui {} :notifications []}
                                :now (java.time.Instant/now)
                                :event event})]
      (is (some? entry) (str "no handler registered for " (:event/type event)))
      (is (not (contains? effects :event/store))
          (str (:event/type event) " must not be written to a session log — a
                session log exists to be replayed into :conversation, and task
                state is already durable in <PA_HOME>/tasks/")))))

(deftest a-scheduler-event-with-no-session-open-creates-no-directory
  (testing "with nothing active, scheduler work runs against runtime state and
            touches no log — there is nothing homeless to collect"
    (doseq [event scheduler-events]
      (let [entry (registry/get-handler (:event/type event))]
        ((:fn entry) {:db {:tasks/scheduled [] :ui {} :notifications []}
                      :now (java.time.Instant/now)
                      :event event})))
    (is (empty? (session-dirs)))
    (is (nil? ((:current *store*))))))
