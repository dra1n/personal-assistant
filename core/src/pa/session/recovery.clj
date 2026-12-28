(ns pa.session.recovery
  "Crash recovery: at startup, every `.live-*` directory is a session that was
  never closed. Its content is all there; what is missing is its name and the
  memories that closing it would have extracted. A saved session that was
  continued and never closed again has its name, and lacks only the memories.

  Recovery is the closing path, not a second implementation of it. This namespace
  finds the orphans and rebuilds what closing cannot read for itself — the
  message count and end time — then dispatches :session/orphaned, which extracts,
  names and saves the session as leaving it with /new would have.

  A recovered session is saved and closed, never resumed. Reopening it would
  mean a crash loop reopens the same directory every boot."
  (:require [integrant.core :as ig]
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

(defn- continued-since-close?
  "Does this saved session's log hold events from after it was last closed? The
  file's modification time settles most sessions without reading the log. A
  sidecar with no :session/extracted-turns predates the marker, and counts as
  fully extracted, as it does for /load."
  [dir]
  (let [{:session/keys [ended-at extracted-turns]} (session/read-metadata dir)
        closed-at (if ended-at (inst-ms ended-at) 0)]
    (boolean
     (and extracted-turns
          (> (session/last-modified dir) closed-at)
          (when-let [at (:event/timestamp (peek (events/load-events (session/events-path dir))))]
            (> (inst-ms at) closed-at))))))

(defn unclosed-saved-dirs
  "Saved session directories that were continued and never closed again, and that
  nothing has written to recently, oldest first. now is epoch milliseconds."
  [root now]
  (filterv #(and (>= (- now (session/last-modified %)) recency-guard-ms)
                 (continued-since-close? %))
           (session/saved-dirs root)))

(defn orphan-event
  "The :session/orphaned event for a directory. The sidecar's message count
  dates from when the session was last saved, so it is recomputed from the log, and
  the session ended when its last event was recorded."
  [dir done]
  (let [log (events/load-events (session/events-path dir))]
    {:event/type :session/orphaned
     :session    (assoc (session/load-session dir)
                        :session/message-count (count (filter session/counts-as-message? log)))
     :ended-at   (:event/timestamp (peek log))
     :done       done}))

(defn recover!
  "Close each session in turn, waiting for one to finish before starting the
  next. One that fails stays unclosed, for the next startup to retry, and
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

;; The scan runs during init, the promotion in the background: it makes LLM calls
;; for each session, and startup should not wait on them.
(defmethod ig/init-key :pa.session/recovery [_ {:keys [events dispatcher]}]
  (let [now  (System/currentTimeMillis)
        dirs (into (orphaned-dirs (:root events) now)
                   (unclosed-saved-dirs (:root events) now))]
    ;; Fill /load's picker with what is already saved; each promotion refreshes it.
    ((:dispatch! dispatcher) {:event/type :session/list-requested})
    (when (seq dirs)
      (log/info "recovering unclosed sessions" {:count (count dirs)}))
    {:worker (future (recover! dirs (:dispatch! dispatcher)))}))

(defmethod ig/halt-key! :pa.session/recovery [_ {:keys [worker]}]
  (some-> worker future-cancel))
