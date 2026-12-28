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
  (:import [java.nio.file CopyOption Files StandardCopyOption]
           [java.time Instant LocalDateTime ZoneId]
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
  "The directory-name form of an instant: 2026-09-04T14-32. Accepts an Instant
  or a java.util.Date, because :session/created-at is an Instant in a live
  session value and comes back from the sidecar as a Date — the same #inst
  asymmetry event timestamps have."
  [instant]
  (.format stamp-formatter (if (instance? java.util.Date instant)
                             (.toInstant ^java.util.Date instant)
                             ^Instant instant)))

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
  [instant]
  (str provisional-prefix (timestamp instant)))

(defn started-at
  "The instant a directory name's timestamp stands for, to the minute, or nil if
  it has none. The fallback for a session whose sidecar is lost: the name still
  says when it began."
  [dir-name]
  (when-let [stamp (re-find (re-pattern stamp-pattern) dir-name)]
    (try
      (-> (LocalDateTime/parse stamp stamp-formatter)
          (.atZone (ZoneId/systemDefault))
          .toInstant)
      (catch java.time.DateTimeException _ nil))))

(defn saved-dir-name
  "The saved name for a session started at instant and named slug. The timestamp
  leads so a listing sorts chronologically; the slug follows so it is greppable."
  [instant slug]
  (str (timestamp instant) "-" slug))

;; Two sessions can start in the same minute, and two can be about the same
;; thing in the same minute, so both shapes need a disambiguating suffix. It
;; keeps whichever shape it was appended to — `.live-…-2` is still provisional,
;; `…-slug-2` is still saved — which is what lets collision handling stay
;; indifferent to which kind of name it is resolving.
(def ^:private max-collision-attempts 100)

(defn candidate-names
  "base, base-2, base-3, … — the names a colliding session tries in order."
  [base]
  (cons base (map #(str base "-" %) (range 2 (+ 2 max-collision-attempts)))))

(defn unique-dir
  "The first name under root not already taken. Advisory only: it answers what
  a name would be, and races with anything else creating directories. Use
  claim-dir! or rename-dir! when the answer has to hold."
  ^java.io.File [root base]
  (first (remove #(.exists ^java.io.File %)
                 (map #(io/file root %) (candidate-names base)))))

(defn claim-dir!
  "Create the first free directory under root named base, base-2, base-3, … and
  return it. Decided by mkdir's own failure rather than by a prior existence
  check, so two processes racing for one name cannot both believe they won it."
  ^java.io.File [root base]
  (.mkdirs (io/file (str root)))
  ;; `some`, not `first`+`filter`: mkdir is a side effect, and filter over a
  ;; chunked seq would run it 32 times before anyone looked at the first result.
  (or (some (fn [name]
              (let [f (io/file root name)]
                (when (.mkdir f) f)))
            (candidate-names base))
      (throw (ex-info "could not claim a session directory"
                      {:root root :base base :attempts max-collision-attempts}))))

(defn rename-dir!
  "Move dir to the first free name under its own parent named base, base-2, … and
  return the new directory. Files/move without REPLACE_EXISTING fails rather
  than clobbering, which is what makes retrying on collision safe rather than
  merely likely to work. Returns nil if every candidate was taken."
  ^java.io.File [^java.io.File dir base]
  (let [root (.getParentFile dir)]
    (some (fn [name]
            (let [target (io/file root name)]
              (try
                (.toFile (java.nio.file.Files/move (.toPath dir) (.toPath target)
                                                   (make-array java.nio.file.CopyOption 0)))
                (catch java.nio.file.FileAlreadyExistsException _ nil))))
          (candidate-names base))))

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
  fill in is nil until the session is saved. :session/extracted-turns is how much
  of the conversation has been through memory extraction, so ending a session
  twice, or resuming it, never extracts the same turns again."
  [id ^Instant created-at]
  {:session/id              id
   :session/title           nil
   :session/slug            nil
   :session/created-at      created-at
   :session/ended-at        nil
   :session/message-count   0
   :session/extracted-turns 0
   :session/tags            []
   :session/summary         nil})

(defn write-metadata!
  "Write the sidecar for the session directory dir. It is replaced in one step, so
  that neither a reader nor a crash can come upon half of it."
  [dir metadata]
  (let [file (io/file (sidecar-path dir))
        tmp  (io/file (str file ".tmp"))]
    (spit tmp (str (pr-str (dissoc metadata :session/dir)) "\n"))
    (Files/move (.toPath tmp) (.toPath file)
                (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))))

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
        dir      (claim-dir! root (provisional-dir-name now))
        metadata (new-metadata (random-uuid) now)]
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
  When the sidecar is missing or unreadable it is rebuilt with a fresh id and
  the start time the directory name carries, so a directory is always loadable
  and always has what save! needs to name it."
  [dir]
  (assoc (or (read-metadata dir)
             (new-metadata (random-uuid) (started-at (.getName (io/file (str dir))))))
         :session/dir (str dir)))

(defn last-modified
  "When the session in dir was last written to, in epoch milliseconds. Falls
  back to the directory itself when events.edn is not there yet, so a session
  another process is halfway through creating does not look ancient."
  [dir]
  (let [events (io/file (events-path dir))]
    (.lastModified (if (.exists events) events (io/file (str dir))))))

;; ---------------------------------------------------------------------------
;; Saving
;;
;; Saving a session *is* renaming its directory — there is no state to flip.
;; That is what makes it idempotent for free: a session whose directory is
;; already a saved name has nothing left to rename, so `/save` followed by quit
;; updates the sidecar twice and moves the directory once.
;; ---------------------------------------------------------------------------

(defn save!
  "Apply metadata updates to a session and, if it is still provisional, rename
  its directory to `<timestamp>-<slug>`. Returns the updated session value.

  The sidecar is written before the move so a crash between the two leaves a
  named sidecar in a provisional directory — recovery renames it and loses
  nothing. A rename that cannot find a free name leaves the session provisional
  and durable rather than failing: naming degrades, durability does not."
  [session updates]
  (let [merged (merge session updates)]
    (write-metadata! (:session/dir session) merged)
    (if-not (provisional? session)
      merged
      (let [slug   (or (:session/slug merged) "session")
            target (rename-dir! (io/file (:session/dir session))
                                (saved-dir-name (:session/created-at merged) slug))]
        (if target
          (assoc merged :session/dir (str target))
          merged)))))

(defn rename!
  "Give an already saved session a new title and slug, keeping the timestamp its
  directory name starts with. Returns the updated session value. Only ever a
  person's decision: nothing automatic renames a saved session, which is what
  lets save! run any number of times.

  A slug it already has moves nothing, so repeating a name does not collide with
  itself and gain a suffix."
  [session title slug]
  (let [current (dir-name session)
        base    (str (re-find (re-pattern stamp-pattern) current) "-" slug)
        renamed (assoc session :session/title title :session/slug slug)
        target  (when-not (= base current)
                  (rename-dir! (io/file (:session/dir session)) base))
        renamed (cond-> renamed target (assoc :session/dir (str target)))]
    (write-metadata! (:session/dir renamed) renamed)
    renamed))
