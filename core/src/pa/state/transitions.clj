(ns pa.state.transitions)

;; ---------------------------------------------------------------------------
;; Runtime state transitions
;;
;; Pure transition functions (fn [db ...] -> db) over the runtime state map.
;; Handlers must use these instead of manipulating db keys directly.
;; State shape changes are contained here, symmetric to pa.state.queries.
;; ---------------------------------------------------------------------------

;; The core runs for weeks, so a collection that only ever grows is a leak.
;; Everything appended to in ordinary use is capped, except :conversation: the
;; prompt is built from it, and it ends with its session.
(def recent-events-limit 500)
(def ^:private tool-results-limit 100)
(def ^:private memories-limit 100)
;; As many as pa.storage.history loads at startup.
(def ^:private history-limit 50)

(defn append-capped
  "Append x to the vector coll, keeping only the last limit items."
  [coll limit x]
  (let [coll'  (conj (or coll []) x)
        excess (- (count coll') limit)]
    (if (pos? excess)
      ;; Copied, because a subvec keeps everything it was cut from reachable.
      (into [] (subvec coll' excess))
      coll')))

(defn record-event
  "Add an event to the bounded tail kept for looking at recent activity.

  The tail is not a full history, so replaying it rebuilds only what those events
  did. To replay a whole session, read its log:
  (pa.runtime.replay/replay-from-disk path)."
  [db event]
  (update db :events/recent append-capped recent-events-limit event))

(defn set-identity [db identity]
  (assoc db :identity identity))

(defn set-history [db entries]
  (assoc db :history/entries (vec entries)))

(defn add-conversation-entry [db entry]
  (update db :conversation conj entry))

(defn- last-user-index [conversation]
  (->> (map-indexed vector conversation)
       (filter (fn [[_ entry]] (= :user (:role entry))))
       last
       first))

(defn attach-resources
  "Attach resolved @-mentioned resources to the most recent user turn. The
  turn's :content stays exactly what was typed — the attachments ride alongside
  it, so the transcript and the history entry are unaffected and only prompt
  assembly reads them."
  [db attachments]
  (if-let [idx (and (seq attachments) (last-user-index (:conversation db)))]
    (assoc-in db [:conversation idx :attachments] (vec attachments))
    db))

(defn clear-conversation
  "Reset the active conversation context to empty so the next LLM turn carries
  no prior turns. A context reset only — persisted events on disk are untouched.
  Drives the /clear command's :conversation/clear event."
  [db]
  (assoc db :conversation []))

(defn set-conversation
  "Replace the whole conversation, as /load does with a replayed session's."
  [db conversation]
  (assoc db :conversation (vec conversation)))

(defn begin-turn
  "Mark a turn as awaiting its final assistant response. Until end-turn, replies
  and tool results still to come belong to the active session."
  [db]
  (assoc db :turn/in-flight? true))

(defn end-turn [db]
  (assoc db :turn/in-flight? false))

(defn set-current-session
  "Record which session is active: one just created, one switched to, or nil when
  none is open."
  [db session]
  (assoc db :session/current session))

(defn rename-current-session
  "Record a session's new name, title and path, if it is still the active one. A
  session can finish saving after it was switched away from."
  [db session]
  (cond-> db
    (and session (= (:id session) (get-in db [:session/current :id])))
    (assoc :session/current session)))

(defn add-closing [db id]
  (update db :sessions/closing (fnil conj #{}) id))

(defn remove-closing [db id]
  (update db :sessions/closing disj id))

(defn await-closing
  "Hold a finished shutdown's event until no session is closing."
  [db event]
  (update db :app/exits-waiting (fnil conj []) event))

(defn begin-shutdown
  "The process is ending, and closes the open session itself."
  [db]
  (assoc db :app/stopping? true))

(defn clear-exits-waiting [db]
  (assoc db :app/exits-waiting []))

(defn add-client [db id]
  (-> db
      (update :clients/connected (fnil conj #{}) id)
      (assoc :clients/absence nil)))

(defn remove-client [db id]
  (update db :clients/connected disj id))

(defn begin-absence
  "Record that nobody is connected any more. id tells this absence from a later one."
  [db id]
  (assoc db :clients/absence {:id id :close? false}))

(defn end-session-with-turn
  "Nobody is coming back to this session: it closes as soon as no reply is due."
  [db]
  (assoc-in db [:clients/absence :close?] true))

(defn set-saved-sessions
  "Record the saved sessions, newest first, for /load's picker."
  [db sessions]
  (assoc db :sessions/saved (vec sessions)))

;; Not called yet; drop the ignore once they are.
#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defn set-ui [db ui-map]
  (assoc db :ui ui-map))

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defn update-ui [db f & args]
  (apply update db :ui f args))

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defn set-task [db id value]
  (assoc-in db [:tasks id] value))

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defn remove-task [db id]
  (update db :tasks dissoc id))

(defn add-memory [db record]
  (update db :memories append-capped memories-limit record))

(defn add-tool-result [db result]
  (update db :tool/results append-capped tool-results-limit result))

(defn append-history [db entry]
  (update db :history/entries append-capped history-limit entry))

(defn add-notification
  "One that is already pending under the same id is replaced."
  [db {:keys [id] :as notification}]
  (update db :notifications/pending
          #(conj (filterv (fn [n] (or (nil? id) (not= id (:id n)))) %) notification)))

(defn clear-notifications [db]
  (assoc db :notifications/pending []))

(defn dismiss-notification [db id]
  (update db :notifications/pending (fnil #(filterv (fn [n] (not= (:id n) id)) %) [])))

(defn set-setting
  "Set runtime setting k to v in the :settings map. The sole transition for
  settings; commands reach it through the :settings/set handler + :db effect."
  [db k v]
  (assoc-in db [:settings k] v))

(defn merge-settings
  "Merge a settings map over the current :settings (the given map wins). Used at
  startup to layer <PA_HOME>/config.edn settings over the code defaults via the
  :system/settings-loaded handler + :db effect."
  [db m]
  (update db :settings merge m))

(defn load-scheduled-tasks [db tasks]
  (assoc db :tasks/scheduled (vec tasks)))

(defn register-scheduled-task [db task]
  (update db :tasks/scheduled (fnil conj []) task))

(defn remove-scheduled-task [db id]
  (update db :tasks/scheduled (fnil #(filterv (fn [t] (not= (:task/id t) id)) %) [])))

(defn replace-scheduled-task [db task]
  (update db :tasks/scheduled
          (fnil #(mapv (fn [t] (if (= (:task/id t) (:task/id task)) task t)) %) [])))
