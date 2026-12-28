(ns pa.client-test
  "The client against the core's own server."
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [pa.client :as client]
            [pa.protocol :as protocol]
            [pa.runtime.clients]
            [pa.runtime.streams]
            [pa.server])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- with-core
  "Calls f with the core's address, its streams, and an atom of what was dispatched."
  [f]
  (let [events  (atom [])
        address (atom nil)
        streams (ig/init-key :pa.runtime/streams {})
        clients (ig/init-key :pa.runtime/clients {:streams streams :llm {:model "a-model"}
                                                  :dispatcher {:dispatch! #(swap! events conj %)}})
        server  (ig/init-key :pa/server {:clients clients :instance {:publish! #(reset! address %)}})]
    (try (f {:url (str "ws://127.0.0.1:" (:port @address)) :secret (:secret @address)} streams events)
         (finally (ig/halt-key! :pa/server server)
                  (ig/halt-key! :pa.runtime/streams streams)))))

(defn- error [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:client/error (ex-data e)))))

(defn- eventually [pred]
  (loop [n 300] (or (pred) (when (pos? n) (Thread/sleep 10) (recur (dec n))))))

(deftest a-conversation-with-the-core
  (with-core
    (fn [address {:keys [publish-delta!]} events]
      (let [{:keys [hello messages send! quit!]} (client/connect! address)]
        (is (= "a-model" (:llm/model hello)))
        (testing "falling behind loses nothing that fits in the core's buffers"
          (run! #(publish-delta! (str %)) (range 1000))
          (is (= (map str (range 1000))
                 (take 1000 (filter identity
                                    (repeatedly #(let [m (first (async/alts!! [messages (async/timeout 5000)]))]
                                                   (when (contains? #{nil :delta} (:stream/id m))
                                                     (:stream/value m "nothing came")))))))))
        (->> (range 20)
             (mapv #(future (send! (protocol/event {:event/type :input/submitted :text (str %)}))))
             (run! deref))
        (is (eventually #(= 20 (count (filter (comp #{:input/submitted} :event/type) @events))))
            "sending from several threads at once")
        (quit!)
        (is (eventually #(= [:client/left true] ((juxt :event/type :quit?) (peek @events)))))
        (quit!)))))

(deftest what-goes-wrong-is-told-apart
  (with-core
    (fn [address _ _]
      (is (= :refused (error #(client/connect! (assoc address :secret "wrong")))))
      (with-redefs [protocol/version (inc protocol/version)]
        ;; Both sides share this var, so the core is told of the older one.
        (let [hello protocol/op]
          (with-redefs [protocol/op (fn [id type _] (hello id type {:protocol/version 1}))]
            (is (= :protocol/version-mismatch (error #(client/connect! address)))))))))
  (is (= :not-running (error #(client/connect! {:url "ws://127.0.0.1:1" :secret "s"})))))

(deftest a-core-on-this-machine-is-found-by-its-file
  (let [home  (.toFile (Files/createTempDirectory "pa-client-" (make-array FileAttribute 0)))
        file  (io/file home "daemon.edn")
        self  (.pid (java.lang.ProcessHandle/current))
        found (fn [content] (spit file content) (client/local-address home))]
    (try
      (is (= :not-running (error #(client/local-address home))) "never started")
      (is (= {:url "ws://127.0.0.1:12" :secret "s"}
             (found (pr-str {:pid self :port 12 :secret "s"}))))
      (doseq [content ["" "{:pid 1" (pr-str {:pid self}) (pr-str {:pid 99999999 :port 12 :secret "s"})]]
        (is (= :not-running (error #(found content))) content))
      (finally (run! io/delete-file (reverse (file-seq home)))))))
