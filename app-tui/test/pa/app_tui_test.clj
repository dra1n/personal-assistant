(ns pa.app-tui-test
  (:require [clojure.core.async :as async]
            [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [pa.app-tui :as app]
            [pa.config :as config]
            [pa.protocol :as protocol]
            [pa.runtime.clients]
            [pa.runtime.dispatcher]
            [pa.runtime.streams]
            [pa.state.db :as db]))

(deftest the-app-adds-the-terminal-to-the-core
  (let [core (config/system-config)
        app  (app/system-config)]
    (is (= [:pa.ui/terminal] (remove (set (keys core)) (keys app))))
    (is (= core (dissoc app :pa.ui/terminal)))
    (testing "and every component is there to be started"
      (is (empty? (remove (set (keys (methods ig/init-key))) (keys app))))
      (is (empty? (remove (set (keys app))
                          (map :key (filter ig/ref? (tree-seq coll? seq app)))))))))

(deftest a-core-in-this-process-is-connected-to-like-any-other
  (reset! db/db (assoc db/initial-db :conversation [{:role :user :content "hi"}]))
  (let [dispatched (atom [])
        streams    (ig/init-key :pa.runtime/streams {})
        clients    (ig/init-key :pa.runtime/clients
                                {:dispatcher {:dispatch! #(swap! dispatched conj %)}
                                 :streams streams :llm {:model "a-model"} :mcp {:resources {}}})
        {:keys [hello messages send! quit!]} (app/connect! clients)
        next! #(async/alt!! messages ([m] m) (async/timeout 5000) ::nothing)]
    (try
      (is (= [{:role :user :content "hi"}] (get-in hello [:db/value :conversation])))
      (is (= "a-model" (:llm/model hello)))
      (send! (protocol/event {:event/type :input/submitted :text "hello"}))
      (is (= [:client/joined :input/submitted] (map :event/type @dispatched)))
      (quit!)
      (is (= [:client/left true] ((juxt :event/type :quit?) (last @dispatched))))
      (is (nil? (last (take-while (complement #{::nothing}) (take 3 (repeatedly next!)))))
          "and the connection ends")
      (finally (ig/halt-key! :pa.runtime/streams streams)
               (reset! db/db db/initial-db)))))
