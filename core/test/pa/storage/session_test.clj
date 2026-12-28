(ns pa.storage.session-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [pa.storage.events :as events]
            [pa.storage.session :as session])
  (:import [java.time Instant]))

;; ---------------------------------------------------------------------------
;; Fixtures — a temp <PA_HOME>/events/ to make sessions under
;; ---------------------------------------------------------------------------

(def ^:dynamic *root* nil)

(defn- delete-tree! [^java.io.File f]
  (when (.isDirectory f)
    (run! delete-tree! (.listFiles f)))
  (.delete f))

(defn- with-tmp-root [f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                      "pa-session-test-"
                      (make-array java.nio.file.attribute.FileAttribute 0)))]
    (binding [*root* (str dir)]
      (try (f) (finally (delete-tree! dir))))))

(use-fixtures :each with-tmp-root)

;; ---------------------------------------------------------------------------
;; Naming shapes — the directory name is the only discriminator, so the two
;; patterns must be disjoint in both directions.
;; ---------------------------------------------------------------------------

(deftest naming-shapes-are-unambiguous
  (testing "a provisional name matches only the provisional pattern"
    (doseq [name [".live-2026-09-04T14-32"
                  ".live-2026-09-04T14-32-2"
                  ".live-2026-09-04T14-32-17"]]
      (is (session/provisional-name? name) name)
      (is (not (session/saved-name? name)) name)))

  (testing "a saved name matches only the saved pattern"
    (doseq [name ["2026-09-04T14-32-sqlite-wal-and-write-locks"
                  "2026-09-04T14-32-a"
                  "2026-09-04T14-32-slug-2"
                  "2026-01-01T00-00-new-year"]]
      (is (session/saved-name? name) name)
      (is (not (session/provisional-name? name)) name)))

  (testing "neither pattern matches a directory that is not a session"
    (doseq [name ["events.edn" "scratch" "2026-09-04T14-32" ".live-nonsense"
                  ".live-2026-09-04T14-32-slug" "not-a-timestamp-slug"]]
      (is (not (session/provisional-name? name)) name)
      (is (not (session/saved-name? name)) name))))

(deftest timestamp-is-sortable-and-filesystem-safe
  (let [stamp (session/timestamp (Instant/parse "2026-09-04T14:32:11Z"))]
    (is (re-matches #"\d{4}-\d{2}-\d{2}T\d{2}-\d{2}" stamp))
    (is (not (re-find #"[:/\\]" stamp))
        "no colon — the minute separator is a dash so the name is a legal path")))

(deftest unique-dir-disambiguates-without-changing-shape
  (testing "a taken provisional name yields another provisional name"
    (let [base (session/provisional-dir-name (Instant/now))]
      (.mkdirs (io/file *root* base))
      (let [next-dir (session/unique-dir *root* base)]
        (is (not (.exists next-dir)))
        (is (session/provisional-name? (.getName next-dir))))))

  (testing "a taken saved name yields another saved name"
    (let [base "2026-09-04T14-32-same-topic"]
      (.mkdirs (io/file *root* base))
      (let [next-dir (session/unique-dir *root* base)]
        (is (= (str base "-2") (.getName next-dir)))
        (is (session/saved-name? (.getName next-dir)))))))

;; ---------------------------------------------------------------------------
;; Layout
;; ---------------------------------------------------------------------------

(deftest create!-writes-both-files
  (testing "a new session is complete on disk immediately"
    (let [s (session/create! *root*)]
      (is (session/provisional? s))
      (is (.exists (io/file (session/events-path (:session/dir s)))))
      (is (.exists (io/file (session/sidecar-path (:session/dir s)))))
      (is (= [] (events/load-events (session/events-path (:session/dir s))))))))

(deftest create!-twice-in-one-minute-makes-two-directories
  (let [a (session/create! *root*)
        b (session/create! *root*)]
    (is (not= (:session/dir a) (:session/dir b)))
    (is (session/provisional? a))
    (is (session/provisional? b))
    (is (= 2 (count (session/provisional-dirs *root*))))))

(deftest listing-tells-saved-from-unsaved-without-opening-anything
  (let [live (session/create! *root*)]
    (.mkdirs (io/file *root* "2026-09-04T14-32-alpha"))
    (.mkdirs (io/file *root* "2026-09-03T09-00-beta"))
    (.mkdirs (io/file *root* "scratch"))
    (is (= [(:session/dir live)] (session/provisional-dirs *root*)))
    (is (= ["2026-09-03T09-00-beta" "2026-09-04T14-32-alpha"]
           (mapv #(.getName (io/file %)) (session/saved-dirs *root*)))
        "oldest first — names sort chronologically because the timestamp leads")))

;; ---------------------------------------------------------------------------
;; session.edn round-trip
;; ---------------------------------------------------------------------------

(deftest sidecar-round-trip
  (testing "every metadata key survives, and Instants come back as insts"
    (let [created  (Instant/parse "2026-09-04T14:32:11Z")
          ended    (Instant/parse "2026-09-04T15:10:00Z")
          id       (random-uuid)
          metadata (assoc (session/new-metadata id created)
                          :session/title         "SQLite WAL and write locks"
                          :session/slug          "sqlite-wal-and-write-locks"
                          :session/ended-at      ended
                          :session/message-count 12
                          :session/tags          [:sqlite :storage]
                          :session/summary       "Worked through WAL mode.")
          dir      (str (io/file *root* "2026-09-04T14-32-sqlite-wal-and-write-locks"))]
      (.mkdirs (io/file dir))
      (session/write-metadata! dir metadata)
      (let [loaded (session/read-metadata dir)]
        (is (= id (:session/id loaded)))
        (is (= "SQLite WAL and write locks" (:session/title loaded)))
        (is (= "sqlite-wal-and-write-locks" (:session/slug loaded)))
        (is (= 12 (:session/message-count loaded)))
        (is (= [:sqlite :storage] (:session/tags loaded)))
        (is (= "Worked through WAL mode." (:session/summary loaded)))
        ;; Instant serializes as #inst → loads back as java.util.Date (inst?),
        ;; exactly as event timestamps do in events.edn.
        (is (inst? (:session/created-at loaded)))
        (is (inst? (:session/ended-at loaded)))
        (is (= (.toEpochMilli created) (inst-ms (:session/created-at loaded))))))))

(deftest sidecar-never-stores-the-directory
  (testing "the directory is where the session is, not a field that could disagree"
    (let [s (session/create! *root*)]
      (session/write-metadata! (:session/dir s) s)
      (is (nil? (:session/dir (session/read-metadata (:session/dir s))))))))

(deftest read-metadata-tolerates-a-missing-or-corrupt-sidecar
  (let [dir (str (io/file *root* "2026-09-04T14-32-orphan"))]
    (.mkdirs (io/file dir))
    (is (nil? (session/read-metadata dir)))
    (spit (session/sidecar-path dir) "{:session/id ")
    (is (nil? (session/read-metadata dir)))
    (is (= dir (:session/dir (session/load-session dir)))
        "a directory is always loadable — events.edn is the durable part")))

;; ---------------------------------------------------------------------------
;; Provisional? is derived, not stored
;; ---------------------------------------------------------------------------

(deftest a-sidecar-is-never-seen-half-written
  (let [metadata (session/new-metadata (random-uuid) (Instant/now))
        _        (session/write-metadata! *root* metadata)
        writing  (future (dotimes [_ 2000] (session/write-metadata! *root* metadata)))
        missed   (loop [missed 0]
                   (if (realized? writing)
                     missed
                     (recur (if (session/read-metadata *root*) missed (inc missed)))))]
    @writing
    (is (zero? missed))
    (is (= ["session.edn"] (vec (.list (io/file *root*)))) "and nothing is left beside it")))

(deftest provisional?-follows-the-directory
  (let [s     (session/create! *root*)
        saved (str (io/file *root* "2026-09-04T14-32-renamed"))]
    (is (session/provisional? s))
    (.renameTo (io/file (:session/dir s)) (io/file saved))
    (is (not (session/provisional? (assoc s :session/dir saved)))
        "renaming the directory is the whole of saving — no field to update")))

;; ---------------------------------------------------------------------------
;; Message count
;; ---------------------------------------------------------------------------

(deftest message-count-counts-turns-not-machinery
  (is (session/counts-as-message? {:event/type :user/message}))
  (is (session/counts-as-message? {:event/type :assistant/response}))
  (doseq [t [:assistant/tool-call :tool/result :mcp/mentions-resolved
             :mcp/prompt-resolved :reminder/due :task/advanced]]
    (is (not (session/counts-as-message? {:event/type t})) (str t))))

;; ---------------------------------------------------------------------------
;; Saving — the rename is the whole of it
;; ---------------------------------------------------------------------------

(deftest save!-renames-the-directory-and-writes-the-sidecar
  (let [s     (session/create! *root*)
        _     (spit (session/events-path (:session/dir s)) "{:event/type :user/message}\n")
        saved (session/save! s {:session/title "SQLite WAL and write locks"
                                :session/slug  "sqlite-wal-and-write-locks"})]
    (is (not (session/provisional? saved)))
    (is (session/saved-name? (session/dir-name saved)))
    (is (not (.exists (io/file (:session/dir s)))) "the provisional directory is gone")
    (is (str/ends-with? (session/dir-name saved) "-sqlite-wal-and-write-locks"))
    (testing "the events came along — the directory moved, the log did not change"
      (is (= 1 (count (events/load-events (session/events-path (:session/dir saved)))))))
    (testing "the sidecar records what it was named"
      (let [metadata (session/read-metadata (:session/dir saved))]
        (is (= "SQLite WAL and write locks" (:session/title metadata)))
        (is (= "sqlite-wal-and-write-locks" (:session/slug metadata)))))))

(deftest save!-keeps-the-timestamp-the-session-started-with
  (let [s     (session/create! *root*)
        saved (session/save! s {:session/slug "topic"})]
    (is (str/starts-with? (session/dir-name saved)
                          (session/timestamp (:session/created-at s)))
        "the name sorts by when the session began, not when it was saved")))

(deftest save!-resolves-a-collision-without-overwriting
  (testing "same slug, same minute — the second session gets a suffix and
            neither log is lost"
    (let [a (session/create! *root*)
          b (session/create! *root*)]
      (spit (session/events-path (:session/dir a)) "{:event/type :test/a}\n")
      (spit (session/events-path (:session/dir b)) "{:event/type :test/b}\n")
      (let [saved-a (session/save! a {:session/slug "same-topic"})
            saved-b (session/save! b {:session/slug "same-topic"})]
        (is (not= (:session/dir saved-a) (:session/dir saved-b)))
        (is (session/saved-name? (session/dir-name saved-b)))
        (is (= :test/a (:event/type (first (events/load-events
                                            (session/events-path (:session/dir saved-a)))))))
        (is (= :test/b (:event/type (first (events/load-events
                                            (session/events-path (:session/dir saved-b)))))))))))

(deftest save!-is-idempotent-once-the-name-is-no-longer-provisional
  (testing "/save followed by quit renames once and rewrites the sidecar twice"
    (let [s      (session/create! *root*)
          first  (session/save! s {:session/title "First" :session/slug "first-name"})
          second (session/save! first {:session/title "Second" :session/slug "second-name"})]
      (is (= (:session/dir first) (:session/dir second))
          "a saved session is never renamed again, whatever the new slug says")
      (is (str/ends-with? (session/dir-name second) "-first-name"))
      (is (= "Second" (:session/title (session/read-metadata (:session/dir second))))
          "but the sidecar still takes the update"))))

(deftest save!-survives-a-session-with-no-slug
  (testing "a rename with nothing to name it by still produces a saved shape"
    (let [saved (session/save! (session/create! *root*) {})]
      (is (session/saved-name? (session/dir-name saved))))))

(deftest rename-dir!-never-clobbers-an-existing-directory
  (let [a (session/create! *root*)
        target "2026-09-04T14-32-taken"]
    (.mkdirs (io/file *root* target))
    (spit (str (io/file *root* target "marker")) "do not lose me")
    (let [moved (session/rename-dir! (io/file (:session/dir a)) target)]
      (is (not= target (.getName moved)))
      (is (.exists (io/file *root* target "marker"))))))
