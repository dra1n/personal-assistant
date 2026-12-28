(ns pa.session.handlers-test
  "The decisions behind closing and saving a session, as plain functions of an
  event. What the effects then do is covered in pa.session.commands-test."
  (:require [clojure.test :refer [deftest is testing]]
            [pa.runtime.registry :as registry]
            [pa.session.handlers]))

(defn- handle [event & {:keys [db]}]
  ((:fn (registry/get-handler (:event/type event))) {:db (or db {}) :event event :now :now}))

(def ^:private turns
  [{:role :user :content "q1"} {:role :assistant :content "a1"}
   {:role :user :content "q2"} {:role :assistant :content "a2"}])

(def ^:private then {:event/type :test/then})
(def ^:private unsaved {:session/id 1 :session/dir "/e/.live-2026-09-04T14-32"
                        :session/extracted-turns 0})
(def ^:private saved {:session/id 2 :session/dir "/e/2026-09-04T14-32-topic"
                      :session/extracted-turns 2})

(defn- closing [s & {:as more}]
  (handle (merge {:event/type :session/closing-read :session s :turns turns :then then} more)))

(deftest closing-extracts-before-anything-is-named
  (let [fx (closing unsaved)]
    (is (= #{:extraction/classify} (set (keys fx))))
    (is (= turns (get-in fx [:extraction/classify :turns])))
    (is (= "1" (get-in fx [:extraction/classify :session-id])))))

(deftest closing-a-resumed-session-extracts-only-what-was-added
  (let [fx (closing saved)]
    (is (= (subvec turns 2) (get-in fx [:extraction/classify :turns])))
    (is (= {:session saved :ended-at :now} (:session/save fx))
        "its sidecar does not wait for the model, and is not what finishes the close")))

(deftest closing-with-nothing-to-extract
  (testing "a saved session is left as it is"
    (is (= {:dispatch then} (closing (assoc saved :session/extracted-turns 4)))))
  (testing "an unsaved one still has to be saved"
    (is (= [:session/name] (keys (closing unsaved :turns []))))
    (is (= then (get-in (closing unsaved :turns []) [:session/name :then])))))

(deftest closing-always-reports-back
  (is (= {:dispatch then} (closing nil :turns nil)) "nothing is open")
  (is (= {:dispatch then} (closing unsaved :turns nil :error? true)) "the log is unreadable"))

(deftest extraction-is-followed-by-the-name-or-the-save
  (let [extracted (fn [s ok?] (handle {:event/type :session/extracted :session s :turns turns
                                       :extracted? ok? :ended-at :then-ended :then then}))]
    (is (= {:session/name {:session (assoc unsaved :session/extracted-turns 4)
                           :turns turns :ended-at :then-ended :then then}
            :session/mark-extracted {:session (assoc unsaved :session/extracted-turns 4)}}
           (extracted unsaved true))
        "marked before the naming call, in case the process dies during it")
    (is (= [:session/name] (keys (extracted unsaved false))))
    (is (= {:session/save {:session (assoc saved :session/extracted-turns 4)
                           :ended-at :then-ended :then then}}
           (extracted saved true)))
    (is (= saved (get-in (extracted saved false) [:session/save :session]))
        "a failed extraction is not marked done, so the next close retries it")))

(deftest leaving-a-session-holds-the-exit-until-it-is-closed
  (let [fx (handle {:event/type :session/left :event/id :e1 :session saved})]
    (is (= #{:e1} (get-in fx [:db :sessions/closing])))
    (is (= saved (get-in fx [:session/read :session])))
    (is (= {:event/type :session/closed :closing/id :e1 :done nil}
           (get-in fx [:session/read :reply :then])))))

(deftest an-orphan-closes-like-a-session-that-was-left
  (let [fx (handle {:event/type :session/orphaned :event/id :e1 :session unsaved
                    :ended-at :last-used :done :promise})]
    (is (= #{:e1} (get-in fx [:db :sessions/closing])) "an exit waits for it")
    (is (= unsaved (get-in fx [:session/read :session])))
    (is (= {:event/type :session/closing-read :ended-at :last-used
            :then {:event/type :session/closed :closing/id :e1 :done :promise}}
           (get-in fx [:session/read :reply])))
    (is (= :last-used (get-in (closing unsaved :ended-at :last-used)
                              [:extraction/classify :then :ended-at])))))

(deftest save-decides-by-what-the-session-is
  (let [save   (fn [s name] (handle {:event/type :session/save-read :event/id 1
                                     :session s :turns turns :name name}))
        notice #(get-in % [:db :notifications/pending 0 :payload :text])]
    (is (= {:session/name {:session unsaved :turns turns :name nil :announce? true}}
           (save unsaved nil)))
    (is (= {:session/rename {:session saved :title "New Name" :slug "new-name"}}
           (save saved "New Name")))
    (is (= [:session/save] (keys (save saved nil))) "no name given, so none is changed")
    (is (= "Nothing to save yet" (notice (save nil "x"))))
    (is (= "Cannot make a session name out of \"!!!\"" (notice (save saved "!!!"))))))
