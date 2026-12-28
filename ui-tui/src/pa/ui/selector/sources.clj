(ns pa.ui.selector.sources
  "The things the input overlay can offer: slash commands, saved sessions for
  /load, and @-mentioned MCP resources. Each is built as a `pa.ui.selector.state`
  source, so the same state machine drives them all and they cannot drift in
  behaviour.

  Building a source is cheap and done per keystroke."
  (:require [pa.state.queries :as queries]
            [pa.ui.selector.state :as selector]))

(defn command-source
  "Slash commands, filtered by name prefix and anchored to the start of the
  buffer — a command is the whole line, not a word inside one."
  [commands]
  {:trigger   "/"
   :anchored? true
   :match     :prefix
   :rows      (mapv (fn [spec]
                      {:label (str "/" (:command spec))
                       :hint  (:hint spec)
                       :help  (:description spec)
                       :value spec
                       :kind  :command})
                    commands)})

(defn mention-source
  "Connected servers' resources, keyed `@server:uri`. Unanchored, because a
  mention belongs inside a sentence, and substring-matched, because the label
  begins with a server name nobody types first — `@arch` should find
  `@everything:demo://…/architecture.md`."
  [resources]
  {:trigger   "@"
   :anchored? false
   :match     :substring
   :rows      (mapv (fn [row]
                      {:label (str "@" (:label row))
                       :hint  (:mime-type row)
                       :help  (:description row)
                       :value row
                       :kind  :resource})
                    resources)})

(defn session-source
  "Saved sessions, offered as /load's argument. Substring-matched, because every
  name begins with a timestamp nobody types first."
  [sessions]
  {:trigger   "/load "
   :anchored? true
   :match     :substring
   :rows      (mapv (fn [s]
                      (let [session-name (:session/name s)]
                        {:label  session-name
                         :hint   (str (:session/message-count s) " msgs")
                         :help   (:session/title s)
                         :insert (str "/load " session-name)
                         :value  s
                         :kind   :session}))
                    sessions)})

(defn active
  "The source the buffer is currently invoking, or nil. At most one can be in
  phase: a command owns the whole line, a session is what follows /load, and a
  mention is a word inside a line."
  [{:keys [input commands resources db]}]
  (let [sessions   (queries/saved-sessions db)
        candidates (cond-> [(command-source commands)]
                     (seq sessions)  (conj (session-source sessions))
                     (seq resources) (conj (mention-source resources)))]
    (first (filter #(selector/token % input) candidates))))
