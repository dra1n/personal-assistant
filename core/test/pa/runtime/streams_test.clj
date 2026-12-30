(ns pa.runtime.streams-test
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [pa.wait :refer [stop-dispatcher!]]
            [integrant.core :as ig]
            [pa.runtime.dispatcher]
            [pa.runtime.handlers]
            [pa.runtime.registry :as registry]
            [pa.runtime.streams]
            [pa.state.db :as db]
            [pa.storage.session :as session]
            [taoensso.timbre :as log]))

(def ^:dynamic *streams* nil)

(use-fixtures :each
  (fn [f]
    (reset! db/db db/initial-db)
    (let [before  (registry/snapshot)
          streams (ig/init-key :pa.runtime/streams {})]
      (binding [*streams* streams]
        (try (f)
             (finally (ig/halt-key! :pa.runtime/streams streams)
                      (registry/restore! before)
                      (reset! db/db db/initial-db)))))))

(defn- subscribe! [] ((:subscribe! *streams*)))

(defn- take! [ch]
  (first (async/alts!! [ch (async/timeout 2000)])))

(defn- wait-for
  "The first value on ch that satisfies pred, or nil after two seconds."
  [ch pred]
  (let [timeout (async/timeout 2000)]
    (loop []
      (when-let [v (first (async/alts!! [ch timeout]))]
        (if (pred v) v (recur))))))

(deftest every-subscriber-receives-every-stream
  (let [subs [(subscribe!) (subscribe!)]]
    ((:publish-state! *streams*) {:db/rev 1})
    ((:publish-delta! *streams*) "Hel")
    (log/info "to both")
    (doseq [{:keys [state delta log]} subs]
      (is (= {:db/rev 1} (take! state)))
      (is (= "Hel" (take! delta)))
      (is (= :info (:level (wait-for log #(= "to both" (:msg %)))))))))

(deftest a-stuck-subscriber-holds-up-nobody
  (let [_stuck (subscribe!)
        live   (subscribe!)]
    ;; Far more than any buffer holds.
    (doseq [n (range 10000)]
      ((:publish-delta! *streams*) n)
      (when (zero? (mod n 500))
        (is (wait-for (:delta live) #(= n %)))))
    ((:publish-state! *streams*) {:db/rev 2})
    (is (= {:db/rev 2} (take! (:state live))))))

(deftest only-the-latest-state-is-kept
  (let [slow (subscribe!)
        live (subscribe!)]
    (doseq [n (range 1 6)]
      ((:publish-state! *streams*) {:db/rev n})
      (is (= {:db/rev n} (take! (:state live)))))
    (is (= {:db/rev 5} (wait-for (:state slow) #(= 5 (:db/rev %)))))))

(deftest leaving-does-not-affect-the-others
  (let [gone (subscribe!)
        live (subscribe!)]
    ((:close! gone))
    ((:publish-delta! *streams*) "still here")
    (is (nil? (take! (:delta gone))))
    (is (= "still here" (take! (:delta live))))))

(defn- with-dispatcher [f & {:as opts}]
  (let [d (ig/init-key :pa.runtime/dispatcher (assoc opts :streams *streams*))]
    (try (f (:dispatch! d))
         (finally (stop-dispatcher! d)))))

(deftest a-change-is-published-with-its-revision
  (registry/reg-handler :test/change (fn [{:keys [db event]}] {:db (assoc db :n (:n event))}))
  (registry/reg-handler :test/no-change (fn [_] {:trace {}}))
  (let [{:keys [state]} (subscribe!)
        tapped          (promise)
        tap             (fn [v] (when (= 2 (get-in v [:db/transition :n])) (deliver tapped true)))]
    (add-tap tap)
    (try
      (with-dispatcher
        (fn [dispatch!]
          (dispatch! {:event/type :test/change :n 1})
          (is (= [1 1] ((juxt :db/rev :n) (take! state))))
          (dispatch! {:event/type :test/no-change})
          (dispatch! {:event/type :test/change :n 2})
          (is (= [2 2] ((juxt :db/rev :n) (take! state)))
              "an event that changed nothing is not a revision")
          (is (true? (deref tapped 2000 false)) "Portal still gets its feed")))
      (finally (remove-tap tap)))))

(deftest switching-session-reaches-every-subscriber
  (let [root  (.toFile (java.nio.file.Files/createTempDirectory
                        "pa-streams-" (make-array java.nio.file.attribute.FileAttribute 0)))
        other (session/save! (session/create! root) {:session/title "Other" :session/slug "other"})
        subs  [(subscribe!) (subscribe!)]]
    (with-dispatcher
      (fn [dispatch!]
        (dispatch! {:event/type   :session/loaded
                    :session      other
                    :conversation [{:role :user :content "from the other session"}]})
        (doseq [{:keys [state]} subs
                :let [db (wait-for state #(seq (:conversation %)))]]
          (is (= "Other" (get-in db [:session/current :title])))
          (is (= ["from the other session"] (map :content (:conversation db))))))
      :events {:current (constantly nil) :switch! identity})
    (run! #(.delete ^java.io.File %) (reverse (file-seq (io/file root))))))
