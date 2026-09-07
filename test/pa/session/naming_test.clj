(ns pa.session.naming-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [pa.session.naming :as naming]
            [pa.storage.session :as session]))

(def ^:private conversation
  [{:role :user      :content "Why does SQLite block writers in WAL mode?"}
   {:role :assistant :content "It doesn't block readers, but there is still one writer at a time."}
   {:role :user      :content "So a second write transaction just waits?"}])

;; ---------------------------------------------------------------------------
;; Slug sanitation
;; ---------------------------------------------------------------------------

(deftest sanitize-slug-produces-a-safe-directory-name
  (testing "lowercase, hyphen-separated, nothing else"
    (is (= "sqlite-wal-write-locks"
           (naming/sanitize-slug "SQLite WAL & write locks")))
    (is (= "a-b" (naming/sanitize-slug "  a / b  ")))
    (is (= "path-traversal" (naming/sanitize-slug "../path/traversal")))
    (is (= "quotes-and-newlines" (naming/sanitize-slug "\"quotes\"\nand\tnewlines")))))

(deftest sanitize-slug-never-produces-a-leading-dot
  (testing "a leading dot is the provisional prefix — a saved session wearing
            one would look unsaved to every listing"
    (doseq [input [".hidden" "...hidden" ".live-2026-09-04T14-32" "  .dotty"]]
      (let [slug (naming/sanitize-slug input)
            dir  (session/saved-dir-name (java.time.Instant/now) slug)]
        (is (not (str/starts-with? slug ".")) input)
        (is (session/saved-name? dir) input)
        (is (not (session/provisional-name? dir)) input)))))

(deftest sanitize-slug-caps-length-without-leaving-a-trailing-hyphen
  (let [slug (naming/sanitize-slug (str/join " " (repeat 40 "verylongword")))]
    (is (<= (count slug) naming/slug-max-length))
    (is (not (str/ends-with? slug "-")))))

(deftest sanitize-slug-folds-latin-diacritics
  (is (= "cafe-creme-naive" (naming/sanitize-slug "Café crème naïve"))))

(deftest sanitize-slug-returns-nil-when-nothing-survives
  (doseq [input [nil "" "   " "!!!" "———" "привет"]]
    (is (nil? (naming/sanitize-slug input)) (pr-str input))))

;; ---------------------------------------------------------------------------
;; Parsing the model's answer
;; ---------------------------------------------------------------------------

(deftest parse-response-reads-title-and-slug
  (let [{:keys [title slug]} (naming/parse-response
                              "{\"title\": \"SQLite WAL and write locks\",
                                \"slug\": \"sqlite-wal-and-write-locks\"}")]
    (is (= "SQLite WAL and write locks" title))
    (is (= "sqlite-wal-and-write-locks" slug))))

(deftest parse-response-strips-a-markdown-fence
  (is (= "one-two" (:slug (naming/parse-response
                           "```json\n{\"title\":\"One two\",\"slug\":\"one-two\"}\n```")))))

(deftest parse-response-sanitizes-what-the-model-returned
  (testing "the model is not trusted to produce a legal directory name"
    (is (= "not-a-slug" (:slug (naming/parse-response
                                "{\"title\":\"T\",\"slug\":\"Not A Slug!\"}"))))
    (is (= "hidden" (:slug (naming/parse-response
                             "{\"title\":\"T\",\"slug\":\".hidden\"}"))))))

(deftest parse-response-invents-a-title-when-only-the-slug-is-usable
  (is (= "sqlite wal" (:title (naming/parse-response
                                "{\"slug\":\"sqlite-wal\"}")))))

(deftest parse-response-returns-nil-on-anything-unusable
  (testing "nil is the signal to fall back — a bad response never leaves a
            session unsaved"
    (doseq [content ["not json at all"
                     "{\"title\": \"no slug here\"}"
                     "{\"title\":\"T\",\"slug\":\"!!!\"}"
                     "{"
                     ""]]
      (is (nil? (naming/parse-response content)) (pr-str content)))))

;; ---------------------------------------------------------------------------
;; Deterministic fallback
;; ---------------------------------------------------------------------------

(deftest fallback-name-comes-from-the-opening-user-message
  (let [{:keys [title slug]} (naming/fallback-name conversation)]
    (is (= "why-does-sqlite-block-writers-in" slug))
    (is (= "Why does SQLite block writers in WAL mode?" title))))

(deftest fallback-name-is-deterministic
  (is (= (naming/fallback-name conversation) (naming/fallback-name conversation))))

(deftest fallback-name-always-yields-a-usable-slug
  (testing "an empty, wordless, or non-Latin conversation still gets a name —
            naming degrades, durability does not"
    (doseq [conv [[]
                  [{:role :assistant :content "I spoke first, somehow"}]
                  [{:role :user :content "!!!"}]
                  [{:role :user :content "привет"}]]]
      (let [{:keys [slug title]} (naming/fallback-name conv)]
        (is (seq slug) (pr-str conv))
        (is (seq title) (pr-str conv))
        (is (session/saved-name? (session/saved-dir-name (java.time.Instant/now) slug))
            (pr-str conv))))))

;; ---------------------------------------------------------------------------
;; nameable? — when the call is worth making
;; ---------------------------------------------------------------------------

(deftest nameable?-needs-a-real-exchange
  (is (naming/nameable? conversation))
  (is (not (naming/nameable? [])))
  (is (not (naming/nameable? [{:role :user :content "hello"}])))
  (is (not (naming/nameable? [{:role :user :content "hello"} {:role :user :content ""}])))
  (is (naming/nameable? [{:role :user :content "hi"} {:role :assistant :content "hello"}])))

;; ---------------------------------------------------------------------------
;; name-for — the whole decision in one call
;; ---------------------------------------------------------------------------

(deftest name-for-prefers-the-model-and-falls-back-otherwise
  (is (= "sqlite-wal" (:slug (naming/name-for conversation
                                              "{\"title\":\"T\",\"slug\":\"sqlite-wal\"}"))))
  (is (= (naming/fallback-name conversation) (naming/name-for conversation "garbage")))
  (is (= (naming/fallback-name conversation) (naming/name-for conversation nil))))
