(ns pa.wait
  "For tests of what happens on another thread. A fixed sleep is too short on a busy
  machine, such as a CI runner, sooner or later."
  (:require [clojure.core.async :as async]))

(defn eventually
  "What pred returns once it is truthy, or nil after twenty seconds."
  [pred]
  (loop [n 2000]
    (or (pred) (when (pos? n) (Thread/sleep 10) (recur (dec n))))))

(defn stop-dispatcher!
  "Close a dispatcher, and wait until it has handled what it was sent. All of them write
  to the one db, so one still at work would overwrite the next test's state."
  [{:keys [channel ended]}]
  (async/close! channel)
  (when-not (async/alt!! ended true (async/timeout 20000) false)
    (throw (ex-info "the dispatcher is still at work" {}))))
