(ns metabase.warehouse-schema.serialization
  "The SerDes of Fields, their Dimensions, FieldValues and user settings, and the user settings of Tables."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn- field-paths-with-suffix
  "The storage path of each of `entities`, which name a Field by `:field_id`, the one of its Field with `suffix`."
  [entities suffix]
  (mapv (fn [entity]
          (let [field-path (serialization/storage-path-prefixes (:field_id entity))]
            (update field-path (dec (count field-path))
                    (fn [segment] (assoc segment :suffix suffix)))))
        entities))

(defn field-entity-ref
  "The ref of a Field `entity`, the ref of its parent Field or Table with its name."
  [{:keys [table_id parent_id name]}]
  (conj (vec (u/seek sequential? [parent_id table_id])) name))

(defn field-storage-paths
  "The storage path of each of the Field `entities`, under `fields/` of its Table by its dotted name."
  [entities _ctx]
  (mapv (fn [field]
          (let [[db-name schema table-name & field-names] (field-entity-ref field)
                field-name                                (str/join "." field-names)]
            (conj (serialization/storage-path-prefixes [db-name schema table-name])
                  {:label "fields"}
                  {:label field-name :key field-name})))
        entities))

(defn- import-dimension-field-ids
  "Imports the `field_id` of Dimensions, keeping the Field id that a Dimension nested in its Field's entity loads with."
  [store _entities field-ids opts]
  (mapv (fn [field-id imported] (if (int? field-id) field-id imported))
        field-ids
        (serialization/column-ids store :model/Field (mapv #(when-not (int? %) %) field-ids) opts)))

(def dimension-field-id-transform
  "The transform of the `field_id` of Dimensions."
  (assoc serialization/field-transform :import import-dimension-field-ids))

(defn dimension-storage-paths
  "The storage path of each of the Dimension `entities`, the one of its Field with a `___dimension` suffix."
  [entities _ctx]
  (field-paths-with-suffix entities "___dimension"))

(defn field-values-storage-paths
  "The storage path of each of the FieldValues `entities`, the one of its Field with a `___fieldvalues` suffix."
  [entities _ctx]
  (field-paths-with-suffix entities "___fieldvalues"))

(defn- ref-value
  "`v`, the value of an identity column of an entity, as a ref holds it, the way the default ref does."
  [v]
  (cond
    (string? v)  (str/trim v)
    (keyword? v) (u/qualified-name v)
    :else        v))

(defn field-values-entity-ref
  "The ref of a FieldValues `entity`, the ref of its Field with its type. A file without a type holds the full
  FieldValues of its Field, which the app DB stores with the type `full`."
  [{:keys [field_id type]}]
  [(ref-value field_id) (ref-value (or type "full"))])

(defn field-user-settings-storage-paths
  "The storage path of each of the FieldUserSettings `entities`, the one of its Field with a `___fieldusersettings`
  suffix."
  [entities _ctx]
  (field-paths-with-suffix entities "___fieldusersettings"))

(defn table-user-settings-storage-paths
  "The storage path of each of the TableUserSettings `entities`, in the directory of its Table with a
  `___tableusersettings` suffix."
  [entities _ctx]
  (mapv (fn [{:keys [table_id]}]
          (conj (serialization/storage-path-prefixes table_id)
                {:label (nth table_id 2) :suffix "___tableusersettings"}))
        entities))

(defn- column-dependencies
  "For each of `entities`, the set of `[model ref]` of the refs in its columns, by `column->model`."
  [column->model entities]
  (mapv (fn [entity]
          (into #{} (keep (fn [[column model]] (some->> (get entity column) (vector model)))) column->model))
        entities))

(defn table-import-dependencies
  "The Database, and the required filter Field, if any, each of the Table `entities` depends on."
  [entities]
  (column-dependencies {:db_id :model/Database, :required_filter_field_id :model/Field} entities))

(defn field-import-dependencies
  "The Table, parent Field and foreign key target each of the Field `entities` depends on."
  [entities]
  (column-dependencies {:table_id           :model/Table
                        :parent_id          :model/Field
                        :fk_target_field_id :model/Field}
                       entities))

(defn dimension-import-dependencies
  "The Fields each of the Dimension `entities` depends on."
  [entities]
  (column-dependencies {:field_id :model/Field, :human_readable_field_id :model/Field} entities))

(defn field-values-import-dependencies
  "The Field each of the FieldValues `entities` depends on."
  [entities]
  (column-dependencies {:field_id :model/Field} entities))

(defn field-user-settings-import-dependencies
  "The Fields each of the FieldUserSettings `entities` depends on."
  [entities]
  (column-dependencies {:field_id :model/Field, :fk_target_field_id :model/Field} entities))

(defn table-user-settings-import-dependencies
  "The Table, and the Collection, the required filter Field and the default Segment, if any, each of the
  TableUserSettings `entities` depends on."
  [entities]
  (column-dependencies {:table_id                 :model/Table
                        :collection_id            :model/Collection
                        :required_filter_field_id :model/Field
                        :default_segment_id       :model/Segment}
                       entities))

(defn stamp-required-filter-set-at
  "The load `items` of Tables or TableUserSettings, each `:row` with its `required_filter_set_at`, which serialization
  does not export: the import time when the row sets or changes the required filter field, the stored time when it
  keeps the field, and nil when it has none."
  [items]
  (let [now (t/offset-date-time)]
    (mapv (fn [{:keys [row local] :as item}]
            (let [field-id (:required_filter_field_id row)]
              (assoc-in item [:row :required_filter_set_at]
                        (cond
                          (nil? field-id)                                nil
                          (= field-id (:required_filter_field_id local)) (:required_filter_set_at local)
                          :else                                          now))))
          items)))
