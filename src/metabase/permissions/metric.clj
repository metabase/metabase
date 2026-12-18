(ns metabase.permissions.metric
  "Filters dimensions and dimension-mappings by user permissions at the API boundary.
   A metric's dimensions are the same for every user, whether the metric stores them or they are
   computed when it is read, but they are returned to individual users filtered by:
   1. Field visibility_type (hidden/sensitive excluded)
   2. Table-level view-data permissions, and for a measure create-queries permissions too
   3. Column-level sandbox restrictions (EE, via defenterprise)"
  (:require
   [metabase.api.common :as api]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.db :as permissions.db]
   [metabase.premium-features.core :refer [defenterprise]]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Batch Lookups -------------------------------------------------

(defn- batch-field-info
  "Batch-fetch field visibility_type and table_id for a set of field IDs.
   Returns {field-id -> {:visibility_type keyword, :table_id int}}."
  [field-ids]
  (when (seq field-ids)
    (into {}
          (map (fn [f] [(:id f) (select-keys f [:visibility_type :table_id])]))
          (permissions.db/field-visibility-info field-ids))))

(defn- batch-table-db-ids
  "Batch-fetch db_id for a set of table IDs.
   Returns {table-id -> db-id}."
  [table-ids]
  (when (seq table-ids)
    (into {}
          (map (fn [t] [(:id t) (:db_id t)]))
          (permissions.db/table-database-ids table-ids))))

;;; ------------------------------------------------- Permission Predicates -------------------------------------------------

(defn- hidden-field?
  "Returns true if the field's visibility_type should be excluded from metric dimensions."
  [visibility-type]
  (contains? #{:hidden :sensitive :retired} visibility-type))

(defn- user-can-access-table?
  "Returns true if the current user has :unrestricted :perms/view-data for the given table."
  [user-id database-id table-id]
  (perms/user-has-permission-for-tables? (perms/user-info user-id) :perms/view-data :unrestricted {table-id database-id}))

;;; ------------------------------------------------- Sandbox Extension -------------------------------------------------

(defenterprise sandbox-restricted-fields
  "For sandboxed tables, returns {table-id -> #{allowed-field-ids}}.
   Tables not in the returned map have no column restriction. nil means no sandboxes apply.
   OSS stub returns nil (fail open — :model/Sandbox not available in OSS).
   EE override uses :feature :none to fail closed when MetaStore is down."
  metabase-enterprise.sandbox.api.metric
  [_table-ids]
  nil)

;;; ------------------------------------------------- Core Filter -------------------------------------------------

(defn- target->field-id
  "Extract the integer field ID from a dimension mapping target ref.
   Returns nil if the target is not a field ref or uses a name instead of ID."
  [target]
  (when (and (vector? target)
             (= 3 (count target)))
    (let [[tag options id-or-name] target]
      (when (and (= tag :field)
                 (map? options)
                 (pos-int? id-or-name))
        id-or-name))))

(defn- metadata-field-info [metadata-provider field-ids]
  (into {}
        (keep (fn [field-id]
                (when-let [field (lib.metadata/field metadata-provider field-id)]
                  [field-id field])))
        field-ids))

(defn can-use-dimension-mapping?
  "Whether the current user can use a dimension mapping as a query breakout."
  [metadata-provider database-id {:keys [target]}]
  (let [[_ options]              target
        target-field-id         (target->field-id target)
        source-field-id         (:source-field options)
        source-field-valid?     (or (not (contains? options :source-field))
                                    (pos-int? source-field-id))
        field-ids               (cond-> #{}
                                  target-field-id           (conj target-field-id)
                                  (pos-int? source-field-id) (conj source-field-id))]
    (and (pos-int? database-id)
         (pos-int? target-field-id)
         source-field-valid?
         (let [field-info  (metadata-field-info metadata-provider field-ids)
               table-ids   (into #{} (keep :table-id) (vals field-info))
               sandbox-map (when (and (not api/*is-superuser?*) (seq table-ids))
                             (sandbox-restricted-fields table-ids))]
           (and (= field-ids (set (keys field-info)))
                (every? (fn [[field-id {:keys [visibility-type table-id]}]]
                          (and (pos-int? table-id)
                               (or api/*is-superuser?*
                                   (and (not (hidden-field? visibility-type))
                                        (user-can-access-table? api/*current-user-id* database-id table-id)
                                        (or (nil? sandbox-map)
                                            (nil? (get sandbox-map table-id))
                                            (contains? (get sandbox-map table-id) field-id))))))
                        field-info))))))

(defn- build-dim->field-id
  "Build a map of {dimension-id -> field-id} from dimensions and their mappings."
  [dimensions dimension-mappings]
  (let [mappings-by-dim-id (into {} (map (juxt :dimension-id identity)) dimension-mappings)]
    (into {}
          (keep (fn [dim]
                  (let [field-id (or (some-> dim :sources first :field-id)
                                     (some-> (get mappings-by-dim-id (:id dim))
                                             :target
                                             target->field-id))]
                    (when field-id
                      [(:id dim) field-id]))))
          dimensions)))

(defn- accessible-table-ids
  "The ids of those Tables of `table->db` on which the current user has each permission of `required-perms`, a map of
   permission type to the least permissive value that suffices."
  [required-perms table->db]
  (let [user-info (perms/user-info api/*current-user-id*)]
    (reduce-kv (fn [table-ids perm-type perm-value]
                 (let [table->value (perms/table-permissions-for-user user-info perm-type (select-keys table->db table-ids))]
                   (into #{}
                         (filter #(perms/at-least-as-permissive? perm-type (get table->value %) perm-value))
                         table-ids)))
               (into #{} (keys table->db))
               required-perms)))

(defn- filter-dimensions-batch
  "`entities`, metrics or measures, in the same order, with the `:dimensions` and `:dimension_mappings` that the current
   user may see. A dimension needs each permission of `required-perms` on the Table of its Field.

   Does the permission lookups once for the whole seq."
  [required-perms entities]
  (if api/*is-superuser?*
    (vec entities)
    (let [dim->fids      (mapv #(build-dim->field-id (:dimensions %) (:dimension_mappings %)) entities)
          all-field-ids  (into #{} (mapcat vals) dim->fids)
          field-info     (batch-field-info all-field-ids)
          table-ids      (into #{} (keep :table_id) (vals field-info))
          table->db      (batch-table-db-ids table-ids)
          sandbox-map    (sandbox-restricted-fields table-ids)
          accessible?    (accessible-table-ids required-perms (into {} (filter val) table->db))
          allowed?       (fn [dim->field-id dim]
                           (let [fid (get dim->field-id (:id dim))]
                             (if-not fid
                               ;; An orphaned dimension has no column to check, and its column may be one the user
                               ;; cannot see, so only a superuser gets it. Any other dimension without a Field is kept.
                               (not= :status/orphaned (:status dim))
                               (let [{:keys [visibility_type table_id]} (get field-info fid)
                                     db-id (get table->db table_id)]
                                 (and
                                  ;; not hidden/sensitive
                                  (not (hidden-field? visibility_type))
                                  ;; user has table access
                                  (or (nil? db-id)
                                      (accessible? table_id))
                                  ;; sandbox allows this field
                                  (or (nil? sandbox-map)
                                      (nil? (get sandbox-map table_id))
                                      (contains? (get sandbox-map table_id) fid)))))))]
      (mapv (fn [{:keys [dimensions dimension_mappings] :as entity} dim->field-id]
              (if (empty? dimensions)
                entity
                (let [kept-ids (into #{} (comp (filter #(allowed? dim->field-id %)) (map :id)) dimensions)]
                  (assoc entity
                         :dimensions         (filterv #(contains? kept-ids (:id %)) dimensions)
                         :dimension_mappings (filterv #(contains? kept-ids (:dimension-id %)) dimension_mappings)))))
            entities
            dim->fids))))

(defn filter-dimensions-for-user-batch
  "Batched [[filter-dimensions-for-user]] across many `metrics`.

   Does the permission lookups once for the whole seq, instead of repeating them per metric. Returns the metrics in
   the same order with `:dimensions`/`:dimension_mappings` filtered.

   Same semantics as [[filter-dimensions-for-user]]: superusers bypass all checks; dimensions
   without a resolvable field ID are kept, unless they are orphaned."
  [metrics]
  (filter-dimensions-batch {:perms/view-data :unrestricted} metrics))

(defn filter-dimensions-for-user
  "Filter dimensions and dimension_mappings on a metric, removing those the
   current user shouldn't see due to:
   1. Field visibility_type (:hidden or :sensitive)
   2. Table-level view-data permissions
   3. Sandbox column restrictions (EE)

   Superusers bypass all checks. Dimensions without resolvable field IDs are
   kept, except orphaned ones: the column of an orphaned dimension cannot be checked.

   When filtering many metrics at once, prefer [[filter-dimensions-for-user-batch]] to avoid
   per-metric queries."
  [metric]
  (first (filter-dimensions-for-user-batch [metric])))

(defn filter-measure-dimensions-for-user
  "[[filter-dimensions-for-user]] for a measure, whose dimensions also need create-queries permissions on their Table.

   A metric runs with the permissions of its Collection, but a measure runs as a query of the user's own, which can use
   only the Tables that the user may query."
  [measure]
  (first (filter-dimensions-batch {:perms/view-data      :unrestricted
                                   :perms/create-queries :query-builder}
                                  [measure])))
