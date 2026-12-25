(ns pa.session.effects
  "Effects behind /save, /load, /sessions and /new. Naming and the rename itself
  are :session/name and :session/save, in pa.runtime.executor; these decide when
  to run them. They live apart because they replay logs, and pa.runtime.replay
  already depends on the executor.

  Loaded for its registration side effects — required by pa.system at startup."
  (:require [clojure.string :as str]
            [pa.runtime.executor :as executor]
            [pa.runtime.replay :as replay]
            [pa.session.naming :as naming]
            [pa.storage.events :as events]
            [pa.storage.session :as session]
            [taoensso.timbre :as log])
  (:import [java.time Instant]))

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
;; Closing a session: extract, then name and save
;;
;;   :session/close → :extraction/classify → :session/extracted → :session/finish
;;
;; Quit, SIGTERM, /load and /new all end a session this way. The rename comes
;; last, so a crash at any point leaves either an ordinary orphan for the next
;; startup to recover or a saved session whose turns are not marked extracted.
;; ---------------------------------------------------------------------------

(defn- close-session! [s then {:keys [dispatch!] :as ctx}]
  (try
    (let [turns (logged-turns s)
          fresh (vec (drop (:session/extracted-turns s 0) turns))]
      ;; An already saved session is complete on disk but for its sidecar, which
      ;; need not wait for the model.
      (when (and (seq fresh) (not (session/provisional? s)))
        (session/save! s {:session/ended-at (Instant/now)}))
      (cond
        (seq fresh)
        (executor/execute-effect :extraction/classify
                                 {:turns      fresh
                                  :session-id (some-> (:session/id s) str)
                                  :then       {:event/type :session/extracted
                                               :session    s
                                               :turn-count (count turns)
                                               :then       then}}
                                 ctx)

        (session/provisional? s)
        (executor/execute-effect :session/finish {:session s :then then} ctx)

        ;; Opened and left without a word: nothing about it has changed.
        :else
        (dispatch! then)))
    (catch Exception e
      (log/error e "could not close session" {:session/dir (:session/dir s)})
      (dispatch! then))))

(defmethod executor/execute-effect :session/close
  [_ {:keys [then]} {:keys [current-session dispatch!] :as ctx}]
  (if-let [s (when current-session (current-session))]
    (close-session! s then ctx)
    (dispatch! then)))

(defmethod executor/execute-effect :session/finish
  [_ {s :session then :then} {:keys [dispatch!] :as ctx}]
  (let [params {:session s :ended-at (Instant/now) :then then}]
    (if (session/provisional? s)
      (if-let [turns (try (logged-turns s)
                          (catch Exception e
                            (log/error e "could not read session" {:session/dir (:session/dir s)})))]
        (executor/execute-effect :session/name (assoc params :turns turns) ctx)
        (dispatch! then))
      (executor/execute-effect :session/save params ctx))))

(defmethod executor/execute-effect :session/switch
  [_ {target :session} {:keys [current-session switch-session! dispatch!] :as ctx}]
  (let [outgoing (current-session)]
    (when target
      (events/terminate-log! (session/events-path (:session/dir target))))
    ;; Switch first: whatever goes wrong while closing the old session, new
    ;; events must not land in it.
    (switch-session! target)
    (when outgoing
      (let [id (random-uuid)]
        (dispatch! {:event/type :session/closing :closing/id id})
        (close-session! outgoing {:event/type :session/closed :closing/id id} ctx)))))

;; ---------------------------------------------------------------------------
;; /save and /sessions
;; ---------------------------------------------------------------------------

(defmethod executor/execute-effect :session/checkpoint
  [_ {:keys [name]} {:keys [current-session switch-session! dispatch!] :as ctx}]
  (let [s (current-session)]
    (cond
      (nil? s)
      (notice! dispatch! "Nothing to save yet")

      (session/provisional? s)
      (executor/execute-effect :session/name
                               {:session s :turns (logged-turns s) :name name :announce? true}
                               ctx)

      (and name (not (naming/sanitize-slug name)))
      (notice! dispatch! (str "Cannot make a session name out of " (pr-str name)))

      ;; Asked for by name, so rename it. Without one a saved session keeps the
      ;; name it has, and only its sidecar catches up.
      name
      (try
        (let [renamed (session/rename! s name (naming/sanitize-slug name))]
          (switch-session! renamed)
          (dispatch! {:event/type :session/saved :session renamed :announce? true}))
        (catch Exception e
          (log/warn e "could not rename session" {:session/dir (:session/dir s)})
          (notice! dispatch! (str "Could not rename to " (pr-str name)))))

      :else
      (do (switch-session! (session/save! s {}))
          (executor/execute-effect :session/list {} ctx)
          (notice! dispatch! (str "Already saved as " (session/dir-name s)))))))

(defmethod executor/execute-effect :session/list
  [_ {:keys [show?]} {:keys [sessions-root dispatch!]}]
  (when sessions-root
    (dispatch! {:event/type :session/listed
                :sessions   (mapv session/load-session (rseq (session/saved-dirs sessions-root)))
                :show?      show?})))
