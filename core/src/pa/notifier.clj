(ns pa.notifier
  "Shows reminders as notifications of the operating system, which are called popups
  here to tell them from the pending notifications clients draw.

  macOS lets only an app post them, so <PA_HOME>/app/Ada.app does it, as a child of
  this process: see notifier-macos/main.swift, which also describes the messages. It
  is told what to show and reports what was pressed. What that means is decided here
  and in the handlers.

  A popup is an addition. A reminder is saved and pending whether or not one could be
  shown."
  (:require [clojure.core.async :as async]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [integrant.core :as ig]
            [pa.runtime.executor :as executor]
            [pa.runtime.registry :as registry]
            [taoensso.timbre :as log])
  (:import [java.io BufferedReader File IOException Writer]
           [java.lang ProcessBuilder$Redirect]
           [java.time Instant ZoneId]
           [java.time.format DateTimeFormatter]
           [java.util Locale]
           [java.util.concurrent TimeUnit]))

;; {:queue <channel of messages for the app> :root <PA_HOME>} while there is an app.
(defonce ^:private running (atom nil))

(defn- app-binary ^File [root] (io/file root "app" "Ada.app" "Contents" "MacOS" "Ada"))
(defn- opener ^File [root] (io/file root "app" "Ada.command"))

;; ---------------------------------------------------------------------------
;; What the buttons are, and what they mean
;; ---------------------------------------------------------------------------

(def ^:private minute-ms 60000)

(def ^:private buttons
  [{:action "dismiss" :title "Dismiss"}
   {:action "snooze-10" :title "Snooze 10 minutes"}
   {:action "snooze-60" :title "Snooze 1 hour"}])

(defn- action->event [action id]
  (case action
    "open"      {:event/type :popup/opened}
    "dismiss"   {:event/type :notification/dismiss :notification/id id}
    "snooze-10" {:event/type :notification/snooze :notification/id id :delay-ms (* 10 minute-ms)}
    "snooze-60" {:event/type :notification/snooze :notification/id id :delay-ms (* 60 minute-ms)}
    nil))

(defn- receive! [dispatch! line]
  (let [{:keys [action id error] :as report}
        (try (let [v (json/read-str line :key-fn keyword)] (when (map? v) v))
             (catch Exception _ nil))
        event (action->event action id)]
    (cond
      event                         (dispatch! event)
      (false? (:authorized report)) (log/warn "macOS does not let Ada show notifications — see System Settings, Notifications"
                                              {:error error})
      (:authorized report)          (log/info "reminders are shown as notifications")
      :else                         (log/warn "the notifier reported a problem" {:line line}))))

;; ---------------------------------------------------------------------------
;; Running the app
;; ---------------------------------------------------------------------------

(defn- send! [^Writer out message]
  (.write out (str (json/write-str message) "\n"))
  (.flush out))

(defn- serve!
  "Pass messages both ways until the app ends or stop is closed."
  [^Process process {:keys [queue stop dispatch!]}]
  (let [ended (async/thread
                (with-open [^BufferedReader in (io/reader (.getInputStream process))]
                  (try (run! #(receive! dispatch! %) (line-seq in))
                       (catch IOException _ nil))))]
    ;; Closing its stdin is what tells the app to end.
    (with-open [out (io/writer (.getOutputStream process))]
      (send! out {:buttons buttons})
      (loop []
        (let [[message port] (async/alts!! [stop ended queue] :priority true)]
          (when (= port queue)
            (send! out message)
            (recur)))))))

(defn- run-once! [root running]
  (try
    (let [process (.start (doto (ProcessBuilder. ^java.util.List [(str (app-binary root))])
                            (.redirectError ProcessBuilder$Redirect/INHERIT)))]
      (try (serve! process running)
           (finally
             (when-not (.waitFor process 2 TimeUnit/SECONDS)
               (.destroyForcibly process)))))
    ;; It could not be started, or ended while it was being written to.
    (catch IOException e
      (log/warn "the notifier failed" {:error (ex-message e)}))))

(def ^:private max-pause-ms (* 5 minute-ms))

(defn- keep-running!
  "Start the app again whenever it ends, waiting longer each time it ends soon."
  [root {:keys [stop] :as running} first-pause-ms]
  (loop [pause first-pause-ms]
    (let [started (System/nanoTime)]
      (run-once! root running)
      (let [lasted-ms (quot (- (System/nanoTime) started) 1000000)
            pause     (if (< lasted-ms minute-ms) pause first-pause-ms)
            [_ port]  (async/alts!! [stop (async/timeout pause)] :priority true)]
        (when-not (= port stop)
          (log/warn "the notifier ended — starting it again")
          (recur (min max-pause-ms (* 2 pause))))))))

;; The scheduler depends on this, whether or not it is switched on: a reminder that is
;; overdue comes due while the scheduler starts.
(defmethod ig/init-key :pa/notifier [_ {:keys [enabled? fs dispatcher first-pause-ms]}]
  (when enabled?
    (let [root (:root fs)]
      (if-not (.canExecute (app-binary root))
        (log/info "reminders are shown in clients only — ada install-notifier adds notifications")
        (let [this {:root      root
                    :dispatch! (:dispatch! dispatcher)
                    :queue     (async/chan (async/sliding-buffer 100))
                    :stop      (async/chan)}]
          (reset! running this)
          (assoc this :done (async/thread (keep-running! root this (or first-pause-ms 1000)))))))))

(defmethod ig/halt-key! :pa/notifier [_ {:keys [stop done]}]
  (when stop
    (reset! running nil)
    (async/close! stop)
    (async/alts!! [done (async/timeout 5000)])))

;; ---------------------------------------------------------------------------
;; Effects. Without the app they do nothing.
;; ---------------------------------------------------------------------------

(def ^:private due-format
  (DateTimeFormatter/ofPattern "d MMM HH:mm" Locale/ENGLISH))

(defn- title [due-at]
  (str "Reminder"
       (when due-at
         (str ", " (.format (.atZone (Instant/ofEpochMilli due-at) (ZoneId/systemDefault)) due-format)))))

(defn- enqueue! [message]
  (some-> (:queue @running) (async/offer! message)))

;; params: a notification
(defmethod executor/execute-effect :popup/show [_ {:keys [id due-at payload]} _ctx]
  (enqueue! {:show {:id id :title (title due-at) :text (or (:text payload) (pr-str payload))}}))

;; params: the ids of notifications
(defmethod executor/execute-effect :popup/remove [_ ids _ctx]
  (enqueue! {:remove ids}))

(defn- open-file! [path]
  (let [process (.start (doto (ProcessBuilder. ^java.util.List ["/usr/bin/open" path])
                          (.redirectErrorStream true)))
        output  (slurp (.getInputStream process))]
    (when-not (zero? (.waitFor process))
      (throw (ex-info "open failed" {:path path :output output})))))

(defmethod executor/execute-effect :terminal/open [_ _ _ctx]
  (when-let [{:keys [root]} @running]
    (future
      (try (open-file! (str (opener root)))
           (catch Exception e
             (log/error e "the assistant could not be opened in a terminal"))))))

(registry/reg-handler :popup/opened
                      (fn [_] {:terminal/open {}}))
