(ns pa.ui.core
  (:require [charm.program :as charm]
            [clojure.core.async :as async]
            [integrant.core :as ig]
            [pa.logging :as logging]
            [pa.state.db :as db]
            [pa.state.projection :as projection]
            [pa.tools.mcp :as mcp-tools]
            [pa.tools.mcp.registry :as mcp]
            [pa.ui.app :as app]
            [pa.ui.subscribe :as subscribe]
            [pa.ui.view :as view]
            [taoensso.timbre :as log]))

(defn- client-view
  "Runtime state as a client gets it, so that what the projection leaves out is
  missed here first. :app/quit-ready? is not for clients; this one still shares a
  process with the core and quits on it."
  [db]
  (cond-> (projection/project-for-client db)
    (:app/quit-ready? db) (assoc :app/quit-ready? true)))

;; ---------------------------------------------------------------------------
;; Integrant component — assembles subscribe + app, manages lifecycle
;; ---------------------------------------------------------------------------

(defmethod ig/init-key :pa.ui/terminal [_ {:keys [dispatcher streams llm mcp]}]
  (let [{:keys [state close!] log-ch :log delta-ch :delta} ((:subscribe! streams))
        db-ch (async/pipe state (async/chan (async/sliding-buffer 1) (map client-view)))
        ;; The terminal belongs to the UI from here on, and a log line on stdout
        ;; would scribble over the frame. Logs are shown in the panel instead.
        _     (logging/set-console! false)
        {:keys [quit! result]}
        (charm/run-async
         {:init   (app/init {:db              (client-view (db/current-db))
                             :resources       (mapv mcp-tools/resource-row
                                                    (mcp/all-resources mcp))
                             :db-ch           db-ch
                             :watch-cmd       (subscribe/watch-db-cmd db-ch)
                             :dispatch!       (:dispatch! dispatcher)
                             :llm-model       (:model llm)
                             :log-ch          log-ch
                             :watch-log-cmd   (subscribe/watch-log-cmd log-ch)
                             :delta-ch        delta-ch
                             :watch-delta-cmd (subscribe/watch-delta-cmd delta-ch)})
          :update app/update-model
          :view   view/view
          :alt-screen  false
          :hide-cursor false})]
    (log/info "terminal UI initialized")
    {:close! close!
     :quit!  quit!
     :result result}))

(defmethod ig/halt-key! :pa.ui/terminal [_ {:keys [quit! close!]}]
  (close!)
  ;; Restore stdout logging, for REPL use.
  (logging/set-console! true)
  (quit!)
  ;; Disable bracketed paste mode so the terminal is clean after exit.
  (doto System/out (.print "[?2004l") (.flush))
  (log/info "terminal UI stopped"))
