(ns metabase.indexed-entities.events
  "Record indexes of Fields as a consumer of the lifecycle events of Fields, their user settings and Tables: a write
  that changes whether a Field should have a record index creates or deletes it."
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
(events/derive! ::table-event :metabase/event)
(events/derive! :event/table-update ::table-event)

(def ^:private field-columns
  "The columns of a Field or its user settings that decide whether the Field should have a record index."
  [:search_indexed :active :base_type :effective_type :semantic_type :parent_id :nfc_path :table_id])

(def ^:private table-columns
  "The columns of a Table that decide whether its Fields should have record indexes."
  [:active :data_layer])

(defn- changed-field-ids
  "The ids of the Fields whose [[field-columns]] the `changes` of an event of a Field or of its user settings change."
  [changes]
  (into []
        (comp (filter #(u.events/changed-any? % field-columns))
              (map (fn [{:keys [object previous-object]}]
                     (let [row (or object previous-object)]
                       (or (:field_id row) (:id row))))))
        changes))

(methodical/defmethod events/publish-event! ::event
  [_topic {:keys [changes user-id]}]
  (when-let [field-ids (not-empty (changed-field-ids changes))]
    (task.index-values/reconcile-field-indexes! field-ids user-id)))

(methodical/defmethod events/publish-event! ::table-event
  [_topic {:keys [changes user-id]}]
  (when-let [table-ids (not-empty (into [] (comp (filter #(u.events/changed-any? % table-columns))
                                                 (map (comp :id #(or (:object %) (:previous-object %)))))
                                        changes))]
    (task.index-values/reconcile-table-field-indexes! table-ids user-id)))
