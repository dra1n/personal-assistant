(ns pa.session.handlers
  "Event handlers for the session lifecycle: naming, saving, and recovering a
  session that was never closed. The commands that name and save the active
  session arrive with `/save`, `/load` and `/new`.

  None of these emits :event/store. A session's name is a fact about the
  session, not a turn in the conversation it holds, and replaying a log must
  not rename the directory it was replayed from."
  (:require [pa.runtime.registry :as registry]))

;; A session left provisional by a process that never closed it, found at startup
;; by pa.session.recovery. It enters the ordinary naming path here; :session is
;; what tells that path it is not saving the active one.
(registry/reg-handler :session/orphaned
                      (fn [{:keys [event]}]
                        {:session/name (select-keys event [:session :turns :ended-at :done])
                         :trace        {:event/type  :session/orphaned
                                        :session/dir (get-in event [:session :session/dir])}}))

;; The name has been decided (by the model, by the fallback, or by the user);
;; turning it into a directory is the effect's job.
(registry/reg-handler :session/named
                      (fn [{:keys [event]}]
                        {:session/save {:session  (:session event)
                                        :title    (:title event)
                                        :slug     (:slug event)
                                        :ended-at (:ended-at event)
                                        :done     (:done event)}
                         :trace        {:event/type :session/named
                                        :session/slug (:slug event)}}))
