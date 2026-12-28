(ns pa.runtime.executor-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pa.wait :refer [eventually]]
            [pa.runtime.executor :as executor]
            [pa.state.db :as db]))

;; ---------------------------------------------------------------------------
;; Fixtures: reset db and trace-log before each test
;; ---------------------------------------------------------------------------

(use-fixtures :each
  (fn [f]
    (reset! db/db db/initial-db)
    (reset! db/trace-log [])
    (f)))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(def ^:private dispatched (atom []))

(defn- make-ctx []
  {:dispatch! (fn [event] (swap! dispatched conj event))})

(use-fixtures :each
  (fn [f]
    (reset! db/db db/initial-db)
    (reset! db/trace-log [])
    (reset! dispatched [])
    (f)))

;; ---------------------------------------------------------------------------
;; :db effect
;; ---------------------------------------------------------------------------

(deftest db-effect-resets-state
  (testing ":db effect replaces runtime state with the new value"
    (let [new-db (assoc db/initial-db :conversation [{:role :user :text "hi"}])]
      (executor/execute-effect :db new-db (make-ctx))
      (is (= new-db (assoc @db/db :db/rev 0))))))

(deftest db-effect-is-only-mutation-site
  (testing "db/db is only modified via :db effect in executor"
    (executor/execute-effect :db (assoc db/initial-db :ui {:focused true}) (make-ctx))
    (is (= {:focused true} (:ui @db/db)))))

;; ---------------------------------------------------------------------------
;; :dispatch effect
;; ---------------------------------------------------------------------------

(deftest dispatch-effect-enqueues-event
  (testing ":dispatch effect calls dispatch! with the event map"
    (executor/execute-effect :dispatch {:event/type :test/ping} (make-ctx))
    (is (= 1 (count @dispatched)))
    (is (= :test/ping (:event/type (first @dispatched))))))

;; ---------------------------------------------------------------------------
;; :dispatch-later effect
;; ---------------------------------------------------------------------------

(deftest dispatch-later-effect-fires-after-delay
  (testing ":dispatch-later fires dispatch! after the specified delay"
    (executor/execute-effect :dispatch-later
                             {:event {:event/type :test/delayed} :delay-ms 300}
                             (make-ctx))
    (is (= 0 (count @dispatched)))
    (is (eventually #(= 1 (count @dispatched))))
    (is (= :test/delayed (:event/type (first @dispatched))))))

;; ---------------------------------------------------------------------------
;; :log/info effect
;; ---------------------------------------------------------------------------

(deftest log-info-effect-does-not-throw
  (testing ":log/info effect executes without throwing"
    (is (nil? (executor/execute-effect :log/info
                                       {:message "test log entry" :context :test}
                                       (make-ctx))))))

;; ---------------------------------------------------------------------------
;; :trace effect
;; ---------------------------------------------------------------------------

(deftest trace-effect-appends-to-trace-log
  (testing ":trace effect appends an entry to db/trace-log"
    (executor/execute-effect :trace {:event/type :test/ping :phase 1} (make-ctx))
    (is (= 1 (count @db/trace-log)))
    (is (= :test/ping (:event/type (first @db/trace-log))))))

(deftest trace-effect-stamps-timestamp
  (testing ":trace stamps :timestamp if not present"
    (executor/execute-effect :trace {:msg "hello"} (make-ctx))
    (is (inst? (:timestamp (first @db/trace-log))))))

;; ---------------------------------------------------------------------------
;; :tap effect
;; ---------------------------------------------------------------------------

(deftest tap-effect-emits-value
  (testing ":tap effect emits value via tap>"
    (let [received (atom nil)
          sink     (fn [v] (reset! received v))]
      (add-tap sink)
      (executor/execute-effect :tap :test-tap-value (make-ctx))
      (eventually #(some? @received))
      (remove-tap sink)
      (is (= :test-tap-value @received)))))

;; ---------------------------------------------------------------------------
;; :event/store effect
;; ---------------------------------------------------------------------------

(deftest event-store-calls-store-event-fn
  (testing ":event/store calls :store-event! in ctx with the event"
    (let [stored (atom nil)
          ctx    (assoc (make-ctx) :store-event! #(reset! stored %))]
      (executor/execute-effect :event/store {:event/type :test/ping} ctx)
      (is (= :test/ping (:event/type @stored))))))

(deftest event-store-without-store-fn-does-not-throw
  (testing ":event/store warns and does not throw when :store-event! is absent"
    (is (nil? (executor/execute-effect :event/store {:event/type :test/ping} (make-ctx))))))

;; ---------------------------------------------------------------------------
;; :task/schedule effect
;; ---------------------------------------------------------------------------

(deftest task-schedule-dispatches-event
  (testing ":task/schedule dispatches a :task/schedule event with :spec"
    (executor/execute-effect :task/schedule {:type :reminder :fire-at 0} (make-ctx))
    (is (= 1 (count @dispatched)))
    (is (= :task/schedule (get-in (first @dispatched) [:event/type])))
    (is (= {:type :reminder :fire-at 0} (get-in (first @dispatched) [:spec])))))

;; ---------------------------------------------------------------------------
;; :task/cancel effect
;; ---------------------------------------------------------------------------

(deftest task-cancel-dispatches-event
  (testing ":task/cancel dispatches a :task/cancel event with :task/id"
    (executor/execute-effect :task/cancel {:task/id "abc"} (make-ctx))
    (is (= 1 (count @dispatched)))
    (is (= :task/cancel (get-in (first @dispatched) [:event/type])))
    (is (= "abc" (get-in (first @dispatched) [:task/id])))))

;; ---------------------------------------------------------------------------
;; Unknown effect type
;; ---------------------------------------------------------------------------

(deftest unknown-effect-type-no-ops
  (testing "unknown effect type logs a warning and does not throw"
    (is (nil? (executor/execute-effect :test/nonexistent-effect {} (make-ctx))))))

;; ---------------------------------------------------------------------------
;; execute-effects!
;; ---------------------------------------------------------------------------

(deftest execute-effects-iterates-map
  (testing "execute-effects! calls execute-effect for each key in the effects map"
    (let [new-db (assoc db/initial-db :tasks {:t1 :pending})]
      (executor/execute-effects!
       {:db       new-db
        :dispatch {:event/type :test/ping}
        :trace    {:msg "batch test"}}
       (make-ctx))
      (is (= new-db (assoc @db/db :db/rev 0)))
      (is (= 1 (count @dispatched)))
      (is (= 1 (count @db/trace-log))))))
