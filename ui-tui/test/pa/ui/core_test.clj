(ns pa.ui.core-test
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [pa.protocol :as protocol]
            [pa.ui.core :as core]))

(deftest the-client-does-without-the-core
  (is (nil? (io/resource "pa/system.clj")) "it is on the classpath of this module"))

(defn- connection [db]
  {:hello {:db/value db} :messages (async/chan 10)})

(defn- take! [ch] (async/alt!! ch ([v] v) (async/timeout 5000) ::nothing))

(defn- link!
  "The receiving side over the given connections, one after another. A connection
  that is an exception is thrown."
  [[first-one & others]]
  (let [channels {:db    (async/chan (async/sliding-buffer 1)) :delta (async/chan 10)
                  :log   (async/chan 10) :link (async/chan 10)}
        left     (atom others)
        current  (atom first-one)
        ended?   (atom false)
        connect  (fn [] (let [[c] @left]
                          (swap! left rest)
                          (if (instance? Exception c) (throw c) c)))
        thread   (with-redefs [core/retry-ms 1]
                   (future (#'core/run-link! connect channels current ended?)))]
    (assoc channels :current current :ended? ended? :thread thread :left left)))

(defn- error [type] (ex-info (str type) {:client/error type}))

(deftest each-message-goes-to-its-own-channel
  (let [{:keys [messages] :as c} (connection {})
        {:keys [db delta log ended? thread]} (link! [c])]
    (async/>!! messages (protocol/stream :delta "a"))
    (async/>!! messages (protocol/state {:db/rev 1 :n 1}))
    (async/>!! messages (protocol/stream :log {:msg "m"}))
    (is (= ["a" {:db/rev 1 :n 1} {:msg "m"}] [(take! delta) (take! db) (take! log)]))
    (reset! ended? true)
    (async/close! messages)
    (is (not= ::hangs (deref thread 5000 ::hangs)) "and it ends with the UI")))

(deftest a-lost-connection-is-made-again
  (let [a (connection {:n 1})
        b (connection {:n 2})
        {:keys [db link current ended? thread]} (link! [a (error :not-running) (error :no-connection) b])]
    (async/close! (:messages a))
    (is (= :connection/lost (:type (take! link))))
    (testing "however often it takes, and the state is the new one"
      (is (= {:type :connection/restored :hello {:db/value {:n 2}}} (take! link)))
      (is (= {:n 2} (take! db)))
      (is (= b @current) "what is sent goes there"))
    (reset! ended? true)
    (async/close! (:messages b))
    (deref thread 5000 nil)))

(deftest a-core-of-another-version-is-not-tried-again
  (let [a (connection {})
        {:keys [link thread left]} (link! [a (error :protocol/version-mismatch) (connection {})])]
    (async/close! (:messages a))
    (is (= [:connection/lost :connection/refused] [(:type (take! link)) (:type (take! link))]))
    (is (not= ::hangs (deref thread 5000 ::hangs)))
    (is (= 1 (count @left)))))
