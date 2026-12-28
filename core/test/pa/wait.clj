(ns pa.wait
  "For tests of what happens on another thread. A fixed sleep is too short on a busy
  machine, such as a CI runner, sooner or later.")

(defn eventually
  "What pred returns once it is truthy, or nil after twenty seconds."
  [pred]
  (loop [n 2000]
    (or (pred) (when (pos? n) (Thread/sleep 10) (recur (dec n))))))
