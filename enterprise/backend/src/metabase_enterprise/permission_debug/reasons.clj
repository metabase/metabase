(ns metabase-enterprise.permission-debug.reasons
  "The reasons behind a permission debugging answer, per group: what each group the person is in gives on a Collection
  and on the Tables a query reads, which row and column security, connection impersonation and database routing
  apply to them."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.permission-debug.db :as permission-debug.db]
   [metabase.api-keys.core :as api-keys]
   [metabase.api.common :as api]
   [metabase.permissions.core :as perms]
   [metabase.query-permissions.core :as query-perms]
   [metabase.request.core :as request]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.match :as match]))

(def ^:private router-sentinel
  "The routing attribute value that keeps a person's queries on the router database itself."
  "__METABASE_ROUTER__")

(def ^:private collection-values
  {:read-and-write :curate
   :read           :view
   :none           :none})

(def ^:private table-permission-types
  {:view-data        :perms/view-data
   :create-queries   :perms/create-queries
   :download-results :perms/download-results})

(defn- group-names
  "A map of group id to the name an admin sees for each of `groups`."
  [groups]
  (let [using-tenants? (boolean (setting/get :use-tenants))]
    (into {} (map (fn [group] [(:id group) (perms/group-display-name group using-tenants?)])) groups)))

(defn- by-group
  "One `{:group-id :group-name :value :applies?}` per group of `groups`, with `value-of` giving the group's value
  (a keyword) and `applies?` marking the groups whose value is `effective`, unless that is `nothing`."
  [groups names value-of effective nothing]
  (mapv (fn [{:keys [id]}]
          (let [value (value-of id)]
            {:group-id   id
             :group-name (get names id)
             :value      (name value)
             :applies?   (and (= value effective) (not= value nothing))}))
        groups))

;;; ------------------------------------------------ Collection --------------------------------------------------

(def ^:private collection-ranks
  "Collection access levels, the most permissive lowest."
  {:read-and-write 0 :read 1 :none 2})

(defn- collections-group-reads
  "The access, `:read-and-write`, `:read` or `:none`, that each group of `group-ids` gives on each of the Collections
  with `collection-ids` (nil: the root Collection), as `{collection-id {group-id access}}`, from one query."
  [group-ids collection-ids]
  (let [paths  (into {}
                     (map (fn [collection-id]
                            (let [target (or collection-id {:metabase.collections.models.collection.root/is-root? true
                                                            :namespace                                            nil})]
                              [collection-id [(perms/collection-readwrite-path target)
                                              (perms/collection-read-path target)]])))
                     collection-ids)
        grants (set (when (seq paths)
                      (permission-debug.db/collection-grant-objects (set group-ids) (into [] (mapcat val) paths))))]
    (update-vals paths
                 (fn [[writes reads]]
                   (into {}
                         (map (fn [group-id]
                                [group-id (cond
                                            (grants [group-id writes]) :read-and-write
                                            (grants [group-id reads])  :read
                                            :else                      :none)]))
                         group-ids)))))

(defn- collection-group-reads
  "The access that each group of `group-ids` gives on the Collection with `collection-id` (nil: the root Collection),
  as `{group-id access}`."
  [group-ids collection-id]
  (get (collections-group-reads group-ids [collection-id]) collection-id))

(defn- collection-summary
  "The id and name of the Collection with `collection-id` (nil: the root Collection), and what gives access to it by a
  rule and not by a group: `:personal?` when it is someone's personal Collection, `:in-personal?` when it is in one,
  and `:tenant?` when it is a tenant Collection or in one."
  [collection-id]
  (let [collection (some-> collection-id permission-debug.db/collection)]
    {:collection-id collection-id
     :name          (if collection-id (:name collection) (tru "Our analytics"))
     :personal?     (some? (:personal_owner_id collection))
     :in-personal?  (and (nil? (:personal_owner_id collection)) (boolean (:is_personal collection)))
     :tenant?       (= "tenant-specific" (some-> collection :namespace name))}))

(defn collection-reasons
  "What each group of the User with `user-id` gives on the Collection with `collection-id` (nil: the root Collection),
  and the User's own access. `:by-rule` is true when the User has access that no group gives, as a personal or tenant
  Collection does, and `:personal?` when the Collection is someone's personal Collection."
  [user-id collection-id]
  (let [groups     (permission-debug.db/user-groups user-id)
        names      (group-names groups)
        group-read (collection-group-reads (map :id groups) collection-id)
        effective  (get (perms/collection-permissions-for-user (perms/user-info user-id) [collection-id]
                                                               {:root-namespace nil})
                        collection-id)
        value-of   (comp collection-values group-read)]
    (assoc (collection-summary collection-id)
           :value         (name (collection-values effective))
           :by-rule       (and (not= :none effective)
                               (every? #(= :none (group-read (:id %))) groups))
           :groups        (by-group groups names value-of (collection-values effective) :none))))

;;; --------------------------------------------------- Tables ---------------------------------------------------

(defn- column-label
  "How a Sandbox's remapping target reads: `Table.Field` for a Field, else the name the target gives."
  [field-labels target]
  (let [field-id (if (integer? target)
                   target
                   (match/match-one target [:field (id :guard pos-int?) _] id))]
    (or (get field-labels field-id)
        (when (string? target) target)
        (match/match-one target [:variable [:template-tag tag-name]] (name tag-name))
        "")))

(defn- sandbox-reasons
  "The row and column security `sandboxes` of the groups, each with the person's attribute values."
  [sandboxes names enforced-ids attributes]
  (let [field-ids    (into #{} (comp (mapcat (comp vals :attribute_remappings))
                                     (keep #(if (integer? %) % (match/match-one % [:field (id :guard pos-int?) _] id))))
                           sandboxes)
        field-labels (permission-debug.db/field-labels field-ids)]
    (mapv (fn [{:keys [id group_id table_id card_id attribute_remappings]}]
            {:sandbox-id       id
             :table-id         table_id
             :group-id         group_id
             :group-name       (get names group_id)
             :enforced?        (contains? enforced-ids id)
             :columns-limited? (some? card_id)
             :filters          (mapv (fn [[attribute target]]
                                       {:attribute attribute
                                        :value     (some-> (get attributes attribute) str)
                                        :column    (column-label field-labels target)
                                        :missing?  (nil? (get attributes attribute))})
                                     attribute_remappings)})
          sandboxes)))

(defn- table-header
  "The ids and names of a Table row of [[permission-debug.db/tables-with-database]]."
  [{:keys [id db_id db_name schema name]}]
  {:table-id id :db-id db_id :db-name db_name :schema schema :name name})

(defn- table-entry
  "One Table's entry: what each group gives for each kind of table permission, and its Sandboxes. `user-values` is
  `{perm-type {table-id value}}`, what the person has on each Table."
  [groups names user-values group-values sandboxes {:keys [id] :as table}]
  (let [permissions (into {}
                          (map (fn [[kind perm-type]]
                                 (let [effective (get-in user-values [perm-type id])]
                                   [kind {:value  (name effective)
                                          :groups (by-group groups names #(get-in group-values [perm-type % id])
                                                            effective
                                                            (perms/least-permissive-data-perms-value perm-type))}])))
                          table-permission-types)]
    (merge (table-header table)
           permissions
           {:sandboxes (filterv #(= id (:table-id %)) sandboxes)})))

(def ^:private download-ranks
  "Download results levels, the most permissive lowest."
  {:one-million-rows 0, :ten-thousand-rows 1, :no 2})

(defn sql-download-groups
  "What holds each group of the User with `user-id` back when SQL results from the Database with `database-id` are
  downloaded: `{:group-id :group-name :value :limiting-table}`, the most permissive group first. `:value` is the
  group's lowest Download results level on any active Table, and `:limiting-table` names the first Table by name that
  has it, or is nil when every Table has the same level."
  [user-id database-id]
  (let [tables    (->> (permission-debug.db/tables-with-database
                        (set (permission-debug.db/active-table-ids-of-database database-id)))
                       (sort-by :name))
        table->db (into {} (map (juxt :id :db_id)) tables)
        groups    (permission-debug.db/user-groups user-id)
        names     (group-names groups)]
    (->> (for [{group-id :id} groups
               :let  [levels (perms/table-permissions-for-groups #{group-id} :perms/download-results table->db)
                      lowest (last (sort-by download-ranks (vals levels)))]
               :when lowest]
           {:group-id       group-id
            :group-name     (get names group-id)
            :value          (name lowest)
            :limiting-table (when-not (apply = (vals levels))
                              (some #(when (= lowest (get levels (:id %))) (:name %)) tables))})
         (sort-by (comp download-ranks keyword :value))
         vec)))

(defn- policy-conflict
  "Why Metabase refuses each query on a Database of a person, as the impersonation driver decides it, or nil.
  `impersonations` are the ConnectionImpersonations of the person's groups on the Database, `enforced` those of them
  in effect, and `sandboxed?` is true when row and column security applies to the person on any Table of the
  Database.

  - `sandbox-and-impersonation`: row and column security applies, and a group has a connection impersonation.
  - `impersonation-attributes`: the connection impersonations in effect use different login attributes."
  [sandboxed? impersonations enforced]
  (cond
    (and sandboxed? (seq impersonations))              "sandbox-and-impersonation"
    (< 1 (count (into #{} (map :attribute) enforced))) "impersonation-attributes"))

(defn- with-conflicts
  "`impersonation-rows`, the reasons of `impersonations`, each with the `:conflict` of its Database as
  [[policy-conflict]] gives it, when there is one. `enforced` are those of `impersonations` in effect, and
  `sandboxed?` answers for a Database id."
  [impersonation-rows impersonations enforced sandboxed?]
  (let [of-db     (fn [rows db-id] (filter #(= db-id (:db_id %)) rows))
        conflicts (into {}
                        (map (fn [db-id]
                               [db-id (policy-conflict (sandboxed? db-id) (of-db impersonations db-id)
                                                       (of-db enforced db-id))]))
                        (distinct (map :db_id impersonations)))]
    (mapv #(m/assoc-some % :conflict (get conflicts (:db-id %))) impersonation-rows)))

(defn- impersonation-reasons
  "The ConnectionImpersonations of the groups with `group-ids` on the Databases with `database-ids`, with the person's
  attribute values, whether each is in effect, and the `:conflict` of its Database. Call it with the person as the
  current user: an admin has none in effect."
  [group-ids names database-ids database-names attributes]
  (let [impersonations (permission-debug.db/impersonations group-ids database-ids)
        enforced       (when-not api/*is-superuser?*
                         (perms/enforced-impersonations-for-groups impersonations group-ids))
        enforced-ids   (into #{} (map :id) enforced)]
    (with-conflicts
      (mapv (fn [{:keys [id db_id group_id attribute]}]
              {:db-id      db_id
               :db-name    (get database-names db_id)
               :group-id   group_id
               :group-name (get names group_id)
               :attribute  attribute
               :value      (some-> (get attributes attribute) str)
               :missing?   (nil? (get attributes attribute))
               :enforced?  (contains? enforced-ids id)})
            impersonations)
      impersonations
      enforced
      perms/sandboxed-user-for-db?)))

(defn- route-reasons
  "The routing of the router Databases among `database-ids` for a person with the login `attributes`. An admin
  (`superuser?`) without the routing attribute stays on the router Database."
  [database-ids attributes superuser?]
  (mapv (fn [{:keys [database_id user_attribute name]}]
          (let [value       (some-> (get attributes user_attribute) str)
                destination (when (and value (not= value router-sentinel))
                              (permission-debug.db/destination-database database_id value))]
            {:db-id            database_id
             :db-name          name
             :attribute        user_attribute
             :value            value
             :status           (cond
                                 (or (= value router-sentinel)
                                     (and (nil? value) superuser?)) "router"
                                 (nil? value)              "missing-value"
                                 destination               "routed"
                                 :else                     "no-destination")
             :destination-id   (:id destination)
             :destination-name (:name destination)}))
        (permission-debug.db/routers database-ids)))

(defn- published-readers
  "`{table-id #{group-id}}`: for each Table of `table->db` that is published into a Collection, those of `group-ids`
  that read the Collection. On such a Table, a user who reads the Collection gets `:query-builder` for Create
  queries when the grants give no access, as `perms/table-permissions-for-user` answers it."
  [group-ids table->db]
  (let [table->collection (perms/published-table-collection-ids (filterv pos-int? (keys table->db)))
        reads             (collections-group-reads group-ids (distinct (vals table->collection)))]
    (update-vals table->collection
                 (fn [collection-id]
                   (into #{} (remove #(= :none (get-in reads [collection-id %]))) group-ids)))))

(defn- with-published
  "`values`, `{table-id value}` of `perm-type` that the groups with `group-ids` give together, with `:query-builder` for
  Create queries on each Table where they give no access and one of them reads the Collection that the Table is
  published into, by `readers` of [[published-readers]]."
  [values perm-type group-ids readers]
  (if (= perm-type :perms/create-queries)
    (into {}
          (map (fn [[table-id value]]
                 [table-id (if (and (= value (perms/least-permissive-data-perms-value perm-type))
                                    (some (set group-ids) (get readers table-id)))
                             :query-builder
                             value)]))
          values)
    values))

(defn- values-by-group
  "`{perm-type {group-id {table-id value}}}`: what each group of `group-ids` gives alone on each Table of `table->db`,
  with the Create queries access of a published Table by `readers` of [[published-readers]]."
  [group-ids table->db readers]
  (let [pairs (for [group-id group-ids, table-id (keys table->db)] [group-id table-id])]
    (into {}
          (map (fn [perm-type]
                 [perm-type (m/map-kv-vals #(with-published %2 perm-type [%1] readers)
                                           (reduce-kv assoc-in
                                                      (zipmap group-ids (repeat {}))
                                                      (perms/group-table-permissions pairs perm-type table->db)))]))
          (vals table-permission-types))))

(defn table-reasons
  "The reasons for the Tables with `table-ids` for the User with `user-id`: per Table, what each group gives for View
  data, Create queries and Download results and the row and column security that applies; and per Database, the
  connection impersonation and the routing."
  [user-id table-ids]
  (let [tables        (permission-debug.db/tables-with-database (set table-ids))
        table->db      (into {} (map (juxt :id :db_id)) tables)
        database-ids   (set (vals table->db))
        database-names (into {} (map (juxt :db_id :db_name)) tables)
        groups         (permission-debug.db/user-groups user-id)
        group-ids      (set (map :id groups))
        names          (group-names groups)
        group-values   (values-by-group group-ids table->db (published-readers group-ids table->db))
        {:keys [enforced-ids attributes superuser? impersonations user-info]}
        (request/with-current-user user-id
          (let [attributes (api/current-user-attributes)]
            {:user-info      (perms/user-info user-id)
             :enforced-ids   (into #{} (map :id) (perms/sandboxes-for-user))
             :attributes     attributes
             :superuser?     api/*is-superuser?*
             :impersonations (impersonation-reasons group-ids names database-ids database-names attributes)}))
        sandboxes      (sandbox-reasons (permission-debug.db/sandboxes group-ids (set (keys table->db)))
                                        names enforced-ids attributes)
        user-values    (into {}
                             (map (fn [perm-type] [perm-type (perms/table-permissions-for-user user-info perm-type table->db)]))
                             (vals table-permission-types))
        entries        (mapv (partial table-entry groups names user-values group-values sandboxes) tables)
        routes         (route-reasons database-ids attributes superuser?)]
    {:tables         entries
     :impersonations impersonations
     :routes         routes}))

(defn user-routes
  "The routing of the Database with `database-id` for the User with `user-id`, as [[table-reasons]] gives it in
  `:routes`: empty when the Database is not a router Database. Also for an admin, whose queries are routed too."
  [user-id database-id]
  (request/with-current-user user-id
    (route-reasons #{database-id} (api/current-user-attributes) api/*is-superuser?*)))

(defn- with-api-key-scopes
  "`users`, each API key among them with the scope of its ApiKey as `:api_key_scope` when it has one. Metabase accepts
  a scoped key only on the endpoints of its scope."
  [users]
  (let [scopes (api-keys/scopes-of-api-key-users (into [] (comp (filter #(= :api-key (:type %))) (map :id)) users))]
    (mapv #(m/assoc-some % :api_key_scope (get scopes (:id %))) users)))

(defn subject-user
  "The person or API key with `user-id`, or nil, as [[permission-debug.db/subject-user]] gives it, with the scope of an
  API key as `:api_key_scope`."
  [user-id]
  (some-> (permission-debug.db/subject-user user-id) vector with-api-key-scopes first))

(defn subject-users-named
  "Up to `limit` people and API keys whose email or full name is `text`, as [[permission-debug.db/subject-users-named]]
  gives them, with the scope of an API key as `:api_key_scope`."
  [text limit]
  (with-api-key-scopes (permission-debug.db/subject-users-named text limit)))

;;; ------------------------------------------- Groups and Databases ---------------------------------------------
;;; A permission check of a group reads what the group gives alone, and with its baseline group, the All Users group
;;; that each of its members is also in (All tenant users for a tenant group). A check of a Database reads every
;;; active Table of the Database.

(defn- baseline-group
  "The All Users group whose members are also in `group`, or nil when `group` is that group or the Administrators group."
  [{:keys [id is_tenant_group magic_group_type]}]
  (let [baseline (if is_tenant_group (perms/all-external-users-group) (perms/all-users-group))]
    (when-not (or (= id (:id baseline)) (= magic_group_type "admin"))
      baseline)))

(defn- with-display-names
  "`groups`, each with the name an admin sees as `:name`."
  [groups]
  (let [using-tenants? (boolean (setting/get :use-tenants))]
    (mapv #(assoc % :name (perms/group-display-name % using-tenants?)) groups)))

(defn subject-group
  "The PermissionsGroup with `group-id`, or nil. Its `:name` is the name an admin sees."
  [group-id]
  (first (with-display-names (perms/groups-by-ids #{group-id}))))

(defn subject-groups-named
  "Up to `limit` PermissionsGroups, in id order, whose name is `text`, ignoring case: the stored name, or the name an
  admin sees, as \"All internal users\" for All Users with Tenants enabled. Their `:name` is the name an admin sees."
  [text limit]
  (let [internal-users-name (perms/group-display-name {:magic_group_type perms/all-users-magic-group-type} true)
        all-users           (when (and (setting/get :use-tenants)
                                       (= (u/lower-case-en (str/trim text)) (u/lower-case-en internal-users-name)))
                              (perms/all-users-group))]
    (->> (cond-> (permission-debug.db/subject-groups-named text limit)
           all-users (conj all-users))
         (m/distinct-by :id)
         (sort-by :id)
         (take limit)
         with-display-names)))

(defn- subject-groups
  "The group `group` and its baseline group, with their names, as `{:group :baseline :names}`."
  [group]
  (let [baseline (baseline-group group)]
    {:group    group
     :baseline baseline
     :names    (group-names (remove nil? [group baseline]))}))

(defn- group-label
  [names group-id]
  {:group-id group-id :group-name (get names group-id)})

(defn group-collection-reasons
  "What the PermissionsGroup `group` gives on the Collection with `collection-id` (nil: the root Collection), alone and
  with its baseline group: `:value` and `:with-baseline` are `curate`, `view` or `none`."
  [group collection-id]
  (let [{:keys [baseline names]} (subject-groups group)
        group-read (collection-group-reads (keep :id [group baseline]) collection-id)
        value      (group-read (:id group))]
    (assoc (collection-summary collection-id)
           :value         (name (collection-values value))
           :baseline      (some->> baseline :id (group-label names))
           :with-baseline (when baseline
                            (name (collection-values (min-key collection-ranks value (group-read (:id baseline)))))))))

(defn- group-sandbox-and-policy-reasons
  "The Sandboxes of `group` and its baseline group on the Tables of `table->db`, their connection impersonations on the
  Databases with `database-ids`, and the routing of those Databases. `database-ids` is not taken from `table->db`, so a
  Database with no active Table still shows its impersonations and routing. `db-table->db` holds every active Table of
  those Databases: a Sandbox on any of them makes a connection impersonation conflict, as [[policy-conflict]] says.

  A Sandbox or a connection impersonation is `:enforced?` when it applies to a member of only the two groups, as
  Metabase decides it for a person. A group has no attribute values, so each filter names only its attribute and
  column."
  [{:keys [group baseline names]} table->db db-table->db database-ids]
  (let [ids              (set (keep :id [group baseline]))
        all-sandboxes    (permission-debug.db/sandboxes ids (set (keys db-table->db)))
        enforced-all     (perms/enforced-sandboxes-for-groups all-sandboxes ids db-table->db)
        sandboxed-dbs    (into #{} (map (comp db-table->db :table_id)) enforced-all)
        sandboxes        (filterv #(contains? table->db (:table_id %)) all-sandboxes)
        enforced-ids     (into #{} (map :id) enforced-all)
        impersonations   (permission-debug.db/impersonations ids database-ids)
        enforced-imps    (perms/enforced-impersonations-for-groups impersonations ids)
        enforced-imp-ids (into #{} (map :id) enforced-imps)]
    {:sandboxes      (sandbox-reasons sandboxes names enforced-ids {})
     :impersonations (with-conflicts
                       (mapv (fn [{:keys [id db_id group_id attribute]}]
                               (assoc (group-label names group_id)
                                      :db-id     db_id
                                      :attribute attribute
                                      :enforced? (contains? enforced-imp-ids id)))
                             impersonations)
                       impersonations
                       enforced-imps
                       sandboxed-dbs)
     :routes         (mapv #(select-keys % [:db-id :db-name :attribute])
                           (route-reasons database-ids {} false))}))

(defn- by-kind
  "`values-by-type`, `{perm-type x}`, keyed by the kinds of [[table-permission-types]] instead."
  [values-by-type]
  (into {} (map (fn [[kind perm-type]] [kind (get values-by-type perm-type)])) table-permission-types))

(defn- group-values
  "For each group of `group-ids`, its label and `:values`, `{kind {table-id value}}`, from `values`."
  [values names group-ids]
  (mapv (fn [group-id]
          (assoc (group-label names group-id) :values (by-kind (update-vals values #(get % group-id)))))
        group-ids))

(defn- native-allowed?
  "Whether a user in exactly the groups with `group-ids` may write a native query on the Database with `database-id`,
  by the grants of the groups, before row and column security."
  [group-ids database-id]
  (contains? (query-perms/native-query-database-ids-for-groups (set group-ids) [database-id]) database-id))

(defn- group-subject-values
  "What a check of `group` reads on the Tables of `table->db`: `:ids`, the group and its baseline group; `:values`, as
  [[values-by-group]] gives it; `:alone`, `{kind {table-id value}}`, what the group gives alone; and
  `:with-baseline`, what the two groups give together, as `perms/table-permissions-for-groups` answers it for a person
  in both. A group's value for a Table with no row of the group is the least permissive one, but together the groups
  combine only the rows that they have, so it is not taken from the values of each group."
  [{:keys [group baseline]} table->db]
  (let [ids     (vec (keep :id [group baseline]))
        readers (published-readers ids table->db)
        values  (values-by-group ids table->db readers)]
    {:ids           ids
     :values        values
     :alone         (by-kind (update-vals values #(get % (:id group))))
     :with-baseline (when baseline
                      (into {}
                            (map (fn [[kind perm-type]]
                                   [kind (with-published (perms/table-permissions-for-groups (set ids) perm-type table->db)
                                           perm-type ids readers)]))
                            table-permission-types))}))

(defn group-table-reasons
  "What the PermissionsGroup `group` gives on the Table with `table-id`: for View data, Create queries and Download
  results `{:value :with-baseline}`, its Sandboxes on the Table, and the connection impersonation and routing of the
  Table's Database."
  [group table-id]
  (let [{:keys [baseline names] :as subject} (subject-groups group)
        [table] (permission-debug.db/tables-with-database #{table-id})
        table->db {table-id (:db_id table)}
        {:keys [alone with-baseline]} (group-subject-values subject table->db)]
    (merge (table-header table)
           {:baseline (some->> baseline :id (group-label names))}
           (into {}
                 (map (fn [[kind]]
                        [kind (cond-> {:value (name (get-in alone [kind table-id]))}
                                baseline (assoc :with-baseline (name (get-in with-baseline [kind table-id]))))]))
                 table-permission-types)
           (group-sandbox-and-policy-reasons subject table->db
                                             (into {table-id (:db_id table)}
                                                   (map (fn [id] [id (:db_id table)]))
                                                   (permission-debug.db/active-table-ids-of-database (:db_id table)))
                                             #{(:db_id table)}))))

(defn database-reasons
  "What a person or a group gets on the Database with `database-id`, with every active Table of the Database in
  `:tables`. `subject` is `{:user-id id}` or `{:group group}`.

  - `:effective`: for each kind of table permission, `{table-id value}`: what the person has, or what the group gives
    alone. For a group also `:with-baseline`, what the group gives with its baseline group.
  - `:groups`: for each group of the person, or for the group and its baseline group, its values in the same shape.
  - `:native?`: whether the person may write a native query on the Database. For a group, `{:value :with-baseline}`,
    what the group's grants give on every Table, before row and column security. Nil when the Database has no
    active Table.
  - `:sandboxes`, `:impersonations` and `:routes`, as [[table-reasons]] gives them. For a group they name no attribute
    values."
  [{:keys [user-id group]} database-id]
  (let [tables    (->> (permission-debug.db/tables-with-database
                        (set (permission-debug.db/active-table-ids-of-database database-id)))
                       (sort-by (juxt :schema :name :id)))
        table->db (into {} (map (fn [{:keys [id]}] [id database-id])) tables)
        base      {:tables (mapv #(select-keys % [:id :schema :name]) tables)}]
    (if user-id
      (let [groups    (permission-debug.db/user-groups user-id)
            group-ids (set (map :id groups))
            names     (group-names groups)
            values    (values-by-group group-ids table->db (published-readers group-ids table->db))]
        (request/with-current-user user-id
          (let [enforced-ids (into #{} (map :id) (perms/sandboxes-for-user))
                attributes   (api/current-user-attributes)
                user-info    (perms/user-info user-id)]
            (merge base
                   {:effective      (into {}
                                          (map (fn [[kind perm-type]]
                                                 [kind (perms/table-permissions-for-user user-info perm-type table->db)]))
                                          table-permission-types)
                    :groups         (group-values values names (map :id groups))
                    :native?        (when (seq tables)
                                      (contains? (query-perms/native-query-database-ids [database-id]) database-id))
                    :sandboxes      (sandbox-reasons (permission-debug.db/sandboxes group-ids (set (keys table->db)))
                                                     names enforced-ids attributes)
                    :impersonations (impersonation-reasons group-ids names #{database-id} {} attributes)
                    :routes         (route-reasons #{database-id} attributes api/*is-superuser?*)}))))
      (let [{:keys [baseline names] :as subject} (subject-groups group)
            {:keys [ids values alone with-baseline]} (group-subject-values subject table->db)]
        (merge base
               {:effective     alone
                :with-baseline with-baseline
                :baseline      (some->> baseline :id (group-label names))
                :groups        (group-values values names ids)
                :native?       (when (seq tables)
                                 (cond-> {:value (native-allowed? [(:id group)] database-id)}
                                   baseline (assoc :with-baseline (native-allowed? ids database-id))))}
               (group-sandbox-and-policy-reasons subject table->db table->db #{database-id}))))))
