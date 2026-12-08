(ns metabase.warehouse-schema.table
  (:require
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.warehouses.core :as warehouses]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- nil-if-unreadable
  [instance]
  (when (and instance (mi/can-read? (t2/hydrate instance :can_read)))
    instance))

(defn present-table
  "Given a table, shape it for the API."
  [table]
  (-> table
      (update :db dissoc :router_database_id)
      (m/update-existing :collection nil-if-unreadable)
      (update :schema str)))

(defn present-tables
  "Given tables, shape each for the API like [[present-table]], reading the readability of all their Collections at
  once."
  [tables]
  (let [readable-ids (into #{}
                           (comp (filter mi/can-read?) (map :id))
                           (t2/hydrate (into [] (comp (keep :collection) (distinct)) tables) :can_read))]
    (mapv (fn [table]
            (-> table
                (update :db dissoc :router_database_id)
                (m/update-existing :collection #(when (contains? readable-ids (:id %)) %))
                (update :schema str)))
          tables)))

(defn- format-fields-for-response [resp]
  (update resp :fields
          (fn [fields]
            (for [{:keys [values] :as field} fields]
              (if (seq values)
                (update field :values field-values/field-values->pairs)
                field)))))

(defenterprise filter-tables-by-data-model-perms
  "Given a list of tables, removes the ones for which the current user does not have data model editing permissions.
  Admin-only without the advanced-permissions feature. Data model reads, sensitive fields and FK targets rely on this
  filter alone, so it must keep nothing the user cannot edit."
  metabase-enterprise.advanced-permissions.common
  [tables]
  (if (mi/superuser?) tables (empty tables)))

(defn check-data-model-perms
  "Return `table`, or throw a 403 unless the current user has data model editing permissions for it."
  [table]
  (api/check-403 (first (filter-tables-by-data-model-perms [table]))))

(defn- can-access-table-for-query-metadata?
  "Returns true if the current user can access this table for query metadata.
  Uses can-read? which checks data permissions, metadata management permissions,
  and collection permissions for published tables."
  [table]
  (mi/can-read? (t2/hydrate table :can_read)))

(defn sensitive-fields-table-ids
  "IDs of the `tables` whose sensitive fields to list: none unless `include-sensitive-fields?`, and then only those the
  current user can edit the data model of."
  [include-sensitive-fields? tables]
  (if include-sensitive-fields?
    (into #{} (map :id) (filter-tables-by-data-model-perms tables))
    #{}))

(defn- nested-field? [{:keys [parent_id nfc_path]}]
  (or (some? parent_id) (seq nfc_path)))

(defn- fields-in-sensitive-columns
  "IDs of the `:fields` of `tables` that are nested in a column marked \"Do not include\". Reads the Fields of each
  Database at once, and only for the tables with nested Fields."
  [tables]
  (into #{}
        (mapcat (fn [[db-id tables]]
                  (let [tables (filter #(some nested-field? (:fields %)) tables)]
                    (when (seq tables)
                      (let [mp (lib-be/application-database-metadata-provider db-id)]
                        ;; warm the cache that `lib.metadata/nested-in-sensitive-column-pred` reads
                        (lib.metadata.protocols/metadatas mp {:lib/type           :metadata/column
                                                              :table-ids          (into #{} (map :id) tables)
                                                              :include-sensitive? true})
                        (for [table tables
                              :let  [hidden? (lib.metadata/nested-in-sensitive-column-pred mp (:id table))]
                              {:keys [id parent_id nfc_path]} (:fields table)
                              :when (hidden? {:id id, :parent-id parent_id, :nfc-path nfc_path})]
                          id))))))
        (group-by :db_id tables)))

(defn- remove-fields-in-sensitive-columns
  "Remove from `tables` the Fields nested in a column marked \"Do not include\", except in the tables with
  `sensitive-table-ids`, whose sensitive Fields the current user can see."
  [sensitive-table-ids tables]
  (let [hidden (fields-in-sensitive-columns (remove (comp sensitive-table-ids :id) tables))]
    (cond->> tables
      (seq hidden) (map (fn [table]
                          (update table :fields #(remove (comp hidden :id) %)))))))

(defn fetch-query-metadata*
  "Returns the query metadata used to power the Query Builder for the given `table`. `include-sensitive-fields?`,
  `include-hidden-fields?` and `include-editable-data-model?` can be either booleans or boolean strings."
  [table {:keys [include-sensitive-fields? include-hidden-fields? include-editable-data-model?]}]
  (api/check-404 table)
  (if include-editable-data-model?
    (check-data-model-perms table)
    (api/check-403 (can-access-table-for-query-metadata? table)))
  (let [include-sensitive-fields? (contains? (sensitive-fields-table-ids include-sensitive-fields? [table]) (:id table))
        hydration-keys            (cond-> [:db [:fields [:target :has_field_values] :has_field_values :dimensions :name_field]
                                           [:segments :definition_description] [:measures :definition_description] :metrics :collection
                                           :can_write]
                                    (premium-features/any-transforms-enabled?) (conj :transform))]
    (-> table
        (update :collection nil-if-unreadable)
        (#(apply t2/hydrate % hydration-keys))
        (#(first (remove-fields-in-sensitive-columns (if include-sensitive-fields? #{(:id table)} #{}) [%])))
        (m/dissoc-in [:db :details])
        format-fields-for-response
        present-table
        (update :fields (partial filter (fn [{visibility-type :visibility_type}]
                                          (case (keyword visibility-type)
                                            :hidden    include-hidden-fields?
                                            :sensitive include-sensitive-fields?
                                            true)))))))

(defn batch-fetch-query-metadatas*
  "Returns the query metadata used to power the Query Builder for the `table`s specified by `ids`.
  Options:
    - `include-sensitive-fields?` - if true, includes fields with visibility_type :sensitive for tables the current
      user can edit the data model of (default false)
    - `include-hidden-fields?` - if true, includes fields with visibility_type :hidden (default false)."
  ([ids]
   (batch-fetch-query-metadatas* ids nil))
  ([ids {:keys [include-sensitive-fields? include-hidden-fields?]}]
   (when (seq ids)
     (let [tables (t2/hydrate (warehouse-schema.db/tables ids) :can_read)
           tables (filter can-access-table-for-query-metadata? tables)
           sensitive-table-ids (sensitive-fields-table-ids include-sensitive-fields? tables)
           tables (->> (t2/hydrate tables [:fields [:target :has_field_values] :has_field_values :dimensions :name_field] :segments :measures :metrics)
                       (remove-fields-in-sensitive-columns sensitive-table-ids))]
       (for [table tables
             :let [excluded-visibility-types (cond-> #{}
                                               (not include-hidden-fields?)
                                               (conj :hidden)
                                               (not (contains? sensitive-table-ids (:id table)))
                                               (conj :sensitive))]]
         (-> table
             (m/dissoc-in [:db :details])
             format-fields-for-response
             present-table
             (update :fields #(remove (comp excluded-visibility-types :visibility_type) %))))))))

(defenterprise fetch-table-query-metadata
  "Returns the query metadata used to power the Query Builder for the given table `id`. `include-sensitive-fields?`,
  `include-hidden-fields?` and `include-editable-data-model?` can be either booleans or boolean strings."
  metabase-enterprise.sandbox.api.table
  [id opts]
  (fetch-query-metadata* (warehouse-schema.db/table id) opts))

(defenterprise batch-fetch-table-query-metadatas
  "Returns the query metadatas used to power the Query Builder for the tables specified by `ids`.
  Options:
    - `include-sensitive-fields?` - if true, includes fields with visibility_type :sensitive for tables the current
      user can edit the data model of (default false)
    - `include-hidden-fields?` - if true, includes fields with visibility_type :hidden (default false)."
  metabase-enterprise.sandbox.api.table
  [ids opts]
  (batch-fetch-query-metadatas* ids opts))

(defenterprise filter-sandboxed-fields
  "Filter `fields` to those visible to the current user under their column-restricting sandbox on `table-id`.
  OSS no-op; the real implementation lives in `metabase-enterprise.sandbox.api.column-filter`."
  metabase-enterprise.sandbox.api.column-filter
  [_table-id fields]
  fields)

(defenterprise batch-filter-sandboxed-fields
  "Filter the `{table-id => fields}` map per the current user's sandbox configuration.
  OSS no-op; the real implementation lives in `metabase-enterprise.sandbox.api.column-filter`."
  metabase-enterprise.sandbox.api.column-filter
  [fields-by-table]
  fields-by-table)

(defenterprise current-user-can-manage-schema-metadata?
  "Returns a boolean whether the current user has permission to edit table metadata for any tables in the schema.
  On OSS, this is only available to admins."
  metabase-enterprise.advanced-permissions.common
  [_db-id _schema-name]
  (mi/superuser?))

(defenterprise filter-schema-by-data-model-perms
  "Given a list of `{:db_id ... :schema ...}` maps, removes the ones for which the current user does not have data
  model editing permissions. Admin-only on OSS."
  metabase-enterprise.advanced-permissions.common
  [schemas]
  (if (mi/superuser?) schemas (empty schemas)))

(defenterprise filter-databases-by-data-model-perms
  "Given a list of databases, removes the ones for which the current user has no data model editing permissions. If
  the databases are hydrated with their tables, also removes the tables the user cannot edit. Admin-only on OSS."
  metabase-enterprise.advanced-permissions.common
  [dbs]
  (if (mi/superuser?) dbs (empty dbs)))

(defn can-read-schema?
  "Does the current user have permissions to know the schema with `schema-name` exists? (Do they have permissions to see
  at least some of its tables?)"
  [database-id schema-name]
  (or
   (contains? #{:query-builder :query-builder-and-native}
              (perms/some-table-in-schema-permission-for-user (perms/user-info api/*current-user-id*) :perms/create-queries database-id schema-name))
   (current-user-can-manage-schema-metadata? database-id schema-name)))

(defn readable-schemas
  "The `[database-id schema-name]` pairs among `schemas` of the schemas the current user can know exist, as
  [[can-read-schema?]] answers for each, in a number of queries that does not grow with the schemas of a Database."
  [schemas]
  (let [schemas   (vec (distinct schemas))
        values    (perms/some-table-in-schemas-permissions-for-user (perms/user-info api/*current-user-id*)
                                                                    :perms/create-queries schemas)
        queryable (into #{} (filter #(contains? #{:query-builder :query-builder-and-native} (get values %))) schemas)]
    (into queryable
          (map (juxt :db_id :schema))
          (filter-schema-by-data-model-perms (into []
                                                   (comp (remove queryable)
                                                         (map (fn [[db-id schema]] {:db_id db-id :schema schema})))
                                                   schemas)))))

(defn browsable-databases-honeysql-filter
  "The `:where` predicate selecting the databases a user may browse: excludes stubs (placeholder
   rows for in-progress database creation) and — unless `:include-analytics?` — the audit
   database, and restricts to non-router databases unless `:router-database-id` scopes to one
   router's destinations. The per-user read permission filter is applied separately by the caller.

   Excluding destination databases (`router_database_id` non-null — the same definition as
   `metabase-enterprise.database-routing.common/is-disallowed-destination-db-access?`) is a
   security boundary, not a nicety: a destination reached directly bypasses the router that would
   reroute a user to their own tenant, so a caller with a raw destination id could otherwise read
   another tenant's data. Keep this in sync with that definition."
  ([] (browsable-databases-honeysql-filter nil))
  ([{:keys [include-analytics? router-database-id]}]
   [:and
    [:= :is_stub false]
    (when-not include-analytics?
      [:= :is_audit false])
    (if router-database-id
      [:= :router_database_id router-database-id]
      [:= :router_database_id nil])]))

(defn database-schemas
  "Returns a list of all the schemas with tables found for the database `id`. Excludes schemas with no tables."
  [id {:keys [include-editable-data-model? include-hidden? can-query?]}]
  (let [filter-schemas (fn [schemas]
                         (if include-editable-data-model?
                           (->> schemas
                                (map (fn [s] {:db_id id :schema s}))
                                filter-schema-by-data-model-perms
                                (map :schema))
                           (let [readable (readable-schemas (map (fn [schema] [id schema]) schemas))]
                             (filter #(contains? readable [id %]) schemas))))
        filter-schemas-by-tables (fn [schemas]
                                   (if can-query?
                                     (let [tables (warehouse-schema.db/active-tables-for-database id)
                                           filtered-tables (filter mi/can-query? (t2/hydrate tables :can_query))
                                           allowed-schemas (set (map :schema filtered-tables))]
                                       (filter #(contains? allowed-schemas %) schemas))
                                     schemas))]
    (warehouses/get-database id {:include-editable-data-model? include-editable-data-model?})
    (->> (warehouse-schema.db/active-table-schemas id include-hidden?)
         filter-schemas
         filter-schemas-by-tables
         ;; for `nil` schemas return the empty string
         (map #(if (nil? %) "" %))
         distinct
         sort)))

(defn schema-tables-list
  "Returns the list of Tables in `schema` of the database `db-id` that are visible to the current user, permission-
  filtered and ordered by `display_name`. Read-checks the database and the schema unless
  `include-editable-data-model?` routes the filtering through data-model permissions instead."
  ([db-id schema]
   (schema-tables-list db-id schema {}))
  ([db-id schema {:keys [include-hidden? include-editable-data-model? can-query? include-measures?]}]
   (when-not include-editable-data-model?
     (api/read-check :model/Database db-id)
     (api/check-403 (can-read-schema? db-id schema)))
   (let [candidate-tables (if include-hidden?
                            (warehouse-schema.db/active-tables-in-schema db-id schema)
                            (warehouse-schema.db/active-visible-tables-in-schema db-id schema))
         filtered-tables  (cond->> (if include-editable-data-model?
                                     (filter-tables-by-data-model-perms candidate-tables)
                                     (mi/readable candidate-tables))
                            can-query? (#(t2/hydrate % :can_query))
                            can-query? (filter mi/can-query?))
         hydration-keys   (cond-> [:collection]
                            (premium-features/any-transforms-enabled?)   (conj :transform)
                            include-measures? (conj :measures))]
     (map #(update % :collection nil-if-unreadable)
          (apply t2/hydrate filtered-tables hydration-keys)))))
