(ns pa.commands.parse-test
  (:require [clojure.test :refer [deftest is testing]]
            [pa.commands.parse :as parse]))

(defn- parse [input]
  (parse/parse input #{"memory" "help"}))

(deftest parses-free-text-args-verbatim
  (testing "the command splits off; :raw-args keeps internal spacing verbatim"
    (is (= {:command "memory" :raw-args "foo  bar"}
           (parse "/memory foo  bar")))))

(deftest parses-none-command
  (is (= {:command "help" :raw-args ""} (parse "/help"))))

(deftest trailing-space-yields-empty-raw-args
  (is (= {:command "help" :raw-args ""} (parse "/help "))))

(deftest non-command-line-returns-nil
  (testing "an ordinary message without a leading slash is not a command"
    (is (nil? (parse "hello")))
    (is (nil? (parse "what is /memory about")))))

(deftest unknown-command-returns-nil
  (testing "a leading slash naming an unregistered command is not a command"
    (is (nil? (parse "/unknown")))
    (is (nil? (parse "/unknown some args")))))

(deftest bare-slash-returns-nil
  (testing "a bare slash (with or without trailing args) is an ordinary message"
    (is (nil? (parse "/")))
    (is (nil? (parse "/ memory")))))

(deftest leading-whitespace-returns-nil
  (testing "leading whitespace means the line does not start with a slash"
    (is (nil? (parse "  /help")))
    (is (nil? (parse "\t/memory foo")))))

(deftest non-string-returns-nil
  (is (nil? (parse nil))))

(deftest multiline-body-captured-whole
  (testing "a newline in the argument body is preserved in :raw-args"
    (is (= {:command "memory" :raw-args "line one\nline two"}
           (parse "/memory line one\nline two")))))

;; ---------------------------------------------------------------------------
;; command-line — the attempt-level parse (registration-agnostic)

(deftest command-line-recognises-unregistered-commands
  (testing "command-line returns the token even when the command is not registered"
    (is (= {:command "nonsense" :raw-args "foo bar"} (parse/command-line "/nonsense foo bar")))
    (is (= {:command "memory" :raw-args "hi"} (parse/command-line "/memory hi")))
    (is (nil? (parse "/nonsense foo bar"))
        "parse still rejects the unregistered command")))

(deftest command-line-nil-for-non-attempts
  (testing "a non-slash line, bare slash, slash-space, or leading whitespace is not an attempt"
    (is (nil? (parse/command-line "hello")))
    (is (nil? (parse/command-line "what is /memory")))
    (is (nil? (parse/command-line "/")))
    (is (nil? (parse/command-line "/ spaced")))
    (is (nil? (parse/command-line "  /help")))))
