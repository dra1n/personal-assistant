(ns pa.scheduler.handlers
  (:require [pa.runtime.registry :as registry]
            [pa.scheduler.tasks :as tasks]
            [pa.state.queries :as queries]
            [pa.state.transitions :as tr]))

;; ---------------------------------------------------------------------------
;; Reminder handlers
;; ---------------------------------------------------------------------------

(registry/reg-handler :reminder/create
                      (fn [{:keys [event now]}]
                        (let [{:keys [text fire-at]} event
                              now-ms (.toEpochMilli now)]
                          (if (or (nil? fire-at) (<= fire-at now-ms))
                            {:tap {:reminder/rejected {:reason  "fire-at is missing or in the past"
                                                       :fire-at fire-at}}}
                            {:task/schedule {:type    :reminder/due
                                             :payload {:text text}
                                             :fire-at fire-at}
                             :tap           {:reminder/created {:text text :fire-at fire-at}}
                             :trace         {:event/type :reminder/create :fire-at fire-at}}))))

(registry/reg-handler :reminder/due
                      (fn [{:keys [db event]}]
                        (let [notification {:id      (:task/id event)
                                            :type    :reminder
                                            :due-at  (:task/fire-at event)
                                            :payload (:task/payload event)}]
                          {:db                 (tr/add-notification db notification)
                           :notification/write notification
                           :popup/show         notification
                           :tap                {:reminder/due notification}
                           :trace              {:event/type :reminder/due :task/id (:task/id event)}})))

;; Those an earlier process fired and nobody has dismissed.
(registry/reg-handler :notifications/loaded
                      (fn [{:keys [db event]}]
                        {:db (reduce tr/add-notification db (:notifications event))}))

;; ---------------------------------------------------------------------------
;; Dismissing. Only reminders are kept on disk (see :reminder/due).
;; ---------------------------------------------------------------------------

(defn- dismiss [db db' dismissed?]
  (let [ids (for [{:keys [id type]} (queries/notifications db)
                  :when (and (= :reminder type) (dismissed? id))]
              id)]
    (cond-> {:db db'}
      (seq ids) (assoc :notification/delete (vec ids)
                       :popup/remove        (vec ids)))))

(registry/reg-handler :notifications/clear
                      (fn [{:keys [db]}]
                        (dismiss db (tr/clear-notifications db) (constantly true))))

(registry/reg-handler :notification/dismiss
                      (fn [{:keys [db event]}]
                        (let [id (:notification/id event)]
                          (dismiss db (tr/dismiss-notification db id) #(= id %)))))

;; The same reminder, due later, so its task takes the notification's id. Dismissing is
;; an event of its own because the task must be on disk before the notification is
;; deleted there: a crash in between shows the reminder twice instead of losing it.
(registry/reg-handler :notification/snooze
                      (fn [{:keys [db event now]}]
                        (let [{:keys [delay-ms] :notification/keys [id]} event]
                          (when-let [{:keys [payload]} (some #(when (and (= id (:id %)) (= :reminder (:type %))) %)
                                                             (queries/notifications db))]
                            (let [task (tasks/snoozed-task id payload (+ (.toEpochMilli now) delay-ms))]
                              {:db         (tr/register-scheduled-task db task)
                               :task/write task
                               :dispatch   {:event/type :notification/dismiss :notification/id id}})))))

;; ---------------------------------------------------------------------------
;; Task commands
;; ---------------------------------------------------------------------------

(registry/reg-handler :task/schedule
                      (fn [{:keys [db event]}]
                        (let [task (tasks/make-task (:spec event))]
                          {:task/write task
                           :db         (tr/register-scheduled-task db task)})))

(registry/reg-handler :task/cancel
                      (fn [{:keys [db event]}]
                        {:task/delete (:task/id event)
                         :db          (tr/remove-scheduled-task db (:task/id event))}))

(registry/reg-handler :scheduler/periodic-reflection
                      (fn [_] {:reflection/run {}}))

(registry/reg-handler :scheduler/consolidate-wisdom
                      (fn [_] {:wisdom/consolidate {}}))

;; ---------------------------------------------------------------------------
;; Task lifecycle — state transitions driven by the ticker
;; ---------------------------------------------------------------------------

(registry/reg-handler :tasks/loaded
                      (fn [{:keys [db event]}]
                        {:db (tr/load-scheduled-tasks db (:tasks event))}))

(registry/reg-handler :task/advanced
                      (fn [{:keys [db event]}]
                        {:db (tr/replace-scheduled-task db (:task event))}))

(registry/reg-handler :task/completed
                      (fn [{:keys [db event]}]
                        (cond-> {:db (tr/remove-scheduled-task db (:task/id event))}
                          (:task event) (assoc :task/complete (:task event)))))
