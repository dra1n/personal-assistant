(ns pa.state.projection-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [pa.state.db :as db]
            [pa.state.projection :as projection]
            [pa.state.queries :as queries]))

(def ^:private client-keys
  #{:db/rev :conversation :turn/in-flight? :session/current :sessions/saved
    :notifications/pending :history/entries :settings :identity})

(deftest only-listed-keys-are-sent
  (let [db (assoc db/initial-db
                  :app/exits-waiting [{:done (promise)}]
                  :app/quit-ready?   true
                  :added/later       "private until listed")]
    (is (= client-keys (set (keys (projection/project-for-client db)))))))

(defn- project-turn [turn]
  (first (:conversation (projection/project-for-client {:conversation [turn]}))))

(deftest turns-lose-what-no-client-draws
  (testing "long tool output becomes a preview that says how much is missing"
    (let [turn (project-turn {:role :tool :tool-call-id "1" :content (str/join (repeat 5000 "x"))})]
      (is (= 1000 (count (:content turn))))
      (is (= 4000 (:content/omitted turn)))))
  (testing "and so do long tool-call arguments, however deep"
    (let [args (get-in (project-turn {:role :assistant
                                      :tool-calls [{:id "1" :name "fs/write"
                                                    :arguments {:path "a.txt" :n 1
                                                                :edits [{:new (str/join (repeat 900 "x"))}]}}]})
                       [:tool-calls 0 :arguments])]
      (is (= ["a.txt" 1] ((juxt :path :n) args)))
      (is (= 501 (count (get-in args [:edits 0 :new]))))))
  (testing "attachments keep their labels"
    (is (= [{:name "Doc" :uri "u" :mime-type "text/plain"}]
           (:attachments (project-turn {:role :user :content "see"
                                        :attachments [{:name "Doc" :uri "u" :mime-type "text/plain"
                                                       :content "the whole document"}]})))))
  (testing "what people and the model wrote is whole"
    (doseq [role [:user :assistant :system]
            :let [turn {:role role :content (str/join (repeat 5000 "x"))}]]
      (is (= turn (project-turn turn)))))
  (testing "short tool output is untouched"
    (let [turn {:role :tool :tool-call-id "1" :content "ok"}]
      (is (= turn (project-turn turn))))))

(deftest sessions-are-sent-without-where-they-are-kept
  (let [db (projection/project-for-client
            {:session/current {:id "1" :title "WAL" :provisional? false :path "/home/x/sessions/wal"}
             :sessions/saved  [{:session/id "1" :session/title "WAL" :session/message-count 2
                                :session/dir "/home/x/sessions/wal" :session/summary "long"}]})]
    (is (= {:id "1" :title "WAL" :provisional? false} (:session/current db)))
    (is (= "wal" (:session/name (first (:sessions/saved db)))))
    (is (not (str/includes? (pr-str db) "/home/x"))))
  (is (nil? (:session/current (projection/project-for-client {:session/current nil})))))

(deftest identity-is-names-and-motd
  (let [db (projection/project-for-client
            {:identity {:identity      {:front-matter {:name "Ada" :traits ["calm"]} :prose "secret"}
                        :user          {:front-matter {:name "Sam" :motd "hi" :job "x"} :prose "secret"}
                        :memory-wisdom {:prose "secret"}}})]
    (is (= ["Ada" "Sam" "hi"]
           ((juxt queries/assistant-name queries/user-name queries/user-motd) db)))
    (is (not (str/includes? (pr-str db) "secret")))))
