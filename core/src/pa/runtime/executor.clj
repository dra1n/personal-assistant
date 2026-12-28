(ns pa.runtime.executor
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [pa.llm.provider :as provider]
            [pa.memory.consolidation :as consolidation]
            [pa.memory.extraction :as extraction]
            [pa.memory.records :as records]
            [pa.session.naming :as naming]
            [pa.state.db :as db]
            [pa.storage.session :as session]
            [pa.tools.mcp :as mcp]
            [pa.tools.mcp.client :as client]
            [pa.tools.registry :as tools]
            [taoensso.timbre :as log]))

;; ---------------------------------------------------------------------------
;; Effect executor
;;
;; execute-effect is a multimethod dispatched on effect-type keyword.
;; Handlers return an effects map; execute-effects! iterates it and calls
;; execute-effect for each entry.
;;
;; ctx is a map passed from the dispatcher containing runtime capabilities:
;;   {:dispatch! fn}
;;
;; Effect vocabulary (Phase 1):
;;
;;   Runtime effects (pure/internal — safe to replay):
;;     :db             — reset runtime state to the new value
;;     :dispatch       — enqueue a new event immediately
;;     :dispatch-later — schedule a delayed event dispatch
;;
;;   Observability effects:
;;     :log/info  — structured log entry via Timbre
;;     :trace     — append an entry to the runtime trace log
;;     :tap       — emit a value via tap> for Portal inspection
;;
;;   Persistence effects (stub — implemented in Phase 2):
;;     :event/store — no-op; defined so Phase 2 is a drop-in
;;
;; MUTATION RULE: :db is the only permitted site for swap!/reset! on db/db.
;;
;; COMPOSITION RULE: an effect never executes another effect. It does its I/O and
;; dispatches an event saying what it found; a handler decides what follows. An
;; effect started from inside another is missing from the trace log, skips
;; validation, and hides a decision where only an integration test can reach it.
;; ---------------------------------------------------------------------------

(defmulti execute-effect
  (fn [effect-type _params _ctx] effect-type))

;; --- :db ---------------------------------------------------------------

(defmethod execute-effect :db [_ new-db _ctx]
  (swap! db/db #(assoc new-db :db/rev (inc (:db/rev % 0)))))

;; --- :dispatch ---------------------------------------------------------

(defmethod execute-effect :dispatch [_ event-map {:keys [dispatch!]}]
  (dispatch! event-map))

;; --- :dispatch-later ---------------------------------------------------
;;
;; params: {:event event-map :delay-ms ms}

(defmethod execute-effect :dispatch-later [_ {:keys [event delay-ms]} {:keys [dispatch!]}]
  (async/go
    (async/<! (async/timeout delay-ms))
    (dispatch! event)))

;; --- :log/info ---------------------------------------------------------
;;
;; params: {:message str, ...extra keys passed as context}

(defmethod execute-effect :log/info [_ {:keys [message] :as params} _ctx]
  (log/info message (dissoc params :message)))

;; --- :trace ------------------------------------------------------------
;;
;; params: any map; :timestamp is stamped automatically if absent

(defmethod execute-effect :trace [_ params _ctx]
  (let [entry (merge {:timestamp (java.time.Instant/now)} params)]
    (db/trace! entry)))

;; --- :tap --------------------------------------------------------------

(defmethod execute-effect :tap [_ value _ctx]
  (tap> value))

;; --- :event/store -------------------------------------------------------
;;
;; params: the event map to persist.
;; ctx must contain :store-event! fn supplied by :storage/events component.
;;
;; The store opens a session when an event arrives and there is none, so this is
;; the only place that can tell runtime state one now exists.

(defmethod execute-effect :event/store [_ event {:keys [store-event! current-session dispatch!]}]
  (if store-event!
    (let [active (or current-session (constantly nil))
          open?  (some? (active))]
      (store-event! event)
      (when-let [opened (and (not open?) (active))]
        (dispatch! {:event/type :session/opened :session opened})))
    (log/warn ":event/store called but no :store-event! in ctx — is :storage/events wired?")))

;; --- :memory/write ------------------------------------------------------
;;
;; params: a memory record map (pa.memory.records/make output).
;; ctx must contain :write-memory! fn supplied by :memory/store component.
;; On success the handler receives a :memory/stored dispatch carrying the
;; persisted record (with :memory/path stamped by the writer).

(defmethod execute-effect :memory/write [_ record {:keys [write-memory! dispatch!]}]
  (if write-memory!
    (let [persisted (write-memory! record)]
      (dispatch! {:event/type :memory/stored :record persisted}))
    (log/warn ":memory/write called but no :write-memory! in ctx — is :memory/store wired?")))

;; --- :memory/index ------------------------------------------------------
;;
;; params: a persisted memory record map (with :memory/path stamped).
;; ctx must contain :index-memory! fn supplied by :memory/indexer component.

(defmethod execute-effect :memory/index [_ record {:keys [index-memory!]}]
  (if index-memory!
    (index-memory! record)
    (log/warn ":memory/index called but no :index-memory! in ctx — is :memory/indexer wired?")))

;; --- :llm/invoke --------------------------------------------------------
;;
;; params: {:messages [{:role :content} ...], :opts {...}?}
;; ctx must contain :llm-provider, :emit-delta!, and :dispatch!.
;;
;; Streams on a background thread so the dispatcher loop is never blocked.
;; Each delta is pushed to the UI via emit-delta! (best-effort live display);
;; the full accumulated text is dispatched as a single :assistant/response
;; event on completion (the authoritative, persisted result).

(defmethod execute-effect :llm/invoke [_ {:keys [messages opts]} {:keys [llm-provider emit-delta! dispatch!]}]
  (if llm-provider
    (future
      (try
        (let [{:keys [content tool-calls]}
              (provider/stream llm-provider messages (or opts {})
                               (fn [delta] (when emit-delta! (emit-delta! delta))))]
          (if (seq tool-calls)
            ;; The model requested tools — hand off to the tool-call path.
            (dispatch! {:event/type :assistant/tool-call :content content :tool-calls tool-calls})
            (dispatch! {:event/type :assistant/response :content content})))
        (catch Throwable e
          (log/error e "LLM stream failed")
          (dispatch! {:event/type :assistant/response
                      :content (str "⚠ LLM error: " (.getMessage e))}))))
    (log/warn ":llm/invoke called but no :llm-provider in ctx — is :llm/provider wired?")))

;; --- :mcp/resolve-mentions ----------------------------------------------
;;
;; params: {:content <the message text>, :resources [<resource rows>]}
;; ctx must contain :dispatch! and, to read anything, :mcp/registry.
;;
;; Reads each @-mentioned resource off-thread and dispatches
;; :mcp/mentions-resolved with the results — the same future + dispatch! hop
;; :llm/invoke uses. A resource that cannot be read is attached as an error
;; rather than dropped: the model must not be left believing it read something
;; it did not. The event is dispatched either way, because the person's message
;; is waiting on it.

(defn- read-mention
  [registry {:keys [server uri] :as row}]
  (if-let [conn (get-in registry [:clients server])]
    (try
      (mcp/read-resource conn row)
      (catch Throwable e
        (log/warn "mcp: could not read mentioned resource"
                  {:server server :uri uri :error (ex-message e)})
        (assoc row :error (ex-message e))))
    (do (log/warn "mcp: mentioned resource's server is not connected" {:server server :uri uri})
        (assoc row :error "server is not connected"))))

(defmethod execute-effect :mcp/resolve-mentions
  [_ {:keys [content resources]} {:keys [dispatch!] :as ctx}]
  (let [registry (:mcp/registry ctx)]
    (future
      (let [attachments (mapv #(read-mention registry %) resources)]
        (dispatch! {:event/type  :mcp/mentions-resolved
                    :content     content
                    :attachments attachments})))))

;; --- :mcp/get-prompt ----------------------------------------------------
;;
;; params: {:server <kw>, :prompt <string>, :arguments {<name> <value>}}
;; ctx must contain :dispatch! and :mcp/registry.
;;
;; Renders a prompt on its server and dispatches :mcp/prompt-resolved with the
;; messages it returned. A failure surfaces as :command/rejected — the person
;; typed a slash command, so the answer belongs where a usage error would go,
;; not in a silent log line.

(defmethod execute-effect :mcp/get-prompt
  [_ {:keys [server prompt arguments]} {:keys [dispatch!] :as ctx}]
  (let [conn (get-in ctx [:mcp/registry :clients server])]
    (if-not conn
      (do (log/warn "mcp: prompt's server is not connected" {:server server :prompt prompt})
          (dispatch! {:event/type :command/rejected
                      :command    (mcp/prompt-command-name server prompt)
                      :reason     :mcp/not-connected
                      :message    (str (name server) " is not connected")}))
      (future
        (try
          (let [messages (mcp/prompt-messages (client/get-prompt conn prompt arguments))]
            (if (seq messages)
              (dispatch! {:event/type :mcp/prompt-resolved
                          :server     server
                          :prompt     prompt
                          :messages   messages})
              (dispatch! {:event/type :command/rejected
                          :command    (mcp/prompt-command-name server prompt)
                          :reason     :mcp/empty-prompt
                          :message    (str "/" (mcp/prompt-command-name server prompt)
                                           " returned nothing to say")})))
          (catch Throwable e
            (log/warn "mcp: could not render prompt"
                      {:server server :prompt prompt :error (ex-message e)})
            (dispatch! {:event/type :command/rejected
                        :command    (mcp/prompt-command-name server prompt)
                        :reason     :mcp/prompt-error
                        :message    (str "/" (mcp/prompt-command-name server prompt)
                                         " failed: " (ex-message e))})))))))

;; --- :tool/invoke -------------------------------------------------------
;;
;; params: {:tool/name <qualified-kw>, :tool/args <map>, :tool/dry-run? <bool>?}
;; ctx is the runtime capability map; it must contain :dispatch!. The tool fn is
;; called as (tool-fn args ctx), so a tool reaches its capabilities (the access
;; policy added in Group 2, dispatch!, etc.) through the same ctx.
;;
;; Resolves the tool from the global registry, times the call, emits a
;; structured log line, and dispatches exactly one :tool/result event carrying
;; the outcome. Like :llm/invoke, the side effect is the impure hop and is never
;; replayed; the dispatched :tool/result is the persisted, replayable record.
;;
;; Dry-run (params :tool/dry-run?) logs the descriptor and emits a :tool/result
;; with status :dry-run WITHOUT calling the tool fn, so no side effect occurs.

(defn- elapsed-ms [start-nanos]
  (quot (- (System/nanoTime) start-nanos) 1000000))

(defmethod execute-effect :tool/invoke
  [_ {tool-name :tool/name args :tool/args dry-run? :tool/dry-run?
      call-id :tool/call-id follow-up? :llm/follow-up?}
   {:keys [dispatch!] :as ctx}]
  (let [tool         (tools/get-tool tool-name)
        schema-error (when tool (tools/validate-args (:schema tool) args))
        ;; Echo correlation/routing keys back on the result so the
        ;; :tool/result handler can match an LLM tool call and continue the turn.
        result!      (fn [m] (dispatch! (merge {:event/type :tool/result
                                                :tool/name  tool-name
                                                :tool/args  args}
                                               (when call-id {:tool/call-id call-id})
                                               (when follow-up? {:llm/follow-up? true})
                                               m)))]
    (cond
      (nil? tool)
      (do (log/warn ":tool/invoke for unknown tool — ignoring" {:tool/name tool-name})
          (result! {:tool/status :error
                    :tool/error  {:type :unknown-tool :tool/name tool-name}}))

      (some? schema-error)
      (do (log/warn ":tool/invoke arg validation failed" {:tool/name tool-name :error schema-error})
          (result! {:tool/status :error
                    :tool/error  {:type :tool/invalid-args :message schema-error}}))

      dry-run?
      (do (log/info "tool dry-run — side effect skipped"
                    {:tool/name tool-name :tool/args args :tool/dry-run true})
          (result! {:tool/status :dry-run}))

      :else
      (let [start (System/nanoTime)]
        (try
          (let [output ((:fn tool) args ctx)
                ms     (elapsed-ms start)]
            (log/info "tool invoked"
                      {:tool/name tool-name :tool/args args :tool/duration-ms ms})
            (result! {:tool/status :ok :tool/output output :tool/duration-ms ms}))
          (catch Throwable e
            (let [ms       (elapsed-ms start)
                  ;; Preserve a thrown ex-info's data (e.g. :tool/access-denied
                  ;; from policy/check) so the result is distinguishable, not a
                  ;; generic :exception. Plain throwables fall back to :exception.
                  ex-data' (when (instance? clojure.lang.ExceptionInfo e) (ex-data e))]
              (log/error e "tool invocation failed" {:tool/name tool-name :tool/args args})
              (result! {:tool/status      :error
                        :tool/duration-ms ms
                        :tool/error       (merge {:type :exception :message (.getMessage e)}
                                                 ex-data')}))))))))

;; --- :history/append ----------------------------------------------------
;;
;; params: a history entry map (pa.storage.history/make-entry output).
;; ctx must contain :append-history! fn supplied by :storage/history component.
;; The in-memory :history/entries update is handled separately via the :db effect
;; in the handler; this effect is responsible for disk persistence only.

(defmethod execute-effect :history/append [_ entry {:keys [append-history!]}]
  (if append-history!
    (append-history! entry)
    (log/warn ":history/append called but no :append-history! in ctx — is :storage/history wired?")))

;; --- :extraction/classify -----------------------------------------------
;;
;; params: {:turns <conversation vector> :session-id <string or nil>
;;          :done <promise or nil> :quit? <bool> :then <event or nil>}
;; :then replaces :extraction/done as the event that reports completion. It gets
;; an :extracted? key saying whether the model was actually consulted, so a
;; failed extraction can be told from one that found nothing.
;; Runs the LLM call on a background thread (like :llm/invoke) so the
;; go-loop is never blocked. Events are dispatched in order within the
;; future, so channel FIFO ordering is preserved.

(defmethod execute-effect :extraction/classify [_ {:keys [turns session-id done quit? then]} {:keys [llm-provider dispatch!]}]
  (letfn [(finish [extracted?]
            (dispatch! (if then
                         (assoc then :extracted? extracted?)
                         {:event/type :extraction/done :done done :quit? quit?})))]
    (if-not llm-provider
      (do (log/warn ":extraction/classify skipped — no :llm-provider in ctx") (finish false))
      (future
        (try
          (let [messages            (extraction/classify-messages turns)
                {:keys [content]}   (provider/invoke llm-provider messages {})
                {:keys [ephemeral
                        permanent]} (extraction/parse-response content)]
            (doseq [{:keys [title summary]} ephemeral]
              (when (and (seq title) (seq summary))
                (dispatch! {:event/type :extraction/write-memory
                            :record     (records/make
                                         (cond-> {:memory/type    :episodic
                                                  :memory/title   title
                                                  :memory/summary summary}
                                           session-id (assoc :memory/session-id session-id)))})))
            (when (seq permanent)
              (dispatch! {:event/type :extraction/merge-wisdom :items permanent}))
            (log/info "extraction complete" {:ephemeral (count ephemeral)
                                             :permanent (count permanent)})
            (finish true))
          (catch Exception e
            (log/warn e ":extraction/classify failed") (finish false)))))))

;; --- :session/name ------------------------------------------------------
;;
;; params: {:turns <conversation vector> :name <explicit slug or nil>
;;          :session <session value or nil> :ended-at <Instant or nil>
;;          :announce? <bool> :done <promise or nil> :then <event or nil>}
;;
;; Everything after :name is carried through untouched for :session/save.
;;
;; Derives the name a session will be saved under and dispatches
;; :session/named. The impure hop is the LLM call; the rename it leads to is
;; :session/save. Three ways out, and all of them dispatch:
;;
;;   an explicit /save <name>  — no model involved
;;   too short, or no provider — the deterministic fallback
;;   otherwise                 — the model, falling back if it fails
;;
;; A session must always end up saved, so there is no path here that dispatches
;; nothing. Naming failure degrades the name, never the durability.

(defmethod execute-effect :session/name [_ {:keys [turns name session ended-at announce? done then]} {:keys [llm-provider dispatch!]}]
  (letfn [(finish [{:keys [title slug]}]
            (dispatch! {:event/type :session/named :title title :slug slug
                        :session session :ended-at ended-at
                        :announce? announce? :done done :then then}))]
    (if-let [explicit (naming/sanitize-slug name)]
      (finish {:title (or (not-empty name) explicit) :slug explicit})
      (if (or (nil? llm-provider) (not (naming/nameable? turns)))
        (finish (naming/fallback-name turns))
        (future
          (finish
           (try
             (let [{:keys [content]} (provider/invoke llm-provider (naming/naming-messages turns) {})]
               (naming/name-for turns content))
             (catch Exception e
               (log/warn e ":session/name failed — falling back to a deterministic name")
               (naming/fallback-name turns)))))))))

;; --- :session/save -------------------------------------------------------
;;
;; params: {:title <string> :slug <string> :session <session value or nil>
;;          :ended-at <Instant or nil> :announce? <bool> :done <promise or nil>
;;          :then <event or nil>}
;; :done is delivered and :then dispatched however this ends, including when the
;; save fails: a shutdown is waiting on one or the other.
;; ctx must contain :current-session and :switch-session! from :storage/events.
;;
;; Saves the active session unless :session names another one — one that crashed,
;; or that was switched away from while its name was being generated. That one is
;; saved and stays closed: only the active session's own rename moves the append
;; path. Identity is :session/id, because the directory is what changes; and when
;; it is the active session, the live value wins, because its message count may
;; have moved on since naming began — all but how much has been extracted, which
;; only the session handed in knows.
;;
;; The name is only applied to a :session that is still unsaved. By the time a
;; background naming finishes, the person may have named the session themselves.
;;
;; A directory that is gone was already saved under another name, by a second
;; naming of the same session that finished first.
;;
;; The rename is the whole of saving, so this is idempotent by construction: a
;; session whose directory already carries a saved name has nothing left to
;; move, and only its sidecar is rewritten.

(defmethod execute-effect :session/save [_ {:keys [title slug ended-at announce? done then] target :session} {:keys [current-session switch-session! dispatch!]}]
  (try
    (let [current (when current-session (current-session))
          active? (and current (or (nil? target)
                                   (= (:session/id target) (:session/id current))))
          to-save (if active?
                    (merge current (select-keys target [:session/extracted-turns]))
                    target)]
      (cond
        (nil? to-save)
        (log/debug ":session/save — no session open, nothing to save")

        (not (.isDirectory (io/file (:session/dir to-save))))
        (log/info ":session/save — already saved under another name"
                  {:session/dir (:session/dir to-save)})

        :else
        (let [named? (and target (not (session/provisional? to-save)))
              saved  (session/save! to-save (cond-> (if named?
                                                      {}
                                                      {:session/title title
                                                       :session/slug  slug})
                                              ended-at (assoc :session/ended-at ended-at)))]
          (when (and switch-session! active?) (switch-session! saved))
          (log/info "session saved" {:session/dir   (:session/dir saved)
                                     :session/title (:session/title saved)})
          (when dispatch!
            (dispatch! {:event/type :session/saved :session saved :announce? announce?})))))
    (catch Exception e
      (log/error e "session could not be saved — its log is intact and will be recovered"))
    (finally
      (when done (deliver done :ok))
      (when then (dispatch! then)))))

;; --- :wisdom/merge -------------------------------------------------------
;;
;; params: a seq of plain-string fact items.
;; ctx must contain :merge-wisdom! fn supplied by :memory/store component.

(defmethod execute-effect :wisdom/merge [_ items {:keys [merge-wisdom!]}]
  (if merge-wisdom!
    (merge-wisdom! items)
    (log/warn ":wisdom/merge called but no :merge-wisdom! in ctx — is :memory/store wired?")))

;; --- :wisdom/consolidate -------------------------------------------------
;;
;; params: {} (no input — reads current wisdom file, rewrites it)
;; Runs the LLM on a background thread (same pattern as :extraction/classify).
;; ctx must contain :llm-provider and :rewrite-wisdom! from :memory/store.

(defmethod execute-effect :wisdom/consolidate [_ _ {:keys [llm-provider read-wisdom! rewrite-wisdom!]}]
  (if-not rewrite-wisdom!
    (log/warn ":wisdom/consolidate called but no :rewrite-wisdom! in ctx — is :memory/store wired?")
    (future
      (try
        (let [current (read-wisdom!)]
          (if (empty? current)
            (log/info "wisdom consolidation skipped — nothing to consolidate")
            (if-not llm-provider
              (log/warn ":wisdom/consolidate skipped — no :llm-provider in ctx")
              (let [messages          (consolidation/consolidation-messages current)
                    {:keys [content]} (provider/invoke llm-provider messages {})
                    consolidated      (consolidation/parse-response content)]
                (if (empty? consolidated)
                  (log/warn ":wisdom/consolidate — LLM returned empty list, skipping rewrite")
                  (do (rewrite-wisdom! consolidated)
                      (log/info "wisdom consolidated"
                                {:before (count current) :after (count consolidated)})))))))
        (catch Exception e
          (log/warn e ":wisdom/consolidate failed"))))))

;; --- default -----------------------------------------------------------

(defmethod execute-effect :default [effect-type _params _ctx]
  (log/warn "unknown effect type — ignoring" {:effect/type effect-type}))

;; ---------------------------------------------------------------------------
;; execute-effects!
;;
;; Iterates the effects map returned by a handler and executes each entry.
;; ctx is the runtime capabilities map {dispatch!}.
;; ---------------------------------------------------------------------------

(defn execute-effects! [effects ctx]
  (doseq [[effect-type params] effects]
    (execute-effect effect-type params ctx)))
