(ns metabase.permissions-rest.data-permissions.graph
  "Code involving reading and writing the API-style data permission graph. This is the graph which we use to represent
  permissions when communicating with the frontend, which has different keys and a slightly different structure
  from the one returned by `metabase.models.data-permissions/data-permissions-graph`, which is based directly on the
  keys and values stored in the `data_permissions` table.

  Essentially, this is a translation layer between the graph used by the v1 permissions schema and the v2 permissions
  schema."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.audit-app.core :as audit]
   [metabase.permissions-rest.db :as permissions-rest.db]
   [metabase.permissions-rest.schema :as permissions-rest.schema]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.data-permissions :as data-permissions]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [toucan2.realize :as t2.realize]))

(set! *warn-on-reflection* true)

(mr/def ::opts
  [:map {:closed true}
   [:group-id  {:optional true} [:maybe pos-int?]]
   [:group-ids {:optional true} [:maybe [:sequential pos-int?]]]
   [:db-id     {:optional true} [:maybe pos-int?]]
   [:audit?    {:optional true} [:maybe :boolean]]
   [:perm-type {:optional true} [:maybe ::permissions.schema/data-permission-type]]])

;; See also: [[permissions.schema/data-permissions]]
(def ^:private ->api-keys
  {:perms/view-data             :view-data
   :perms/create-queries        :create-queries
   :perms/download-results      :download
   :perms/manage-table-metadata :data-model
   :perms/manage-database       :details
   :perms/transforms            :transforms})

(def ^:private ->api-vals
  {:perms/view-data             {:unrestricted           :unrestricted
                                 :legacy-no-self-service :legacy-no-self-service
                                 :blocked                :blocked}
   :perms/create-queries        {:query-builder-and-native :query-builder-and-native
                                 :query-builder            :query-builder
                                 :no                       :no}
   :perms/download-results      {:one-million-rows  :full
                                 :ten-thousand-rows :limited
                                 :no                nil}
   :perms/manage-table-metadata {:yes :all :no nil}
   :perms/manage-database       {:yes :yes :no :no}
   :perms/transforms            {:yes :yes :no :no}})

(defenterprise add-impersonations-to-permissions-graph
  "Augment the permissions graph with active connection impersonation policies. OSS implementation returns graph as-is."
  metabase-enterprise.impersonation.models
  [graph & [_opts]]
  graph)

(defenterprise add-sandboxes-to-permissions-graph
  "Augment the permissions graph with active connection impersonation policies. OSS implementation returns graph as-is."
  metabase-enterprise.sandbox.models.sandbox
  [graph & [_opts]]
  graph)

(mu/defn ellide? :- :boolean
  "If a table has the least permissive value for a perm type, leave it out."
  [type  :- ::permissions.schema/data-permission-type
   value :- ::permissions.schema/data-permission-value]
  (= (perms/least-permissive-data-perms-value type) value))

(defn- rename-or-ellide-kv
  "Renames a kv pair from the data-permissions-graph to an API-style data permissions graph (which we send to the client)."
  [[type value]]
  (when-not (ellide? type value)
    [(->api-keys type) ((->api-vals type) value)]))

(mr/def ::schema->table-id->perm-value
  [:map-of :string [:map-of nat-int? ::permissions.schema/data-permission-value]])

(mu/defn- api-table-perms
  "Helper to transform 'leaf' values with table-level schemas in the data permissions graph into an API-style data permissions value.
   Coalesces permissions at the schema level if all table-level permissions within a schema are identical."
  [type :- ::permissions.schema/data-permission-type
   schema->table-id->api-val :- ::schema->table-id->perm-value]
  (let [transform-val         (fn [perm-val] ((->api-vals type) perm-val))
        coalesce-or-transform (fn [table-id->perm]
                                (let [unique-perms (set (vals table-id->perm))]
                                  (if (= 1 (count unique-perms))
                                    ;; Coalesce to schema-level permission if all table perms are identical
                                    (transform-val (first unique-perms))
                                    ;; Otherwise, transform each table-level permission individually
                                    (into {} (map (fn [[table-id perm-val]]
                                                    [table-id (transform-val perm-val)])
                                                  (filter (fn [[_ perm-val]] (not (ellide? type perm-val)))
                                                          table-id->perm))))))]
    (->> (update-vals schema->table-id->api-val coalesce-or-transform)
         (filter second)
         (into {}))))

(defn- granular-perm-rename [perms perm-key legacy-path]
  (let [perm-value (get perms perm-key)]
    (when perm-value
      (cond
        (map? perm-value)
        (assoc-in {} legacy-path (api-table-perms perm-key perm-value))

        (not (ellide? perm-key perm-value))
        (assoc-in {} legacy-path ((->api-vals perm-key) perm-value))))))

(defn- rename-perm
  "Transforms a 'leaf' value with db-level or table-level perms in the data permissions graph into an API-style data permissions value.
  There's some tricks in here that ellide schema-level and table-level permissions values that are the most-permissive setting."
  [perm-map]
  (let [granular-keys [:perms/download-results :perms/manage-table-metadata
                       :perms/view-data :perms/create-queries]]
    (m/deep-merge
     (into {} (keep rename-or-ellide-kv (apply dissoc perm-map granular-keys)))
     (granular-perm-rename perm-map :perms/download-results [:download :schemas])
     (granular-perm-rename perm-map :perms/manage-table-metadata [:data-model :schemas])
     (granular-perm-rename perm-map :perms/view-data [:view-data])
     (granular-perm-rename perm-map :perms/create-queries [:create-queries]))))

(def ^:private admin-perms
  {:view-data      :unrestricted
   :create-queries :query-builder-and-native
   :download       {:schemas :full}
   :data-model     {:schemas :all}
   :details        :yes
   :transforms     :yes})

(def ^:private data-analyst-perms
  "Data Analysts have implicit manage-table-metadata permission for all databases."
  {:data-model {:schemas :all}})

(defn- add-admin-perms-to-permissions-graph
  "These are not stored in the data-permissions table, but the API expects them to be there (for legacy reasons), so here we populate it.
  For every db in the incoming graph, adds on admin permissions."
  [api-graph {:keys [db-id group-ids group-id audit?]}]
  (let [admin-group-id (u/the-id (perms/admin-group))
        db-ids         (if db-id [db-id] (permissions-rest.db/non-destination-database-ids (when-not audit? audit/audit-db-id)))]
    ;; Don't add admin perms when we're fetching the perms for a specific non-admin group or set of groups
    (if (or (= group-id admin-group-id)
            (contains? (set group-ids) admin-group-id)
            ;; If we're not filtering on specific group IDs, always include the admin group
            (and (nil? group-id)
                 (nil? (seq group-ids))))
      (reduce (fn [api-graph db-id]
                (assoc-in api-graph [admin-group-id db-id] admin-perms))
              api-graph
              db-ids)
      api-graph)))

(defn- add-data-analyst-perms-to-permissions-graph
  "Data Analysts have implicit manage-table-metadata permission for all databases.
  This is not stored in the data-permissions table, so we add it to the graph for the API."
  [api-graph {:keys [db-id group-ids group-id audit?]}]
  (let [data-analyst-group-id (u/the-id (perms/data-analyst-group))
        db-ids                (if db-id [db-id] (permissions-rest.db/non-destination-database-ids (when-not audit? audit/audit-db-id)))]
    ;; Don't add data analyst perms when we're fetching perms for a specific non-data-analyst group
    (if (or (= group-id data-analyst-group-id)
            (contains? (set group-ids) data-analyst-group-id)
            ;; If we're not filtering on specific group IDs, always include the data analyst group
            (and (nil? group-id)
                 (nil? (seq group-ids))))
      (reduce (fn [api-graph db-id]
                (update-in api-graph [data-analyst-group-id db-id]
                           #(merge % data-analyst-perms)))
              api-graph
              db-ids)
      api-graph)))

(defn- remove-empty-vals
  "Recursively walks a nested map from bottom-up, removing keys with nil or empty map values."
  [m]
  (if (map? m)
    (->> m
         (map (fn [[k v]] [k (remove-empty-vals v)]))
         (filter (fn [[_ v]] (not (or (nil? v) (and (map? v) (empty? v))))))
         (into {}))
    m))

(mr/def ::graph
  [:map-of [:int {:title "group-id" :min 0}]
   [:map-of [:int {:title "db-id" :min 0}]
    [:map-of ::permissions.schema/data-permission-type
     [:or
      ::permissions.schema/data-permission-value
      [:map-of [:string {:title "schema"}]
       [:map-of
        [:int {:title "table-id" :min 0}]
        ::permissions.schema/data-permission-value]]]]]])

(defn- collapse-uniform-view-data
  "If every table-level `:perms/view-data` value across every schema for a given (group, db) is the same
   scalar, collapse the schema/table map to that scalar at the db level. Without this, a newly-added DB
   whose tables are all uniformly `:blocked` (e.g. via the going-granular path during sync) is reported
   as a `{schema {table-id :blocked}}` map, which the frontend interprets as `granular`. Only applied to
   `:perms/view-data`; other granular perm types intentionally retain their map shape."
  [perm-type->value]
  (let [view-data-val (:perms/view-data perm-type->value)
        leaf-vals     (when (map? view-data-val)
                        (into #{} (mapcat vals) (vals view-data-val)))]
    (cond-> perm-type->value
      (= 1 (count leaf-vals))
      (assoc :perms/view-data (first leaf-vals)))))

(defn- data-perms-reducible
  "Reducible of the raw `data_permissions` rows for the given `opts`. Using a reducible (rather than realizing the full
  result set) keeps the row data out of memory -- we reduce each row into the graph as it streams from the app DB.
  Ordered by `(group_id, db_id)` so that all rows for a given (group, db) arrive contiguously, which lets
  [[reduce-into-graph]] finalize and compact each (group, db) perm-map without buffering the whole graph.

  Rows are fetched with a raw query rather than a model select, and realized one at a time: key access on unrealized
  result-set rows goes through toucan2's deferred-row machinery on every lookup, which benchmarked ~15x slower than
  realizing each row once and reading plain map keys. The raw query skips the model transforms, so `:type` and
  `:value` arrive as strings and are keywordized here."
  [{:keys [group-id group-ids db-id perm-type audit?]}]
  (eduction
   (map (fn [row]
          (-> (t2.realize/realize row)
              (update :type keyword)
              (update :value keyword))))
   (permissions-rest.db/data-permissions-reducible
    {:perm-type             perm-type
     :db-id                 db-id
     :group-id              group-id
     :group-ids             group-ids
     :excluded-database-id  (when-not audit? audit/audit-db-id)})))

(defn- add-perm
  "Reducing step that accumulates one `data_permissions` row's value into its (group, db) `perm-map`: a table-level
  row at `[perm-type schema table-id]`, a db-level row at `[::database-level perm-type]` until
  [[apply-database-level-values]] places it."
  [perm-map {:keys [schema table-id value] perm-type :type}]
  (let [path (if table-id
               [perm-type (or schema "") table-id]
               [::database-level perm-type])]
    (assoc-in perm-map path value)))

(defn- active-tables-by-database
  "The `:id` and `:schema` of each active table of the databases with `db-ids`, as `{db-id [table ...]}`."
  [db-ids]
  (group-by :db_id (filter :active (permissions-rest.db/tables-for-databases (set db-ids)))))

;; A perm type with both a db-level row and table-level rows is a state older releases could write (#68792).
(defn- apply-database-level-values
  "Moves the db-level values that [[add-perm]] set aside to `[perm-type]`. For a perm type that also has table-level
  values, each table value becomes the [[perms/coalesce]] of it and the db-level value. The perm type's value is the
  db-level value when every combined value equals it, else the table map; then `::fill` maps the perm type to its
  db-level value, which [[fill-tables-without-values]] gives the tables that have no value."
  [perm-map]
  (reduce-kv (fn [perm-map perm-type db-value]
               (if-let [schema->table->value (get perm-map perm-type)]
                 (let [combined (update-vals schema->table->value
                                             (fn [table->value]
                                               (update-vals table->value #(perms/coalesce perm-type [db-value %]))))]
                   (if (every? #{db-value} (mapcat vals (vals combined)))
                     (assoc perm-map perm-type db-value)
                     (-> perm-map
                         (assoc perm-type combined)
                         (assoc-in [::fill perm-type] db-value))))
                 (assoc perm-map perm-type db-value)))
             (dissoc perm-map ::database-level)
             (::database-level perm-map)))

(defn- fill-tables-without-values
  "Gives each of `tables` (`{:id :schema}` maps) that has no value of a perm type in `perm-map`'s `::fill` the db-level
  value `::fill` holds for it, and removes `::fill`."
  [perm-map tables]
  (reduce-kv (fn [perm-map perm-type db-value]
               (reduce (fn [perm-map {:keys [id schema]}]
                         (update-in perm-map [perm-type (or schema "") id] #(or % db-value)))
                       perm-map
                       tables))
             (dissoc perm-map ::fill)
             (::fill perm-map)))

(defn- reduce-into-graph
  "Builds the nested `group-id -> db-id -> <perm-map>` graph by streaming `reducible`, applying `finalize` (e.g. collapse
  + rename + prune) to each (group, db)'s perm-map and dropping it if `finalize` empties it. `database-tables` is a
  function of a set of database ids returning their active tables as `{db-id [{:id :schema} ...]}`; it is called once,
  for the databases where a perm type has both a db-level row and table-level rows that the db-level value does not
  cover.

  `reducible` MUST be ordered by `(group_id, db_id)` so each (group, db)'s rows arrive contiguously: we accumulate one
  raw perm-map at a time and commit it as soon as its group ends, so the full raw table-level graph -- which can be on
  the order of a gigabyte -- is never materialized. (Buffering and grouping after the fact, e.g. via `partition-by`,
  would materialize the whole result set.) Only the perm-maps that need their database's tables wait for the end."
  ([reducible finalize]
   (reduce-into-graph reducible finalize active-tables-by-database))
  ([reducible finalize database-tables]
   (let [add-to-graph (fn [graph path perm-map]
                        (let [perm-map (finalize perm-map)]
                          (cond-> graph (seq perm-map) (assoc-in path perm-map))))
         commit       (fn [[graph pending] path perm-map]
                        (if (nil? path)
                          [graph pending]
                          (let [perm-map (apply-database-level-values perm-map)]
                            (if (::fill perm-map)
                              [graph (conj pending [path perm-map])]
                              [(add-to-graph graph path perm-map) pending]))))
         [graph+pending last-path perm-map]
         (reduce (fn [[graph+pending last-path perm-map] row]
                   (let [row-path [(:group-id row) (:db-id row)]]
                     (if (= row-path last-path)
                       ;; same (group, db) as the previous row: keep accumulating
                       [graph+pending last-path (add-perm perm-map row)]
                       ;; new (group, db): commit the finished group, then start the next one
                       [(commit graph+pending last-path perm-map) row-path (add-perm {} row)])))
                 [[{} []] nil nil]
                 reducible)
         [graph pending] (commit graph+pending last-path perm-map)
         db-id->tables   (when (seq pending)
                           (database-tables (into #{} (map (fn [[[_group-id db-id]]] db-id)) pending)))]
     (reduce (fn [graph [[_group-id db-id :as path] perm-map]]
               (add-to-graph graph path (fill-tables-without-values perm-map (get db-id->tables db-id))))
             graph
             pending))))

(mu/defn data-permissions-graph :- ::graph
  "Returns a tree representation of all data permissions. Can be optionally filtered by group ID, database ID,
  and/or permission type. This is intended to power the permissions editor in the admin panel, and should not be used
  for permission enforcement, as it will read much more data than necessary."
  [& {:as opts} :- [:maybe ::opts]]
  (reduce-into-graph (data-perms-reducible opts) collapse-uniform-view-data))

(defn- maybe-hide-tenant-groups [groups]
  (apply dissoc groups (perms/hidden-tenant-group-ids (keys groups))))

(mu/defn api-graph :- ::permissions-rest.schema/data-permissions-graph
  "Converts the backend representation of the data permissions graph to the representation we send over the API. Mainly
  renames permission types and values from the names stored in the database to the ones expected by the frontend.
  - Converts DB key names to API key names
  - Converts DB value names to API value names
  - Nesting: see [[rename-perm]] to see which keys in `graph` affect which paths in the api permission-graph
  - Adds sandboxed entries, and impersonations to graph
  - Hides tenant-group entries when the Tenants feature is disabled, mirroring the visibility rules used by the
    permissions group listing endpoints."
  ([]
   (api-graph {}))

  ([& {:as opts} :- [:maybe ::opts]]
   {:revision (perms/latest-permissions-revision-id)
    :groups (-> (reduce-into-graph (data-perms-reducible opts)
                                   (fn [perm-map]
                                     (-> perm-map
                                         collapse-uniform-view-data
                                         rename-perm
                                         remove-empty-vals)))
                (add-sandboxes-to-permissions-graph opts)
                (add-impersonations-to-permissions-graph opts)
                (add-admin-perms-to-permissions-graph opts)
                (add-data-analyst-perms-to-permissions-graph opts)
                (maybe-hide-tenant-groups))}))

;;; ---------------------------------------- Updating permissions -----------------------------------------------------

(defenterprise delete-sandboxes-for-permissions-change!
  "Delete GTAPs (sandboxes) that are no longer needed after the permissions graph is updated. This is EE-specific --
  OSS impl is a no-op, since sandboxes are an EE-only feature."
  metabase-enterprise.sandbox.models.permissions.delete-sandboxes
  [_])

(defenterprise delete-connection-impersonations-for-permissions-change!
  "Delete connection impersonation policies that are no longer needed after the permissions graph is updated. This is
  EE-specific -- OSS impl is a no-op, since connection impersonation is an EE-only feature."
  metabase-enterprise.impersonation.models
  [_])

(defn ee-permissions-exception
  "Exception to throw when a permissions operation fails due to missing Enterprise Edition code, or missing a valid
   token with the advanced-permissions feature."
  [perm-type]
  (ex-info
   (tru "The {0} permissions functionality is only enabled if you have a premium token with the advanced-permissions feature."
        (str/replace (name perm-type) "-" " "))
   {:status-code 402}))

;; Bulk update implementation ====================================================================================
;; Instead of iterating over groups x dbs x perm-types x schemas and making individual DB calls,
;; this implementation:
;; 1. Pre-fetches all tables and current permissions in bulk (2 queries)
;; 2. Uses pure functions to compute the desired state
;; 3. Diffs desired vs current to produce minimal inserts/deletes
;; 4. Applies changes in bulk (2 queries)

(def ^:private api-val->db-val
  {:view-data      {:unrestricted           :unrestricted
                    :impersonated           :unrestricted
                    :sandboxed              :unrestricted
                    :legacy-no-self-service :legacy-no-self-service
                    :blocked                :blocked}
   :create-queries {:query-builder-and-native :query-builder-and-native
                    :query-builder            :query-builder
                    :no                       :no}
   :download       {:full    :one-million-rows
                    :limited :ten-thousand-rows
                    :none    :no}
   :data-model     {:all  :yes
                    :none :no}
   :details        {:yes :yes :no :no}
   :transforms     {:yes :yes :no :no}})

(def ^:private api-key->perm-type
  {:view-data      :perms/view-data
   :create-queries :perms/create-queries
   :download       :perms/download-results
   :data-model     :perms/manage-table-metadata
   :details        :perms/manage-database
   :transforms     :perms/transforms})

(defn- resolve-api-value
  "Translates an API permission value for a single [group-id db-id api-key] into a map of
   {table-id-or-nil {:perm_value v :schema_name s}}. A nil key means db-level."
  [api-key api-value db-id tables-by-db-schema]
  (let [raw-value (if (#{:download :data-model} api-key)
                    (:schemas api-value)
                    api-value)]
    (if (keyword? raw-value)
      {nil {:perm_value  (get-in api-val->db-val [api-key raw-value])
            :schema_name nil}}
      (into {}
            (mapcat
             (fn [[schema-str schema-val]]
               (let [db-schema (not-empty schema-str)]
                 (if (keyword? schema-val)
                   (map (fn [{:keys [id schema]}]
                          [id {:perm_value  (get-in api-val->db-val [api-key schema-val])
                               :schema_name schema}])
                        (get tables-by-db-schema [db-id db-schema]))
                   (map (fn [[table-id table-val]]
                          [table-id {:perm_value  (get-in api-val->db-val [api-key table-val])
                                     :schema_name db-schema}])
                        schema-val)))))
            raw-value))))

(defn- add-implications:db-level
  [desired group-id db-id perm-type db-value]
  (reduce (fn [desired {:keys [applies? implied-type implied-value]}]
            (cond-> desired
              (applies? db-value)
              (update [group-id db-id implied-type]
                      #(merge % {nil {:perm_value implied-value :schema_name nil}}))))
          desired
          (perms/permission-implications perm-type false)))

(defn- add-implications:table-level
  [desired group-id db-id perm-type table-entries]
  (reduce (fn [desired {:keys [applies? implied-type implied-value database-wide?]}]
            (cond
              (not database-wide?)
              (update desired [group-id db-id implied-type]
                      #(merge %
                              (into {}
                                    (keep (fn [[tid {:keys [perm_value schema_name]}]]
                                            (when (applies? perm_value)
                                              [tid {:perm_value implied-value :schema_name schema_name}])))
                                    table-entries)))

              (some (comp applies? :perm_value) (vals table-entries))
              (update desired [group-id db-id implied-type]
                      #(merge % {nil {:perm_value implied-value :schema_name nil}}))

              :else
              desired))
          desired
          (perms/permission-implications perm-type true)))

(defn- add-implications
  "Given a desired-state map and entries just added for a perm-type, merges in implied permission changes.
   Implications from later-processed perm-types override earlier values."
  [desired group-id db-id perm-type entries]
  (let [has-db-level? (contains? entries nil)
        db-value      (get-in entries [nil :perm_value])
        table-entries (dissoc entries nil)]
    (cond
      has-db-level?          (add-implications:db-level desired group-id db-id perm-type db-value)
      (empty? table-entries) desired
      :else                  (add-implications:table-level desired group-id db-id perm-type table-entries))))

(defn- compute-desired-state
  "Process the API graph changes in dependency order, producing a desired-state map of
   {[group-id db-id perm-type] {table-id-or-nil {:perm_value v :schema_name s}}}."
  [graph tables-by-db-schema]
  (reduce
   (fn [desired [group-id db-id api-key api-value]]
     (let [perm-type (api-key->perm-type api-key)
           entries   (resolve-api-value api-key api-value db-id tables-by-db-schema)]
       (-> desired
           (update [group-id db-id perm-type] #(merge % entries))
           (add-implications group-id db-id perm-type entries))))
   {}
   (for [[group-id group-changes] graph
         [db-id db-changes] group-changes
         api-key [:details :data-model :download :transforms :create-queries :view-data]
         :let [api-value (get db-changes api-key)]
         :when api-value]
     [group-id db-id api-key api-value])))

(defn- expand-to-table-level
  "Expands a db-level permission value to table-level entries for all tables in the db.
   :query-builder-and-native becomes :query-builder per table since it can only be db-level."
  [perm-value all-tables]
  (let [table-value (perms/table-level-value perm-value)]
    (into {}
          (map (fn [{:keys [id schema]}]
                 [id {:perm_value table-value :schema_name schema}]))
          all-tables)))

(defn- table-permissions-map [current-rows]
  (into {}
        (keep (fn [{:keys [table_id perm_value schema_name] :as _row}]
                (when table_id
                  [table_id
                   {:perm_value  perm_value
                    :schema_name schema_name}])))
        current-rows))

(defn- perms->base-state
  "The current value of each table, `{table-id {:perm_value v :schema_name s}}`. With a db-level row, a table that also
  has a row of its own gets the [[perms/coalesce]] of both, as permission checks give it."
  [perm-type current-rows current-db-row all-tables]
  (if current-db-row
    (let [db-value (:perm_value current-db-row)]
      (merge (expand-to-table-level db-value all-tables)
             (update-vals (table-permissions-map current-rows)
                          (fn [entry]
                            (update entry :perm_value
                                    #(perms/table-level-value (perms/coalesce perm-type [db-value %])))))))
    (table-permissions-map current-rows)))

(defn- finalize-tuple
  "For a single [group-id db-id perm-type], compute the final desired DataPermissions rows.
   Merges desired entries with current state for unmentioned tables, then coalesces if possible.

   Coalescing rules (matching legacy behavior):
   - Explicit db-level desired (nil key, no table overrides) → always db-level
   - Mixed (db-level default + table overrides) where all values same → coalesce to db-level
   - Table-level desired, current was db-level, all values match current → keep db-level (no-op)
   - Otherwise → table-level rows"
  [group-id db-id perm-type desired-entries current-rows all-tables]
  (let [has-db-level?  (contains? desired-entries nil)
        table-entries  (dissoc desired-entries nil)]
    (if (and has-db-level? (empty? table-entries))
      [{:perm_type   perm-type
        :group_id    group-id
        :perm_value  (:perm_value (desired-entries nil))
        :db_id       db-id}]
      (let [current-db-row (first (filter #(nil? (:table_id %)) current-rows))
            base-state     (if has-db-level?
                             (expand-to-table-level (:perm_value (desired-entries nil)) all-tables)
                             (perms->base-state perm-type current-rows current-db-row all-tables))
            final-state    (merge base-state table-entries)
            values         (into #{} (map :perm_value) (vals final-state))
            all-same?      (and (= 1 (count values))
                                (seq all-tables)
                                (= (count final-state) (count all-tables)))
            coalesce?      (and all-same?
                                (or has-db-level?
                                    (and current-db-row
                                         (= (first values) (:perm_value current-db-row)))))]
        (if coalesce?
          [{:perm_type   perm-type
            :group_id    group-id
            :perm_value  (first values)
            :db_id       db-id}]
          (mapv (fn [[table-id {:keys [perm_value schema_name]}]]
                  {:perm_type   perm-type
                   :group_id    group-id
                   :perm_value  perm_value
                   :db_id       db-id
                   :table_id    table-id
                   :schema_name schema_name})
                final-state))))))

(def ^:private row-signature
  (juxt :perm_type :perm_value :table_id :schema_name))

(defn- rows-match?
  "Check if the current rows already represent the desired state (no changes needed)."
  [current-rows desired-rows]
  (= (into #{} (map row-signature) current-rows)
     (into #{} (map row-signature) desired-rows)))

(defn- active-table-values
  "The `perm-type` value of each of `active-tables` in `rows`: the [[perms/coalesce]] of its own row and the
  database-level row, as permission checks give it, or the one of the two that exists."
  [perm-type rows active-tables]
  (let [db-value        (some #(when-not (:table_id %) (:perm_value %)) rows)
        table-id->value (into {} (keep (fn [{:keys [table_id perm_value]}] (when table_id [table_id perm_value]))) rows)]
    (into {} (map (fn [{:keys [id]}]
                    [id (if-let [own-value (table-id->value id)]
                          (if db-value (perms/coalesce perm-type [db-value own-value]) own-value)
                          db-value)]))
          active-tables)))

(defn- keeps-active-table-values?
  "Whether `current-rows` hold rows of inactive tables and `desired-rows` change no value of the active tables."
  [perm-type current-rows desired-rows all-tables]
  (let [inactive-ids  (into #{} (comp (remove :active) (map :id)) all-tables)
        active-tables (filter :active all-tables)]
    (and (some (comp inactive-ids :table_id) current-rows)
         (= (active-table-values perm-type current-rows active-tables)
            (active-table-values perm-type desired-rows active-tables)))))

(defn- compute-diff
  "Given the desired state, current permissions index, and tables-by-db,
   returns {:to-delete [id ...] :to-insert [row-map ...]}, keeping the rows of a tuple whose active tables keep their values."
  [desired-state current-perms-index tables-by-db]
  (reduce-kv
   (fn [acc [group-id db-id perm-type] desired-entries]
     (let [current-rows (get current-perms-index [group-id db-id perm-type] [])
           all-tables   (get tables-by-db db-id [])
           desired-rows (finalize-tuple group-id db-id perm-type desired-entries current-rows all-tables)]
       (if (or (rows-match? current-rows desired-rows)
               (keeps-active-table-values? perm-type current-rows desired-rows all-tables))
         acc
         (-> acc
             (update :to-delete into (keep :id) current-rows)
             (update :to-insert into desired-rows)))))
   {:to-delete [] :to-insert []}
   desired-state))

(defn- validate-blocked-permissions!
  [graph]
  (doseq [[_group-id group-changes] graph
          [_db-id db-changes] group-changes]
    (when (= (:view-data db-changes) :blocked)
      (when-not (premium-features/has-feature? :advanced-permissions)
        (throw (ee-permissions-exception :blocked))))))

(defn- check-data-analyst-locked-permissions
  "Check that we're not modifying data-model permission for the Data Analysts group.
   Data Analysts always have full data-model (manage-table-metadata) permissions."
  [group-updates]
  (let [data-analyst-group-id (u/the-id (perms/data-analyst-group))]
    (when-let [da-updates (get group-updates data-analyst-group-id)]
      (doseq [[_db-id db-changes] da-updates]
        (when (and (contains? db-changes :data-model)
                   (not= (:data-model db-changes) (:data-model data-analyst-perms)))
          (throw (ex-info (tru "You cannot modify the data model permission for the ''{0}'' group."
                               (:name (perms/data-analyst-group)))
                          {:status-code 400})))))))

(defn- check-transforms-permissions!
  [graph current-perms]
  (doseq [[group-id db-updates] graph
          [db-id db-changes] db-updates
          :when (= (:transforms db-changes) :yes)]
    (let [create-queries (if (contains? db-changes :create-queries)
                           (:create-queries db-changes)
                           (some (fn [{:keys [table_id perm_value]}]
                                   (when (nil? table_id) perm_value))
                                 (get current-perms [group-id db-id :perms/create-queries])))]
      (when (not= create-queries :query-builder-and-native)
        (throw (ex-info (tru "Transforms permission requires \"Query builder and native\" data access for the database.")
                        {:status-code 400}))))))

(defenterprise check-native-access-without-sandboxes!
  "Throw a 400 if a group in `native-group-db-ids`, a set of `[group-id db-id]` pairs being granted native query
  access, would also have a sandbox on that database once `graph` is applied. OSS impl is a no-op, since sandboxes are
  an EE-only feature."
  metabase-enterprise.sandbox.models.permissions.delete-sandboxes
  [_graph _native-group-db-ids])

(defn- check-native-access-compatible-with-sandboxes!
  "Native queries bypass sandboxing, so a group can't be granted native access to a database it has a sandbox on.
  Sandboxing a Table for a group that already has native access is fine: creating the sandbox revokes it."
  [graph]
  (check-native-access-without-sandboxes!
   graph
   (into #{}
         (for [[group-id db-updates] graph
               [db-id db-changes]    db-updates
               :when                 (= :query-builder-and-native (:create-queries db-changes))]
           [group-id db-id]))))

(defn check-audit-db-permissions
  "Check that the changes coming in does not attempt to change audit database permission. Admins should
  change these permissions implicitly via collection permissions."
  [group-updates]
  (let [changes-ids (->> group-updates
                         vals
                         (map keys)
                         (apply concat))]
    (when (some #{audit/audit-db-id} changes-ids)
      (throw (ex-info (tru "Audit database permissions can only be changed by updating audit collection permissions.")
                      {:status-code 400})))))

(mu/defn update-data-perms-graph!*
  "Takes an API-style perms graph and sets the permissions in the database accordingly.
   Uses bulk operations to minimize database round-trips."
  ([graph :- [:map-of
              ::permissions-rest.schema/group-id
              [:maybe [:map-of ::permissions-rest.schema/id ::permissions-rest.schema/db-perms]]]]
   (let [affected-group-ids  (keys graph)
         affected-db-ids     (into #{} (mapcat keys) (vals graph))
         all-tables          (when (seq affected-db-ids)
                               (permissions-rest.db/tables-for-databases affected-db-ids))
         tables-by-db-schema (group-by (juxt :db_id :schema) all-tables)
         tables-by-db        (group-by :db_id all-tables)
         current-perms       (or (perms/index-database-permissions affected-group-ids affected-db-ids) {})
         desired-state       (compute-desired-state graph tables-by-db-schema)
         {:keys [to-delete to-insert]} (compute-diff desired-state current-perms tables-by-db)]
     (validate-blocked-permissions! graph)
     (check-transforms-permissions! graph current-perms)
     (check-native-access-compatible-with-sandboxes! graph)
     (when (seq to-delete)
       (data-permissions/delete-data-permissions! to-delete))
     (when (seq to-insert)
       (data-permissions/create-data-permissions! to-insert))))

  ;; The following arity is provided solely for convenience for tests/REPL usage
  ([ks        :- [:vector [:or :int :string :keyword]]
    new-value :- [:or
                  ::permissions.schema/data-permission-value
                  [:map-of ::permissions.schema/data-permission-type ::permissions.schema/data-permission-value]
                  [:ref ::permissions-rest.schema/schemas]
                  [:ref ::permissions-rest.schema/db-perms]]]
   (-> (api-graph)
       :groups
       (assoc-in ks new-value)
       update-data-perms-graph!*)))

(mu/defn update-data-perms-graph!
  "Takes an API-style perms graph and sets the permissions in the database accordingly. Additionally ensures
  impersonations and sandboxes are consistent if necessary."
  ([graph-updates :- ::permissions-rest.schema/data-permissions-graph]
   (when (seq graph-updates)
     (perms/with-global-permissions-lock
       (let [group-updates (:groups graph-updates)]
         (check-data-analyst-locked-permissions group-updates)
         (check-audit-db-permissions group-updates)
         (update-data-perms-graph!* group-updates)
         (delete-connection-impersonations-for-permissions-change! group-updates)
         (delete-sandboxes-for-permissions-change! group-updates)))))

  ;; The following arity is provided solely for convenience for tests/REPL usage
  ([ks        :- [:vector [:or :int :string :keyword]]
    new-value :- [:or
                  ::permissions.schema/data-permission-value
                  [:map-of ::permissions.schema/data-permission-type ::permissions.schema/data-permission-value]
                  [:ref ::permissions-rest.schema/schemas]
                  [:ref ::permissions-rest.schema/db-perms]]]
   (-> (api-graph)
       (assoc-in (cons :groups ks) new-value)
       update-data-perms-graph!)))
