(ns pa.runtime.clients
  "The core's side of pa.protocol: what each message from a client does, and what a
  connected client is sent. How messages travel is for whoever calls :connect!."
  (:require [clojure.core.async :as async]
            [integrant.core :as ig]
            [pa.commands.registry :as commands]
            [pa.protocol :as protocol]
            [pa.state.db :as db]
            [pa.state.projection :as projection]
            [pa.tools.mcp :as mcp]
            [pa.tools.mcp.registry :as mcp.registry]
            [taoensso.timbre :as log]))

(defn- command-list
  "The commands as a client offers them. Running one is up to the core."
  []
  (->> (commands/all-commands)
       (sort-by :command)
       (mapv (fn [spec]
               (assoc (select-keys spec [:command :description :arg-spec])
                      :hint (commands/usage-hint spec))))))

(defn- resource-list [registry]
  (mapv (fn [resource]
          (let [row (mcp/resource-row resource)]
            (assoc (select-keys row [:name :description :mime-type])
                   :label (mcp/resource-label row))))
        (mcp.registry/all-resources registry)))

;; Commands and resources are sent once. MCP servers connect before any client can
;; and are not reconnected, so neither list changes while the core runs.
(defn- hello [{:keys [llm mcp]} {:keys [op/id] theirs :protocol/version}]
  (if (= theirs protocol/version)
    (let [db (projection/project-for-client (db/current-db))]
      (protocol/reply id {:protocol/version protocol/version
                          :db/rev           (:db/rev db)
                          :db/value         db
                          :llm/model        (:model llm)
                          :commands         (command-list)
                          :resources        (resource-list mcp)}))
    (protocol/failure id :protocol/version-mismatch
                      (str "This client speaks protocol version " theirs
                           " and the core speaks version " protocol/version
                           ". Update the older one"
                           (when (> theirs protocol/version) ", then restart the core")
                           "."))))

(defn- refuse
  "Log it, and return the reply if it asked for one."
  [message why]
  (let [{:keys [op/id] :as m} (when (map? message) message)]
    (log/warn "refused a client's message" (select-keys m [:msg/kind :event/type :op/type]))
    (when (some? id)
      (protocol/failure id :protocol/refused why))))

(defn- handle!
  "Act on a message, and return the reply if it asks for one."
  [{:keys [dispatcher] :as deps} message]
  (if-let [{:keys [msg/kind op/id op/type] :as accepted} (protocol/accept message)]
    (case kind
      :event (do ((:dispatch! dispatcher) (dissoc accepted :msg/kind)) nil)
      :op    (case type
               :client/hello (hello deps accepted)
               :client/bye   (protocol/reply id nil)))
    (refuse message "The core does not accept this request.")))

;; ---------------------------------------------------------------------------
;; Connections
;; ---------------------------------------------------------------------------

(defn- send-all!
  "Put replies on out, and once a hello has been answered, state and streams too.
  Each value waits to be taken before the next is chosen. Whatever arrives meanwhile
  is kept or dropped by the subscription's buffers, so a client that is behind skips
  to the latest state."
  [out replies {:keys [state delta log]}]
  (async/go-loop [ports [replies]
                  rev   -1]
    (let [[v port] (async/alts! ports :priority true)]
      (when (some? v)
        (condp = port
          replies (let [{:keys [reply greeted? last?]} v]
                    (when (async/>! out reply)
                      (cond
                        last?    (async/close! out)
                        greeted? (recur [replies state delta log] (get-in reply [:op/value :db/rev]))
                        :else    (recur ports rev))))
          ;; One from before the hello may still be in the buffer.
          state   (if (> (:db/rev v) rev)
                    (when (async/>! out (protocol/state (projection/project-for-client v)))
                      (recur ports (:db/rev v)))
                    (recur ports rev))
          delta   (when (async/>! out (protocol/stream :delta v)) (recur ports rev))
          log     (when (async/>! out (protocol/stream :log v)) (recur ports rev)))))))

(defn- connect!
  "Returns {:receive! <fn of a message> :out <channel of messages> :close! <fn>}.
  out closes when the core has nothing more to say, which is after it has answered a
  :client/bye. Until a hello is accepted nothing else is.

  The core is told who joins and leaves: a client that says goodbye has quit, and one
  that is closed without it has lost its connection."
  [{:keys [streams dispatcher] :as deps}]
  (let [subscription ((:subscribe! streams))
        replies      (async/chan 32)
        out          (async/chan)
        id           (random-uuid)
        status       (atom :new)
        join!        (fn []
                       (when (compare-and-set! status :new :joined)
                         ((:dispatch! dispatcher) {:event/type :client/joined :client/id id})))
        leave!       (fn [quit?]
                       (when (= :joined (first (reset-vals! status :left)))
                         ((:dispatch! dispatcher) {:event/type :client/left :client/id id :quit? quit?})))
        close!       (fn []
                       (leave! false)
                       ((:close! subscription))
                       (async/close! replies)
                       (async/close! out))]
    (send-all! out replies subscription)
    {:out      out
     :close!   close!
     :receive! (fn [message]
                 (let [hello? (= :client/hello (:op/type message))
                       reply  (if (or hello? (= :joined @status))
                                (handle! deps message)
                                (refuse message "Say hello first."))
                       ok?    (= :ok (:op/status reply))
                       bye?   (and ok? (= :client/bye (:op/type message)))]
                   (when (and ok? hello?) (join!))
                   (when bye? (leave! true))
                   (when (and reply (not (async/offer! replies {:reply    reply
                                                                :greeted? (and ok? hello?)
                                                                :last?    bye?})))
                     ;; Asking without reading the answers.
                     (close!))))}))

(defmethod ig/init-key :pa.runtime/clients [_ deps]
  {:handle!  (partial handle! deps)
   :connect! (partial connect! deps)})
