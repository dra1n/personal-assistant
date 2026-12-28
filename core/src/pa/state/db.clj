(ns pa.state.db
  (:require [pa.state.transitions :as tr]))

;; ---------------------------------------------------------------------------
;; Runtime state atom
;;
;; This is the single source of truth for operational runtime state.
;; It is intentionally small — this is not long-term memory.
;;
;; MUTATION RULE: two permitted mutation sites only —
;;   1. pa.runtime.executor/execute-effect :db  — applies handler state transitions
;;   2. pa.runtime.dispatcher/process-event!    — appends to :events/recent before handler runs
;; All other code reads via current-db. No swap!/reset! elsewhere.
;; ---------------------------------------------------------------------------

(def initial-db
  {;; Counts the changes made through the :db effect, so a client can tell which
   ;; of two snapshots is newer. Starts over when the process does.
   :db/rev            0
   :conversation      []
   ;; Between a user message and the final assistant response. Switching sessions
   ;; is refused meanwhile, so a late reply cannot land in the wrong log.
   :turn/in-flight?   false
   ;; The session events are being stored in, as {:id :title :path :provisional?},
   ;; or nil before the first message. A projection of :storage/events' active
   ;; session, which stays the authority on where events go.
   :session/current   nil
   :sessions/saved    []
   ;; Sessions switched away from whose memories and name are still being
   ;; produced, and the exits waiting for them.
   :sessions/closing  #{}
   :app/exits-waiting []
   :app/stopping?     false
   ;; Ids of the connected clients, and, since the last of them left,
   ;; {:id … :close? …}. :close? once the session is not to outlast a reply still
   ;; being written. Both stay empty in a process whose UI is not a client.
   :clients/connected #{}
   :clients/absence   nil
   :tasks             {}
   :tasks/scheduled   []
   :memories          []
   :tool/results      []
   :events/recent     []
   :ui                {}
   :history/entries   []
   ;; Reminders that came due, and notices. Facts about the world, not about one
   ;; screen: dismissing one anywhere dismisses it everywhere.
   :notifications/pending []
   :identity          {}
   ;; In-session command/runtime settings. Changed only via the set-setting /
   ;; merge-settings transitions through the :db effect; read via queries/setting.
   ;; These are the code defaults; a :settings map in <PA_HOME>/config.edn is
   ;; merged over them at startup (config wins) via the :system/settings-loaded
   ;; event. :markdown defaults on — assistant replies render as styled markdown
   ;; unless the user sets {:settings {:markdown false}}.
   :settings          {:markdown true}})

(def db (atom initial-db))

(defn current-db
  "Return a snapshot of the current runtime state. Used by the coeffect injector."
  []
  @db)

;; ---------------------------------------------------------------------------
;; Trace log: the most recent entries written by the :trace effect and the
;; tracing interceptors. Every event writes two or three.
;; ---------------------------------------------------------------------------

(def trace-limit 1000)

(def trace-log (atom []))

(defn trace! [entry]
  (swap! trace-log tr/append-capped trace-limit entry))
