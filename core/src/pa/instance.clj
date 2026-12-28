(ns pa.instance
  "One core per PA_HOME: two would write to each other's session logs, and one
  starting would take the other's open session for a crashed one.

  A core holds a lock on <PA_HOME>/daemon.edn for as long as it runs. The operating
  system drops the lock with the process, however it ends, so the file being there
  says nothing: it is left behind, emptied, and only the lock counts.

  The file also says how to reach the core:

    {:pid :started-at :protocol-version}   always
    {:port :secret}                        when it accepts connections

  It holds the secret, so only its owner can read it. It is rewritten in place,
  since replacing it would leave the lock on a deleted file; a reader that finds
  half of it should try again.

  Reading it inside the process that holds the lock would drop the lock. POSIX
  releases a process's locks on a file when it closes any handle to that file."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [integrant.core :as ig]
            [pa.protocol :as protocol]
            [pa.storage.fs :as fs])
  (:import [java.io File RandomAccessFile]
           [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.file Files]
           [java.nio.file.attribute PosixFilePermissions]
           [java.util Date]))

;; Paths locked by this process, for the reason above: a second attempt from here
;; must not open the file.
(defonce ^:private held (atom #{}))

(defn- claim! [path]
  (let [[before _] (swap-vals! held conj path)]
    (not (contains? before path))))

(defn- read-holder [file]
  (try (edn/read-string (slurp file))
       (catch Exception _ nil)))

(defn- refuse [root pid]
  (throw (ex-info (str "The assistant is already running"
                       (when pid (str " (process " pid ")"))
                       " with its files in " root
                       ". Stop it first, or set PA_HOME to another directory.")
                  {:pa/startup-error :instance/held :pid pid})))

(defn- write! [^FileChannel channel info]
  (let [bytes (ByteBuffer/wrap (.getBytes (if info (prn-str info) "") "UTF-8"))]
    (.truncate channel 0)
    (.position channel 0)
    (while (.hasRemaining bytes)
      (.write channel bytes))))

(defmethod ig/init-key :pa/instance [_ {:keys [root]}]
  (let [root       (io/file (or root (fs/pa-home)))
        ^File file (io/file root "daemon.edn")
        path       (.getCanonicalPath file)
        pid        (.pid (java.lang.ProcessHandle/current))]
    (.mkdirs root)
    (when-not (claim! path)
      (refuse root pid))
    (try
      (let [handle  (RandomAccessFile. file "rw")
            channel (.getChannel handle)]
        (when-not (.tryLock channel)
          (let [holder (read-holder file)]
            (.close handle)
            (refuse root (:pid holder))))
        (Files/setPosixFilePermissions (.toPath file) (PosixFilePermissions/fromString "rw-------"))
        (let [info {:pid pid :started-at (Date.) :protocol-version protocol/version}]
          (write! channel info)
          {:path     path
           :channel  channel
           ;; Adds to what the file says, once there is a port to connect to.
           :publish! #(write! channel (merge info %))}))
      (catch Throwable t
        (swap! held disj path)
        (throw t)))))

(defmethod ig/halt-key! :pa/instance [_ {:keys [path ^FileChannel channel]}]
  (write! channel nil)
  (.close channel)
  (swap! held disj path))
