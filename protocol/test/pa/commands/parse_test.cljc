(ns pa.commands.parse-test
  (:require [clojure.test :refer [deftest is testing]]
            [pa.commands.parse :as parse]))

(deftest parses-free-text-args-verbatim
  (testing "the command splits off; :raw-args keeps internal spacing verbatim"
    (is (= {:command "memory" :raw-args "foo  bar"}
           (parse/command-line "/memory foo  bar")))))

(deftest parses-none-command
  (is (= {:command "help" :raw-args ""} (parse/command-line "/help"))))

(deftest trailing-space-yields-empty-raw-args
  (is (= {:command "help" :raw-args ""} (parse/command-line "/help "))))

(deftest non-command-line-returns-nil
  (testing "an ordinary message without a leading slash is not a command"
    (is (nil? (parse/command-line "hello")))
    (is (nil? (parse/command-line "what is /memory about")))))

(deftest bare-slash-returns-nil
  (testing "a bare slash (with or without trailing args) is an ordinary message"
    (is (nil? (parse/command-line "/")))
    (is (nil? (parse/command-line "/ memory")))))

(deftest leading-whitespace-returns-nil
  (testing "leading whitespace means the line does not start with a slash"
    (is (nil? (parse/command-line "  /help")))
    (is (nil? (parse/command-line "\t/memory foo")))))

(deftest non-string-returns-nil
  (is (nil? (parse/command-line nil))))

(deftest multiline-body-captured-whole
  (testing "a newline in the argument body is preserved in :raw-args"
    (is (= {:command "memory" :raw-args "line one\nline two"}
           (parse/command-line "/memory line one\nline two")))))

(deftest any-command-name-is-recognised
  (testing "whether it exists is for the core to say"
    (is (= {:command "nonsense" :raw-args "foo bar"} (parse/command-line "/nonsense foo bar")))
    (is (= {:command "memory" :raw-args "hi"} (parse/command-line "/memory hi")))))
