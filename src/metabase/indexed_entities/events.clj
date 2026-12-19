(ns metabase.indexed-entities.events
  "Record indexes of Fields as a consumer of the lifecycle events of Fields and their user settings: a write that
  changes the search_indexed of a Field creates or deletes the Field's record index."
  (:require
   [metabase.events.core :as events]
   [metabase.indexed-entities.task.index-values :as task.index-values]
   [metabase.util.events :as u.events]
   [methodical.core :as methodical]))

(events/derive! ::event :metabase/event)
(events/derive! :event/field-create ::event)
(events/derive! :event/field-update ::event)
(events/derive! :event/field-user-settings-create ::event)
(events/derive! :event/field-user-settings-update ::event)
(events/derive! :event/field-user-settings-delete ::event)

(defn- changed-field-ids
  "The ids of the Fields whose search_indexed the `changes` of an event of a Field or of its user settings change."
  [changes]
  (into []
        (comp (filter #(u.events/changed? % :search_indexed))
              (map (fn [{:keys [object previous-object]}]
                     (let [row (or object previous-object)]
                       (or (:field_id row) (:id row))))))
        changes))

(methodical/defmethod events/publish-event! ::event
  [_topic {:keys [changes user-id]}]
  (when-let [field-ids (not-empty (changed-field-ids changes))]
    (task.index-values/reconcile-field-indexes! field-ids user-id)))
