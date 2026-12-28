(ns pa.runtime.deltas
  "The LLM streaming side-channel: the dispatcher produces (via emit-delta!), a
  user interface consumes. Its own component, so both can depend on it without a
  dependency cycle.

  The buffer drops when full. Live display is best-effort; the full response text
  is accumulated by the :llm/invoke effect, not reconstructed from this channel."
  (:require [clojure.core.async :as async]
            [integrant.core :as ig]))

(defmethod ig/init-key :ui/deltas [_ _]
  (async/chan (async/dropping-buffer 4096)))

(defmethod ig/halt-key! :ui/deltas [_ ch]
  (some-> ch async/close!))
