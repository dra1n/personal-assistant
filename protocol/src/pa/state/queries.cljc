(ns pa.state.queries
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Runtime state query layer
;;
;; Pure selector functions (fn [db] ...) over the runtime state map.
;; Consumers — UI, REPL tooling, replay, tests — call these instead of
;; reaching into db structure directly. State shape changes are contained here.
;; ---------------------------------------------------------------------------

(defn conversation
  "Return the conversation history vector."
  [db]
  (:conversation db))

(defn current-session
  "The active session as {:id :title :path :provisional?}, or nil when none is
  open yet."
  [db]
  (:session/current db))

(defn turn-in-flight?
  "Is the assistant still working on a turn?"
  [db]
  (boolean (:turn/in-flight? db)))

(defn sessions-closing?
  "Is a session that was switched away from still being saved?"
  [db]
  (boolean (seq (:sessions/closing db))))

(defn clients-connected? [db]
  (boolean (seq (:clients/connected db))))

(defn absence
  "{:id … :close? …} since the last client left, or nil."
  [db]
  (:clients/absence db))

(defn stopping? [db]
  (boolean (:app/stopping? db)))

(defn exits-waiting [db]
  (:app/exits-waiting db))

(defn saved-sessions
  "The saved sessions, newest first, as session values without their events."
  [db]
  (:sessions/saved db))

(defn tasks
  "Return the tasks map."
  [db]
  (:tasks db))

(defn recent-events
  "Return the recent-events vector accumulated by the dispatcher."
  [db]
  (:events/recent db))

(defn ui-prefs
  "Return the UI preferences map."
  [db]
  (:ui db))

(defn identity-context
  "Return the identity context map loaded at startup."
  [db]
  (:identity db))

(defn- non-blank [s]
  (when-not (str/blank? (str s)) s))

(defn assistant-name
  "The assistant's display name from identity.md front-matter, or nil if unset."
  [db]
  (non-blank (get-in db [:identity :identity :front-matter :name])))

(defn user-name
  "The user's display name from user.md front-matter, or nil if unset."
  [db]
  (non-blank (get-in db [:identity :user :front-matter :name])))

(defn user-motd
  "The user's configured message-of-the-day from user.md front-matter, or nil
  if unset (the header then falls back to a rotating usage tip)."
  [db]
  (non-blank (get-in db [:identity :user :front-matter :motd])))

(defn memories
  "Return the in-session memory records vector."
  [db]
  (:memories db))

(defn tool-results
  "Return the tool-result records recorded this session."
  [db]
  (:tool/results db))

(defn scheduled-tasks
  "Return the scheduled-task vector."
  [db]
  (:tasks/scheduled db))

(defn due-tasks
  "Return tasks whose :task/fire-at is at or before now-ms."
  [db now-ms]
  (filterv #(<= (:task/fire-at %) now-ms) (:tasks/scheduled db)))

(defn notifications
  "Return the pending UI notifications vector."
  [db]
  (:notifications/pending db))

(defn setting
  "Return the value of runtime setting k (from the :settings map), or nil if
  unset. Symmetric with the set-setting transition."
  [db k]
  (get-in db [:settings k]))
