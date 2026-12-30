(ns pa.system-test
  (:require [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [pa.config :as config]
            [pa.instance]
            [pa.logging]
            [pa.observability]
            [pa.runtime.clients]
            [pa.runtime.dispatcher]
            [pa.runtime.handlers]
            [pa.runtime.streams]
            [pa.storage.events]
            [pa.storage.fs]
            [pa.storage.history]
            [pa.storage.identity]
            [pa.storage.memory-store]
            [pa.db.sqlite]
            [pa.memory.indexer]
            [pa.llm.component]
            [pa.notifier]
            [pa.scheduler.core]
            [pa.tools.fs.policy]
            [pa.tools.mcp.policy :as policy]
            [pa.wait :refer [eventually]]))

(defn- start-test-system []
  (let [cfg (-> (config/system-config)
                (dissoc :pa.observability/portal)     ; skip Portal in CI
                ;; This config points at the developer's real PA_HOME, so
                ;; recovery would send their unsaved sessions to the LLM and
                ;; rename them. Covered in pa.session.recovery-test instead.
                (dissoc :pa.session/recovery)
                ;; Blank the server list rather than dropping :mcp/registry,
                ;; which the dispatcher refs: the real component still starts
                ;; and halts, it just has nothing to spawn. Without this the
                ;; suite would launch whatever MCP servers the developer has
                ;; enabled in their own config.edn.
                (assoc-in [:tool.mcp/policy :servers] nil))]
    (ig/init cfg)))

(deftest system-starts
  (testing "all Integrant components initialize without throwing"
    (let [sys (start-test-system)]
      (is (map? sys))
      (is (contains? sys :pa.logging/timbre))
      (is (contains? sys :pa.runtime/dispatcher))
      (ig/halt! sys))))

(deftest system-halts
  (testing "all components halt cleanly"
    (let [sys (start-test-system)]
      (is (nil? (ig/halt! sys))))))

(deftest mcp-policy-is-wired
  (testing "the policy component initializes as part of the full system"
    ;; Shape only, never contents: :servers reflects whatever this machine's
    ;; config.edn declares, so asserting on it would make the suite depend on
    ;; the developer's personal config. Default-deny and malformed-entry
    ;; behavior are covered in pa.tools.mcp.policy-test against fixtures.
    (let [sys (start-test-system)
          pol (:tool.mcp/policy sys)]
      (is (contains? sys :tool.mcp/policy))
      (is (map? (:servers pol)))
      (is (pos-int? (:connect-timeout-ms pol)))
      (is (every? :command (vals (policy/enabled-servers pol))))
      (ig/halt! sys))))

(deftest event-bus-lifecycle
  (testing "dispatcher channel is open after init"
    (let [sys (start-test-system)
          ch  (get-in sys [:pa.runtime/dispatcher :channel])]
      (is (some? ch))
      (ig/halt! sys))))

(deftest tap-sink
  (testing "tap> values are received by a registered sink"
    (let [received (atom [])
          sink     (fn [v] (swap! received conj v))]
      (add-tap sink)
      (tap> :hello-phase-0)
      (eventually #(some #{:hello-phase-0} @received))
      (remove-tap sink)
      ;; Contains, not equals: tap> is process-global, and the full-system
      ;; tests above leave async db-transition taps that can land in this
      ;; window — this test only asserts our own value arrives.
      (is (some #{:hello-phase-0} @received)))))
