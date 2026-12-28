(ns pa.session.handlers
  "Event handlers for the session lifecycle: naming, saving, and recovering a
  session that was never closed, plus the targets of `/save`, `/load`,
  `/sessions` and `/new`. The I/O is in pa.session.effects.

  None of these emits :event/store. A session's name is a fact about the
  session, not a turn in the conversation it holds, and replaying a log must
  not rename the directory it was replayed from."
  (:require [clojure.string :as str]
            [pa.runtime.registry :as registry]
            [pa.session.naming :as naming]
            [pa.state.queries :as queries]
            [pa.state.transitions :as tr]
            [pa.storage.session :as session]))

(defn- notify [db event text]
  (tr/add-notification db {:id      (:event/id event)
                           :type    :session/notice
                           :payload {:text text}}))

;; The name has been decided (by the model, by the fallback, or by the user);
;; turning it into a directory is the effect's job.
(registry/reg-handler :session/named
                      (fn [{:keys [event]}]
                        {:session/save {:session  (:session event)
                                        :title    (:title event)
                                        :slug     (:slug event)
                                        :ended-at (:ended-at event)
                                        :done     (:done event)
                                        :then     (:then event)
                                        :announce? (:announce? event)}
                         :trace        {:event/type :session/named
                                        :session/slug (:slug event)}}))

;; ---------------------------------------------------------------------------
;; Closing a session: extract, then name and save
;;
;;   :session/read → :session/closing-read → :extraction/classify
;;                 → :session/extracted    → :session/name or :session/save
;;
;; Quit, SIGTERM, /load, /new and crash recovery all end a session this way.
;; :then is the event that reports it finished, and every path has to lead to it:
;; a shutdown may be waiting. The rename comes last, so a crash at any point
;; leaves either an ordinary orphan for the next startup to recover or a saved
;; session whose turns are not marked extracted. Naming can take a while, so an
;; orphan-to-be is marked before it: recovering it must not extract twice.
;; ---------------------------------------------------------------------------

(defn- finish
  "The effects that put a closed session on disk under its name."
  [s turns ended-at then]
  (if (session/provisional? s)
    {:session/name {:session s :turns turns :ended-at ended-at :then then}}
    {:session/save {:session s :ended-at ended-at :then then}}))

(registry/reg-handler :session/closing-read
                      (fn [{:keys [event now]}]
                        (let [{:keys [turns error? ended-at then] s :session} event
                              ended (or ended-at now)
                              fresh (vec (drop (:session/extracted-turns s 0) turns))]
                          (cond
                            (or (nil? s) error?)
                            {:dispatch then}

                            (seq fresh)
                            (cond-> {:extraction/classify
                                     {:turns      fresh
                                      :session-id (some-> (:session/id s) str)
                                      :then       {:event/type :session/extracted
                                                   :session    s
                                                   :turns      turns
                                                   :ended-at   ended
                                                   :then       then}}}
                              ;; Complete on disk but for its sidecar, which need
                              ;; not wait for the model.
                              (not (session/provisional? s))
                              (assoc :session/save {:session s :ended-at ended}))

                            (session/provisional? s)
                            (finish s turns ended then)

                            ;; Opened and left without a word: nothing changed.
                            :else
                            {:dispatch then}))))

;; Only a session whose extraction ran is marked as extracted; otherwise the next
;; close tries again.
(registry/reg-handler :session/extracted
                      (fn [{:keys [event]}]
                        (let [{:keys [turns extracted? ended-at then] s :session} event
                              s (cond-> s
                                  extracted? (assoc :session/extracted-turns (count turns)))]
                          (cond-> (finish s turns ended-at then)
                            (and extracted? (session/provisional? s))
                            (assoc :session/mark-extracted {:session s})))))

(defn- close-in-background
  "Close a session that is not the active one. An exit waits for it (see
  :extraction/done)."
  [db {:keys [session ended-at done] id :event/id}]
  {:db (tr/add-closing db id)
   :session/read
   {:session session
    :reply   {:event/type :session/closing-read
              :ended-at   ended-at
              :then       {:event/type :session/closed
                           :closing/id id
                           :done       done}}}})

;; A session was switched away from.
(registry/reg-handler :session/left
                      (fn [{:keys [db event]}]
                        (close-in-background db event)))

;; A session, saved or not, left by a process that never closed it, found at startup
;; by pa.session.recovery, which waits on :done before starting the next. It ended
;; when it was last used, not now.
(registry/reg-handler :session/orphaned
                      (fn [{:keys [db event]}]
                        (assoc (close-in-background db event)
                               :trace {:event/type  :session/orphaned
                                       :session/dir (get-in event [:session :session/dir])})))

(defn- current-view
  "What runtime state records about the active session."
  [s]
  (when s
    (let [provisional? (session/provisional? s)]
      {:id           (:session/id s)
       :title        (or (:session/title s)
                         (when-not provisional? (session/dir-name s)))
       :path         (:session/dir s)
       :provisional? provisional?})))

(registry/reg-handler :session/opened
                      (fn [{:keys [db event]}]
                        {:db (tr/set-current-session db (current-view (:session event)))}))

(registry/reg-handler :session/saved
                      (fn [{:keys [db event]}]
                        (let [s (:session event)]
                          {:db (cond-> (tr/rename-current-session db (current-view s))
                                 (:announce? event)
                                 (notify event (str "Saved as " (session/dir-name s))))
                           :session/list {}})))

(registry/reg-handler :session/notice
                      (fn [{:keys [db event]}]
                        {:db (notify db event (:text event))}))

;; ---------------------------------------------------------------------------
;; /save — a checkpoint. The session stays open and no memories are extracted.
;; ---------------------------------------------------------------------------

(registry/reg-handler :session/save-requested
                      (fn [{:keys [event]}]
                        {:session/read {:reply {:event/type :session/save-read
                                                :name       (:name event)}}}))

;; An unsaved session is named: as asked, or by the model. A saved one is renamed
;; if a name was given, and otherwise keeps the one it has.
(registry/reg-handler :session/save-read
                      (fn [{:keys [db event]}]
                        (let [{:keys [turns error? name] s :session} event
                              slug (naming/sanitize-slug name)]
                          (cond
                            (nil? s)
                            {:db (notify db event "Nothing to save yet")}

                            error?
                            {:db (notify db event "Could not read this session's log")}

                            (session/provisional? s)
                            {:session/name {:session s :turns turns :name name :announce? true}}

                            slug
                            {:session/rename {:session s :title name :slug slug}}

                            name
                            {:db (notify db event (str "Cannot make a session name out of "
                                                       (pr-str name)))}

                            :else
                            {:session/save {:session s
                                            :then    {:event/type :session/notice
                                                      :text (str "Already saved as "
                                                                 (session/dir-name s))}}}))))

;; ---------------------------------------------------------------------------
;; /sessions, and the list behind /load's picker
;; ---------------------------------------------------------------------------

(def ^:private date-format
  (.withZone (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm")
             (java.time.ZoneId/systemDefault)))

(defn- session-line [{:session/keys [title created-at message-count] :as s}]
  (str (or title (session/dir-name s)) " — "
       (when created-at
         (str (.format date-format (java.time.Instant/ofEpochMilli (inst-ms created-at))) ", "))
       message-count (if (= 1 message-count) " message" " messages")
       "\n  " (session/dir-name s)))

(defn sessions-text [sessions]
  (if (seq sessions)
    (str "Saved sessions:\n\n" (str/join "\n" (map session-line sessions)))
    "No saved sessions yet."))

(registry/reg-handler :session/list-requested
                      (fn [{:keys [event]}]
                        {:session/list {:show? (:show? event)}}))

(registry/reg-handler :session/listed
                      (fn [{:keys [db event]}]
                        {:db (cond-> (tr/set-saved-sessions db (:sessions event))
                               (:show? event)
                               (tr/add-conversation-entry
                                {:role :system :content (sessions-text (:sessions event))}))}))

;; ---------------------------------------------------------------------------
;; /load and /new
;;
;; Replacing :conversation and moving the append path happen in one event, so no
;; event can be handled between them and be stored in a session it is not part of.
;; Both are refused mid-turn: the reply would arrive after the switch. /load
;; checks twice because reading the target happens between its two events.
;; ---------------------------------------------------------------------------

(def ^:private mid-turn-text
  "Wait for the reply to finish before switching sessions")

(defn close-if-unattended
  "Something a client asked for finished after the last one had left: a reply, or a
  /load. Close the session it left open."
  [{:keys [db] :as effects}]
  (let [{:keys [id close?]} (queries/absence db)]
    (cond-> effects
      close? (assoc :dispatch {:event/type :session/unattended :absence/id id}))))

(registry/reg-handler :session/load-requested
                      (fn [{:keys [db event]}]
                        (cond
                          (queries/turn-in-flight? db) {:db (notify db event mid-turn-text)}
                          (str/blank? (:name event))
                          {:db (notify db event "/load requires a session name — see /sessions")}
                          :else {:session/load {:name (str/trim (:name event))}})))

(registry/reg-handler :session/loaded
                      (fn [{:keys [db event]}]
                        (if (queries/turn-in-flight? db)
                          {:db (notify db event mid-turn-text)}
                          (close-if-unattended
                           {:db (-> db
                                    (tr/set-conversation (:conversation event))
                                    (tr/set-current-session (current-view (:session event))))
                            :session/switch {:session (:session event)}}))))

(defn- leave-session
  "Close the open session, if there is one, and start empty."
  [db]
  {:db (-> db tr/clear-conversation (tr/set-current-session nil))
   :session/switch {:session nil}})

(registry/reg-handler :session/new-requested
                      (fn [{:keys [db event]}]
                        (if (queries/turn-in-flight? db)
                          {:db (notify db event mid-turn-text)}
                          (leave-session db))))

;; ---------------------------------------------------------------------------
;; Clients coming and going
;;
;; The session closes when the last client leaves: at once if it quit, and after a
;; while if its connection was lost, since a laptop that slept or a phone that
;; changed networks comes back. The core itself keeps running.
;; ---------------------------------------------------------------------------

(def ^:private grace-ms (* 10 60 1000))

(registry/reg-handler :client/joined
                      (fn [{:keys [db event]}]
                        {:db (tr/add-client db (:client/id event))}))

(registry/reg-handler :client/left
                      (fn [{:keys [db event]}]
                        (let [id   (:event/id event)
                              db'  (tr/remove-client db (:client/id event))
                              over {:event/type :session/unattended :absence/id id}]
                          (cond
                            (queries/clients-connected? db') {:db db'}
                            (:quit? event) {:db (tr/begin-absence db' id) :dispatch over}
                            :else          {:db             (tr/begin-absence db' id)
                                            :dispatch-later {:event over :delay-ms grace-ms}}))))

;; Nobody is coming back. Whoever connects after this finds an empty conversation.
(registry/reg-handler :session/unattended
                      (fn [{:keys [db event]}]
                        (if (and (= (:absence/id event) (:id (queries/absence db)))
                                 ;; Both would extract it.
                                 (not (queries/stopping? db)))
                          (let [db' (tr/end-session-with-turn db)]
                            (if (queries/turn-in-flight? db)
                              {:db db'}
                              (leave-session db')))
                          ;; Someone came back, or shutting down closes it.
                          {})))
