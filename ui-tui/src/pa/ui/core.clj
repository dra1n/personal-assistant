(ns pa.ui.core
  (:require [charm.program :as charm]
            [clojure.core.async :as async]
            [integrant.core :as ig]
            [pa.logging :as logging]
            [pa.protocol :as protocol]
            [pa.state.projection :as projection]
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

(defn- say-hello [{:keys [handle!]}]
  (let [{:op/keys [status value message]}
        (handle! (protocol/op 1 :client/hello {:protocol/version protocol/version}))]
    (if (= :ok status)
      value
      (throw (ex-info message {})))))

(defn- sender
  "What the UI calls with an event. :app/quit-requested is not in the protocol: only
  a UI in the core's own process can end it."
  [{:keys [handle!]} {:keys [dispatch!]}]
  (fn [event]
    (if (= :app/quit-requested (:event/type event))
      (dispatch! event)
      (handle! (protocol/event event)))))

;; ---------------------------------------------------------------------------
;; Integrant component — assembles subscribe + app, manages lifecycle
;; ---------------------------------------------------------------------------

(defmethod ig/init-key :pa.ui/terminal [_ {:keys [dispatcher clients streams]}]
  (let [{:keys [state close!] log-ch :log delta-ch :delta} ((:subscribe! streams))
        db-ch (async/pipe state (async/chan (async/sliding-buffer 1) (map client-view)))
        ;; After subscribing, so no change falls between the two.
        hello (say-hello clients)
        ;; The terminal belongs to the UI from here on, and a log line on stdout
        ;; would scribble over the frame. Logs are shown in the panel instead.
        _     (logging/set-console! false)
        {:keys [quit! result]}
        (charm/run-async
         {:init   (app/init {:db              (:db/value hello)
                             :commands        (:commands hello)
                             :resources       (:resources hello)
                             :db-ch           db-ch
                             :watch-cmd       (subscribe/watch-db-cmd db-ch)
                             :dispatch!       (sender clients dispatcher)
                             :llm-model       (:llm/model hello)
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
