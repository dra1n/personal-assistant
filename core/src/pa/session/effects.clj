(ns pa.session.effects
  "The I/O behind /save, /load, /sessions, /new and quitting. Each effect does
  one thing and reports it as an event; what happens next is decided in
  pa.session.handlers. Naming and saving are :session/name and :session/save, in
  pa.runtime.executor. These live apart because they replay logs, and
  pa.runtime.replay already depends on the executor.

  Loaded for its registration side effects — required by pa.system at startup."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [pa.runtime.executor :as executor]
            [pa.runtime.replay :as replay]
            [pa.storage.events :as events]
            [pa.storage.session :as session]
            [taoensso.timbre :as log]))

(defn- notice! [dispatch! text]
  (dispatch! {:event/type :session/notice :text text}))

(defn- logged-turns
  "The conversation a session's own log holds. Read from the log rather than from
  :conversation, which /clear empties and which carries /help output."
  [s]
  (:conversation (replay/replay-from-disk (session/events-path (:session/dir s)))))

;; ---------------------------------------------------------------------------
;; Loading
;; ---------------------------------------------------------------------------

(defn close-tool-calls
  "Answer every tool call that never got a result. A session that ended mid-call
  has one, and providers reject a conversation in which a call goes unanswered —
  so without this a crashed session would load but could not be continued."
  [conversation]
  (loop [out [] turns (seq conversation)]
    (if-let [[turn & more] turns]
      (if-let [calls (seq (:tool-calls turn))]
        (let [[results others] (split-with #(= :tool (:role %)) more)
              answered         (set (map :tool-call-id results))]
          (recur (-> (conj out turn)
                     (into results)
                     (into (for [{:keys [id]} calls :when (not (answered id))]
                             {:role :tool :tool-call-id id
                              :content "ERROR: interrupted — the session ended before this finished"})))
                 (seq others)))
        (recur (conj out turn) (seq more)))
      out)))

(defn find-session
  "The saved session directories matching name: the one called exactly that, or
  else every one containing it."
  [root name]
  (let [dirs     (session/saved-dirs root)
        dir-name #(session/dir-name {:session/dir %})]
    (or (seq (filter #(= name (dir-name %)) dirs))
        (filter #(str/includes? (dir-name %) (str/lower-case name))
                dirs))))

(defmethod executor/execute-effect :session/load
  [_ {:keys [name]} {:keys [sessions-root current-session dispatch!]}]
  (let [[dir & others] (find-session sessions-root name)]
    (cond
      (nil? dir)
      (notice! dispatch! (str "No saved session matches " (pr-str name)))

      (seq others)
      (notice! dispatch! (str (pr-str name) " matches " (inc (count others))
                              " sessions — be more specific"))

      (= dir (:session/dir (current-session)))
      (notice! dispatch! "That session is already open")

      :else
      (try
        (let [s     (session/load-session dir)
              turns (logged-turns s)]
          (dispatch! {:event/type   :session/loaded
                      ;; No marker means the session predates it, when quitting
                      ;; extracted everything.
                      :session      (update s :session/extracted-turns #(or % (count turns)))
                      :conversation (close-tool-calls turns)}))
        (catch Exception e
          (log/warn e "could not load session" {:session/dir dir})
          (notice! dispatch! (str "Could not load " name)))))))

;; ---------------------------------------------------------------------------
;; Reading and switching
;; ---------------------------------------------------------------------------

;; params: {:session <session value, or nil for the active one> :reply <event>}
;; Dispatches :reply with :session and the :turns its log holds, so a handler can
;; decide what to do about them. :session is nil when none is open, and :error?
;; is set when the log cannot be read; a reply always comes, because a shutdown
;; may be waiting on it.
(defmethod executor/execute-effect :session/read
  [_ {:keys [session reply]} {:keys [current-session dispatch!]}]
  (let [s (or session (when current-session (current-session)))]
    (dispatch!
     (merge reply
            {:session s}
            (when s
              (try
                {:turns (logged-turns s)}
                (catch Exception e
                  (log/error e "could not read session" {:session/dir (:session/dir s)})
                  {:error? true})))))))

;; params: {:session <session value>}
;; Records how much of a session has been extracted, in its sidecar only. The
;; directory may already have been saved under another name; that save keeps its
;; own count.
(defmethod executor/execute-effect :session/mark-extracted [_ {:keys [session]} _ctx]
  (let [dir (:session/dir session)]
    (try
      (when (.isDirectory (io/file dir))
        (session/write-metadata! dir (merge session
                                            (session/read-metadata dir)
                                            (select-keys session [:session/extracted-turns]))))
      (catch Exception e
        (log/warn e "could not mark session extracted" {:session/dir dir})))))

;; params: {:session <session value, or nil for none>}
;; Moves the append path, and reports the session it moved away from.
(defmethod executor/execute-effect :session/switch
  [_ {target :session} {:keys [current-session switch-session! dispatch!]}]
  (let [outgoing (current-session)]
    (when target
      (events/terminate-log! (session/events-path (:session/dir target))))
    (switch-session! target)
    (when outgoing
      (dispatch! {:event/type :session/left :session outgoing}))))

;; params: {:session <session value> :title <string> :slug <string>}
;; Renames the active session, provided it is still the one that was meant.
(defmethod executor/execute-effect :session/rename
  [_ {:keys [session title slug]} {:keys [current-session switch-session! dispatch!]}]
  (let [current (current-session)]
    (if (= (:session/id session) (:session/id current))
      (try
        (let [renamed (session/rename! current title slug)]
          (switch-session! renamed)
          (dispatch! {:event/type :session/saved :session renamed :announce? true}))
        (catch Exception e
          (log/warn e "could not rename session" {:session/dir (:session/dir current)})
          (notice! dispatch! (str "Could not rename to " (pr-str title)))))
      (notice! dispatch! "That session is no longer open"))))

(defmethod executor/execute-effect :session/list
  [_ {:keys [show?]} {:keys [sessions-root dispatch!]}]
  (when sessions-root
    (dispatch! {:event/type :session/listed
                :sessions   (mapv session/load-session (rseq (session/saved-dirs sessions-root)))
                :show?      show?})))
