(ns user
  (:require [integrant.repl :as ig-repl]
            [integrant.repl.state :as ig-state]
            [pa.app-tui :as app]))

(ig-repl/set-prep! app/system-config)

(def ^:export start  ig-repl/go)
(def ^:export stop   ig-repl/halt)
(def ^:export reset  ig-repl/reset)
(defn ^:export system [] ig-state/system)