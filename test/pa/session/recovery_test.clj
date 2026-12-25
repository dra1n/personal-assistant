(ns pa.session.recovery-test
  "Crash recovery, driven through a real dispatcher so a promotion takes the
  same event path a clean quit does."
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.core :as ig]
            [pa.llm.provider :as provider]
            [pa.runtime.dispatcher]
            [pa.runtime.executor :as executor]
            [pa.runtime.handlers]
            [pa.session.effects]
            [pa.session.handlers]
            [pa.session.recovery :as recovery]
            [pa.state.db :as db]
            [pa.storage.events :as events]
            [pa.storage.session :as session])
  (:import [java.time Instant]))

(def ^:dynamic *home* nil)
(def ^:dynamic *memories* nil)

(defn- root [] (str (io/file *home* "events")))

(defn- delete-tree! [^java.io.File f]
  (when (.isDirectory f)
    (run! delete-tree! (.listFiles f)))
  (.delete f))

(use-fixtures :each
  (fn [f]
    (let [home (.toFile (java.nio.file.Files/createTempDirectory
                         "pa-recovery-"
                         (make-array java.nio.file.attribute.FileAttribute 0)))
          before @db/db]
      (.mkdirs (io/file home "events"))
      (reset! db/db db/initial-db)
      (binding [*home* (str home) *memories* (atom [])]
        (try (f) (finally (reset! db/db before)
                          (delete-tree! home)))))))

(def ^:private hour-ms (* 60 60 1000))

(defn- event [type content]
  {:event/type type :event/id (random-uuid)
   :event/timestamp (Instant/parse "2026-09-04T12:00:00Z") :content content})

(defn- touch! [dir ms-ago]
  (.setLastModified (io/file (session/events-path dir))
                    (- (System/currentTimeMillis) ms-ago)))

(defn- orphan!
  "A session directory as a crashed process leaves it: a creation-time sidecar
  beside a log that has moved on."
  [stamp events & {:keys [ms-ago] :or {ms-ago hour-ms}}]
  (let [dir (str (io/file (root) (str ".live-" stamp)))]
    (.mkdirs (io/file dir))
    (session/write-metadata! dir (session/new-metadata (random-uuid) (session/started-at stamp)))
    (spit (session/events-path dir) "")
    (run! #(events/append-event! (session/events-path dir) %) events)
    (touch! dir ms-ago)
    dir))

(defn- exchange [question]
  [(event :user/message question) (event :assistant/response "An answer.")])

(defn- with-recovery
  "Start the store, dispatcher and recovery; wait for recovery to finish; call
  (f store)."
  [llm f]
  (let [store      (ig/init-key :storage/events {:fs {:root *home*}})
        dispatcher (ig/init-key :pa.runtime/dispatcher
                                {:events store :llm llm
                                 :memory {:write-memory! #(do (swap! *memories* conj %) %)}})
        component  (ig/init-key :pa.session/recovery {:events store :dispatcher dispatcher})]
    (try
      (is (not= ::timed-out (deref (:worker component) 5000 ::timed-out)))
      (f store)
      (finally
        (ig/halt-key! :pa.session/recovery component)
        (async/close! (:channel dispatcher))))))

(defn- naming-llm
  "Names every session by the opening question, recording the naming calls, and
  extracts one memory from each, recording what it was given."
  [calls & [extractions]]
  (reify provider/LLMProvider
    (invoke [_ messages _]
      (if (str/starts-with? (:content (first messages)) "You name a conversation")
        (do (swap! calls conj (:content (last messages)))
            {:content "{\"title\":\"Named by the model\",\"slug\":\"named-by-the-model\"}"
             :tool-calls []})
        (do (some-> extractions (swap! conj (:content (last messages))))
            {:content "{\"ephemeral\":[{\"title\":\"T\",\"summary\":\"S\"}],\"permanent\":[]}"
             :tool-calls []})))
    (stream [_ _ _ _] (throw (ex-info "recovery must not stream" {})))))

(deftest an-orphan-is-promoted-through-the-naming-path
  (orphan! "2026-09-04T14-32" (exchange "Why does WAL block writers?"))
  (let [calls (atom [])]
    (with-recovery (naming-llm calls)
      (fn [store]
        (is (empty? (session/provisional-dirs (root))))
        (let [[dir :as dirs] (session/saved-dirs (root))
              metadata       (session/read-metadata dir)]
          (is (= 1 (count dirs)))
          (is (str/ends-with? dir "2026-09-04T14-32-named-by-the-model"))
          (is (= "Named by the model" (:session/title metadata)))
          (is (= 2 (:session/message-count metadata))
              "recounted from the log, not the stale sidecar")
          (is (= #inst "2026-09-04T12:00:00Z" (:session/ended-at metadata))
              "it ended when it was last used, not when it was recovered")
          (is (= 2 (count (events/load-events (session/events-path dir))))))
        (is (= 1 (count @calls)) "replaying the log must not answer it again")
        (testing "and is closed, not resumed"
          (is (nil? ((:current store))))
          (is (empty? (:conversation (db/current-db)))))))))

(deftest an-orphans-memories-are-extracted-once
  (let [dir         (orphan! "2026-09-04T14-32" (exchange "Why does WAL block writers?"))
        id          (:session/id (session/read-metadata dir))
        extractions (atom [])]
    (with-recovery (naming-llm (atom []) extractions)
      (fn [_]
        (let [metadata (session/read-metadata (first (session/saved-dirs (root))))]
          (is (= 2 (:session/extracted-turns metadata)))
          (is (= [(str id)] (map :memory/session-id @*memories*))))))
    (is (= 1 (count @extractions)))))

(deftest a-crash-while-naming-does-not-extract-twice
  (let [dir (orphan! "2026-09-04T14-32" (exchange "Why does WAL block writers?"))]
    (executor/execute-effect :session/mark-extracted
                             {:session (assoc (session/load-session dir)
                                              :session/extracted-turns 2)} {})
    (is (session/provisional? (session/load-session dir)) "still an orphan")
    (let [calls (atom []) extractions (atom [])]
      (with-recovery (naming-llm calls extractions)
        (fn [_]
          (is (empty? @extractions))
          (is (= 1 (count @calls)) "but it is still named")
          (is (= 1 (count (session/saved-dirs (root))))))))))

(deftest an-orphan-that-cannot-be-extracted-is-saved-and-left-unmarked
  (orphan! "2026-09-04T14-32" (exchange "Why does WAL block writers?"))
  (with-recovery nil
    (fn [_]
      (is (= 0 (:session/extracted-turns
                (session/read-metadata (first (session/saved-dirs (root))))))
          "so closing it after a /load tries again"))))

(deftest several-orphans-are-promoted-oldest-first
  (orphan! "2026-09-05T09-00" (exchange "second question"))
  (orphan! "2026-09-04T09-00" (exchange "first question"))
  (orphan! "2026-09-06T09-00" (exchange "third question"))
  (let [calls (atom [])]
    (with-recovery (naming-llm calls)
      (fn [_]
        (is (= ["first" "second" "third"]
               (map #(second (re-find #"User: (\w+) question" %)) @calls)))
        (is (= 3 (count (session/saved-dirs (root)))))))))

(deftest a-recently-written-session-is-left-alone
  (let [live (orphan! "2026-09-04T14-32" (exchange "still typing") :ms-ago 1000)]
    (orphan! "2026-09-03T14-32" (exchange "long gone"))
    (with-recovery nil
      (fn [_]
        (is (= [live] (session/provisional-dirs (root)))
            "another process may still be appending to it")
        (is (= 1 (count (session/saved-dirs (root)))))))))

(deftest recovery-does-not-disturb-the-active-session
  (orphan! "2026-09-04T14-32" (exchange "crashed"))
  (let [store  (ig/init-key :storage/events {:fs {:root *home*}})
        _      ((:append-event! store) (event :user/message "current"))
        active ((:current store))
        disp   (ig/init-key :pa.runtime/dispatcher {:events store})]
    (try
      (recovery/recover! (recovery/orphaned-dirs (root) (System/currentTimeMillis))
                         (:dispatch! disp))
      (is (= active ((:current store))))
      (is (= [(:session/dir active)] (session/provisional-dirs (root))))
      (finally (async/close! (:channel disp))))))

(deftest a-damaged-orphan-is-still-recovered
  (testing "a crash mid-append truncates the last line, and may lose the sidecar"
    (let [dir (orphan! "2026-09-04T14-32" (exchange "Why does WAL block writers?"))]
      (spit (session/events-path dir) "{:event/type :user/mess" :append true)
      (.delete (io/file (session/sidecar-path dir)))
      (touch! dir hour-ms)
      (with-recovery nil
        (fn [_]
          (let [[saved] (session/saved-dirs (root))
                metadata (session/read-metadata saved)]
            (is (str/ends-with? saved "2026-09-04T14-32-why-does-wal-block-writers"))
            (is (uuid? (:session/id metadata)))
            (is (= 2 (:session/message-count metadata)))))))))

(deftest one-failure-does-not-stop-the-rest
  (let [bad  (orphan! "2026-09-03T14-32" (exchange "bad"))
        good (orphan! "2026-09-04T14-32" (exchange "good"))
        seen (atom [])]
    (recovery/recover! [bad good]
                       (fn [{:keys [session done]}]
                         (when (= bad (:session/dir session))
                           (throw (ex-info "boom" {})))
                         (swap! seen conj (:session/dir session))
                         (deliver done :ok)))
    (is (= [good] @seen))))
