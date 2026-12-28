(ns pa.app-tui
  "The core and the terminal client in one process, for development. The client is the
  one that otherwise connects to a daemon, and gets the same messages."
  (:require [clojure.core.async :as async]
            [integrant.core :as ig]
            [pa.config :as config]
            [pa.logging :as logging]
            [pa.protocol :as protocol]
            [pa.protocol.wire :as wire]
            [pa.system :as system]
            [pa.ui.core :as ui]))

(defn- over-the-wire
  "A message as the other side would get it from a socket. What cannot be encoded, or
  arrives as something else, should show up here first."
  [message]
  (wire/decode (wire/encode message)))

(defn connect!
  "What pa.client/connect! returns, for a core in this process."
  [{:keys [connect!]}]
  (let [{:keys [receive! out]} (connect!)
        messages (async/pipe out (async/chan 1 (map over-the-wire)))
        send!    (comp receive! over-the-wire)]
    (send! (protocol/op 0 :client/hello {:protocol/version protocol/version}))
    {:hello    (:op/value (async/<!! messages))
     :messages messages
     :send!    send!
     :quit!    #(send! (protocol/op 1 :client/bye {}))}))

(defmethod ig/init-key :pa.ui/terminal [_ {:keys [clients]}]
  ;; The terminal belongs to the UI from here on, and a log line on stdout would
  ;; scribble over the frame.
  (logging/set-console! false)
  (ui/start! #(connect! clients)))

(defmethod ig/halt-key! :pa.ui/terminal [_ {:keys [stop!]}]
  (stop!)
  (logging/set-console! true))

(defn system-config []
  (config/system-config "app-tui.edn"))

(defn -main [& _args]
  ;; Before anything is logged: the UI that would otherwise do it starts last.
  (logging/set-console! false)
  (let [sys (system/start! system-config)]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. #(system/stop!)))
    @(get-in sys [:pa.ui/terminal :result])
    (System/exit 0)))
