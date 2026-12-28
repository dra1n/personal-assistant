(ns pa.state.db-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pa.wait :refer [eventually]]
            [integrant.core :as ig]
            [pa.runtime.dispatcher]
            [pa.runtime.executor :as executor]
            [pa.runtime.registry :as registry]
            [pa.state.db :as db]
            [pa.state.transitions :as tr]
            [pa.storage.history :as history]))

;; ---------------------------------------------------------------------------
;; Fixtures
;; ---------------------------------------------------------------------------

(use-fixtures :each
  (fn [f]
    (reset! db/db db/initial-db)
    (reset! db/trace-log [])
    (let [before (registry/snapshot)]
      (f)
      (registry/restore! before))))

;; ---------------------------------------------------------------------------
;; Initial state shape
;; ---------------------------------------------------------------------------

(deftest initial-db-shape
  (testing "initial-db contains all required keys with correct empty values"
    (is (= [] (:conversation db/initial-db)))
    (is (= {} (:tasks db/initial-db)))
    (is (= [] (:events/recent db/initial-db)))
    (is (= {} (:ui db/initial-db)))))

(deftest db-atom-starts-at-initial
  (testing "db atom starts equal to initial-db after fixture reset"
    (is (= db/initial-db @db/db))))

;; ---------------------------------------------------------------------------
;; State only changes via :db effect
;; ---------------------------------------------------------------------------

(deftest db-effect-is-the-transition-mechanism
  (testing ":db effect correctly updates runtime state"
    (let [new-db (assoc db/initial-db :conversation [{:role :user :text "hi"}])]
      (executor/execute-effect :db new-db {})
      (is (= (assoc new-db :db/rev 1) @db/db))
      (executor/execute-effect :db new-db {})
      (is (= 2 (:db/rev @db/db)) "counted from the live state, not the handler's copy"))))

;; ---------------------------------------------------------------------------
;; :events/recent accumulation
;; ---------------------------------------------------------------------------

(deftest events-recent-grows-per-dispatch
  (testing ":events/recent grows by one entry per dispatched event"
    (let [d (ig/init-key :pa.runtime/dispatcher {:config {:env :test}})]
      (try
        (registry/reg-handler :test/ping (fn [_] {}))
        ((:dispatch! d) {:event/type :test/ping})
        (is (eventually #(= 1 (count (:events/recent @db/db)))))
        ((:dispatch! d) {:event/type :test/ping})
        (is (eventually #(= 2 (count (:events/recent @db/db)))))
        (finally (ig/halt-key! :pa.runtime/dispatcher d))))))

(deftest events-recent-contains-stamped-events
  (testing "accumulated events in :events/recent have :event/id and :event/timestamp"
    (let [d (ig/init-key :pa.runtime/dispatcher {:config {:env :test}})]
      (try
        (registry/reg-handler :test/stamp (fn [_] {}))
        ((:dispatch! d) {:event/type :test/stamp})
        (eventually #(seq (:events/recent @db/db)))
        (let [event (first (:events/recent @db/db))]
          (is (= :test/stamp (:event/type event)))
          (is (uuid? (:event/id event)))
          (is (inst? (:event/timestamp event))))
        (finally (ig/halt-key! :pa.runtime/dispatcher d))))))

(deftest events-recent-accumulates-across-types
  (testing ":events/recent accumulates events regardless of handler existence"
    (let [d (ig/init-key :pa.runtime/dispatcher {:config {:env :test}})]
      (try
        ((:dispatch! d) {:event/type :test/no-handler-here})
        (is (eventually #(= 1 (count (:events/recent @db/db)))))
        (finally (ig/halt-key! :pa.runtime/dispatcher d))))))

;; ---------------------------------------------------------------------------
;; Bounded growth
;; ---------------------------------------------------------------------------

(deftest append-capped-keeps-the-tail
  (is (= [1] (tr/append-capped nil 3 1)))
  (is (= [1 2 3] (tr/append-capped [1 2] 3 3)))
  (is (= [2 3 4] (tr/append-capped [1 2 3] 3 4)))
  (is (not (instance? clojure.lang.APersistentVector$SubVector
                      (tr/append-capped [1 2 3] 3 4)))
      "a subvec would keep the dropped items in memory"))

(deftest events-recent-is-bounded
  (let [db (reduce tr/record-event db/initial-db (range 2000))]
    (is (= (range (- 2000 tr/recent-events-limit) 2000) (:events/recent db)))))

(deftest trace-log-is-bounded
  (dotimes [n (+ db/trace-limit 200)]
    (executor/execute-effect :trace {:n n} {}))
  (is (= db/trace-limit (count @db/trace-log)))
  (is (= (+ db/trace-limit 199) (:n (peek @db/trace-log)))))

(deftest other-collections-are-bounded
  (let [grow #(reduce % db/initial-db (range 1000))]
    (is (= 100 (count (:tool/results (grow tr/add-tool-result)))))
    (is (= 100 (count (:memories (grow tr/add-memory)))))
    (is (= history/history-limit (count (:history/entries (grow tr/append-history))))
        "as many as a restart would load")
    (is (= 1000 (count (:conversation (grow tr/add-conversation-entry))))
        "the prompt is built from it, so it is never trimmed")))
