(ns pa.ui.subscribe
  "Brings what the core broadcasts into the charm event loop. Each command parks on
  one of the subscription's channels and emits a message when something arrives;
  update-model schedules it again each time. A closed channel ends it."
  (:require [charm.program :as charm]
            [clojure.core.async :as async]))

(defn watch-db-cmd
  "Emits {:type :runtime/db-updated :db <snapshot>}."
  [db-ch]
  (charm/cmd
    (fn []
      (when-let [snapshot (async/<!! db-ch)]
        {:type :runtime/db-updated :db snapshot}))))

(defn watch-log-cmd
  "Emits {:type :log/appended :entry {:level kw :msg str :instant inst}}."
  [log-ch]
  (charm/cmd
    (fn []
      (when-let [entry (async/<!! log-ch)]
        {:type :log/appended :entry entry}))))

(defn watch-delta-cmd
  "Emits {:type :llm/delta :delta <text fragment>}."
  [delta-ch]
  (charm/cmd
    (fn []
      (when-let [delta (async/<!! delta-ch)]
        {:type :llm/delta :delta delta}))))

(defn watch-link-cmd
  "Emits what pa.ui.core reports about the connection, as it is:
  {:type :connection/lost}, {:type :connection/restored :hello <value>} or
  {:type :connection/refused :message <text>}."
  [link-ch]
  (charm/cmd (fn [] (async/<!! link-ch))))
