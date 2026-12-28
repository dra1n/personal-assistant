(ns pa.runtime.streams
  "What the core broadcasts: runtime state, log entries and the text of replies as
  they are written. Any number of subscribers can listen.

  A subscriber gets channels of its own, which drop what it is too slow to take.
  They are made here rather than passed in because a mult waits for its slowest
  tap: one channel that blocked would hold up every other subscriber.

    :state  the db after each change; only the latest is kept
    :log    {:level :msg :instant}
    :delta  a fragment of the reply being written

  Losing log entries or deltas is harmless. The log file has every entry, and the
  finished reply arrives as state."
  (:require [clojure.core.async :as async]
            [integrant.core :as ig]
            [taoensso.timbre :as log]))

(def ^:private buffers
  {:state #(async/sliding-buffer 1)
   :log   #(async/dropping-buffer 1024)
   :delta #(async/dropping-buffer 4096)})

(defn- channels []
  (update-vals buffers #(async/chan (%))))

(defn- subscribe!
  "Returns {:state <ch> :log <ch> :delta <ch> :close! <fn>}. State arrives when it
  next changes, so read the current one after subscribing, not before."
  [mults]
  (let [taps (channels)]
    (doseq [[k ch] taps]
      (async/tap (mults k) ch))
    (assoc taps :close! (fn []
                          (doseq [[k ch] taps]
                            (async/untap (mults k) ch)
                            (async/close! ch))))))

(defn- log-appender [ch]
  {:enabled?  true
   :async?    false
   :min-level :debug
   :fn        (fn [{:keys [level msg_ instant]}]
                (async/offer! ch {:level level :msg (force msg_) :instant instant}))})

(defmethod ig/init-key :pa.runtime/streams [_ _]
  (let [sources (channels)
        mults   (update-vals sources async/mult)]
    (log/merge-config! {:appenders {:stream (log-appender (:log sources))}})
    {:sources        sources
     ;; Neither ever blocks: both are called on the dispatcher's loop, or while a
     ;; reply is being read.
     :publish-state! #(async/offer! (:state sources) %)
     :publish-delta! #(async/offer! (:delta sources) %)
     :subscribe!     #(subscribe! mults)}))

(defmethod ig/halt-key! :pa.runtime/streams [_ {:keys [sources]}]
  (log/merge-config! {:appenders {:stream {:enabled? false}}})
  ;; Closing a source closes its subscribers' channels too.
  (run! async/close! (vals sources)))
