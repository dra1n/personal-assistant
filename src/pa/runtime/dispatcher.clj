(ns pa.runtime.dispatcher
  (:require [clojure.core.async :as async]
            [integrant.core :as ig]
            [pa.http :as http]
            [pa.runtime.events :as events]
            [pa.runtime.interceptors :as interceptors]
            [pa.state.db :as db]
            [pa.state.transitions :as tr]
            [taoensso.timbre :as log]))

;; ---------------------------------------------------------------------------
;; Dispatcher Integrant component
;;
;; Owns the core.async channel and the consumer go-loop.
;; Builds system-context once at start time and closes it over process-event!.
;;
;; process-event! accumulates the event into :events/recent then delegates
;; to the interceptor chain runner (Group 5). The chain handles coeffect
;; injection, handler invocation, effect validation, tracing, and execution.
;; ---------------------------------------------------------------------------

(defn- process-event! [event system-context]
  ;; Permitted mutation site 2: accumulate event into :events/recent before handler runs.
  (swap! db/db tr/record-event event)
  ;; A handler or effect that throws must not kill the consumer go-loop — if it
  ;; did, every later event (including :extraction/done, which delivers the
  ;; halt promise) would go unprocessed and shutdown would hang on its timeout.
  ;; Log the failure and keep consuming.
  (try
    (interceptors/run-standard-chain event system-context)
    (catch Throwable t
      (log/error t "event processing failed — event dropped"
                 {:event/type (:event/type event)}))))

(defmethod ig/init-key :pa.runtime/dispatcher [_ {:keys [config settings events identity history memory indexer llm policy mcp deltas]}]
  (let [ch (async/chan 256)
        dispatch! (fn [event-map]
                    (async/put! ch (events/make-event event-map)))
        ;; Non-blocking push of an LLM delta onto the UI side-channel. Deltas
        ;; are best-effort live display; the authoritative full text is
        ;; accumulated by the :llm/invoke effect, so dropping is harmless.
        emit-delta! (fn [delta] (when deltas (async/offer! deltas delta)))
        system-context {:config  config
                        :runtime {:dispatch!          dispatch!
                                  :store-event!       (:append-event! events)
                                  :current-session    (:current events)
                                  :switch-session!    (:switch! events)
                                  :sessions-root      (:root events)
                                  :append-history!    (:append-entry! history)
                                  :write-memory!      (:write-memory! memory)
                                  :merge-wisdom!      (:merge-wisdom! memory)
                                  :read-wisdom!       (:read-wisdom! memory)
                                  :rewrite-wisdom!    (:rewrite-wisdom! memory)
                                  :index-memory!      (:index-memory! indexer)
                                  :retrieve-memories! (:retrieve-memories! indexer)
                                  :llm-provider       llm
                                  :tool.fs/policy     policy
                                  :mcp/registry       mcp
                                  :http               (http/hato-client)
                                  :emit-delta!        emit-delta!}}]
    (async/go-loop []
      (when-let [event (async/<! ch)]
        (process-event! event system-context)
        (recur)))
    (when (seq (:history history))
      (dispatch! {:event/type :history/loaded
                  :entries    (:history history)}))
    (when identity
      (dispatch! {:event/type :system/identity-loaded
                  :identity   (:identity identity)}))
    (when (seq settings)
      (dispatch! {:event/type :system/settings-loaded
                  :settings   settings}))
    (log/info "dispatcher started")
    {:channel   ch
     :dispatch! dispatch!}))

(defmethod ig/halt-key! :pa.runtime/dispatcher [_ {:keys [channel dispatch!]}]
  ;; A ctrl+c quit already ran extraction in front of the UI (see
  ;; pa.ui.app / :extraction/done's :quit? branch) before the charm program
  ;; exited and this halt fired — re-running it here would duplicate LLM
  ;; calls and memory/wisdom writes. Only run it as a fallback (e.g. a
  ;; SIGTERM with no UI in the loop) when that hasn't already happened.
  (if (:app/quit-ready? (db/current-db))
    (log/info "extraction already completed before shutdown — skipping")
    (let [done (promise)]
      (dispatch! {:event/type :extraction/run :done done})
      (when-not (deref done 120000 nil)
        (log/warn "extraction timed out — session memories may not have been saved"))))
  (async/close! channel)
  (log/info "dispatcher stopped"))
