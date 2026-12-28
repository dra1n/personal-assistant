(ns pa.commands.handlers
  "Handlers for the built-in commands' target events. Command events flow through
  the normal dispatch -> coeffect -> handler -> effect pipeline like any other
  event; these handlers return declarative effects only (no side effects here).
  Loaded for its registration side effects — required by pa.system at startup.

  :input/submitted   -> what a person typed: a command's event, or :user/message.
  :command/help      -> append a system turn listing the registered commands.
  :memory/note       -> persist the note as a memory record via :memory/write
                        (indexed + retrievable, like an extracted memory).
  :conversation/clear-> reset the active conversation context via :db.
  :command/rejected  -> surface a usage error as a UI notification via :db.

  (/markdown's :settings/set handler is generic and lives in pa.runtime.handlers.)"
  (:require [clojure.string :as str]
            [pa.commands.args :as args]
            [pa.commands.parse :as parse]
            [pa.commands.registry :as commands]
            [pa.memory.records :as records]
            [pa.runtime.registry :as registry]
            [pa.state.transitions :as tr]))

(defn input-event
  "The event a submitted line stands for. A line that starts with a command never
  reaches the model, even when the command is unknown or misused."
  [text]
  (let [text (str/trim text)]
    (if-let [{:keys [command raw-args]} (parse/command-line text)]
      (if-let [spec (commands/get-command command)]
        (let [{:keys [args error]} (args/resolve spec raw-args)]
          (if error
            {:event/type :command/rejected :command command
             :message    (:message error)  :reason  (:reason error)}
            ((:->event spec) args)))
        {:event/type :command/rejected :command command
         :message    (str "Unknown command: /" command) :reason :unknown-command})
      {:event/type :user/message :content text})))

(registry/reg-handler :input/submitted
                      (fn [{:keys [event]}]
                        {:dispatch (input-event (:text event))}))

(defn help-text
  "A newline-separated listing of every registered command as '/name — desc',
  sorted by name. Read straight from the registry so it always matches what is
  registered."
  []
  (->> (commands/all-commands)
       (sort-by :command)
       (map (fn [{:keys [command description]}]
              (str "/" command " — " description)))
       (str/join "\n")
       (str "Available commands:\n\n")))

(registry/reg-handler :command/help
                      (fn [{:keys [db]}]
                        {:db (tr/add-conversation-entry
                              db {:role :system :content (help-text)})}))

(registry/reg-handler :memory/note
                      (fn [{:keys [event]}]
                        (let [text (:text event)]
                          {:memory/write (records/make {:memory/type    :fact
                                                        :memory/title   text
                                                        :memory/summary text})})))

(registry/reg-handler :conversation/clear
                      (fn [{:keys [db]}]
                        {:db (tr/clear-conversation db)}))

(registry/reg-handler :command/rejected
                      (fn [{:keys [db event]}]
                        {:db (tr/add-notification
                              db {:id      (:event/id event)
                                  :type    :command/error
                                  :payload {:text (:message event)}})}))
