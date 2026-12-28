(ns pa.state.projection
  "The part of runtime state that clients are given.

  Every state change is sent to every client, so what no client draws is left out.
  This lists the keys that are sent, not the ones that are not: a key added to the
  db stays private until someone adds it here. Some must stay private, because
  :app/exits-waiting holds promises, which cannot be encoded.

  Clients read the result through pa.state.queries, so it keeps the db's shape."
  (:require [clojure.walk :as walk]
            [pa.storage.session :as session]))

(def ^:private client-keys
  [:db/rev
   :conversation
   :turn/in-flight?
   :session/current
   :sessions/saved
   :notifications/pending
   :history/entries
   :settings])

;; Enough for a few lines on a wide screen. The model and the session's log have
;; the full text.
(def ^:private tool-content-limit 1000)
(def ^:private argument-limit 500)

(defn- shorten-tool-output
  "Cut a tool result to a preview, with :content/omitted as the number of
  characters left out."
  [{:keys [content] :as turn}]
  (let [omitted (- (count content) tool-content-limit)]
    (if (and (string? content) (pos? omitted))
      (assoc turn
             :content         (subs content 0 tool-content-limit)
             :content/omitted omitted)
      turn)))

(defn- shorten-argument [x]
  (if (and (string? x) (> (count x) argument-limit))
    (str (subs x 0 argument-limit) "…")
    x))

(defn- project-turn [turn]
  (cond-> turn
    (= :tool (:role turn)) shorten-tool-output
    (:tool-calls turn)     (update :tool-calls
                                   (partial mapv #(update % :arguments (partial walk/postwalk shorten-argument))))
    (:attachments turn)    (update :attachments
                                   (partial mapv #(select-keys % [:name :uri :mime-type :error])))))

(defn- project-identity
  "The names and the message of the day. The rest of these files is for the model."
  [{:keys [identity user]}]
  {:identity {:front-matter (select-keys (:front-matter identity) [:name])}
   :user     {:front-matter (select-keys (:front-matter user) [:name :motd])}})

(defn- project-saved-session [s]
  (-> (select-keys s [:session/id :session/title :session/created-at :session/message-count])
      ;; What /load takes.
      (assoc :session/name (session/dir-name s))))

(defn project-for-client [db]
  (-> (select-keys db client-keys)
      (update :conversation (partial mapv project-turn))
      (update :sessions/saved (partial mapv project-saved-session))
      (update :session/current #(some-> % (select-keys [:id :title :provisional?])))
      (assoc :identity (project-identity (:identity db)))))
