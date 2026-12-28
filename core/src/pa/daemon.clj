(ns pa.daemon
  "The core as a process of its own, without a user interface. It runs until it is
  told to stop, whether or not anyone is connected."
  (:require [pa.config :as config]
            [pa.server]
            [pa.system :as system]))

(defn system-config []
  (config/system-config "daemon.edn"))

(defn -main [& _args]
  (system/start! (system-config))
  (.addShutdownHook (Runtime/getRuntime) (Thread. #(system/stop!)))
  @(promise))
