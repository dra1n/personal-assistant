(ns pa.storage.session
  "A session is a directory under `<PA_HOME>/events/` holding its own
  `events.edn` and a `session.edn` metadata sidecar. This namespace owns that
  layout: the two directory shapes, the sidecar, and the listing that tells one
  shape from the other.

  Two shapes exist, and the directory name is the only discriminator:

      .live-2026-09-04T14-32                       provisional — still open
      2026-09-04T14-32-sqlite-wal-and-write-locks  saved — named from content

  The leading dot keeps unsaved work out of ordinary listings and globs, and
  makes the shapes impossible to confuse: a saved name can never begin with one
  because slug sanitation forbids it. Keeping the state in the name rather than
  in a field means crash recovery is a listing, not a bookkeeping problem —
  there is no status field that can disagree with the directory it sits in.

  The sidecar exists so listing and searching sessions never has to open a
  multi-megabyte `events.edn`: `/sessions` and `/load`'s picker read N small
  files, not N large ones."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import [java.time Instant ZoneId]
           [java.time.format DateTimeFormatter]))

;; java.time.Instant has no default EDN print method — same fix as storage.events.
(defmethod print-method java.time.Instant [^java.time.Instant instant ^java.io.Writer w]
  (.write w "#inst \"")
  (.write w (.toString instant))
  (.write w "\""))

;; ---------------------------------------------------------------------------
;; Directory names
;;
;; Local time, because the name exists to be found by a human running ls in a
;; local-first tool on one machine; minute resolution, because that is enough to
;; sort a personal assistant's sessions and short enough to stay readable.
;; ---------------------------------------------------------------------------

(def provisional-prefix ".live-")

(def ^:private stamp-formatter
  (.withZone (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH-mm")
             (ZoneId/systemDefault)))

(def ^:private stamp-pattern "\\d{4}-\\d{2}-\\d{2}T\\d{2}-\\d{2}")

;; Both shapes carry an optional -N disambiguating suffix (see unique-dir), so
;; the patterns have to admit one. A provisional name is a timestamp and nothing
;; else; a saved name is a timestamp followed by a slug, which can never be
;; empty and can never start with a dot.
(def ^:private provisional-re (re-pattern (str "\\Q" provisional-prefix "\\E" stamp-pattern "(?:-\\d+)?")))
(def ^:private saved-re       (re-pattern (str stamp-pattern "-.+")))

(defn timestamp
  "The directory-name form of an instant: 2026-09-04T14-32."
  [^Instant instant]
  (.format stamp-formatter instant))

(defn provisional-name?
  "Is this directory name a session that was never saved?"
  [dir-name]
  (boolean (re-matches provisional-re dir-name)))

(defn saved-name?
  "Is this directory name a saved, content-named session?"
  [dir-name]
  (boolean (re-matches saved-re dir-name)))

(defn provisional-dir-name
  "The provisional name for a session started at instant."
  [^Instant instant]
  (str provisional-prefix (timestamp instant)))

(defn unique-dir
  "The first name under root not already taken: base, then base-2, base-3, …
  Two sessions can start in the same minute, and two can be about the same thing
  in the same minute, so both shapes need this. The suffix keeps whichever shape
  it was appended to — `.live-…-2` is still provisional, `…-slug-2` still saved."
  ^java.io.File [root base]
  (loop [n 1]
    (let [f (io/file root (if (= 1 n) base (str base "-" n)))]
      (if (.exists f)
        (recur (inc n))
        f))))

;; ---------------------------------------------------------------------------
;; Paths & session values
;;
;; A session value is its sidecar metadata plus the directory it lives in.
;; Whether it is provisional is derived from the directory name rather than
;; stored, so the two can never disagree.
;; ---------------------------------------------------------------------------

(defn events-path [dir]
  (str (io/file (str dir) "events.edn")))

(defn sidecar-path [dir]
  (str (io/file (str dir) "session.edn")))

(defn dir-name [session]
  (.getName (io/file (str (:session/dir session)))))

(defn provisional? [session]
  (provisional-name? (dir-name session)))

;; ---------------------------------------------------------------------------
;; session.edn
;; ---------------------------------------------------------------------------

(defn new-metadata
  "The sidecar a freshly created session starts with. Everything a name would
  fill in is nil until the session is saved."
  [id ^Instant created-at]
  {:session/id            id
   :session/title         nil
   :session/slug          nil
   :session/created-at    created-at
   :session/ended-at      nil
   :session/message-count 0
   :session/tags          []
   :session/summary       nil})

(defn write-metadata!
  "Write the sidecar for the session directory dir."
  [dir metadata]
  (spit (sidecar-path dir) (str (pr-str (dissoc metadata :session/dir)) "\n")))

(defn read-metadata
  "Parse the sidecar in dir, or nil if it is missing or unreadable. A session
  whose sidecar cannot be read is still a session — its events.edn is the
  durable part — so callers list and recover it rather than skipping it."
  [dir]
  (let [f (io/file (sidecar-path dir))]
    (when (.exists f)
      (try
        (edn/read-string (slurp f))
        (catch Exception _ nil)))))

;; ---------------------------------------------------------------------------
;; Message count
;;
;; What a human means by "3 messages": the turns, not the machinery inside them.
;; A tool call and its result are part of a turn, so neither is counted.
;;
;; The count is kept live in the session value and written to the sidecar when
;; the session is saved, rather than rewriting a file on every append. A session
;; that crashes therefore has a stale count on disk, which is exactly what
;; recovery recomputes from events.edn.
;; ---------------------------------------------------------------------------

(def ^:private counted-event-types
  #{:user/message :assistant/response})

(defn counts-as-message? [event]
  (contains? counted-event-types (:event/type event)))

;; ---------------------------------------------------------------------------
;; Creating & listing
;; ---------------------------------------------------------------------------

(defn create!
  "Create a provisional session under root and return its session value. Writes
  both files up front so a session is complete on disk from the moment it
  exists — a crash one event in still leaves something recovery can name."
  [root]
  (let [now      (Instant/now)
        dir      (unique-dir root (provisional-dir-name now))
        metadata (new-metadata (random-uuid) now)]
    (.mkdirs dir)
    (spit (events-path dir) "")
    (write-metadata! dir metadata)
    (assoc metadata :session/dir (str dir))))

(defn- dirs-matching [root pred]
  (->> (.listFiles (io/file (str root)))
       (filter #(.isDirectory ^java.io.File %))
       (filter #(pred (.getName ^java.io.File %)))
       (sort-by #(.getName ^java.io.File %))
       (mapv #(str %))))

(defn saved-dirs
  "Saved session directories under root, oldest first — names sort
  chronologically because the timestamp leads."
  [root]
  (dirs-matching root saved-name?))

(defn provisional-dirs
  "Provisional session directories under root, oldest first. Each one is a
  session that was never closed."
  [root]
  (dirs-matching root provisional-name?))

(defn load-session
  "The session value for an existing directory: its sidecar plus the directory.
  Falls back to a bare value when the sidecar is missing, so a directory is
  always loadable."
  [dir]
  (assoc (or (read-metadata dir)
             (new-metadata nil nil))
         :session/dir (str dir)))
