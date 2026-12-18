(ns metabase.warehouse-schema.audit
  "What the audit spec of a TableUserSettings needs beyond its columns."
  (:require
   [metabase.util.events :as u.events]
   [metabase.warehouse-schema.db :as warehouse-schema.db]))

(set! *warn-on-reflection* true)

(defn published?
  "Whether the `event` of a write of a TableUserSettings publishes its Table."
  [{:keys [object] :as event}]
  (and (u.events/changed? event :is_published)
       (true? (:is_published object))))

(defn unpublished?
  "Whether the update `event` of a TableUserSettings takes its Table back from publication."
  [{:keys [object previous-object] :as event}]
  (and (u.events/changed? event :is_published)
       (not (true? (:is_published object)))
       (some? previous-object)))

(defn filter-settings-changed?
  "Whether the `event` of a write of a TableUserSettings changes the required filter or the default segment of its
  Table."
  [event]
  (u.events/changed-any? event [:required_filter_set :required_filter_field_id :required_filter_default
                                :default_segment_id]))

(defn moment-details
  "The details to store for each of the `events` of a write of a Table's settings, its id, name and Database, read
  together."
  [events]
  (let [tables (warehouse-schema.db/tables-by-ids (into [] (comp (map (comp :table_id :object)) (distinct)) events))]
    (mapv #(select-keys (get tables (:table_id (:object %))) [:id :name :db_id]) events)))
