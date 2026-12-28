(ns pa.wait
  "For tests of what happens on another thread. A fixed sleep is too short on a busy
  machine, such as a CI runner, sooner or later.")

(defn eventually
  "What pred returns once it is truthy, or nil after five seconds."
  [pred]
  (loop [n 500]
    (or (pred) (when (pos? n) (Thread/sleep 10) (recur (dec n))))))
