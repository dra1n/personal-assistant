(ns pa.session.recovery
  "Crash recovery: at startup, every `.live-*` directory is a session that was
  never closed. Its content is all there; the only thing missing is its name.

  Recovery is the save path, not a second implementation of it. This namespace
  finds the orphans and rebuilds what the save path needs to know about each —
  its conversation, message count and end time — then dispatches
  :session/orphaned, which runs the same :session/name → :session/save a clean
  quit does.

  A recovered session is saved and closed, never resumed. Reopening it would
  mean a crash loop reopens the same directory every boot."
  (:require [integrant.core :as ig]
            [pa.runtime.replay :as replay]
            [pa.storage.events :as events]
            [pa.storage.session :as session]
            [taoensso.timbre :as log]))

;; INTERIM. A second process may be appending to a `.live-*` directory right
;; now, and renaming it would pull the log out from under it. A recently written
;; log is therefore left alone, and picked up by a later startup. Phase 11's
;; single-instance lock supersedes this guess; delete it when that lands.
(def ^:private recency-guard-ms (* 5 60 1000))

;; Orphans are promoted one at a time so they are promoted in order. This bounds
;; how long one that never finishes can hold up the rest.
(def ^:private promote-timeout-ms 120000)

(defn orphaned-dirs
  "Provisional session directories under root that nothing has written to
  recently, oldest first. now is epoch milliseconds."
  [root now]
  (filterv #(>= (- now (session/last-modified %)) recency-guard-ms)
           (session/provisional-dirs root)))

(defn orphan-event
  "The :session/orphaned event for a directory. The sidecar's message count
  dates from when the session was created, so it is recomputed from the log, and
  the session ended when its last event was recorded."
  [dir done]
  (let [log (events/load-events (session/events-path dir))]
    {:event/type :session/orphaned
     :session    (assoc (session/load-session dir)
                        :session/message-count (count (filter session/counts-as-message? log)))
     :turns      (:conversation (replay/replay log))
     :ended-at   (:event/timestamp (peek log))
     :done       done}))

(defn recover!
  "Promote each directory in turn, waiting for one to finish before starting the
  next. One that fails stays provisional, for the next startup to retry, and
  does not stop the others."
  [dirs dispatch!]
  (doseq [dir dirs]
    (try
      (let [done (promise)]
        (dispatch! (orphan-event dir done))
        (when-not (deref done promote-timeout-ms nil)
          (log/warn "session recovery timed out" {:session/dir dir})))
      (catch InterruptedException e (throw e))
      (catch Exception e
        (log/warn e "session recovery failed" {:session/dir dir})))))

;; The scan runs during init, the promotion in the background: naming is an LLM
;; call per session, and startup should not wait on it.
(defmethod ig/init-key :pa.session/recovery [_ {:keys [events dispatcher]}]
  (let [dirs (orphaned-dirs (:root events) (System/currentTimeMillis))]
    ;; Fill /load's picker with what is already saved; each promotion refreshes it.
    ((:dispatch! dispatcher) {:event/type :session/list-requested})
    (when (seq dirs)
      (log/info "recovering unsaved sessions" {:count (count dirs)}))
    {:worker (future (recover! dirs (:dispatch! dispatcher)))}))

(defmethod ig/halt-key! :pa.session/recovery [_ {:keys [worker]}]
  (some-> worker future-cancel))
