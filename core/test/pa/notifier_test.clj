(ns pa.notifier-test
  "A shell script stands in for the app. It notes what it is sent."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [integrant.core :as ig]
            [pa.notifier]
            [pa.runtime.executor :as executor]
            [pa.runtime.registry :as registry]
            [pa.wait :refer [eventually]])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *root* nil)

(use-fixtures :each
  (fn [f]
    (let [root (.toFile (Files/createTempDirectory "pa-notifier-test-" (make-array FileAttribute 0)))]
      (binding [*root* root]
        (try (f) (finally (run! #(.delete ^java.io.File %) (reverse (file-seq root)))))))))

(defn- install-app! [& lines]
  (let [f (io/file *root* "app/Ada.app/Contents/MacOS/Ada")]
    (io/make-parents f)
    (spit f (str/join "\n" (concat ["#!/bin/sh" (str "cd '" *root* "'") "echo $$ >> started"] lines [""])))
    (.setExecutable f true)))

(def ^:private note-messages "while read -r line; do printf '%s\\n' \"$line\" >> got; done; echo yes > ended")

(defn- lines [file]
  (let [f (io/file *root* file)]
    (if (.exists f) (str/split-lines (slurp f)) [])))

(defn- got [] (mapv #(json/read-str % :key-fn keyword) (lines "got")))

(defn- with-notifier [f]
  (let [events (atom [])
        this   (ig/init-key :pa/notifier {:enabled?       true
                                          :first-pause-ms 10
                                          :fs             {:root (str *root*)}
                                          :dispatcher     {:dispatch! #(swap! events conj %)}})]
    (try (f this events) (finally (ig/halt-key! :pa/notifier this)))))

(defn- run-effect! [type params] (executor/execute-effect type params {}))

(deftest the-app-is-told-what-to-show-and-ends-with-the-core
  (install-app! note-messages)
  (with-notifier
    (fn [_ _]
      (run-effect! :popup/show {:id "t1" :type :reminder :due-at 0 :payload {:text "say \"hi\"\nüber"}})
      (run-effect! :popup/remove ["t1"])
      (is (eventually #(= 3 (count (got)))))
      (let [[{:keys [buttons]} {:keys [show]} removal] (got)]
        (is (= ["dismiss" "snooze-10" "snooze-60"] (map :action buttons)))
        (is (= {:id "t1" :text "say \"hi\"\nüber"} (dissoc show :title)))
        (is (re-matches #"Reminder, \d+ \w{3} \d\d:\d\d" (:title show)))
        (is (= {:remove ["t1"]} removal)))
      (is (= [] (lines "ended")))))
  (is (= ["yes"] (lines "ended")) "its stdin was closed, and it was waited for")
  (is (= 1 (count (lines "started")))))

(deftest what-is-pressed-becomes-an-event
  (install-app! "cat <<'END'"
                "{\"authorized\":true}"
                "{\"action\":\"dismiss\",\"id\":\"a\"}"
                "not json"
                "[1]"
                "{\"action\":\"format-disk\",\"id\":\"a\"}"
                "{\"error\":\"no\"}"
                "{\"action\":\"snooze-10\",\"id\":\"b\"}"
                "{\"action\":\"snooze-60\",\"id\":\"c\"}"
                "{\"action\":\"open\",\"id\":\"d\"}"
                "END"
                note-messages)
  (with-notifier
    (fn [_ events]
      (is (eventually #(= 4 (count @events))))
      (is (= [{:event/type :notification/dismiss :notification/id "a"}
              {:event/type :notification/snooze :notification/id "b" :delay-ms 600000}
              {:event/type :notification/snooze :notification/id "c" :delay-ms 3600000}
              {:event/type :popup/opened}]
             @events)))))

(deftest an-app-that-ends-is-started-again
  (install-app! "[ $(wc -l < started) -ge 3 ] || exit 1" note-messages)
  (with-notifier
    (fn [_ _]
      (is (eventually #(seq (got))))
      (run-effect! :popup/show {:id "t1" :payload {:text "x"}})
      (is (eventually #(= "t1" (get-in (last (got)) [:show :id]))) "and works as before")
      (is (= 3 (count (lines "started")))))))

(deftest without-the-app-nothing-is-shown-and-nothing-fails
  (with-notifier
    (fn [this _]
      (is (nil? this))
      (is (nil? (run-effect! :popup/show {:id "t1" :payload {:text "x"}})))
      (is (nil? (run-effect! :popup/remove ["t1"])))
      (is (nil? (run-effect! :terminal/open {}))))))

(deftest a-click-opens-the-assistant
  (is (= {:terminal/open {}} ((:fn (registry/get-handler :popup/opened)) {})))
  (install-app! note-messages)
  (let [opened (promise)]
    (with-redefs [pa.notifier/open-file! #(deliver opened %)]
      (with-notifier
        (fn [_ _]
          (run-effect! :terminal/open {})
          (is (= (str (io/file *root* "app/Ada.command")) (deref opened 20000 nil))))))))
