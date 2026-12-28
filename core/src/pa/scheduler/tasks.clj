(ns pa.scheduler.tasks
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [pa.storage.fs :as fs]
            [taoensso.timbre :as log])
  (:import [java.util UUID]))

;; Task schema:
;;   :task/id          — string UUID (or stable name for heartbeat jobs)
;;   :task/type        — qualified keyword; doubles as the dispatched event type
;;                       e.g. :reminder/due | :scheduler/periodic-reflection
;;   :task/payload     — map (task-type-specific data)
;;   :task/fire-at     — Unix epoch ms (long)
;;   :task/interval-ms — long for repeating tasks, nil for one-shots

(defn make-task [{:keys [type payload fire-at interval-ms]}]
  {:task/id          (str (UUID/randomUUID))
   :task/type        type
   :task/payload     (or payload {})
   :task/fire-at     fire-at
   :task/interval-ms interval-ms})

(defn snoozed-task
  "A reminder that came due before, under the same id."
  [id payload fire-at]
  (assoc (make-task {:type :reminder/due :payload payload :fire-at fire-at}) :task/id id))

(defn- safe-filename [id]
  (str/replace id "/" "_"))

(defn- task-file [root id]
  (io/file root "tasks" "scheduled" (str (safe-filename id) ".edn")))

(defn- completed-file [root id]
  (io/file root "tasks" "completed" (str (safe-filename id) ".edn")))

(defn write-task!
  "Persist a task EDN to tasks/scheduled/<id>.edn. Returns the task."
  [root task]
  (fs/replace-file! (task-file root (:task/id task)) (pr-str task))
  task)

(defn delete-task!
  "Remove a task EDN file from tasks/scheduled/."
  [root id]
  (.delete (task-file root id)))

(defn- read-task [^java.io.File f]
  (let [{:task/keys [id type fire-at interval-ms] :as task}
        (try (let [v (edn/read-string (slurp f))] (when (map? v) v))
             (catch Exception _ nil))]
    (if (and (string? id) (qualified-keyword? type) (int? fire-at)
             (or (nil? interval-ms) (int? interval-ms)))
      task
      (log/warn "skipping a scheduled task that cannot be read" {:path (str f)}))))

(defn load-tasks
  "Load all tasks from tasks/scheduled/. Returns a vector. A file that does not hold
  a task is left where it is: one of them must not keep the core from starting."
  [root]
  (let [dir (io/file root "tasks" "scheduled")]
    (if (.isDirectory dir)
      (->> (.listFiles dir)
           (filter #(str/ends-with? (.getName %) ".edn"))
           (keep read-task)
           vec)
      [])))

(defn complete-task!
  "Move a one-shot task from tasks/scheduled/ to tasks/completed/. Returns nil."
  [root task]
  (let [dest (completed-file root (:task/id task))]
    (io/make-parents dest)
    (fs/replace-file! dest (pr-str (assoc task :task/completed-at (System/currentTimeMillis))))
    (.delete (task-file root (:task/id task)))))

(defn advance-task!
  "Move a repeating task to its first :task/fire-at after now and rewrite EDN.
  Returns updated task. Intervals missed while the process was down or the
  machine asleep are skipped, not made up for, and the schedule keeps its phase:
  a daily 9:00 task that ran late at 15:00 is next due at 9:00."
  [root {:task/keys [fire-at interval-ms] :as task} now-ms]
  (let [interval (max 1 interval-ms)
        missed   (quot (max 0 (- now-ms fire-at)) interval)
        updated  (assoc task :task/fire-at (+ fire-at (* interval (inc missed))))]
    (write-task! root updated)
    updated))
