(ns pa.session.handlers
  "Event handlers for the session lifecycle. Naming and saving only, for now —
  the commands that trigger them arrive with `/save`, `/load` and `/new`.

  None of these emits :event/store. A session's name is a fact about the
  session, not a turn in the conversation it holds, and replaying a log must
  not rename the directory it was replayed from."
  (:require [pa.runtime.registry :as registry]))

;; The name has been decided (by the model, by the fallback, or by the user);
;; turning it into a directory is the effect's job.
(registry/reg-handler :session/named
                      (fn [{:keys [event]}]
                        {:session/save {:title    (:title event)
                                        :slug     (:slug event)
                                        :ended-at (:ended-at event)
                                        :done     (:done event)}
                         :trace        {:event/type :session/named
                                        :session/slug (:slug event)}}))
