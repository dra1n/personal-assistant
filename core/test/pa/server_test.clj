(ns pa.server-test
  "Real sockets. What is sent over them is covered by pa.runtime.clients-test."
  (:require [clojure.core.async :as async]
            [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [pa.protocol.wire :as wire]
            [pa.server])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers WebSocket WebSocket$Listener
            WebSocketHandshakeException]
           [java.util.concurrent CompletionException ExecutionException]))

(defn- with-server
  "Calls f with the port and what was published. connect! stands in for the core."
  [connect! opts f]
  (let [published (atom nil)
        server    (ig/init-key :pa/server (merge {:clients  {:connect! connect!}
                                                  :instance {:publish! #(reset! published %)}}
                                                 opts))]
    (try (f (:port server) @published)
         (finally (ig/halt-key! :pa/server server)))))

(defn- open-socket
  "Returns the socket, the messages it receives, and a promise of its end. With
  :deaf? it never reads."
  [port secret & {:keys [deaf?]}]
  (let [received (async/chan 1000)
        closed   (promise)
        partial  (StringBuilder.)
        listener (reify WebSocket$Listener
                   (onOpen [_ ws] (when-not deaf? (.request ws 1)))
                   (onText [_ ws text last?]
                     (.append partial text)
                     (when last?
                       (async/put! received (wire/decode (str partial)))
                       (.setLength partial 0))
                     (.request ws 1)
                     nil)
                   (onClose [_ _ _ _] (deliver closed true) nil)
                   (onError [_ _ _] (deliver closed true)))
        socket   (-> (HttpClient/newHttpClient)
                     (.newWebSocketBuilder)
                     (.header "Authorization" (str "Bearer " secret))
                     (.buildAsync (URI. (str "ws://127.0.0.1:" port)) listener)
                     (.get))]
    {:socket socket :received received :closed closed}))

(defn- take! [ch] (first (async/alts!! [ch (async/timeout 5000)])))

(defn- fake-core
  "A connect! whose one connection is handed over through a promise."
  [connection & {:keys [on-receive] :or {on-receive (constantly nil)}}]
  (fn []
    (let [out    (async/chan)
          closed (promise)
          c      {:out out :closed closed :receive! #(on-receive out %)
                  :close! #(do (async/close! out) (deliver closed true))}]
      (deliver connection c)
      c)))

(deftest messages-cross-both-ways
  (let [connection (promise)]
    (with-server (fake-core connection :on-receive #(async/put! %1 {:echo %2})) {}
      (fn [port {:keys [secret]}]
        (let [{:keys [^WebSocket socket received]} (open-socket port secret)
              long-text (apply str (repeat 200000 "é"))]
          (.get (.sendText socket (wire/encode {:text long-text}) true))
          (is (= {:echo {:text long-text}} (take! received)))
          (testing "many more than may be unanswered at once"
            (async/onto-chan! (:out @connection) (range 1 501) false)
            (is (= (range 1 501) (repeatedly 500 #(take! received)))))
          (.get (.sendClose socket WebSocket/NORMAL_CLOSURE ""))
          (is (true? (deref (:closed @connection) 5000 false)) "the core learns that it left"))))))

(deftest the-secret-is-required
  (let [connection (promise)]
    (with-server (fake-core connection) {:secret "right"}
      (fn [port {:keys [secret]}]
        (is (= "right" secret))
        (doseq [given ["wrong" "" "right2"]]
          (is (= 401 (try (open-socket port given) nil
                          (catch ExecutionException e
                            (.. ^WebSocketHandshakeException (ex-cause e) getResponse statusCode))))))
        (is (= 401 (.statusCode (.send (HttpClient/newHttpClient)
                                       (.build (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port))))
                                       (HttpResponse$BodyHandlers/ofString)))))
        (is (not (realized? connection)))))))

(deftest without-one-in-the-settings-each-start-has-its-own
  (let [secret #(with-server (constantly nil) {:secret nil} (fn [_ published] (:secret published)))
        [a b]  [(secret) (secret)]]
    (is (<= 32 (count a)))
    (is (not= a b))))

(deftest a-port-in-use-is-explained
  (with-server (constantly nil) {}
    (fn [port _]
      (let [e (try (with-server (constantly nil) {:port port} (constantly nil))
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= :server/port-in-use (:pa/startup-error (ex-data e))))))))

(deftest an-unreadable-message-ends-the-connection
  (with-server (fake-core (promise)) {}
    (fn [port {:keys [secret]}]
      (let [{:keys [^WebSocket socket closed]} (open-socket port secret)]
        (.get (.sendText socket "{not json" true))
        (is (true? (deref closed 5000 false)))))))

(deftest a-client-that-stops-reading-stops-being-sent-to
  (let [connection (promise)
        opts       {:stuck-ms 500}]
    (with-server (fake-core connection) opts
      (fn [port {:keys [secret]}]
        (open-socket port secret :deaf? true)
        (let [{:keys [out closed]} (deref connection 5000 nil)
              taken (count (take-while true? (repeatedly 100 #(first (async/alts!! [[out "x"] (async/timeout 200)])))))]
          (is (<= taken 17) "the rest stays with the connection, which drops it")
          (is (true? (deref closed 5000 false)) "and in the end it is disconnected"))))))

(deftest a-client-that-is-gone-is-noticed-without-anything-to-send
  (let [connection (promise)]
    (with-server (fake-core connection) {:quiet-ms 100}
      (fn [port {:keys [secret]}]
        (open-socket port secret :deaf? true)
        (is (true? (deref (:closed (deref connection 5000 nil)) 5000 false)))))
    (let [connection (promise)]
      (with-server (fake-core connection) {:quiet-ms 100}
        (fn [port {:keys [secret]}]
          (let [{:keys [closed]} (open-socket port secret)]
            (is (= ::open (deref closed 1000 ::open)) "one that is only quiet stays")))))))
