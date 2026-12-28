(ns pa.app-tui-test
  (:require [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [pa.app-tui :as app]
            [pa.config :as config]))

(deftest the-app-adds-the-terminal-to-the-core
  (let [core (config/system-config)
        app  (app/system-config)]
    (is (= [:pa.ui/terminal] (remove (set (keys core)) (keys app))))
    (is (= core (dissoc app :pa.ui/terminal)))
    (testing "and every component is there to be started"
      (is (empty? (remove (set (keys (methods ig/init-key))) (keys app))))
      (is (empty? (remove (set (keys app))
                          (map :key (filter ig/ref? (tree-seq coll? seq app)))))))))
