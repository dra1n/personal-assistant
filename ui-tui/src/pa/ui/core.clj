(ns pa.ui.core
  "Runs the terminal UI over a connection to the core, and connects again when it is
  lost.

  A connection is what pa.client/connect! returns. Anything of that shape will do:
  pa.app-tui makes one to a core in the same process."
  (:require [charm.program :as charm]
            [clojure.core.async :as async]
            [pa.client :as client]
            [pa.protocol :as protocol]
            [pa.ui.app :as app]
            [pa.ui.subscribe :as subscribe]
            [pa.ui.view :as view]))

(def ^:private retry-ms 1000)

(defn- receive!
  "Hand on what the core sends until the connection is lost."
  [{:keys [messages]} {:keys [db delta log]}]
  (loop []
    (when-let [message (async/<!! messages)]
      (case (:msg/kind message)
        :state  (async/>!! db (:db/value message))
        :stream (async/>!! (case (:stream/id message) :delta delta :log log)
                           (:stream/value message))
        ;; A reply. Nothing the UI asks for has one it needs.
        nil)
      (recur))))

(defn- reconnect!
  "Try until there is a connection. nil if there is no point in trying further, or
  the UI has ended."
  [connect {:keys [link]} ended?]
  (loop []
    (Thread/sleep retry-ms)
    (when-not @ended?
      (let [[connection error message]
            (try [(connect)]
                 (catch Exception e [nil (:client/error (ex-data e)) (ex-message e)]))]
        (cond
          connection connection
          (= :protocol/version-mismatch error)
          (do (async/>!! link {:type :connection/refused :message message}) nil)
          :else (recur))))))

(defn- run-link!
  "Keep the UI's channels fed from one connection after another. current holds the
  live one."
  [connect {:keys [db link] :as channels} current ended?]
  (loop [connection @current]
    (receive! connection channels)
    (reset! current nil)
    (when-not @ended?
      (async/>!! link {:type :connection/lost})
      (when-let [{:keys [hello] :as next-one} (reconnect! connect channels ended?)]
        (reset! current next-one)
        ;; By the same channel as every other state, so that an older one still
        ;; waiting there cannot come after it.
        (async/>!! db (:db/value hello))
        (async/>!! link {:type :connection/restored :hello hello})
        (recur next-one)))))

(defn start!
  "Connect, then run the UI. connect is called with no arguments, again whenever the
  connection is lost; the first failure is thrown.
  Returns {:result <promise of the final model> :stop! <fn>}. Call :stop! after the
  result too: it says goodbye to the core."
  [connect]
  (let [{:keys [hello] :as connection} (connect)
        current  (atom connection)
        ended?   (atom false)
        channels {:db    (async/chan (async/sliding-buffer 1))
                  :delta (async/chan 1024)
                  :log   (async/chan (async/sliding-buffer 1024))
                  :link  (async/chan 8)}
        send!    (fn [event]
                   (try (when-let [{:keys [send!]} @current]
                          (send! (protocol/event event))
                          true)
                        ;; Lost, which the receiving side finds out for itself.
                        (catch Exception _ false)))
        {:keys [quit! result]}
        (charm/run-async
         {:init   (app/init {:db              (:db/value hello)
                             :commands        (:commands hello)
                             :resources       (:resources hello)
                             :llm-model       (:llm/model hello)
                             :send!           send!
                             :db-ch           (:db channels)
                             :watch-cmd       (subscribe/watch-db-cmd (:db channels))
                             :log-ch          (:log channels)
                             :watch-log-cmd   (subscribe/watch-log-cmd (:log channels))
                             :delta-ch        (:delta channels)
                             :watch-delta-cmd (subscribe/watch-delta-cmd (:delta channels))
                             :link-ch         (:link channels)
                             :watch-link-cmd  (subscribe/watch-link-cmd (:link channels))})
          :update app/update-model
          :view   view/view
          :alt-screen  false
          :hide-cursor false})]
    (doto (Thread. #(run-link! connect channels current ended?) "core-connection")
      (.setDaemon true)
      (.start))
    {:result result
     :stop!  (fn []
               (reset! ended? true)
               (quit!)
               (deref result 1000 nil)
               (when-let [{:keys [quit!]} @current] (quit!))
               ;; Bracketed paste, which app/init turned on.
               (doto System/out (.print "[?2004l") (.flush)))}))

(defn -main [& _args]
  (let [[{:keys [result stop!]} error]
        (try [(start! #(client/connect! (client/address)))]
             (catch clojure.lang.ExceptionInfo e
               (if (:client/error (ex-data e)) [nil (ex-message e)] (throw e))))
        error (or error
                  (let [model @result]
                    (stop!)
                    (:exit-message model)))]
    (when error
      (binding [*out* *err*] (println error)))
    (shutdown-agents)
    (System/exit (if error 1 0))))
