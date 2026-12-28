(ns pa.system
  "Starts and stops a system. Requiring this loads every core component; an app
  requires its own and passes the config that names them."
  (:require [integrant.core :as ig]
            [pa.instance]
            [pa.logging]
            [pa.observability]
            [pa.commands.builtin]
            [pa.commands.handlers]
            [pa.runtime.clients]
            [pa.runtime.dispatcher]
            [pa.runtime.handlers]
            [pa.runtime.streams]
            [pa.storage.events]
            [pa.storage.fs]
            [pa.storage.history]
            [pa.storage.identity]
            [pa.storage.memory-store]
            [pa.db.sqlite]
            [pa.memory.indexer]
            [pa.llm.component]
            [pa.notifier]
            [pa.scheduler.core]
            [pa.session.effects]
            [pa.session.handlers]
            [pa.session.recovery]
            [pa.tools.fs.policy]
            [pa.tools.mcp]
            [pa.tools.mcp.policy]
            [pa.tools.mcp.registry]
            [pa.tools.fs]
            [pa.tools.network.search]
            [pa.tools.network.fetch]
            [pa.tools.network.youtube]
            [pa.tools.os]
            [pa.tools.reminder]
            [pa.tools.time]))

(defonce ^:private state (atom nil))

(defn- startup-error
  "What to tell the person when e is something they can put right, or nil."
  [e]
  (some #(when (:pa/startup-error (ex-data %)) (ex-message %))
        (take-while some? (iterate ex-cause e))))

(defn start!
  "Start a process's system, from a function that reads its config. If it cannot
  start for a reason the person can put right, say so and exit."
  [read-config]
  (try
    (reset! state (ig/init (read-config)))
    (catch Exception e
      (if-let [message (startup-error e)]
        (do (binding [*out* *err*] (println message))
            (System/exit 1))
        (throw e)))))

(defn stop! []
  (when-let [sys @state]
    (ig/halt! sys)
    (reset! state nil)))

(defn ^:export system [] @state)
