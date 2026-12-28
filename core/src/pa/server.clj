(ns pa.server
  "Lets clients in over a WebSocket, one message of pa.protocol per text frame. It
  listens on this machine only.

  A client sends the secret when it connects, as `Authorization: Bearer <secret>`.
  Listening locally is not protection enough: any web page open in a browser here
  can connect to a local port.

  http-kit queues whatever it is given and does not say how much is waiting, so a
  client that stopped reading would fill the core's memory. Every frame is therefore
  followed by a ping, which a client answers once it has read that far, and only so
  many may be unanswered. Past that nothing more is taken from the connection, whose
  own buffers drop what does not fit."
  (:require [clojure.core.async :as async]
            [clojure.string :as str]
            [integrant.core :as ig]
            [org.httpkit.server :as http]
            [pa.protocol.wire :as wire]
            [taoensso.timbre :as log])
  (:import [java.net BindException]
           [java.security MessageDigest SecureRandom]
           [java.util HexFormat]
           [java.util.concurrent Semaphore TimeUnit]
           [org.httpkit.server AsyncChannel Frame$PingFrame]))

(def ^:private max-unanswered 16)

(def ^:private defaults
  {;; How long a client may leave max-unanswered frames unread.
   :stuck-ms 30000
   ;; How long nothing is sent before asking whether the client is still there.
   ;; It has until the next such moment to answer.
   :quiet-ms 15000})

(defn- ping! [^AsyncChannel ch]
  (.send ch (Frame$PingFrame. (byte-array 0)) false))

(defn- send-all!
  "Send what the connection has to say until either side is gone."
  [ch out ^Semaphore window {:keys [stuck-ms quiet-ms]}]
  (loop []
    (let [[message port] (async/alts!! [out (async/timeout quiet-ms)])
          go-on?
          (cond
            (some? message)
            (if (.tryAcquire window stuck-ms TimeUnit/MILLISECONDS)
              (and (http/send! ch (wire/encode message)) (ping! ch))
              (log/warn "client stopped reading — disconnecting it"))

            (= port out) false

            (= max-unanswered (.availablePermits window))
            (do (.acquire window) (ping! ch))

            :else (log/info "client is gone — disconnecting it"))]
      (when go-on? (recur)))))

(defn- accept-client [request {:keys [connect!]} opts]
  (let [window     (Semaphore. max-unanswered)
        connection (delay (connect!))]
    (http/as-channel
     request
     {:on-open    (fn [^AsyncChannel ch]
                    (.setPongHandler ch (fn [_]
                                          ;; A client may send a pong nobody asked for.
                                          (when (< (.availablePermits window) max-unanswered)
                                            (.release window))))
                    (let [{:keys [out]} @connection]
                      (async/thread
                        (try (send-all! ch out window opts)
                             (catch Throwable t (log/error t "sending to a client failed"))
                             (finally (http/close ch))))))
      :on-receive (fn [ch text]
                    (if-let [message (try (wire/decode text) (catch Exception _ nil))]
                      ((:receive! @connection) message)
                      (do (log/warn "client sent something unreadable — disconnecting it")
                          (http/close ch))))
      :on-close   (fn [_ _]
                    ((:close! @connection)))})))

(defn- authorized? [request ^String secret]
  (let [[_ given] (re-matches #"(?i)Bearer (.+)" (get-in request [:headers "authorization"] ""))]
    (and given
         (MessageDigest/isEqual (.getBytes ^String given "UTF-8") (.getBytes secret "UTF-8")))))

(defn- handler [clients secret opts]
  (fn [request]
    (cond
      (not (authorized? request secret)) {:status 401 :body "Wrong or missing secret.\n"}
      (not (:websocket? request))        {:status 426 :headers {"Upgrade" "websocket"}
                                          :body   "This is a WebSocket endpoint.\n"}
      :else                              (accept-client request clients opts))))

(defn- random-secret []
  (let [bytes (byte-array 32)]
    (.nextBytes (SecureRandom.) bytes)
    (.formatHex (HexFormat/of) bytes)))

(defn- listen! [handler port]
  (try
    (http/run-server handler {:ip "127.0.0.1" :port port :legacy-return-value? false
                              :warn-logger  (fn [message t] (log/warn t message))
                              :error-logger (fn [message t] (log/error t message))})
    (catch BindException e
      (throw (ex-info (str "Port " port " is in use by another program. Set another in config.edn,"
                           " under :server :port, or remove it to have a free one picked.")
                      {:pa/startup-error :server/port-in-use :port port} e)))))

;; Without a port or a secret in the settings, each start picks its own; clients on
;; this machine read both from daemon.edn.
(defmethod ig/init-key :pa/server [_ {:keys [clients instance port secret] :as opts}]
  (let [secret (if (str/blank? secret) (random-secret) secret)
        server (listen! (handler clients secret (merge defaults (select-keys opts [:stuck-ms :quiet-ms])))
                        (or port 0))
        port   (http/server-port server)]
    ((:publish! instance) {:port port :secret secret})
    (log/info "listening for clients" {:port port})
    {:server server :port port}))

(defmethod ig/halt-key! :pa/server [_ {:keys [server]}]
  (some-> (http/server-stop! server {:timeout 100}) (deref 2000 nil))
  (log/info "no longer listening for clients"))
