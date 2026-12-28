(ns pa.storage.notifications
  "Reminders that have come due and that nobody has dismissed yet, one EDN file each
  under <PA_HOME>/notifications/, so that they outlive the process that fired them."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [pa.storage.fs :as fs]
            [taoensso.timbre :as log]))

(defn- dir [root] (io/file root "notifications"))

(defn- file [root id]
  (io/file (dir root) (str (str/replace id "/" "_") ".edn")))

(defn write! [root {:keys [id] :as notification}]
  (fs/replace-file! (file root id) (str (pr-str notification) "\n")))

(defn delete! [root id]
  (.delete ^java.io.File (file root id)))

(defn- read-notification [^java.io.File f]
  (let [notification (try (edn/read-string (slurp f)) (catch Exception _ nil))]
    (if (and (map? notification) (string? (:id notification)))
      notification
      (log/warn "skipping a saved notification that cannot be read" {:path (str f)}))))

(defn load-all
  "The saved notifications, the one due first first. A file that cannot be read is
  left where it is."
  [root]
  (->> (.listFiles (dir root))
       (filter #(str/ends-with? (.getName ^java.io.File %) ".edn"))
       (keep read-notification)
       (sort-by #(or (:due-at %) 0))
       vec))
