(ns pa.runtime.clients-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.core :as ig]
            [pa.commands.builtin]
            [pa.protocol :as protocol]
            [pa.protocol.wire :as wire]
            [pa.runtime.clients]
            [pa.state.db :as db])
  (:import [java.time Instant]))

(use-fixtures :each
  (fn [f] (reset! db/db db/initial-db) (try (f) (finally (reset! db/db db/initial-db)))))

(defn- client
  "Returns [send! dispatched]. Messages and replies go through the wire format."
  []
  (let [dispatched (atom [])
        {:keys [handle!]}
        (ig/init-key :pa.runtime/clients
                     {:dispatcher {:dispatch! #(swap! dispatched conj %)}
                      :llm        {:model "a-model" :api-key "secret"}
                      :mcp        {:resources {:docs [{:uri "demo://notes" :mimeType "text/plain"}]}}})]
    [#(some-> (handle! (wire/decode (wire/encode %))) wire/encode wire/decode)
     dispatched]))

(defn- hello [send!]
  (send! (protocol/op 7 :client/hello {:protocol/version protocol/version})))

(deftest hello-has-everything-needed-to-draw
  (reset! db/db (assoc db/initial-db
                       :db/rev 12
                       :conversation [{:role :user :content "hi"}]
                       :app/exits-waiting [{:done (promise)}]
                       :history/entries [{:history/text "a" :history/timestamp (Instant/now)}]
                       :sessions/saved [{:session/dir "/e/2026-09-05T10-00-wal"
                                         :session/title "WAL"
                                         :session/created-at #inst "2026-09-05"}]))
  (let [[send!] (client)
        {:op/keys [id status value] :as reply} (hello send!)]
    (is (= [7 :ok] [id status]))
    (is (= [protocol/version 12 "a-model"]
           ((juxt :protocol/version :db/rev :llm/model) value)))
    (is (= [{:role :user :content "hi"}] (get-in value [:db/value :conversation])))
    (is (= [{:label "docs:demo://notes" :name "demo://notes" :description nil :mime-type "text/plain"}]
           (:resources value)))
    (is (= "2026-09-05T10-00-wal" (get-in value [:db/value :sessions/saved 0 :session/name])))
    (is (= Instant
           (type (get-in value [:db/value :sessions/saved 0 :session/created-at]))
           (type (get-in value [:db/value :history/entries 0 :history/timestamp]))))
    (is (not (str/includes? (pr-str reply) "secret")))))

(deftest commands-are-sent-as-data
  (let [[send!]  (client)
        commands (get-in (hello send!) [:op/value :commands])
        by-name  (into {} (map (juxt :command identity)) commands)]
    (is (= (sort (map :command commands)) (map :command commands)))
    (is (= {:command     "markdown"
            :description "Toggle terminal markdown rendering"
            :arg-spec    {:kind :enum :values ["on" "off"] :setting :markdown}
            :hint        "on | off"}
           (by-name "markdown")))
    (is (= "<session>" (:hint (by-name "load"))))))

(deftest a-different-protocol-version-is-turned-away
  (let [[send!] (client)
        ask     #(send! (protocol/op 1 :client/hello {:protocol/version %}))
        newer   (ask (inc protocol/version))]
    (is (= [:error :protocol/version-mismatch] ((juxt :op/status :op/error) newer)))
    (is (str/includes? (:op/message newer) "restart the core"))
    (is (not (contains? newer :op/value)))
    (is (= :error (:op/status (ask (dec protocol/version)))))))

(deftest a-listed-event-is-dispatched
  (let [[send! dispatched] (client)]
    (is (nil? (send! (protocol/event {:event/type :input/submitted :text "/help"}))))
    (send! (protocol/event {:event/type :notification/dismiss :notification/id "n1"}))
    (is (= [{:event/type :input/submitted :text "/help"}
            {:event/type :notification/dismiss :notification/id "n1"}]
           @dispatched))))

(deftest anything-else-is-refused
  (let [[send! dispatched] (client)]
    (is (nil? (send! {:msg/kind :event :event/type :app/quit-requested})))
    (is (nil? (send! "not even a map")))
    (is (= :protocol/refused (:op/error (send! {:msg/kind :op :op/id 1 :op/type :session/extract})))
        "a request always gets an answer")
    (is (= [] @dispatched))))

(deftest bye-is-acknowledged
  (let [[send! dispatched] (client)]
    (is (= :ok (:op/status (send! (protocol/op 2 :client/bye {})))))
    (is (= [] @dispatched))))
