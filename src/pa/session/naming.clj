(ns pa.session.naming
  "Deriving a session's name from its own content.

  Search across sessions is the whole point of splitting them up, so the name
  has to carry meaning: `2026-09-04T14-32-sqlite-wal-and-write-locks` is
  findable with `ls` and `grep`, and a UUID is not.

  Naming is a small LLM call of its own rather than a field folded into the
  extraction pass. The roadmap proposed folding it in, but that collides with
  `/save` being a checkpoint: a mid-session `/save` would then run extraction
  and write memories from a conversation that is not over, and the double-run
  guard would have to track which turns had already been extracted rather than
  merely whether extraction had run. One extra small call per session buys a
  `/save` that renames and nothing else. See the phase spec's design decision 1.

  Everything here is pure. The call itself is the `:session/name` effect."
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.text Normalizer Normalizer$Form]))

;; ---------------------------------------------------------------------------
;; Naming prompt
;; ---------------------------------------------------------------------------

(def ^:private system-prompt
  "You name a conversation so it can be found again months later.

Return a JSON object with exactly two fields:
  \"title\" — a one-line human title, sentence case, at most 60 characters.
  \"slug\"  — a short kebab-case slug of two to five words. Lowercase ASCII
              letters, digits and hyphens only; transliterate anything else.
              It becomes a directory name.

Name what the conversation was about, specifically enough to tell it apart from
a similar one: \"sqlite-wal-and-write-locks\", not \"database-discussion\".

Respond only with the JSON object — no markdown fences, no explanation.")

(defn- conversation-turn? [{:keys [role content]}]
  (and (#{:user :assistant} role) (seq content)))

(defn- format-turns [conversation]
  (->> conversation
       (keep (fn [{:keys [role content] :as turn}]
               (when (conversation-turn? turn)
                 (str (str/capitalize (name role)) ": " content))))
       (str/join "\n\n")))

(defn naming-messages
  "Build the messages vector for the naming LLM call."
  [conversation]
  [{:role :system :content system-prompt}
   {:role :user   :content (format-turns conversation)}])

;; A single user message with no reply is not worth an LLM call — the
;; deterministic fallback names it just as well, and skipping the call is one
;; less thing to fail on the quit path.
(def ^:private min-turns-to-name 2)

(defn nameable?
  "Is there enough conversation here to be worth asking the model to name it?"
  [conversation]
  (>= (count (filter conversation-turn? conversation)) min-turns-to-name))

;; ---------------------------------------------------------------------------
;; Slug sanitation
;;
;; The slug becomes a directory name, so it is reduced to lowercase ASCII
;; letters, digits and hyphens. Latin diacritics are folded first (é → e) so an
;; accented title survives; a script that does not fold to ASCII at all does not
;; survive, and the caller falls back. In practice the model transliterates,
;; because the prompt asks it to.
;;
;; A slug can never start with a dot: that is the provisional prefix, and a
;; saved session wearing one would look unsaved to every listing.
;; ---------------------------------------------------------------------------

(def slug-max-length 60)
(def title-max-length 80)

;; The name a session gets when nothing usable can be derived from its content.
;; The timestamp still leads, so it remains sortable and distinct.
(def default-slug "session")

(defn- fold-diacritics [s]
  (-> (Normalizer/normalize s Normalizer$Form/NFD)
      (str/replace #"\p{InCombiningDiacriticalMarks}+" "")))

(defn- truncate [s n]
  (if (> (count s) n) (subs s 0 n) s))

(defn sanitize-slug
  "A slug safe to use as a directory name, or nil if nothing usable is left."
  [s]
  (some-> s
          not-empty
          fold-diacritics
          str/lower-case
          (str/replace #"[^a-z0-9]+" "-")
          (truncate slug-max-length)
          (str/replace #"^-+|-+$" "")
          not-empty))

(defn- clean-title [s]
  (some-> s str/trim not-empty (str/replace #"\s+" " ") (truncate title-max-length) str/trim))

;; ---------------------------------------------------------------------------
;; Response parsing
;; ---------------------------------------------------------------------------

(defn- strip-code-fence [s]
  (-> s
      str/trim
      (str/replace #"(?s)^```[a-z]*\n?" "")
      (str/replace #"\n?```$" "")
      str/trim))

(defn parse-response
  "Parse the naming call's JSON response into {:title ... :slug ...}, or nil if
  it produced nothing usable. nil is the signal to fall back — a malformed
  response must never leave a session unsaved."
  [content]
  (try
    (let [{:keys [title slug]} (json/read-str (strip-code-fence content) :key-fn keyword)]
      (when-let [slug (sanitize-slug slug)]
        {:title (or (clean-title title) (str/replace slug "-" " "))
         :slug  slug}))
    (catch Exception _ nil)))

;; ---------------------------------------------------------------------------
;; Deterministic fallback
;;
;; A session must always end up saved. Naming failure degrades the name, never
;; the durability — so every path out of here yields a usable slug.
;; ---------------------------------------------------------------------------

(def ^:private fallback-word-count 6)

(defn- first-user-text [conversation]
  (some (fn [{:keys [role content]}]
          (when (and (= :user role) (seq content)) content))
        conversation))

(defn fallback-name
  "A name derived from the opening user message, for when the LLM is
  unavailable, errors, or returns nothing usable."
  [conversation]
  (let [text (first-user-text conversation)]
    {:title (or (clean-title text) "Untitled session")
     :slug  (or (some-> text
                        (str/split #"\s+")
                        (->> (take fallback-word-count) (str/join " "))
                        sanitize-slug)
                default-slug)}))

(defn name-for
  "The name to save a conversation under: the model's, when it produced a usable
  one, and the deterministic fallback otherwise. Never nil."
  [conversation content]
  (or (some-> content parse-response)
      (fallback-name conversation)))
