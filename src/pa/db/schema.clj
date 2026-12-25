(ns pa.db.schema
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(defn- columns [ds table]
  (into #{} (map :name)
        (jdbc/execute! ds [(str "PRAGMA table_info(" table ")")]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn- add-session-id!
  "Add memories.session_id to an index created before sessions existed. Existing
  rows keep NULL: nothing recorded where they came from."
  [ds]
  (when-not (contains? (columns ds "memories") "session_id")
    (jdbc/execute! ds ["ALTER TABLE memories ADD COLUMN session_id TEXT"])))

(defn init!
  "Create the memories and memories_fts tables if they do not already exist, and
  bring an older memories table up to date."
  [ds]
  (jdbc/execute! ds ["PRAGMA journal_mode=WAL"])
  (jdbc/execute! ds
    ["CREATE TABLE IF NOT EXISTS memories (
        id         TEXT PRIMARY KEY,
        path       TEXT NOT NULL,
        type       TEXT NOT NULL,
        title      TEXT NOT NULL,
        summary    TEXT NOT NULL,
        tags       TEXT NOT NULL DEFAULT '[]',
        created_at INTEGER NOT NULL,
        session_id TEXT
      )"])
  (add-session-id! ds)
  (jdbc/execute! ds
    ["CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts
      USING fts5(id UNINDEXED, title, summary, tags)"]))
