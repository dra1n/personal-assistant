(ns pa.instance-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.core :as ig]
            [pa.instance]
            [pa.protocol :as protocol])
  (:import [java.lang ProcessBuilder$Redirect]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.util.concurrent TimeUnit]))

(def ^:dynamic *home* nil)

(use-fixtures :each
  (fn [f]
    (binding [*home* (.toFile (Files/createTempDirectory "pa-instance-" (make-array FileAttribute 0)))]
      (try (f) (finally (run! io/delete-file (reverse (file-seq *home*))))))))

(defn- start [] (ig/init-key :pa/instance {:root *home*}))
(defn- stop [instance] (ig/halt-key! :pa/instance instance))

(defn- refusal
  "The error from starting, or nil when it starts."
  []
  (try (stop (start)) nil
       (catch clojure.lang.ExceptionInfo e e)))

(defn- in-another-process
  "Run form in a JVM of its own, whose output can be read."
  [form]
  (.start (doto (ProcessBuilder. ^java.util.List
                                 [(str (System/getProperty "java.home") "/bin/java")
                                  "-cp" (System/getProperty "java.class.path")
                                  "clojure.main" "-e" (pr-str form)])
            (.redirectError ProcessBuilder$Redirect/INHERIT))))

(deftest one-at-a-time
  (let [first-one (start)]
    (testing "within a process, however often it is tried"
      (is (refusal))
      (is (refusal)))
    (stop first-one)
    (is (nil? (refusal)) "and the next can start once it has stopped")))

(deftest another-process-is-refused-until-this-one-ends
  (let [form     `(do (require 'integrant.core 'pa.instance)
                      (try (integrant.core/init-key :pa/instance {:root ~(str *home*)})
                           (println "started")
                           (catch clojure.lang.ExceptionInfo e# (println (ex-message e#))))
                      (flush)
                      @(promise))
        process  (in-another-process form)]
    (try
      (is (= "started" (.readLine (io/reader (.getInputStream process)))))
      (let [e (refusal)]
        (is (= [:instance/held (.pid process)] ((juxt :pa/startup-error :pid) (ex-data e))))
        (is (re-find (re-pattern (str "process " (.pid process))) (ex-message e))))
      (testing "a killed process leaves its file, which does not count"
        (.destroyForcibly process)
        (.waitFor process 10 TimeUnit/SECONDS)
        (is (pos? (.length (io/file *home* "daemon.edn"))))
        (is (nil? (refusal))))
      (finally (.destroyForcibly process)))))

(deftest the-file-says-how-to-connect
  (let [file     (io/file *home* "daemon.edn")
        instance (start)]
    ((:publish! instance) {:port 1234 :secret "s"})
    (is (= (PosixFilePermissions/fromString "rw-------")
           (Files/getPosixFilePermissions (.toPath file) (make-array LinkOption 0)))
        "it holds the secret")
    ;; Reading it from here would drop the lock, so this comes last.
    (let [info (edn/read-string (slurp file))]
      (is (= {:port 1234 :secret "s" :protocol-version protocol/version
              :pid (.pid (java.lang.ProcessHandle/current))}
             (dissoc info :started-at)))
      (is (inst? (:started-at info))))
    (stop instance)
    (is (= "" (slurp file)) "and says nothing once the core has stopped")))
