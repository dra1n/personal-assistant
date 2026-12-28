(ns pa.daemon-test
  (:require [clojure.test :refer [deftest is]]
            [integrant.core :as ig]
            [pa.config :as config]
            [pa.daemon :as daemon]))

(deftest the-daemon-adds-the-server-to-the-core
  (let [core   (config/system-config)
        daemon (daemon/system-config)]
    (is (= core (dissoc daemon :pa/server)))
    (is (empty? (remove (set (keys (methods ig/init-key))) (keys daemon))))
    (is (empty? (remove (set (keys daemon))
                        (map :key (filter ig/ref? (tree-seq coll? seq daemon))))))))
