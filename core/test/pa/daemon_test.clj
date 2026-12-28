(ns pa.daemon-test
  (:require [clojure.test :refer [deftest is]]
            [integrant.core :as ig]
            [pa.config :as config]
            [pa.daemon :as daemon]))

(deftest the-daemon-adds-the-server-and-switches-on-the-notifier
  (let [core   (config/system-config)
        daemon (daemon/system-config)]
    (is (= (dissoc core :pa/notifier) (dissoc daemon :pa/server :pa/notifier)))
    (is (= [nil true] (map (comp :enabled? :pa/notifier) [core daemon])))
    (is (empty? (remove (set (keys (methods ig/init-key))) (keys daemon))))
    (is (empty? (remove (set (keys daemon))
                        (map :key (filter ig/ref? (tree-seq coll? seq daemon))))))))
