(ns pa.ada-test
  "bin/ada, with real cores in a home of their own. Nothing here goes near launchd,
  except to print what would be installed."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [pa.client :as client])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *home* nil)

(defn- ada [& args]
  (let [env (assoc (dissoc (into {} (System/getenv)) "OPENAI_MODEL")
                   "PA_HOME"         (str *home*)
                   ;; Never a real model.
                   "LLM_PROVIDER"    "openai"
                   "OPENAI_BASE_URL" "http://127.0.0.1:1")]
    (apply shell/sh "../bin/ada" (concat args [:env env]))))

(use-fixtures :each
  (fn [f]
    ;; A space and an ampersand, for the quoting.
    (let [parent (.toFile (Files/createTempDirectory "pa-ada-" (make-array FileAttribute 0)))]
      (binding [*home* (io/file parent "a & b")]
        (.mkdirs *home*)
        (try (f)
             (finally (ada "stop")
                      (run! io/delete-file (reverse (file-seq parent)))))))))

(defn- file-pid [] (some->> (slurp (io/file *home* "daemon.edn")) (re-find #":pid (\d+)") second parse-long))
(defn- alive? [pid] (let [h (java.lang.ProcessHandle/of pid)] (and (.isPresent h) (.isAlive (.get h)))))

(deftest a-core-from-start-to-stop
  (testing "nothing is running, though a killed core left its file"
    (spit (io/file *home* "daemon.edn") "{:pid 99999999, :port 1}\n")
    (is (= [1 "Not running.\n"] ((juxt :exit :out) (ada "status"))))
    (is (= [0 "Not running.\n"] ((juxt :exit :out) (ada "stop"))))
    (is (= 1 (:exit (ada "logs")))))
  (testing "two started at once end up as one"
    (let [results (mapv deref [(future (ada "start")) (future (ada "start"))])]
      (is (= [0 0] (map :exit results)) (pr-str results))
      (is (apply = (map :out results)))))
  (let [pid (file-pid)]
    (is (str/includes? (:out (ada "status")) (str "Running: process " pid ", port ")))
    (is (= 0 (:exit (ada "start"))) "starting it again changes nothing")
    (is (= pid (file-pid)))
    (testing "a client can connect to it"
      (let [{:keys [hello quit!]} (client/connect! (client/local-address *home*))]
        (is (seq (:commands hello)))
        (quit!)))
    ;; The start that lost the race may have said so there.
    (is (not (re-find #"INFO|DEBUG|WARN" (slurp (io/file *home* "logs/daemon.log"))))
        "the log goes to pa.log only")
    (is (= [0 "Stopping. An open session is saved first.\nStopped.\n"]
           ((juxt :exit :out) (ada "stop"))))
    (is (not (alive? pid)))
    (is (= 1 (:exit (ada "status"))))))

(deftest variables-in-the-homes-env-file-reach-the-core
  (spit (io/file *home* ".env") "OPENAI_MODEL=from-the-home\n")
  (is (= 0 (:exit (ada "start"))))
  (let [{:keys [hello quit!]} (client/connect! (client/local-address *home*))]
    (is (= "from-the-home" (:llm/model hello)))
    (quit!)))

(deftest a-core-that-cannot-start-says-why
  (spit (io/file *home* "config.edn") "{:llm {")
  (let [{:keys [exit err]} (ada "start")]
    (is (= 1 exit))
    (is (str/includes? err "The core did not start."))
    (is (str/includes? err (str "Malformed user settings file: " *home* "/config.edn")))))

(deftest another-program-with-the-same-pid-is-left-alone
  (let [other (.start (ProcessBuilder. ["sleep" "60"]))]
    (try
      (spit (io/file *home* "daemon.edn") (str "{:pid " (.pid other) ", :port 1}\n"))
      (is (= "Not running.\n" (:out (ada "stop"))))
      (is (.isAlive other))
      (testing "nor is a core inside another program, such as this one"
        (spit (io/file *home* "daemon.edn") (str "{:pid " (.pid (java.lang.ProcessHandle/current)) "}\n"))
        (is (= 1 (:exit (ada "stop")) (:exit (ada "start")))))
      (finally (.destroy other)
               (spit (io/file *home* "daemon.edn") "")))))

(deftest unknown-commands-are-not-guessed-at
  (is (= 2 (:exit (ada "strat"))))
  (is (= 0 (:exit (ada "help")))))

(when (str/includes? (System/getProperty "os.name") "Mac")
  (deftest the-agent-is-described-correctly
    (let [{:keys [exit out]} (ada "install-agent" "--print")
          file (io/file *home* "agent.plist")
          get  #(str/trim (:out (shell/sh "plutil" "-extract" % "raw" "-o" "-" (str file))))]
      (is (= 0 exit))
      (spit file out)
      (is (= 0 (:exit (shell/sh "plutil" "-lint" (str file)))))
      (is (= (str *home*) (get "WorkingDirectory") (get "EnvironmentVariables.PA_HOME")))
      (is (= (str *home* "/app/ada.jar") (get "ProgramArguments.3")))
      (is (.canExecute (io/file (get "ProgramArguments.0"))))
      (is (= ["true" "true"] (map get ["KeepAlive" "RunAtLoad"])))
      (is (< 120 (parse-long (get "ExitTimeOut")))))))
