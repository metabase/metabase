(ns metabase.model-persistence.events.database-update
  "Handler of the update event of Databases that stops the scheduled refresh of the persisted models of a Database
  whose update turned model persistence off."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.events.core :as events]
   [metabase.model-persistence.task.persist-refresh :as task.persist-refresh]
   [metabase.util.log :as log]
   [methodical.core :as methodical]))

(events/derive! ::event :metabase/event)
(events/derive! :event/database-update ::event)

(defn- turned-persistence-off?
  "Whether the `change` of a Database turned its model persistence off."
  [{:keys [object previous-object]}]
  (and (get-in previous-object [:settings :persist-models-enabled])
       (not (get-in object [:settings :persist-models-enabled]))))

(methodical/defmethod events/publish-event! ::event
  [_topic {:keys [changes]}]
  (when-let [databases (not-empty (into [] (comp (filter turned-persistence-off?) (map :object)) changes))]
    ;; Quartz does not roll back with the transaction of the update
    (mdb/do-after-commit
     (fn []
       (doseq [database databases]
         (try
           (task.persist-refresh/unschedule-persistence-for-database! database)
           (catch Throwable e
             (log/warnf "Failed to unschedule the model refresh of Database %s: %s" (:id database) (ex-message e)))))))))
