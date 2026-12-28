(ns pa.logging-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [pa.logging :as logging]))

(deftest the-log-file-rotates
  (let [dir    (.toFile (java.nio.file.Files/createTempDirectory
                         "pa-logging-" (make-array java.nio.file.attribute.FileAttribute 0)))
        path   (str (io/file dir "pa.log"))
        append (:fn (logging/file-appender path 1000))]
    (try
      (dotimes [n 500]
        (append {:output_ (delay (str "line " n " " (str/join (repeat 50 "x"))))}))
      (let [files (.listFiles dir)]
        (is (= 6 (count files)) "the current file and five older ones")
        (is (every? #(< (.length ^java.io.File %) 1200) files))
        (is (str/includes? (slurp path) "line 499")))
      (finally
        (run! #(.delete ^java.io.File %) (.listFiles dir))
        (.delete dir)))))
