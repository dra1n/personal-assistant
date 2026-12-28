(ns pa.commands.handlers-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [pa.commands.handlers :as handlers]        ; registers the command handlers
            [pa.commands.registry :as commands]
            [pa.runtime.registry :as registry]
            [pa.state.queries :as queries]))

;; Isolate the command registry so help enumeration is deterministic; the
;; handler registry (global) keeps the real registrations from the ns load.
(use-fixtures :each
  (fn [f]
    (let [snap (commands/snapshot)]
      (commands/restore! {})
      (commands/reg-command {:command "alpha" :description "First"
                             :arg-spec {:kind :none} :->event (fn [_] {})})
      (commands/reg-command {:command "beta" :description "Second"
                             :arg-spec {:kind :none} :->event (fn [_] {})})
      (try (f) (finally (commands/restore! snap))))))

(defn- handler [event-type]
  (:fn (registry/get-handler event-type)))

;; ---------------------------------------------------------------------------
;; :input/submitted

(defn- submitted [text]
  (:dispatch ((handler :input/submitted) {:event {:text text}})))

(deftest a-line-is-a-message-unless-it-starts-with-a-command
  (is (= {:event/type :user/message :content "hello\nthere"} (submitted "  hello\nthere \n")))
  (doseq [text ["what is /alpha about" "/ spaced" "/"]]
    (is (= {:event/type :user/message :content text} (submitted text)))))

(deftest a-command-becomes-its-own-event
  (commands/reg-command {:command "note" :description "Third"
                         :arg-spec {:kind :free-text :required true :placeholder "<text>"}
                         :->event  (fn [args] {:event/type :test/note :text (:text args)})})
  (is (= {:event/type :test/note :text "buy  milk"} (submitted " /note buy  milk"))))

(deftest a-bad-command-is-rejected-and-never-reaches-the-model
  (let [unknown (submitted "/nonsense foo")
        misused (submitted "/alpha foo")]
    (is (= [:command/rejected :unknown-command] ((juxt :event/type :reason) unknown)))
    (is (str/includes? (:message unknown) "/nonsense"))
    (is (= [:command/rejected :surplus-argument] ((juxt :event/type :reason) misused)))))

;; ---------------------------------------------------------------------------
;; :command/help

(deftest help-text-enumerates-exactly-registered-commands
  (testing "help-text lists every registered command, sorted, and nothing else"
    (is (= "Available commands:\n\n/alpha — First\n/beta — Second" (handlers/help-text)))))

(deftest help-handler-appends-a-system-turn
  (testing ":command/help appends the listing to the conversation as a system turn"
    (let [fx   ((handler :command/help) {:db {:conversation []}})
          turn (last (:conversation (:db fx)))]
      (is (= :system (:role turn)))
      (is (= (handlers/help-text) (:content turn))))))

;; ---------------------------------------------------------------------------
;; :memory/note

(deftest memory-note-writes-a-memory-record
  (testing ":memory/note persists the verbatim text as a :fact record via :memory/write"
    (let [record (:memory/write
                  ((handler :memory/note) {:event {:event/type :memory/note :text "buy  milk"}}))]
      (is (= :fact (:memory/type record)))
      (is (= "buy  milk" (:memory/summary record)) "internal spacing preserved verbatim")
      (is (= "buy  milk" (:memory/title record)))
      (is (string? (:memory/id record)) "records/make stamps an id")
      (is (inst? (:memory/created-at record)) "records/make stamps a timestamp"))))

;; ---------------------------------------------------------------------------
;; :conversation/clear

(deftest conversation-clear-resets-the-conversation
  (testing ":conversation/clear empties the active conversation via :db"
    (let [fx ((handler :conversation/clear)
              {:db {:conversation [{:role :user :content "hi"}
                                   {:role :assistant :content "hello"}]}})]
      (is (= [] (:conversation (:db fx)))))))

;; ---------------------------------------------------------------------------
;; :command/rejected

(deftest command-rejected-adds-a-notification
  (testing ":command/rejected surfaces the usage message as a UI notification"
    (let [fx   ((handler :command/rejected)
                {:db {} :event {:event/type :command/rejected
                                :event/id "id-1" :message "/markdown: bad value"}})
          note (last (queries/notifications (:db fx)))]
      (is (not (contains? fx :notification/write)) "only reminders are kept on disk")
      (is (= "id-1" (:id note)))
      (is (= "/markdown: bad value" (get-in note [:payload :text]))))))
