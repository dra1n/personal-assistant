(ns pa.system
  "Starts and stops a system. Requiring this loads every core component; an app
  requires its own and passes the config that names them."
  (:require [integrant.core :as ig]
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

(defn start! [config]
  (let [sys (ig/init config)]
    (reset! state sys)
    sys))

(defn stop! []
  (when-let [sys @state]
    (ig/halt! sys)
    (reset! state nil)))

(defn ^:export system [] @state)
