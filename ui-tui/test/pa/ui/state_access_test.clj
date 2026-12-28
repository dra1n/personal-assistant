(ns pa.ui.state-access-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest the-ui-never-mutates-state
  (is (= []
         (vec (for [f     (sort (file-seq (io/file "src")))
                    :when (str/ends-with? (.getName ^java.io.File f) ".clj")
                    :when (re-find #"swap!|reset!" (slurp f))]
                (.getPath ^java.io.File f))))
      "events change state, and handlers decide how"))
