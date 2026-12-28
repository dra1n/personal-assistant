(ns pa.storage.fs-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.java.io :as io]
            [pa.config]
            [pa.storage.fs :as fs]))

(def ^:dynamic *tmp-root* nil)

(defn- delete-dir! [f]
  (when (.isDirectory f)
    (doseq [child (.listFiles f)]
      (delete-dir! child)))
  (.delete f))

(defn- with-tmp-dir [f]
  (let [tmp (java.nio.file.Files/createTempDirectory
             "pa-test-" (make-array java.nio.file.attribute.FileAttribute 0))
        root (str tmp)]
    (binding [*tmp-root* root]
      (try (f) (finally (delete-dir! (io/file root)))))))

(use-fixtures :each with-tmp-dir)

(deftest bootstrap-creates-directory-structure
  (testing "all required directories exist after bootstrap"
    (fs/bootstrap! *tmp-root*)
    (doseq [path ["identity"
                  "memory/daily"
                  "cognition/reflections"
                  "tasks/scheduled"
                  "tasks/completed"
                  "events"
                  "system"
                  "workspace"
                  "sqlite"]]
      (is (.isDirectory (io/file *tmp-root* path)) (str path " should be a directory")))))

(deftest bootstrap-creates-identity-templates
  (testing "identity template files are created with content"
    (fs/bootstrap! *tmp-root*)
    (doseq [filename ["identity.md" "user.md" "agents.md"]]
      (let [f (io/file *tmp-root* "identity" filename)]
        (is (.exists f) (str filename " should exist"))
        (is (pos? (.length f)) (str filename " should not be empty"))))))

(deftest bootstrap-creates-system-templates
  (testing "system/tools.md is created with the default allowlist content"
    (fs/bootstrap! *tmp-root*)
    (let [f (io/file *tmp-root* "system" "tools.md")]
      (is (.exists f) "system/tools.md should exist")
      (is (pos? (.length f)) "system/tools.md should not be empty")
      (is (re-find #"(?m)```allowlist" (slurp f)) "ships with an allowlist block"))))

(deftest bootstrap-creates-memory-wisdom-template
  (testing "memory/memory.md is created with content"
    (fs/bootstrap! *tmp-root*)
    (let [f (io/file *tmp-root* "memory" "memory.md")]
      (is (.exists f) "memory/memory.md should exist")
      (is (pos? (.length f)) "memory/memory.md should not be empty"))))

(deftest bootstrap-creates-config-template
  (testing "config.edn is created at the root and the real loader can read it"
    (fs/bootstrap! *tmp-root*)
    (let [f (io/file *tmp-root* "config.edn")]
      (is (.exists f) "config.edn should exist")
      ;; Asserted through pa.config's own loader rather than edn/read-string:
      ;; the template may carry aero tags, and what matters is that the thing
      ;; reading it at startup succeeds.
      (is (map? (#'pa.config/load-settings (str f) {}))
          "template must stay readable by pa.config at startup"))))

(deftest bootstrap-creates-no-event-log
  (testing "events/ is created empty — sessions make their own directories, and
            nothing creates or expects a top-level events.edn"
    (fs/bootstrap! *tmp-root*)
    (let [events-dir (io/file *tmp-root* "events")]
      (is (.isDirectory events-dir))
      (is (empty? (seq (.listFiles events-dir)))))))

(deftest bootstrap-is-idempotent
  (testing "running bootstrap twice does not overwrite existing files"
    (fs/bootstrap! *tmp-root*)
    (let [identity (io/file *tmp-root* "identity" "identity.md")
          tools    (io/file *tmp-root* "system" "tools.md")]
      (spit identity "custom content")
      (spit tools "custom allowlist")
      (fs/bootstrap! *tmp-root*)
      (is (= "custom content" (slurp identity)))
      (is (= "custom allowlist" (slurp tools)) "an edited tools.md is preserved"))))

(deftest a-file-is-replaced-in-one-step
  (let [dir  (.toFile (java.nio.file.Files/createTempDirectory
                       "pa-replace-" (make-array java.nio.file.attribute.FileAttribute 0)))
        file (io/file dir "a.md")
        link (io/file dir "link.md")
        permissions #(java.nio.file.attribute.PosixFilePermissions/toString
                      (java.nio.file.Files/getPosixFilePermissions
                       (.toPath %) (make-array java.nio.file.LinkOption 0)))]
    (try
      (fs/replace-file! file "one é")
      (is (= "one é" (slurp file)))
      (java.nio.file.Files/setPosixFilePermissions
       (.toPath file) (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))
      (java.nio.file.Files/createSymbolicLink
       (.toPath link) (.toPath file) (make-array java.nio.file.attribute.FileAttribute 0))
      (fs/replace-file! link "two")
      (is (= "two" (slurp file)) "a link is followed")
      (is (java.nio.file.Files/isSymbolicLink (.toPath link)) "and stays one")
      (is (= "rw-------" (permissions file)) "what was private stays private")
      (is (= #{"a.md" "link.md"} (set (.list dir))) "nothing is left behind")
      (finally (run! io/delete-file (reverse (file-seq dir)))))))
