(ns pa.runtime.clients
  "The core's side of pa.protocol: what each message from a client does. How it
  arrived, and where a reply goes, is for whoever calls :handle!. State and streams
  are broadcast by pa.runtime.streams."
  (:require [integrant.core :as ig]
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

(defn- handle!
  "Act on a message, and return the reply if it asks for one."
  [{:keys [dispatcher] :as deps} message]
  (if-let [{:keys [msg/kind op/id op/type] :as accepted} (protocol/accept message)]
    (case kind
      :event (do ((:dispatch! dispatcher) (dissoc accepted :msg/kind)) nil)
      :op    (case type
               :client/hello (hello deps accepted)
               :client/bye   (protocol/reply id nil)))
    (let [{:keys [op/id] :as m} (when (map? message) message)]
      (log/warn "refused a client's message" (select-keys m [:msg/kind :event/type :op/type]))
      (when (some? id)
        (protocol/failure id :protocol/refused "The core does not accept this request.")))))

(defmethod ig/init-key :pa.runtime/clients [_ deps]
  {:handle! (partial handle! deps)})
