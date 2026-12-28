(ns pa.runtime.handlers
  (:require [pa.llm.prompt :as prompt]
            [pa.runtime.coeffects :as coeffects]
            [pa.runtime.events :as events]
            [pa.runtime.registry :as registry]
            ;; :extraction/run hands over to these; without them registered, a
            ;; shutdown would wait out its timeout.
            [pa.session.effects]
            [pa.session.handlers :as session]
            [pa.state.queries :as queries]
            [pa.state.transitions :as tr]
            [pa.storage.history :as history]
            [pa.tools.registry :as tools]))

(defn- assemble-for [db memories]
  (prompt/assemble {:identity        (:identity db)
                    :conversation    (:conversation db)
                    :memory-snippets (or memories [])}))

(registry/reg-handler :notifications/clear
                      (fn [{:keys [db]}]
                        {:db (tr/clear-notifications db)}))

(registry/reg-handler :notification/dismiss
                      (fn [{:keys [db event]}]
                        {:db (tr/dismiss-notification db (:notification/id event))}))

;; ---------------------------------------------------------------------------
;; Settings handlers
;;
;; Runtime settings live in the :settings map, changed only here via the
;; set-setting transition through the :db effect (never mutated directly). The
;; /markdown command dispatches :settings/set; consumers read via
;; queries/setting. Not persisted this phase — see Phase 7 requirements.
;; ---------------------------------------------------------------------------

(registry/reg-handler :settings/set
                      (fn [{:keys [db event]}]
                        {:db    (tr/set-setting db (:key event) (:value event))
                         :trace {:event/type :settings/set
                                 :key        (:key event)
                                 :value      (:value event)}}))

;; Dispatched once at dispatcher startup with the :settings map from
;; <PA_HOME>/config.edn; merges it over the code defaults so config wins.
(registry/reg-handler :system/settings-loaded
                      (fn [{:keys [db event]}]
                        {:db    (tr/merge-settings db (:settings event))
                         :trace {:event/type :system/settings-loaded
                                 :settings   (:settings event)}}))

;; ---------------------------------------------------------------------------
;; System lifecycle handlers
;; ---------------------------------------------------------------------------

(registry/reg-handler :system/identity-loaded
                      (fn [{:keys [db event]}]
                        {:db (tr/set-identity db (:identity event))}))

(registry/reg-handler :history/loaded
                      (fn [{:keys [db event]}]
                        {:db (tr/set-history db (:entries event))}))

;; ---------------------------------------------------------------------------
;; Memory handlers
;; ---------------------------------------------------------------------------

(registry/reg-handler :memory/stored
                      (fn [{:keys [db event]}]
                        {:db           (tr/add-memory db (:record event))
                         :memory/index (:record event)
                         :trace        {:event/type :memory/stored :id (get-in event [:record :memory/id])}}))

;; ---------------------------------------------------------------------------
;; Conversation handlers
;;
;; A plain turn is two persisted events: :user/message (in) and
;; :assistant/response (out). Both append to :conversation and are stored, so
;; replay reconstructs the conversation from them alone. :user/message also
;; assembles the prompt and emits the :llm/invoke effect; replay applies only
;; :db, so the LLM is never called on replay.
;;
;; When the model calls a tool instead of answering, the turn grows: each
;; :assistant/tool-call → :tool/result pair adds two persisted events, and a
;; final :assistant/response closes the turn. The follow-up :llm/invoke
;; re-advertises tools so the model can chain calls (search → fetch → answer);
;; the model is expected to stop calling tools once it has enough information.
;; ---------------------------------------------------------------------------

;; A message that @-mentions resources takes one extra hop before the model is
;; called: reading a resource is I/O, so it becomes a :mcp/resolve-mentions
;; effect whose result arrives as :mcp/mentions-resolved, and that handler emits
;; the :llm/invoke this one would have. A message with no mentions — every
;; message, in a session with no MCP servers — takes exactly the path it always
;; did.
(registry/reg-handler :user/message
                      [coeffects/memories-interceptor coeffects/mentions-interceptor]
                      (fn [{:keys [db event memories mentions]}]
                        (let [content    (:content event)
                              db'        (-> db
                                             (tr/add-conversation-entry {:role :user :content content})
                                             tr/begin-turn)
                              entry      (history/make-entry content)
                              duplicate? (= content (:history/text (last (:history/entries db))))]
                          (cond-> {:db          (if duplicate? db' (tr/append-history db' entry))
                                   :event/store event
                                   :trace       {:event/type :user/message}}
                            (seq mentions)
                            (assoc :mcp/resolve-mentions {:content   content
                                                          :resources mentions})

                            (empty? mentions)
                            (assoc :llm/invoke {:messages (assemble-for db' memories)
                                                :opts     {:tools (tools/advertise)}})

                            (not duplicate?)
                            (assoc :history/append entry)))))

;; The resolved contents live in this event, so replaying the log rebuilds the
;; attachments without an MCP server present — the same reason replay never
;; calls the LLM. :content is carried over so memory retrieval sees the message
;; text, exactly as it did on :user/message.
(registry/reg-handler :mcp/mentions-resolved
                      [coeffects/memories-interceptor]
                      (fn [{:keys [db event memories]}]
                        (let [db' (tr/attach-resources db (:attachments event))]
                          {:db          db'
                           :event/store event
                           :llm/invoke  {:messages (assemble-for db' memories)
                                         :opts     {:tools (tools/advertise)}}
                           :trace       {:event/type :mcp/mentions-resolved}})))


;; An MCP prompt is rendered by its server, so invoking one takes the same two
;; hops a mention does: :mcp/get-prompt fetches the messages, and the resolved
;; event carries them into the conversation. Persisting the resolved event is
;; what lets replay rebuild the turn without the server.
(registry/reg-handler :mcp/prompt-invoke
                      (fn [{:keys [event]}]
                        {:mcp/get-prompt {:server    (:server event)
                                          :prompt    (:prompt event)
                                          :arguments (:arguments event)}
                         :trace          {:event/type :mcp/prompt-invoke}}))

(registry/reg-handler :mcp/prompt-resolved
                      (fn [{:keys [db event]}]
                        (let [db' (tr/begin-turn (reduce tr/add-conversation-entry db (:messages event)))]
                          {:db          db'
                           :event/store event
                           :llm/invoke  {:messages (assemble-for db' [])
                                         :opts     {:tools (tools/advertise)}}
                           :trace       {:event/type :mcp/prompt-resolved}})))

(registry/reg-handler :assistant/tool-call
                      (fn [{:keys [db event]}]
                        (let [{:keys [content tool-calls]} event
                              tc  (first tool-calls)                ; fire the first; the rest run sequentially via :tool/result
                              db' (tr/add-conversation-entry db {:role       :assistant
                                                                 :content    content
                                                                 :tool-calls tool-calls})]
                          {:db          db'
                           :event/store event
                           :tool/invoke {:tool/name      (:name tc)
                                         :tool/args      (:arguments tc)
                                         :tool/call-id   (:id tc)
                                         :llm/follow-up? true}
                           :trace       {:event/type :assistant/tool-call :tool/name (:name tc)}})))

(registry/reg-handler :assistant/response
                      (fn [{:keys [db event]}]
                        (session/close-if-unattended
                         {:db          (-> db
                                           (tr/add-conversation-entry {:role :assistant :content (:content event)})
                                           tr/end-turn)
                          :event/store event
                          :trace       {:event/type :assistant/response}})))

;; ---------------------------------------------------------------------------
;; Tool handlers
;;
;; :tool/result is the persisted outcome of a :tool/invoke effect. The effect
;; performs the side effect (and is never replayed); this handler records the
;; result into runtime state and stores it, so replay reconstructs tool
;; outcomes as data without re-running the tool — the same pattern as
;; :llm/invoke -> :assistant/response and :memory/write -> :memory/stored.
;;
;; When the result carries a :tool/call-id it came from an LLM tool call, so the
;; outcome is also appended to the conversation as a :role :tool turn. The model
;; may have requested several tools in one turn; they run sequentially —
;; whenever a result lands, the next unresolved call in the batch is fired, and
;; only once every call has a result (and the event carries :llm/follow-up? true)
;; does the LLM get re-invoked (with tools, enabling multi-hop) to continue.
;; This keeps the assistant message's N tool_calls matched by N tool results, as
;; the API requires. A result with no :tool/call-id (a directly-invoked tool)
;; only records.
;; ---------------------------------------------------------------------------

(defn- tool-result->content
  "A string rendering of the tool outcome for the :role :tool conversation turn."
  [event]
  (if (= :error (:tool/status event))
    (str "ERROR: " (get-in event [:tool/error :message] (:tool/error event)))
    (pr-str (:tool/output event))))

(defn- unresolved-tool-calls
  "The tool-calls of the most recent assistant tool-call turn that don't yet
  have a matching :role :tool result after it, in order. Empty once the whole
  batch is resolved. Drives sequential execution of a multi-call turn."
  [conversation]
  (let [conv (vec conversation)
        idx  (->> conv
                  (keep-indexed (fn [i e] (when (seq (:tool-calls e)) i)))
                  last)]
    (when idx
      (let [satisfied (set (keep :tool-call-id (subvec conv (inc idx))))]
        (remove #(satisfied (:id %)) (:tool-calls (nth conv idx)))))))

(registry/reg-handler :tool/result
                      (fn [{:keys [db event]}]
                        (let [base {:db          (tr/add-tool-result db (events/payload event))
                                    :event/store event
                                    :trace       {:event/type  :tool/result
                                                  :tool/name   (:tool/name event)
                                                  :tool/status (:tool/status event)}}]
                          (if-let [call-id (:tool/call-id event)]
                            (let [db'     (tr/add-conversation-entry (:db base)
                                                                     {:role         :tool
                                                                      :tool-call-id call-id
                                                                      :content      (tool-result->content event)})
                                  pending (unresolved-tool-calls (:conversation db'))]
                              (cond-> (assoc base :db db')
                                ;; more calls in this batch — fire the next one
                                (seq pending)
                                (assoc :tool/invoke {:tool/name      (:name (first pending))
                                                     :tool/args      (:arguments (first pending))
                                                     :tool/call-id   (:id (first pending))
                                                     :llm/follow-up? (:llm/follow-up? event)})
                                ;; batch complete — re-invoke the LLM with tools for multi-hop
                                (and (empty? pending) (:llm/follow-up? event))
                                (assoc :llm/invoke {:messages (assemble-for db' [])
                                                    :opts     {:tools (tools/advertise)}})))
                            base))))

;; ---------------------------------------------------------------------------
;; App lifecycle
;; ---------------------------------------------------------------------------

;; ctrl+c's entry point: names the user's intent ("quit") rather than reaching
;; for :extraction/run directly, and triggers it as an effect. :extraction/run
;; stays reusable, ordinary memory-extraction plumbing; :quit? is the only
;; thing that ties this run to a shutdown (see :extraction/done below).
(registry/reg-handler :app/quit-requested
                      (fn [_]
                        {:dispatch {:event/type :extraction/run :quit? true}}))

;; ---------------------------------------------------------------------------
;; Memory extraction
;; ---------------------------------------------------------------------------

;; The process is ending, so the active session is too: close it — extract, then
;; name and save — and report :extraction/done once it is on disk under its name.
;; What to extract comes from the session's own log, never from :conversation,
;; which /clear empties and a resumed session fills with turns already extracted.
(registry/reg-handler :extraction/run
                      (fn [{:keys [event]}]
                        {:session/read {:reply {:event/type :session/closing-read
                                                :then       {:event/type :extraction/done
                                                             :done       (:done event)
                                                             :quit?      (:quit? event)}}}}))

(registry/reg-handler :extraction/write-memory
                      (fn [{:keys [event]}]
                        {:memory/write (:record event)}))

(registry/reg-handler :extraction/merge-wisdom
                      (fn [{:keys [event]}]
                        {:wisdom/merge (:items event)}))

;; Exception to the no-side-effects rule: delivers the halt coordination
;; promise so ig/halt-key! unblocks and closes the channel. This is
;; infrastructure glue, not domain logic — the promise never touches db state.
;;
;; :quit? marks a UI-initiated shutdown (ctrl+c): flipping :app/quit-ready?
;; in db lets pa.ui.app see it via the normal :runtime/db-updated subscription
;; and only then quit the charm program, so extraction's log lines land in the
;; still-live UI instead of firing after the terminal has already torn down.
;;
;; A session left by /load or /new may still be closing in the background. Exiting
;; would cut its extraction short, so the exit waits for it.
(defn- exit [db {:keys [done quit?]}]
  (when done (deliver done :ok))
  (cond-> db quit? (assoc :app/quit-ready? true)))

(registry/reg-handler :extraction/done
                      (fn [{:keys [db event]}]
                        (cond
                          (queries/sessions-closing? db) {:db (tr/await-closing db event)}
                          (:quit? event)                 {:db (exit db event)}
                          :else                          (do (exit db event) {}))))

(registry/reg-handler :session/closed
                      (fn [{:keys [db event]}]
                        ;; The same exception as above: recovery is waiting.
                        (some-> (:done event) (deliver :ok))
                        (let [db' (tr/remove-closing db (:closing/id event))]
                          {:db (if (queries/sessions-closing? db')
                                 db'
                                 (reduce exit (tr/clear-exits-waiting db')
                                         (queries/exits-waiting db')))})))
