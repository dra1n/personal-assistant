(ns pa.runtime.clients-test
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.core :as ig]
            [pa.commands.builtin]
            [pa.protocol :as protocol]
            [pa.protocol.wire :as wire]
            [pa.runtime.clients]
            [pa.runtime.dispatcher]
            [pa.runtime.handlers]
            [pa.runtime.streams]
            [pa.state.db :as db]
            [pa.state.transitions :as tr]
            [pa.storage.events])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Instant]))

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

;; ---------------------------------------------------------------------------
;; Connections
;; ---------------------------------------------------------------------------

(defn- with-core
  "Calls f with a function that connects a client, and the streams, over a real
  dispatcher and session log."
  [f]
  (let [home       (.toFile (Files/createTempDirectory "pa-clients-" (make-array FileAttribute 0)))
        streams    (ig/init-key :pa.runtime/streams {})
        store      (ig/init-key :storage/events {:fs {:root (str home)}})
        dispatcher (ig/init-key :pa.runtime/dispatcher {:events store :streams streams})
        {:keys [connect!]} (ig/init-key :pa.runtime/clients
                                        {:dispatcher dispatcher :streams streams})]
    (try (f connect! streams)
         (finally
           (async/close! (:channel dispatcher))
           (ig/halt-key! :pa.runtime/streams streams)
           (run! io/delete-file (reverse (file-seq home)))))))

(defn- wait-for
  "The first message to the client that satisfies pred, or nil after two seconds."
  [{:keys [out]} pred]
  (let [timeout (async/timeout 2000)]
    (loop []
      (when-let [m (first (async/alts!! [out timeout]))]
        (if (pred m) m (recur))))))

(defn- greet! [{:keys [receive!] :as connection}]
  (receive! (protocol/op 1 :client/hello {:protocol/version protocol/version}))
  (assert (wait-for connection :op/id))
  connection)

(defn- conversation [message] (map :content (get-in message [:db/value :conversation])))

(deftest a-message-from-one-client-reaches-all
  (with-core
    (fn [connect! _]
      (let [[a b] (repeatedly 2 #(greet! (connect!)))]
        ((:receive! a) (protocol/event {:event/type :input/submitted :text "hello"}))
        (doseq [client [a b]]
          (is (wait-for client #(= ["hello"] (conversation %)))))))))

(deftest a-notification-dismissed-by-one-client-is-gone-for-the-others
  (reset! db/db (tr/add-notification db/initial-db {:id "n1" :type :reminder :payload {:text "stretch"}}))
  (with-core
    (fn [connect! _]
      (let [[a b] (repeatedly 2 #(greet! (connect!)))]
        ((:receive! a) (protocol/event {:event/type :notification/dismiss :notification/id "n1"}))
        (is (wait-for b #(and (= :state (:msg/kind %))
                              (empty? (get-in % [:db/value :notifications/pending])))))))))

(deftest a-client-that-reads-nothing-holds-up-nobody
  (with-core
    (fn [connect! {:keys [publish-delta! publish-state!]}]
      (let [stuck (greet! (connect!))
            live  (greet! (connect!))]
        (doseq [n (range 1 10001)]
          (publish-delta! (str n))
          (when (zero? (mod n 500))
            (is (wait-for live #(= (str n) (:stream/value %))))))
        (doseq [rev (range 1000 1010)]
          (publish-state! {:db/rev rev})
          (is (wait-for live #(= rev (:db/rev %)))))
        (testing "and what it finds when it reads again is the latest state"
          ;; At most one message was already on its way.
          (is (= 1009 (:db/rev (wait-for stuck #(= :state (:msg/kind %)))))))))))

(deftest nothing-is-sent-or-accepted-before-hello
  (with-core
    (fn [connect! {:keys [publish-delta!]}]
      (let [{:keys [receive! out] :as early} (connect!)
            other                            (greet! (connect!))]
        (publish-delta! "secret")
        (receive! (protocol/event {:event/type :input/submitted :text "too early"}))
        (receive! (protocol/op 5 :client/bye {}))
        (is (= [5 :protocol/refused] ((juxt :op/id :op/error) (async/<!! out))))
        (receive! (protocol/op 6 :client/hello {:protocol/version (inc protocol/version)}))
        (is (= :protocol/version-mismatch (:op/error (async/<!! out))))
        (is (nil? (async/poll! out)) "a refused hello opens nothing")
        ((:receive! other) (protocol/event {:event/type :input/submitted :text "in time"}))
        (is (= ["in time"] (conversation (wait-for other #(seq (conversation %))))))
        (greet! early)
        (publish-delta! "now")
        (is (wait-for early #(= "now" (:stream/value %))) "it can still say hello properly")))))

(deftest a-state-older-than-the-hello-is-not-sent
  (with-core
    (fn [connect! {:keys [publish-state!]}]
      (let [client (connect!)]
        (swap! db/db assoc :db/rev 50)
        (publish-state! {:db/rev 49})
        (greet! client)
        (publish-state! {:db/rev 51})
        (is (= 51 (:db/rev (wait-for client #(= :state (:msg/kind %))))))))))

(deftest asking-without-reading-ends-the-connection
  (with-core
    (fn [connect! _]
      (let [{:keys [receive! out]} (connect!)]
        (dotimes [n 100] (receive! (protocol/op n :client/bye {})))
        (is (< (count (async/<!! (async/into [] out))) 40))))))
