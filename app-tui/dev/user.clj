(ns user
  (:require [integrant.repl :as ig-repl]
            [integrant.repl.state :as ig-state]
            [pa.app-tui :as app]
            [pa.state.db :as db]))

(ig-repl/set-prep! (fn []
                     ;; As a new process would find it. The atom outlives a stopped
                     ;; system, conversation and all.
                     (reset! db/db db/initial-db)
                     (app/system-config)))

(def ^:export start  ig-repl/go)
(def ^:export stop   ig-repl/halt)
(def ^:export reset  ig-repl/reset)
(defn ^:export system [] ig-state/system)
