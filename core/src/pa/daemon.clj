(ns pa.daemon
  "The core as a process of its own, without a user interface. It runs until it is
  told to stop, whether or not anyone is connected."
  (:require [pa.config :as config]
            [pa.logging :as logging]
            [pa.server]
            [pa.system :as system]))

(defn system-config []
  (config/system-config "daemon.edn"))

;; --quiet leaves the log to its file, for a core whose output goes to a file too.
(defn -main [& args]
  (logging/set-console! (not (some #{"--quiet"} args)))
  (system/start! system-config)
  (.addShutdownHook (Runtime/getRuntime) (Thread. #(system/stop!)))
  @(promise))
