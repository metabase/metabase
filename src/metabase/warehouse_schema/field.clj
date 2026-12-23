(ns metabase.warehouse-schema.field
  (:require
   [metabase.api.common :as api]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.warehouse-schema.table :as schema.table]
   [toucan2.core :as t2]))

(defn hydrate-target-with-data-model-perms
  "Hydrate the FK target of `field` as `:target`, or nil when `field` is not an FK or the current user cannot edit the
  data model of the target's table."
  [field]
  (let [target-field-id (when (isa? (:semantic_type field) :type/FK)
                          (:fk_target_field_id field))
        target-field    (when-let [target-field (and target-field-id (warehouse-schema.db/field target-field-id))]
                          (when (seq (schema.table/filter-tables-by-data-model-perms [(:table (t2/hydrate target-field :table))]))
                            target-field))]
    (assoc field :target target-field)))

(defn get-field
  "Get `Field` with ID."
  [id {:keys [include-editable-data-model?]}]
  (let [field (-> (api/check-404 (warehouse-schema.db/field id))
                  (t2/hydrate [:table :db] :has_field_values :dimensions :name_field)
                  (update :table #(first (schema.table/hide-sandboxed-required-filters [%]))))
        field (if include-editable-data-model?
                (hydrate-target-with-data-model-perms field)
                (t2/hydrate field :target))]
    ;; Normal read perms = normal access.
    ;;
    ;; There's also a special case where we allow you to fetch a Field even if you don't have full read permissions for
    ;; it: if you have segmented query access to the Table it belongs to. In this case, we'll still let you fetch the
    ;; Field, since this is required to power features like Dashboard filters, but we'll treat this Field a little
    ;; differently in other endpoints such as the FieldValues fetching endpoint.
    ;;
    ;; Check for permissions and throw 403 if we don't have them...
    (if include-editable-data-model?
      (schema.table/check-data-model-perms (:table field))
      (api/check-403 (mi/can-read? (t2/hydrate field :can_read))))
    ;; ...but if we do, return the Field <3
    field))

(defn get-fields
  "Get `Field`s with IDs in `ids`."
  [ids]
  (when (seq ids)
    (let [fields (warehouse-schema.db/fields ids)]
      (-> (mi/readable fields)
          (t2/hydrate :has_field_values [:dimensions :human_readable_field] :name_field)))))

(defn field-ids->table-ids
  "Get sorted unique table IDs for readable Fields with IDs in `ids`."
  [ids]
  (->> (when (seq ids)
         (t2/hydrate (warehouse-schema.db/field-table-id-rows ids) :table))
       mi/readable
       (keep :table_id)
       set
       sort
       vec))

;;; ----------------------------------------------- Filter settings ------------------------------------------------
;;; How a filter on a Field works: its Filtering setting (`has_field_values`), its Visibility (`visibility_type`) and
;;; its stored list of values. These reads change nothing: they create no stored values, and they do not query the
;;; warehouse.

(mr/def ::filter-settings
  "The filter settings of one Field, as [[filter-settings]] gives them."
  [:map {:closed true}
   [:id                         ::lib.schema.id/field]
   [:name                       :string]
   [:display_name               [:maybe :string]]
   [:table_id                   ::lib.schema.id/table]
   [:table_schema               [:maybe :string]]
   [:table_name                 [:maybe :string]]
   [:base_type                  [:maybe :keyword]]
   [:effective_type             [:maybe :keyword]]
   [:semantic_type              [:maybe :keyword]]
   [:has_field_values           [:maybe :keyword]]
   [:effective_has_field_values [:maybe :keyword]]
   [:inferred_has_field_values  [:maybe :keyword]]
   [:visibility_type            [:maybe :keyword]]
   [:active                     [:maybe :boolean]]
   [:preview_display            [:maybe :boolean]]
   [:fk_target_field_id         [:maybe ::lib.schema.id/field]]])

(defn- inferred-filtering
  "The Filtering that a filter on `field` uses when its `has_field_values` is `has-field-values`."
  [field has-field-values]
  (lib/infer-has-field-values {:base-type        (:base_type field)
                               :effective-type   (:effective_type field)
                               :has-field-values has-field-values}))

(defn- with-table-and-effective-filtering
  "`fields` with the `:table_schema` and `:table_name` of their Table in `tables`, a map of Tables by id,
  `:effective_has_field_values`, the Filtering that a filter on the Field uses, and `:inferred_has_field_values`, the
  Filtering that it uses when `has_field_values` is not set."
  [fields tables]
  (mapv (fn [{:keys [table_id has_field_values] :as field}]
          (assoc field
                 :table_schema               (get-in tables [table_id :schema])
                 :table_name                 (get-in tables [table_id :name])
                 :effective_has_field_values (inferred-filtering field has_field_values)
                 :inferred_has_field_values  (inferred-filtering field nil)))
        fields))

(mu/defn filter-settings :- [:sequential ::filter-settings]
  "The filter settings of the Fields with `field-ids`, also of inactive and hidden Fields, in id order: their name,
  Table, types, `:has_field_values` as stored, `:effective_has_field_values`, `:inferred_has_field_values`,
  `:visibility_type`, `:active`, `:preview_display` and `:fk_target_field_id`."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (let [fields (warehouse-schema.db/fields-filter-settings field-ids)]
    (with-table-and-effective-filtering fields (warehouse-schema.db/tables-by-ids (mapv :table_id fields)))))

(mu/defn table-filter-settings :- [:sequential ::filter-settings]
  "The filter settings, as [[filter-settings]] gives them, of every Field of `table`, also of inactive and hidden
  Fields, in database order."
  [{table-id :id :as table} :- [:map [:id ::lib.schema.id/table] [:schema [:maybe :string]] [:name :string]]]
  (with-table-and-effective-filtering (warehouse-schema.db/table-fields-filter-settings table-id) {table-id table}))

(mu/defn stored-values-status
  "The state of the full stored list of values of the Field `field`, a map with the columns of [[filter-settings]]:

  - `:ineligible-reason`: nil when a scan stores a list for the Field, else why not, from its settings: `:visibility`,
    `:preview-off`, `:type` or `:filtering`.
  - `:stored?`: whether a full list is stored. When it is, also `:count` (the number of values, never the values),
    `:has-more?` (the list was cut at its limit), `:updated-at`, `:last-used-at` and `:inactive?` (scheduled scans skip
    the list because nobody used it recently)."
  [{field-id :id :as field} :- ::filter-settings]
  (let [newest (warehouse-schema.db/newest-full-field-values field-id)]
    (cond-> {:ineligible-reason (field-values/field-values-ineligible-reason field)
             :stored?           (some? newest)}
      newest (assoc :count        (count (:values newest))
                    :has-more?    (boolean (:has_more_values newest))
                    :updated-at   (:updated_at newest)
                    :last-used-at (:last_used_at newest)
                    :inactive?    (boolean (field-values/inactive? newest))))))
