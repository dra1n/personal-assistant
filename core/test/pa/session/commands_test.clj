(ns pa.session.commands-test
  "/save, /load, /sessions, /new and quitting, driven through a real dispatcher
  and event store."
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.core :as ig]
            [pa.commands.args :as args]
            [pa.commands.builtin]
            [pa.commands.registry :as commands]
            [pa.llm.provider :as provider]
            [pa.runtime.dispatcher]
            [pa.runtime.handlers]
            [pa.runtime.registry :as runtime-registry]
            [pa.scheduler.core]
            [pa.scheduler.tasks :as tasks]
            [pa.session.effects :as effects]
            [pa.session.handlers]
            [pa.state.db :as db]
            [pa.state.queries :as queries]
            [pa.storage.events :as events]
            [pa.storage.session :as session]))

(def ^:dynamic *root* nil)
(def ^:dynamic *store* nil)
(def ^:dynamic *dispatch!* nil)
(def ^:dynamic *llm* nil)
(def ^:dynamic *memories* nil)

(defn- delete-tree! [^java.io.File f]
  (when (.isDirectory f) (run! delete-tree! (.listFiles f)))
  (.delete f))

(defn- naming-call? [messages]
  (str/starts-with? (:content (first messages)) "You name a conversation"))

(defn- fake-llm
  "Answers chat turns with \"ok\", names sessions by a counter, and records the
  user content of every extraction. gate, when given, holds chat replies."
  [{:keys [extractions chat-gate name-gate extract-gate extract-reply]}]
  (let [n (atom 0)]
    (reify provider/LLMProvider
      (invoke [_ messages _]
        (if (naming-call? messages)
          (do (some-> @name-gate deref)
              {:content (str "{\"title\":\"Title\",\"slug\":\"named-" (swap! n inc) "\"}")})
          (do (swap! extractions conj (:content (last messages)))
              (some-> @extract-gate deref)
              (if-let [reply @extract-reply]
                {:content reply}
                (throw (ex-info "extraction is down" {}))))))
      (stream [_ _ _ _]
        (some-> @chat-gate deref)
        {:content "ok" :tool-calls []}))))

(use-fixtures :each
  (fn [f]
    (let [home   (.toFile (java.nio.file.Files/createTempDirectory
                           "pa-session-commands-"
                           (make-array java.nio.file.attribute.FileAttribute 0)))
          before @db/db
          memories (atom [])
          llm    {:extractions (atom []) :chat-gate (atom nil) :name-gate (atom nil)
                  :extract-gate (atom nil)
                  :extract-reply (atom "{\"ephemeral\":[],\"permanent\":[]}")}
          _      (.mkdirs (io/file home "events"))
          _      (reset! db/db db/initial-db)
          store  (ig/init-key :storage/events {:fs {:root (str home)}})
          disp   (ig/init-key :pa.runtime/dispatcher {:events store :llm (fake-llm llm)
                                                      :memory {:write-memory! (fn [r] (swap! memories conj r) r)}})]
      (binding [*root* (:root store) *store* store *dispatch!* (:dispatch! disp) *llm* llm
                *memories* memories]
        (try (f)
             (finally (async/close! (:channel disp))
                      (reset! db/db before)
                      (delete-tree! home)))))))

(defn- eventually [pred]
  (loop [n 300]
    (or (pred) (when (pos? n) (Thread/sleep 10) (recur (dec n))))))

(defn- command! [name raw]
  (let [spec (commands/get-command name)]
    (*dispatch!* ((:->event spec) (:args (args/resolve spec raw))))))

(defn- say! [text]
  (let [n (count (queries/conversation (db/current-db)))]
    (*dispatch!* {:event/type :user/message :content text})
    (is (eventually #(let [d (db/current-db)]
                       (and (>= (count (queries/conversation d)) (+ 2 n))
                            (not (queries/turn-in-flight? d))))))))

(defn- current [] ((:current *store*)))
(defn- said [] (mapv :content (queries/conversation (db/current-db))))
(defn- notices [] (mapv #(get-in % [:payload :text]) (queries/notifications (db/current-db))))
(defn- noticed? [s] (eventually #(some (fn [n] (str/includes? n s)) (notices))))
(defn- logged [dir] (mapv :content (events/load-events (session/events-path dir))))

(defn- saved-session!
  "A session already on disk before the process started."
  [dir-name events]
  (let [dir (str (io/file *root* dir-name))]
    (.mkdirs (io/file dir))
    (spit (session/events-path dir) "")
    (run! #(events/append-event! (session/events-path dir) (merge {:event/id (random-uuid)} %)) events)
    (session/write-metadata! dir (assoc (session/new-metadata (random-uuid) (session/started-at dir-name))
                                        :session/title "Earlier"
                                        :session/message-count (count events)
                                        :session/extracted-turns (count events)))
    dir))

(def ^:private earlier
  [{:event/type :user/message :content "old question"}
   {:event/type :assistant/response :content "old answer"}])

(defn- request-quit!
  "What stopping the process does. Returns the promise it waits on."
  []
  (let [done (promise)]
    (*dispatch!* {:event/type :extraction/run :done done})
    done))
(defn- quit! [] (is (= :ok (deref (request-quit!) 5000 nil))))

;; --- /save ------------------------------------------------------------------

(deftest save-is-a-checkpoint
  (say! "hello")
  (command! "save" "My Name")
  (is (noticed? "-my-name"))
  (is (str/ends-with? (session/dir-name (current)) "-my-name"))
  (say! "more")
  (testing "the session stays open and keeps appending to the renamed log"
    (is (= ["hello" "ok" "more" "ok"] (said) (logged (:session/dir (current))))))
  (testing "saving again without a name does not rename"
    (command! "save" "")
    (is (noticed? "Already saved"))
    (is (str/ends-with? (session/dir-name (current)) "-my-name"))
    (is (= 4 (:session/message-count (session/read-metadata (:session/dir (current)))))))
  (is (empty? @(:extractions *llm*)) "a checkpoint writes no memories"))

(deftest save-with-a-name-renames-a-saved-session
  (say! "hello")
  (command! "save" "first name")
  (is (noticed? "-first-name"))
  (let [before (current)
        named? (fn [title] (eventually #(= title (:title (queries/current-session (db/current-db))))))]
    (command! "save" "Second Name")
    (is (named? "Second Name"))
    (is (str/ends-with? (session/dir-name (current)) "-second-name"))
    (is (= (session/timestamp (:session/created-at before))
           (subs (session/dir-name (current)) 0 16)))
    (is (= (:session/id before) (:session/id (current))) "so its memories still point at it")
    (testing "a name it already has does not collide with itself"
      (command! "save" "second name")
      (is (named? "second name"))
      (is (str/ends-with? (session/dir-name (current)) "-second-name")))
    (testing "a name another session has gets a suffix"
      (saved-session! (str (subs (session/dir-name (current)) 0 16) "-taken") earlier)
      (command! "save" "taken")
      (is (named? "taken"))
      (is (str/ends-with? (session/dir-name (current)) "-taken-2")))
    (command! "save" "!!!")
    (is (noticed? "Cannot make a session name"))
    (say! "more")
    (is (= ["hello" "ok" "more" "ok"] (logged (:session/dir (current)))))
    (is (= 2 (count (session/saved-dirs *root*))))
    (quit!)
    (is (= "taken" (:session/title (session/read-metadata (:session/dir (current)))))
        "quitting leaves the chosen name alone")))

(deftest a-slow-generated-name-does-not-replace-a-chosen-one
  (say! "hello")
  (let [gate (promise)]
    (reset! (:name-gate *llm*) gate)
    (command! "save" "")
    (command! "save" "Mine")
    (is (noticed? "-mine"))
    (deliver gate :go)
    (is (eventually #(= 2 (count (notices)))))
    (is (= "Mine" (:session/title (current)) (:session/title (session/read-metadata (:session/dir (current))))))
    (is (str/ends-with? (session/dir-name (current)) "-mine"))))

(deftest save-with-nothing-said
  (command! "save" "")
  (is (noticed? "Nothing to save"))
  (is (empty? (.listFiles (io/file *root*)))))

(deftest a-slow-save-does-not-name-the-next-session
  (say! "first")
  (let [gate (promise)]
    (reset! (:name-gate *llm*) gate)
    (command! "save" "")
    (command! "new" "")
    (is (eventually #(nil? (current))))
    (say! "second")
    (deliver gate :go)
    (is (eventually #(= 1 (count (session/saved-dirs *root*)))))
    (Thread/sleep 50)
    (is (session/provisional? (current)))
    (is (= ["second" "ok"] (logged (:session/dir (current)))))
    (is (= ["first" "ok"] (logged (first (session/saved-dirs *root*)))))))

;; --- /new -------------------------------------------------------------------

(deftest new-closes-the-session-and-starts-blank
  (say! "hello")
  (command! "new" "")
  (is (eventually #(= 1 (count (session/saved-dirs *root*)))))
  (is (= [] (said)))
  (is (nil? (current)) "the next session is created by its first message")
  (is (inst? (:session/ended-at (session/read-metadata (first (session/saved-dirs *root*))))))
  (is (eventually #(= 1 (count @(:extractions *llm*)))))
  (is (str/includes? (first @(:extractions *llm*)) "hello")))

;; --- /load ------------------------------------------------------------------

(deftest load-saves-the-outgoing-session-and-resumes-the-target
  (let [dir (saved-session! "2026-09-04T14-32-old-topic" earlier)]
    (say! "current topic")
    (command! "load" "old-topic")
    (is (eventually #(= ["old question" "old answer"] (said))))
    (is (eventually #(empty? (session/provisional-dirs *root*))) "nothing stranded")
    (is (= 2 (count (session/saved-dirs *root*))))
    (say! "follow-up")
    (is (= ["old question" "old answer" "follow-up" "ok"] (logged dir)))
    (testing "leaving it again extracts only what was added"
      (command! "new" "")
      (is (eventually #(= 2 (count @(:extractions *llm*)))))
      (let [text (last @(:extractions *llm*))]
        (is (str/includes? text "follow-up"))
        (is (not (str/includes? text "old question"))))
      (is (= 4 (:session/message-count (session/read-metadata dir))))
      (is (= "Earlier" (:session/title (session/read-metadata dir)))))))

(deftest a-session-only-looked-at-is-not-extracted-again
  (saved-session! "2026-09-04T14-32-old-topic" earlier)
  (command! "load" "old-topic")
  (is (eventually #(seq (said))))
  (command! "new" "")
  (is (eventually #(empty? (said))))
  (Thread/sleep 50)
  (is (empty? @(:extractions *llm*))))

(deftest load-reports-a-name-it-cannot-resolve
  (saved-session! "2026-09-04T14-32-topic-a" earlier)
  (saved-session! "2026-09-04T14-33-topic-b" earlier)
  (say! "current")
  (command! "load" "nope")
  (is (noticed? "No saved session"))
  (command! "load" "topic")
  (is (noticed? "matches 2 sessions"))
  (command! "load" "")
  (is (noticed? "requires a session name"))
  (is (= ["current" "ok"] (said)) "the open session is untouched"))

(deftest switching-is-refused-mid-turn
  (saved-session! "2026-09-04T14-32-old-topic" earlier)
  (let [gate (promise)]
    (reset! (:chat-gate *llm*) gate)
    (*dispatch!* {:event/type :user/message :content "slow one"})
    (command! "load" "old-topic")
    (command! "new" "")
    (is (eventually #(= 2 (count (notices)))))
    (deliver gate :go)
    (is (eventually #(= ["slow one" "ok"] (said))))
    (is (= ["slow one" "ok"] (logged (:session/dir (current))))
        "the reply lands in the session that asked")))

(deftest a-session-that-crashed-mid-write-can-be-continued
  (let [dir (saved-session! "2026-09-04T14-32-crashed" earlier)]
    (spit (session/events-path dir) "{:event/type :user/mess" :append true)
    (command! "load" "crashed")
    (is (eventually #(= 2 (count (said)))))
    (say! "after")
    (is (= ["old question" "old answer" "after" "ok"] (logged dir)))))

(deftest unanswered-tool-calls-are-closed
  (let [call   {:role :assistant :content "" :tool-calls [{:id "a"} {:id "b"}]}
        result {:role :tool :tool-call-id "a" :content "1"}
        fixed  (effects/close-tool-calls [call result {:role :user :content "hi"}])]
    (is (= [:assistant :tool :tool :user] (map :role fixed)))
    (is (= ["a" "b"] (keep :tool-call-id fixed)))
    (is (= fixed (effects/close-tool-calls fixed)))))

;; --- /sessions --------------------------------------------------------------

(deftest sessions-lists-newest-first-from-the-sidecars
  (saved-session! "2026-09-04T14-32-older" earlier)
  (let [newer (saved-session! "2026-09-05T14-32-newer" earlier)]
    (.delete (io/file (session/events-path newer)))
    (command! "sessions" "")
    (is (eventually #(seq (said))))
    (let [text (first (said))]
      (is (str/includes? text "Earlier — 2026-09-05 14:32, 2 messages"))
      (is (< (str/index-of text "-newer") (str/index-of text "-older"))))
    (is (= 2 (count (queries/saved-sessions (db/current-db)))) "and fills /load's picker")))

;; --- quitting ---------------------------------------------------------------

(deftest quitting-extracts-then-saves
  (say! "hello")
  (reset! (:extract-reply *llm*)
          "{\"ephemeral\":[{\"title\":\"T\",\"summary\":\"S\"}],\"permanent\":[]}")
  (let [id (:session/id (current))]
    (quit!)
    (let [[dir :as dirs] (session/saved-dirs *root*)
          metadata       (session/read-metadata dir)]
      (is (= 1 (count dirs)))
      (is (empty? (session/provisional-dirs *root*)) "saved before the program may exit")
      (is (= {:session/message-count 2 :session/extracted-turns 2}
             (select-keys metadata [:session/message-count :session/extracted-turns])))
      (is (inst? (:session/ended-at metadata))))
    (is (= [(str id)] (map :memory/session-id @*memories*)) "memories say where they came from")))

(deftest save-then-quit-extracts-once-and-renames-once
  (say! "hello")
  (command! "save" "kept name")
  (is (noticed? "-kept-name"))
  (let [dir (:session/dir (current))]
    (quit!)
    (is (= [dir] (session/saved-dirs *root*)))
    (is (= 1 (count @(:extractions *llm*))))))

(deftest quitting-a-resumed-session-extracts-only-what-was-added
  (let [dir (saved-session! "2026-09-04T14-32-old-topic" earlier)]
    (command! "load" "old-topic")
    (is (eventually #(seq (said))))
    (say! "follow-up")
    (quit!)
    (is (= 1 (count @(:extractions *llm*))))
    (is (not (str/includes? (first @(:extractions *llm*)) "old question")))
    (is (= 4 (:session/extracted-turns (session/read-metadata dir))))))

(deftest quitting-extracts-what-clear-hid
  (say! "before clearing")
  (command! "clear" "")
  (quit!)
  (is (str/includes? (first @(:extractions *llm*)) "before clearing")))

(deftest quitting-with-nothing-said
  (quit!)
  (is (empty? (.listFiles (io/file *root*))))
  (is (empty? @(:extractions *llm*))))

(deftest a-failed-extraction-still-saves-and-is-tried-again
  (say! "hello")
  (let [reply @(:extract-reply *llm*)]
    (reset! (:extract-reply *llm*) nil)
    (command! "new" "")
    (is (eventually #(seq (session/saved-dirs *root*))))
    (let [[dir] (session/saved-dirs *root*)]
      (is (= 0 (:session/extracted-turns (session/read-metadata dir))))
      (reset! (:extract-reply *llm*) reply)
      (is (eventually #(seq (queries/saved-sessions (db/current-db)))))
      (command! "load" (session/dir-name {:session/dir dir}))
      (is (eventually #(seq (said))))
      (quit!)
      (is (= 2 (count @(:extractions *llm*))))
      (is (= 2 (:session/extracted-turns (session/read-metadata dir)))))))

(deftest quitting-waits-for-a-session-still-closing
  (say! "hello")
  (let [gate (promise)]
    (reset! (:extract-gate *llm*) gate)
    (command! "new" "")
    (is (eventually #(queries/sessions-closing? (db/current-db))))
    (let [done (request-quit!)]
      (is (= ::waiting (deref done 100 ::waiting)))
      (deliver gate :go)
      (is (= :ok (deref done 5000 nil))))
    (is (= 1 (count (session/saved-dirs *root*))))))

(deftest a-save-that-fails-does-not-block-the-exit
  (say! "hello")
  (.delete (io/file (session/events-path (:session/dir (current)))))
  (delete-tree! (io/file (:session/dir (current))))
  (quit!))

;; --- :session/current -------------------------------------------------------

(defn- shown [] (queries/current-session (db/current-db)))

(deftest state-follows-the-active-session
  (saved-session! "2026-09-04T14-32-old-topic" earlier)
  (is (nil? (shown)) "nothing is open before the first message")
  (say! "hello")
  (is (eventually shown))
  (is (= {:id (:session/id (current)) :title nil :path (:session/dir (current)) :provisional? true}
         (shown)))
  (command! "save" "My Name")
  (is (eventually #(= "My Name" (:title (shown)))))
  (is (false? (:provisional? (shown))))
  (is (= (:session/dir (current)) (:path (shown))) "the path follows the rename")
  (command! "load" "old-topic")
  (is (eventually #(= "Earlier" (:title (shown)))))
  (command! "new" "")
  (is (eventually #(nil? (shown)))))

(deftest a-session-saved-after-it-was-left-does-not-take-over-the-header
  (say! "first")
  (let [gate (promise)]
    (reset! (:name-gate *llm*) gate)
    (command! "new" "")
    (is (eventually #(nil? (shown))))
    (say! "second")
    (deliver gate :go)
    (is (eventually #(seq (queries/saved-sessions (db/current-db)))))
    (is (:provisional? (shown)))
    (is (= (:session/id (current)) (:id (shown))))))

;; --- What does not belong to a session --------------------------------------

(defn- fire-reminders!
  "Start a real scheduler with a one-shot and a repeating reminder overdue, and
  wait until both have fired and been completed or advanced."
  []
  (let [home      (.getParent (io/file *root*))
        due       (- (System/currentTimeMillis) 5000)
        reminder  #(tasks/make-task (merge {:type :reminder/due :fire-at due} %))
        once      (reminder {:payload {:text "stand up"}})
        repeating (reminder {:payload {:text "drink water"} :interval-ms 3600000})
        scheduled #(into {} (map (juxt :task/id :task/fire-at))
                         (queries/scheduled-tasks (db/current-db)))]
    (.mkdirs (io/file home "tasks" "scheduled"))
    (run! #(tasks/write-task! home %) [once repeating])
    (let [scheduler (ig/init-key :pa/scheduler {:fs         {:root home}
                                                :dispatcher {:dispatch! *dispatch!*}
                                                :tick-ch-fn (constantly (async/chan))})]
      (try
        (is (noticed? "stand up"))
        (is (noticed? "drink water"))
        (is (eventually #(let [fire-at (scheduled)]
                           (and (not (contains? fire-at (:task/id once)))
                                (= (+ due 3600000) (get fire-at (:task/id repeating))))))
            "one completed, the other advanced")
        (finally (ig/halt-key! :pa/scheduler scheduler))))))

(deftest the-scheduler-does-not-write-to-the-open-session
  (say! "hello")
  (let [log (io/file (session/events-path (:session/dir (current))))]
    (is (eventually #(= 2 (count (events/load-events (str log))))))
    (let [before (slurp log)]
      (fire-reminders!)
      (is (= before (slurp log))))))

(deftest nothing-but-a-message-opens-a-session
  (fire-reminders!)
  (command! "sessions" "")
  (is (eventually #(= ["No saved sessions yet."] (said))))
  (is (nil? (current)))
  (is (empty? (.listFiles (io/file *root*))))
  (say! "hello")
  (is (= 1 (count (.listFiles (io/file *root*))))))

(deftest a-session-the-model-cannot-name-is-still-saved
  (reset! (:name-gate *llm*) (delay (throw (ex-info "naming is down" {}))))
  (say! "how do write locks work")
  (command! "save" "")
  (is (eventually #(some-> (current) session/provisional? not)))
  (is (str/includes? (session/dir-name (current)) "how-do-write-locks-work"))
  (is (= ["how do write locks work" "ok"] (logged (:session/dir (current))))))

;; --- clients coming and going -------------------------------------------------

(defn- join! [id] (*dispatch!* {:event/type :client/joined :client/id id}))
(defn- leave! [id quit?] (*dispatch!* {:event/type :client/left :client/id id :quit? quit?}))

(defn- settle!
  "Wait until everything dispatched so far, and what it led to, has been handled."
  []
  (dotimes [_ 5]
    (let [id (random-uuid)]
      (*dispatch!* {:event/type :test/marker :event/id id})
      (is (eventually #(some (fn [e] (= id (:event/id e))) (:events/recent (db/current-db))))))))

(defn- grace-over!
  "What happens ten minutes after a connection was lost."
  [absence-id]
  (*dispatch!* {:event/type :session/unattended :absence/id absence-id})
  (settle!))

(defn- absence-id [] (:id (queries/absence (db/current-db))))
(defn- saved-dirs [] (session/saved-dirs *root*))
(defn- closed? [] (eventually #(and (nil? (current)) (= 1 (count (saved-dirs))) (empty? (said)))))

(deftest the-last-client-quitting-closes-the-session
  (join! :a)
  (join! :b)
  (say! "hello")
  (leave! :a true)
  (settle!)
  (is (some? (current)) "while another is connected nothing closes")
  (is (= ["hello" "ok"] (said)))
  (leave! :b true)
  (is (closed?))
  (is (= 1 (count @(:extractions *llm*))))
  (testing "and the core goes on, with a new session for whoever comes next"
    (join! :c)
    (say! "again")
    (is (= ["again" "ok"] (said) (logged (:session/dir (current)))))))

(deftest a-lost-connection-is-given-time
  (join! :a)
  (say! "hello")
  (leave! :a false)
  (settle!)
  (is (= ["hello" "ok"] (said)))
  (let [first-absence (absence-id)]
    (testing "coming back keeps the session"
      (join! :a2)
      (grace-over! first-absence)
      (is (some? (current)))
      (is (= ["hello" "ok"] (said))))
    (testing "and the time starts over with the next loss"
      (leave! :a2 false)
      (settle!)
      (grace-over! first-absence)
      (is (some? (current)))
      (grace-over! (absence-id))
      (is (closed?))))
  (is (= [(* 10 60 1000) :session/unattended]
         ((juxt :delay-ms (comp :event/type :event))
          (:dispatch-later ((:fn (runtime-registry/get-handler :client/left))
                            {:db    {:clients/connected #{:a}}
                             :event {:event/id 1 :client/id :a :quit? false}}))))))

(deftest a-reply-in-progress-is-finished-first
  (let [gate (promise)]
    (reset! (:chat-gate *llm*) gate)
    (join! :a)
    ;; As a client does it: the text, then goodbye, without waiting.
    (*dispatch!* {:event/type :input/submitted :text "hello"})
    (leave! :a true)
    (settle!)
    (is (some? (current)))
    (is (= ["hello"] (said)))
    (deliver gate true)
    (is (closed?))
    (is (= ["hello" "ok"] (logged (first (saved-dirs)))))))

(deftest a-client-back-before-the-reply-keeps-the-session
  (let [gate (promise)]
    (reset! (:chat-gate *llm*) gate)
    (join! :a)
    (*dispatch!* {:event/type :input/submitted :text "hello"})
    (leave! :a true)
    (settle!)
    (join! :b)
    (deliver gate true)
    (is (eventually #(= ["hello" "ok"] (said))))
    (settle!)
    (is (some? (current)))))

(deftest a-session-loaded-after-everyone-left-does-not-stay-open
  (saved-session! "2026-09-04T10-00-earlier" earlier)
  (join! :a)
  (leave! :a true)
  (settle!)
  (command! "load" "earlier")
  (settle!)
  (is (eventually #(and (nil? (current)) (empty? (said))))))

(deftest a-core-nobody-connects-to-keeps-its-conversation-empty
  (testing "what the scheduler raises touches neither the conversation nor a log"
    (*dispatch!* {:event/type :reminder/due :task/id "t1" :task/payload {:text "stretch"}})
    (settle!)
    (is (= [{:text "stretch"}] (map :payload (queries/notifications (db/current-db)))))
    (is (empty? (said)))
    (is (nil? (current)))
    (doseq [type [:reminder/due :reminder/create :task/schedule :task/cancel :tasks/loaded
                  :task/advanced :task/completed :scheduler/periodic-reflection
                  :scheduler/consolidate-wisdom]
            :let [fx ((:fn (runtime-registry/get-handler type))
                      {:db db/initial-db :now (java.time.Instant/now)
                       :event {:event/type type :fire-at Long/MAX_VALUE
                               :spec {:type :reminder/due :fire-at 1 :payload {}}}})]]
      (is (not (contains? fx :event/store)) (str type))
      (is (empty? (get-in fx [:db :conversation])) (str type))))
  (testing "and the reminder is still there for the first client"
    (join! :a)
    (settle!)
    (is (= 1 (count (queries/notifications (db/current-db)))))))

(deftest stopping-right-after-the-last-client-quit-closes-the-session-once
  (dotimes [n 20]
    (join! n)
    (say! "hello")
    ;; Whichever of the two gets to it first.
    (leave! n true)
    (quit!)
    (is (= (inc n) (count @(:extractions *llm*)) (count (saved-dirs))))
    (is (empty? (session/provisional-dirs *root*)))
    ;; The next process.
    ((:switch! *store*) nil)
    (reset! db/db db/initial-db)))
