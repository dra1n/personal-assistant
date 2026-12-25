(ns pa.storage.events
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [integrant.core :as ig]
            [pa.storage.session :as session]
            [taoensso.timbre :as log]))

;; java.time.Instant has no default EDN print method — emit #inst tagged literal
;; so round-trips via edn/read-string produce inst?-satisfying java.util.Date values.
(defmethod print-method java.time.Instant [^java.time.Instant instant ^java.io.Writer w]
  (.write w "#inst \"")
  (.write w (.toString instant))
  (.write w "\""))

(def ^:private write-lock (Object.))

(defn append-event!
  "Append event to the newline-delimited EDN event log at path."
  [path event]
  (locking write-lock
    (spit path (str (pr-str event) "\n") :append true)))

(defn terminate-log!
  "End the log at path with a newline if a crash left it without one, so the next
  append starts a line of its own instead of extending a half-written event."
  [path]
  (locking write-lock
    (with-open [f (java.io.RandomAccessFile. (str path) "rw")]
      (let [length (.length f)]
        (when (pos? length)
          (.seek f (dec length))
          (when-not (= (int \newline) (.read f))
            (.write f (int \newline))))))))

(defn- parse-line
  "The event on one log line, or nil if it cannot be read. A crash mid-append
  leaves a truncated last line, and one lost event must not make the rest of
  the session unloadable."
  [path line-number line]
  (try
    (edn/read-string line)
    (catch Exception e
      (log/warn "skipping unreadable event" {:path path
                                             :line line-number
                                             :error (ex-message e)})
      nil)))

(defn load-events
  "Parse all events from the newline-delimited EDN log at path.
  Returns a vector of event maps. Returns [] if the file is missing or empty.
  Unreadable lines are logged and skipped."
  [path]
  (let [f (io/file path)]
    (if (.exists f)
      (->> (slurp f)
           str/split-lines
           (map-indexed (fn [i line] [(inc i) line]))
           (remove (comp str/blank? second))
           (into [] (keep (fn [[n line]] (parse-line path n line)))))
      [])))

;; ---------------------------------------------------------------------------
;; :storage/events — the session-aware event store
;;
;; The path an event is appended to is now held in an atom rather than closed
;; over at init, because /load and /new change which session is active while the
;; process runs. Every caller still goes through :append-event!, so the
;; dispatcher ctx keeps the shape it has always had.
;;
;; Lazy creation lives here rather than in a handler because this is the only
;; place that knows a real event is about to be written. Connecting creates
;; nothing; neither does an event that never reaches :event/store. Scheduler
;; events are excluded by construction rather than filtered on read — no
;; scheduler handler emits :event/store, because none of them contributes to
;; :conversation and replaying them would duplicate task state that is already
;; durable in <PA_HOME>/tasks/.
;;
;; Nothing here knows about the pre-session <PA_HOME>/events/events.edn. It is
;; deleted by hand, once, outside the app: no probe, no fallback, no warning, no
;; cleanup. Its memories were extracted into <PA_HOME>/memory/ and the SQLite
;; index long ago, and a compatibility check would outlive the file by years.
;; ---------------------------------------------------------------------------

(defn- ensure-session!
  "The active session, opening one if there isn't one. Double-checked under a
  lock because creating a directory is a side effect and swap! may retry."
  [root active]
  (or @active
      (locking active
        (or @active
            (let [s (session/create! root)]
              (log/info "session opened" {:session/dir (:session/dir s)})
              (reset! active s))))))

(defmethod ig/init-key :storage/events [_ {:keys [fs]}]
  (let [root   (str (io/file (:root fs) "events"))
        active (atom nil)]
    {:root          root
     :current       (fn [] @active)
     :path-fn       (fn [] (some-> @active :session/dir session/events-path))
     :switch!       (fn [session] (reset! active session))
     :append-event! (fn [event]
                      (let [s (ensure-session! root active)]
                        (append-event! (session/events-path (:session/dir s)) event)
                        (when (session/counts-as-message? event)
                          (swap! active update :session/message-count inc))))}))

(defmethod ig/halt-key! :storage/events [_ _])
