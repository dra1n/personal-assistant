(ns pa.session.effects-test
  "The :session/name and :session/save effects, and the handler between them.
  Naming is the impure hop; the rename is the effect it leads to."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [pa.llm.provider :as provider]
            [pa.runtime.executor :as executor]
            [pa.runtime.registry :as registry]
            [pa.session.handlers]
            [pa.session.naming :as naming]
            [pa.storage.session :as session]))

(def ^:dynamic *root* nil)

(defn- delete-tree! [^java.io.File f]
  (when (.isDirectory f)
    (run! delete-tree! (.listFiles f)))
  (.delete f))

(defn- with-tmp-root [f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                      "pa-session-effects-"
                      (make-array java.nio.file.attribute.FileAttribute 0)))]
    (binding [*root* (str dir)]
      (try (f) (finally (delete-tree! dir))))))

(use-fixtures :each with-tmp-root)

(def ^:private turns
  [{:role :user      :content "Why does SQLite block writers in WAL mode?"}
   {:role :assistant :content "There is still one writer at a time."}])

(defn- provider-returning [content]
  (reify provider/LLMProvider
    (invoke [_ _ _] {:content content :tool-calls []})
    (stream [_ _ _ _] {:content content :tool-calls []})))

(def ^:private provider-that-throws
  (reify provider/LLMProvider
    (invoke [_ _ _] (throw (ex-info "provider is down" {})))
    (stream [_ _ _ _] (throw (ex-info "provider is down" {})))))

(defn- name-session!
  "Run :session/name and return the :session/named event it dispatched. The LLM
  path runs on a future, so wait for the dispatch rather than assuming it."
  [params ctx]
  (let [dispatched (promise)]
    (executor/execute-effect :session/name params
                             (assoc ctx :dispatch! #(deliver dispatched %)))
    (deref dispatched 2000 ::timed-out)))

;; ---------------------------------------------------------------------------
;; :session/name — three ways in, and every one of them dispatches
;; ---------------------------------------------------------------------------

(deftest an-explicit-name-skips-the-model
  (let [called (atom false)
        llm    (reify provider/LLMProvider
                 (invoke [_ _ _] (reset! called true) {:content "{}" :tool-calls []})
                 (stream [_ _ _ _] {:content "" :tool-calls []}))
        event  (name-session! {:turns turns :name "My Own Name"} {:llm-provider llm})]
    (is (= :session/named (:event/type event)))
    (is (= "my-own-name" (:slug event)))
    (is (= "My Own Name" (:title event)))
    (is (not @called) "/save <name> is the user's decision, not the model's")))

(deftest the-model-names-a-real-conversation
  (let [event (name-session!
               {:turns turns}
               {:llm-provider (provider-returning
                               "{\"title\":\"SQLite WAL and write locks\",
                                 \"slug\":\"sqlite-wal-and-write-locks\"}")})]
    (is (= "sqlite-wal-and-write-locks" (:slug event)))
    (is (= "SQLite WAL and write locks" (:title event)))))

(deftest a-conversation-too-short-to-name-never-reaches-the-model
  (let [called (atom false)
        llm    (reify provider/LLMProvider
                 (invoke [_ _ _] (reset! called true) {:content "{}" :tool-calls []})
                 (stream [_ _ _ _] {:content "" :tool-calls []}))
        event  (name-session! {:turns [{:role :user :content "just one line"}]}
                              {:llm-provider llm})]
    (is (not @called))
    (is (= (:slug (naming/fallback-name [{:role :user :content "just one line"}]))
           (:slug event)))))

(deftest naming-falls-back-when-the-provider-is-missing-errors-or-rambles
  (testing "every failure still dispatches a usable name — a session must
            always end up saved"
    (doseq [[label ctx] [["no provider"    {}]
                         ["provider down"  {:llm-provider provider-that-throws}]
                         ["garbage back"   {:llm-provider (provider-returning "sorry, I can't")}]
                         ["empty slug"     {:llm-provider (provider-returning "{\"slug\":\"\"}")}]]]
      (let [event (name-session! {:turns turns} ctx)]
        (is (= :session/named (:event/type event)) label)
        (is (= (naming/fallback-name turns) (select-keys event [:title :slug])) label)))))

(deftest the-done-promise-rides-through-naming
  (let [done  (promise)
        event (name-session! {:turns turns :done done} {})]
    (is (= done (:done event))
        "the quit path has to know when the rename finished, not when naming did")))

;; ---------------------------------------------------------------------------
;; :session/named handler — pure, and never part of the conversation
;; ---------------------------------------------------------------------------

(deftest named-handler-emits-the-save-effect
  (let [done (promise)
        fx   ((:fn (registry/get-handler :session/named))
              {:event {:event/type :session/named :title "T" :slug "s" :done done}})]
    (is (= "T" (get-in fx [:session/save :title])))
    (is (= "s" (get-in fx [:session/save :slug])))
    (is (= done (get-in fx [:session/save :done])))
    (is (not (contains? fx :event/store))
        "a session's name is a fact about the session, not a turn in it —
         replaying a log must not rename the directory it came from")))

;; ---------------------------------------------------------------------------
;; :session/save — the rename, through the component's seam
;; ---------------------------------------------------------------------------

(defn- store-ctx
  "A ctx over a real session directory, standing in for :storage/events."
  []
  (let [active (atom (session/create! *root*))]
    [active {:current-session (fn [] @active)
             :switch-session! (fn [s] (reset! active s))}]))

(deftest save-renames-and-switches-the-active-session
  (let [[active ctx] (store-ctx)
        provisional  (:session/dir @active)
        done         (promise)]
    (executor/execute-effect :session/save
                             {:title "SQLite WAL" :slug "sqlite-wal" :done done} ctx)
    (is (= :ok (deref done 1000 ::timed-out)))
    (is (not (session/provisional? @active)))
    (is (str/ends-with? (session/dir-name @active) "-sqlite-wal"))
    (is (not (.exists (io/file provisional))))
    (is (= "SQLite WAL" (:session/title (session/read-metadata (:session/dir @active))))
        "the component's view of the session follows the directory")))

(deftest saving-twice-renames-once
  (let [[active ctx] (store-ctx)]
    (executor/execute-effect :session/save {:title "First" :slug "first"} ctx)
    (let [after-first (:session/dir @active)]
      (executor/execute-effect :session/save {:title "Second" :slug "second"} ctx)
      (is (= after-first (:session/dir @active))
          "/save then quit: the directory moves once, the sidecar updates twice")
      (is (= "Second" (:session/title (session/read-metadata (:session/dir @active))))))))

(deftest save-records-ended-at-only-when-given-one
  (testing "/save is a checkpoint, so it leaves :session/ended-at alone; the
            quit path is what closes a session"
    (let [[active ctx] (store-ctx)]
      (executor/execute-effect :session/save {:slug "checkpoint"} ctx)
      (is (nil? (:session/ended-at (session/read-metadata (:session/dir @active)))))
      (executor/execute-effect :session/save
                               {:slug "checkpoint" :ended-at (java.time.Instant/now)} ctx)
      (is (inst? (:session/ended-at (session/read-metadata (:session/dir @active))))))))

(deftest save-with-no-session-open-is-a-no-op-that-still-finishes
  (testing "quitting without ever sending a message must not hang on the promise"
    (let [done (promise)]
      (executor/execute-effect :session/save
                               {:title "T" :slug "s" :done done}
                               {:current-session (fn [] nil)})
      (is (= :ok (deref done 1000 ::timed-out)))
      (is (empty? (.listFiles (io/file *root*)))))))
