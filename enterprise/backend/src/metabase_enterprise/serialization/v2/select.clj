(ns metabase-enterprise.serialization.v2.select
  "Which rows of each model an export takes: the caller's side of [[metabase.serialization.core/export]], which exports
  whatever rows it is given."
  (:require
   [metabase-enterprise.serialization.db :as serialization.db]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [toucan2.core :as t2]
   [toucan2.realize :as t2.realize]))

(set! *warn-on-reflection* true)

(defn- in-collections
  "The clause matching rows whose `column`, `:collection_id` by default, is in `collection-set`, nil standing for the
  root collection."
  ([collection-set]
   (in-collections :collection_id collection-set))
  ([column collection-set]
   (let [ids (vec (remove nil? collection-set))]
     (cond-> [:or [:= 1 0]]
       (seq ids)                  (conj [:in column ids])
       (some nil? collection-set) (conj [:= column nil])))))

(defn- in-ids
  "The clause matching rows whose `column` is one of `ids`; with no `ids`, no row."
  [column ids]
  [:in column (if (seq ids) (vec ids) [nil])])

(defn- order-columns
  "The columns the rows of `model` export in order of: its `entity_id`, which every app DB compares byte by byte so that
  entities sharing a name get the same file name suffixes on every instance, else its primary key."
  [model]
  (if (some #{:entity_id} (concat (serialization/copy-columns model) (keys (serialization/transforms model))))
    [:entity_id]
    [(first (t2/primary-keys model))]))

(defmulti where
  "The honey SQL clause restricting the rows of `model` an export of `opts` takes, beyond the `:ids` it names: by
  default the rows in its `:collection-set`, when it names one and the model lives in collections."
  {:arglists '([model opts])}
  (fn [model _opts] model))

(defmethod where :default [model {:keys [collection-set]}]
  (when (and (seq collection-set) (contains? (serialization/transforms model) :collection_id))
    (in-collections collection-set)))

(defn- not-in-exploration-document
  "The clause leaving out the Cards an exploration Summary document materializes."
  []
  [:or [:= :document_id nil]
   [:in :document_id ^:allow-subquery {:select [:id] :from [(t2/table-name :model/Document)] :where [:= :exploration_id nil]}]])

(defmethod where :model/Card [_ {:keys [collection-set]}]
  [:and (when (seq collection-set) (in-collections collection-set)) (not-in-exploration-document)])

(defmethod where :model/CardTest [_ {:keys [card-ids]}]
  (when card-ids (in-ids :card_id card-ids)))

(defmethod where :model/ActionTest [_ {:keys [action-ids]}]
  (when action-ids (in-ids :action_id action-ids)))

(defmethod where :model/Document [_ {:keys [collection-set]}]
  [:and (when (seq collection-set) (in-collections collection-set)) [:= :exploration_id nil]])

(defmethod where :model/CustomVizPlugin [_ _opts]
  ;; a dev-only plugin has no stored bundle to export
  [:not= :bundle_hash nil])

(defmethod where :model/Database [_ {:keys [include-h2?]}]
  [:and
   [:= :router_database_id nil]
   [:not= :is_sample true]
   [:not= :is_stub true]
   (when-not include-h2? [:not= :engine "h2"])])

(defmethod where :model/NativeQuerySnippet [_ {:keys [collection-set ids]}]
  (when (and (seq collection-set) (empty? ids))
    (in-collections collection-set)))

(defmethod where :model/Collection [_ {:keys [collection-set ids]}]
  [:and
   (cond
     (seq collection-set) (let [ids (vec (remove nil? collection-set))]
                            (if (seq ids) [:in :id ids] [:= 1 0]))
     (nil? ids)           [:= :personal_owner_id nil])
   [:or [:= :type nil] [:not= :type "trash"]]])

(defn- of-fields-of-tables
  "The clause matching rows of the Fields of the Tables with `table-ids`, or of every Field when it is nil. It reads the
  Field table, which the app DB sandbox filters, so it leaves out the Fields of workspace isolation schemas."
  [table-ids]
  [:in :field_id (vary-meta (cond-> {:select [:id] :from [(t2/table-name :model/Field)]}
                              table-ids (assoc :where (in-ids :table_id table-ids)))
                            assoc :allow-subquery true)])

(defmethod where :model/Table [_ {:keys [collection-set table-ids]}]
  (cond
    table-ids                (in-ids :id table-ids)
    (seq collection-set)     [:exists ^:allow-subquery {:select [1]
                                                        :from   [[(t2/table-name :model/TableUserSettings) :s]]
                                                        :where  [:and
                                                                 [:= :s.table_id (u/qualified-key (t2/table-name :model/Table) :id)]
                                                                 [:= :s.is_published true]
                                                                 (in-collections :s.collection_id collection-set)]}]))

(defmethod where :model/Field [_ {:keys [table-ids]}]
  (when table-ids (in-ids :table_id table-ids)))

(defmethod where :model/TableUserSettings [_ {:keys [table-ids]}]
  ;; The read of the Table table leaves out the Tables of workspace isolation schemas, which the app DB sandbox hides.
  [:in :table_id (vary-meta (cond-> {:select [:id] :from [(t2/table-name :model/Table)]}
                              table-ids (assoc :where (in-ids :id table-ids)))
                            assoc :allow-subquery true)])

(defmethod where :model/Segment [_ {:keys [table-ids]}]
  (when table-ids (in-ids :table_id table-ids)))

(defmethod where :model/Measure [_ {:keys [table-ids]}]
  (when table-ids (in-ids :table_id table-ids)))

(defmethod where :model/FieldUserSettings [_ {:keys [table-ids]}]
  (of-fields-of-tables table-ids))

(defmethod where :model/Dimension [_ {:keys [table-ids]}]
  (of-fields-of-tables table-ids))

(defmethod where :model/FieldValues [_ _opts]
  ;; Advanced FieldValues cache the values one context sees (a sandbox, impersonation, a linked filter), keyed by a
  ;; hash that means nothing on another instance.
  [:and [:= :type "full"] (of-fields-of-tables nil)])

(defn- archived-column?
  "Whether the rows of `model` export an `archived` column."
  [model]
  (boolean (some #{:archived} (serialization/copy-columns model))))

(defn- where-clause
  "The honey SQL clause of the rows of `model` an export of `opts` takes (see [[select-rows]])."
  [model {:keys [ids skip-archived] :as opts}]
  [:and
   (when ids (in-ids (first (t2/primary-keys model)) ids))
   (when (and skip-archived (archived-column? model)) [:not :archived])
   (where model opts)])

(defmethod where :model/SegmentTest [_ opts]
  ;; The tests of the Segments that an export with the same options takes. `:ids` names segment tests, not Segments.
  [:in :segment_id ^:allow-subquery {:select [:id]
                                     :from   [(t2/table-name :model/Segment)]
                                     :where  (where-clause :model/Segment (dissoc opts :ids))}])

(defmethod where :model/MeasureTest [_ opts]
  ;; The tests of the Measures that an export with the same options takes. `:ids` names measure tests, not Measures.
  [:in :measure_id ^:allow-subquery {:select [:id]
                                     :from   [(t2/table-name :model/Measure)]
                                     :where  (where-clause :model/Measure (dissoc opts :ids))}])

(defn select-rows
  "A reducible of the realized rows of `model` an export of `opts` takes, in stable export order: the ones with the
  primary keys `:ids` when given, the ones [[where]] picks for the `:collection-set`, `:table-ids`, `:card-ids` or
  `:action-ids` given, and unarchived ones with `:skip-archived`. SegmentTests and MeasureTests follow the Segments and
  Measures the same options pick."
  [model opts]
  (if (= model :model/Setting)
    (setting/exportable-settings)
    (eduction (map t2.realize/realize)
              (serialization.db/rows-for-export (into [model] (serialization/columns model)) (where-clause model opts) (order-columns model)))))

(defn select-ids
  "The primary keys of the rows of `model` an export of `opts` takes (see [[select-rows]])."
  [model opts]
  (serialization.db/ids-for-export model (first (t2/primary-keys model)) (where-clause model opts)))
