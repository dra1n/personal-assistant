(ns pa.scheduler.core
  (:require [clojure.core.async :as async]
            [integrant.core :as ig]
            [pa.scheduler.effects :as effects]
            [pa.scheduler.handlers]
            [pa.scheduler.heartbeat :as heartbeat]
            [pa.scheduler.tasks :as tasks]
            [pa.state.db :as db]
            [pa.state.queries :as queries]
            [pa.storage.notifications :as notifications]
            [taoensso.timbre :as log])
  (:import [java.time Instant]))

(def ^:private tick-ms 60000)

(defn- now-ms [] (.toEpochMilli (Instant/now)))

;; ---------------------------------------------------------------------------
;; Task dispatch — task type IS the event type (must be a qualified keyword)
;; ---------------------------------------------------------------------------

(defn- process-task!
  "Fire task via event system. A repeating one is advanced on disk here; the rest is
  up to the handlers."
  [root dispatch! task]
  (log/info "scheduler: firing" {:task/id (:task/id task) :task/type (:task/type task)})
  (dispatch! (merge {:event/type (:task/type task)} task))
  (if (:task/interval-ms task)
    (dispatch! {:event/type :task/advanced :task (tasks/advance-task! root task (now-ms))})
    ;; Its file is moved when this is handled, which is after the event above. Should
    ;; the process end before that, the task fires again instead of being lost.
    (dispatch! {:event/type :task/completed :task/id (:task/id task) :task task})))

;; ---------------------------------------------------------------------------
;; Ticker — reads task state from db/db
;; ---------------------------------------------------------------------------

;; One task that cannot be written to disk must not end the ticker, which would
;; silence every reminder until the process restarts.
(defn- run-due! [root dispatch!]
  (doseq [task (queries/due-tasks (db/current-db) (now-ms))]
    (try
      (process-task! root dispatch! task)
      (catch Exception e
        (log/error e "scheduler: task failed" {:task/id (:task/id task)})))))

(defn- emit-state! []
  (tap> {:scheduler/tick
         {:tasks     (mapv #(select-keys % [:task/id :task/type :task/fire-at])
                           (queries/scheduled-tasks (db/current-db)))
          :ticked-at (str (Instant/now))}}))

(defn- start-ticker! [root dispatch! control-ch tick-ch-fn]
  (async/go-loop []
    (let [[_ ch] (async/alts! [control-ch (tick-ch-fn)])]
      (when (not= ch control-ch)
        (run-due! root dispatch!)
        (emit-state!)
        (recur)))))

;; ---------------------------------------------------------------------------
;; Integrant component
;; ---------------------------------------------------------------------------

(defmethod ig/init-key :pa/scheduler [_ {:keys [fs dispatcher tick-ch-fn]}]
  (let [root       (:root fs)
        dispatch!  (:dispatch! dispatcher)
        _          (heartbeat/register-if-missing! root (tasks/load-tasks root))
        loaded     (tasks/load-tasks root)
        control-ch (async/chan 1)
        now        (now-ms)
        tick-ch-fn (or tick-ch-fn #(async/timeout tick-ms))]

    (effects/register! {:root root})

    (dispatch! {:event/type :notifications/loaded :notifications (notifications/load-all root)})
    (dispatch! {:event/type :tasks/loaded :tasks loaded})
    ;; Catch-up: fire overdue tasks immediately using the freshly-loaded list
    ;; (db not yet populated — :tasks/loaded is still queued). process-task! is
    ;; safe here: it dispatches :task/advanced/:task/completed events which are
    ;; enqueued after :tasks/loaded and process once db is populated.
    (doseq [task (filterv #(<= (:task/fire-at %) now) loaded)]
      (process-task! root dispatch! task))
    (emit-state!)
    (start-ticker! root dispatch! control-ch tick-ch-fn)

    (log/info "scheduler: initialized")
    {:control-ch control-ch}))

(defmethod ig/halt-key! :pa/scheduler [_ {:keys [control-ch]}]
  (async/close! control-ch)
  (log/info "scheduler: stopped"))
