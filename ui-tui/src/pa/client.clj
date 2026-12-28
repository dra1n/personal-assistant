(ns pa.client
  "A client's connection to the core, over a WebSocket.

  Where the core is comes from ADA_URL (ws://host:port) and ADA_SECRET, for one on
  another machine, and otherwise from the daemon.edn that a core on this machine
  writes. Starting a core is for `ada start`; this only finds one."
  (:require [clojure.core.async :as async]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [pa.protocol :as protocol]
            [pa.protocol.wire :as wire])
  (:import [java.io IOException]
           [java.lang ProcessHandle]
           [java.net ConnectException URI]
           [java.net.http HttpClient WebSocket WebSocket$Listener WebSocketHandshakeException]
           [java.time Duration]
           [java.util.concurrent ExecutionException]))

(def ^:private reply-ms 10000)
(def ^:private quit-ms 2000)

(defn- fail
  ([error message] (fail error message nil))
  ([error message cause] (throw (ex-info message {:client/error error} cause))))

(defn- not-running [& [cause]]
  (fail :not-running "The core is not running. Start it with: ada start" cause))

(defn- alive? [pid]
  (let [handle (ProcessHandle/of pid)]
    (and (.isPresent handle) (.isAlive ^ProcessHandle (.get handle)))))

(defn local-address
  "Where the core with its files in home listens. A core that was killed leaves its
  daemon.edn behind."
  [home]
  (let [{:keys [pid port secret]} (try (edn/read-string (slurp (io/file home "daemon.edn")))
                                       (catch IOException _ nil)
                                       ;; Read while it was being written.
                                       (catch RuntimeException _ nil))]
    (if (and pid port (alive? pid))
      {:url (str "ws://127.0.0.1:" port) :secret secret}
      (not-running))))

(defn address []
  (if-let [url (System/getenv "ADA_URL")]
    {:url url :secret (System/getenv "ADA_SECRET")}
    (local-address (or (System/getenv "PA_HOME")
                       (str (System/getProperty "user.home") "/.config/personal-assistant")))))

(defn- listener
  "Puts each message on ch, and asks for the next once it has been taken, so that a
  client which falls behind is seen to by the core. ch closes with the connection,
  and closed is delivered."
  [ch closed]
  (let [text (StringBuilder.)
        end! (fn [] (deliver closed true) (async/close! ch))]
    (reify WebSocket$Listener
      (onText [_ ws part last?]
        (.append text part)
        (if last?
          (let [message (wire/decode (str text))]
            (.setLength text 0)
            (async/put! ch message (fn [_] (.request ws 1))))
          (.request ws 1))
        nil)
      (onClose [_ _ _ _] (end!) nil)
      (onError [_ _ _] (end!)))))

(defn- open-socket ^WebSocket [{:keys [url secret]} ch closed]
  (try
    (-> (HttpClient/newHttpClient)
        (.newWebSocketBuilder)
        (.connectTimeout (Duration/ofSeconds 5))
        (.header "Authorization" (str "Bearer " secret))
        (.buildAsync (URI. url) (listener ch closed))
        (.get))
    (catch ExecutionException e
      (let [cause (ex-cause e)]
        (cond
          (instance? ConnectException cause)
          (not-running cause)

          (and (instance? WebSocketHandshakeException cause)
               (= 401 (.statusCode (.getResponse ^WebSocketHandshakeException cause))))
          (fail :refused "The core refused the secret." cause)

          :else
          (fail :no-connection (str "Could not connect to " url) cause))))))

(defn- await-reply [ch id]
  (let [timeout (async/timeout reply-ms)]
    (loop []
      (when-let [message (first (async/alts!! [ch timeout]))]
        (if (= id (:op/id message)) message (recur))))))

(defn connect!
  "Connect and say hello. Returns
    {:hello    <the value of the reply>
     :messages <channel of what follows, closed when the connection is lost>
     :send!    <fn of a message>
     :quit!    <fn: say goodbye, which tells the core this was not a lost connection>}
  or throws with a message for the person."
  [address]
  (let [messages (async/chan 16)
        closed   (promise)
        socket   (open-socket address messages closed)
        send!    (fn [message]
                   ;; One at a time: the socket refuses a second send before the
                   ;; first has finished.
                   (locking socket
                     (.get (.sendText socket (wire/encode message) true)))
                   nil)]
    (send! (protocol/op 0 :client/hello {:protocol/version protocol/version}))
    (let [{:op/keys [status value message error]} (await-reply messages 0)]
      (when-not (= :ok status)
        (.abort socket)
        (fail (or error :no-connection) (or message "The core did not answer.")))
      {:hello    value
       :messages messages
       :send!    send!
       :quit!    (fn []
                   (try
                     (send! (protocol/op 1 :client/bye {}))
                     ;; The core ends the connection once it has taken note. Its last
                     ;; messages have to be read for that to be seen.
                     (async/go-loop [] (when (async/<! messages) (recur)))
                     (deref closed quit-ms nil)
                     ;; Lost already.
                     (catch Exception _ nil))
                   (.abort socket))})))
