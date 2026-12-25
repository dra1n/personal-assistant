(ns pa.session.handlers
  "Event handlers for the session lifecycle: naming, saving, and recovering a
  session that was never closed, plus the targets of `/save`, `/load`,
  `/sessions` and `/new`. The I/O is in pa.session.effects.

  None of these emits :event/store. A session's name is a fact about the
  session, not a turn in the conversation it holds, and replaying a log must
  not rename the directory it was replayed from."
  (:require [clojure.string :as str]
            [pa.runtime.registry :as registry]
            [pa.state.queries :as queries]
            [pa.state.transitions :as tr]
            [pa.storage.session :as session]))

(defn- notify [db event text]
  (tr/add-notification db {:id      (:event/id event)
                           :type    :session/notice
                           :payload {:text text}}))

;; A session left provisional by a process that never closed it, found at startup
;; by pa.session.recovery. It enters the ordinary naming path here; :session is
;; what tells that path it is not saving the active one.
(registry/reg-handler :session/orphaned
                      (fn [{:keys [event]}]
                        {:session/name (select-keys event [:session :turns :ended-at :done])
                         :trace        {:event/type  :session/orphaned
                                        :session/dir (get-in event [:session :session/dir])}}))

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

;; Extraction is over, so the session can take its name. Only a session whose
;; extraction ran is marked as extracted; otherwise the next close tries again.
(registry/reg-handler :session/extracted
                      (fn [{:keys [event]}]
                        {:session/finish {:session (cond-> (:session event)
                                                     (:extracted? event)
                                                     (assoc :session/extracted-turns (:turn-count event)))
                                          :then    (:then event)}}))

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
                        {:session/checkpoint {:name (:name event)}}))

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
                          {:db (-> db
                                   (tr/set-conversation (:conversation event))
                                   (tr/set-current-session (current-view (:session event))))
                           :session/switch {:session (:session event)}})))

(registry/reg-handler :session/new-requested
                      (fn [{:keys [db event]}]
                        (if (queries/turn-in-flight? db)
                          {:db (notify db event mid-turn-text)}
                          {:db (-> db tr/clear-conversation (tr/set-current-session nil))
                           :session/switch {:session nil}})))
