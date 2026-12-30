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
   [metabase.collections.models.collection :as collection]
   [metabase.permissions.core :as perms]
   [metabase.query-permissions.core :as query-perms]
   [metabase.request.core :as request]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.match :as match]))

(set! *warn-on-reflection* true)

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

(def ^:private root-collection
  "What stands for the root Collection in the functions of the permissions module that take a Collection or its id."
  {:metabase.collections.models.collection.root/is-root? true, :namespace nil})

(defn- collection-group-reads
  "The access, `:read-and-write`, `:read` or `:none`, that each group of `group-ids` gives on `collection`, a Collection
  row (nil: the root Collection), as `{group-id access}`. The Data Analysts group has no Permissions row for a
  Collection of transforms: its members write each of them, so the group gives `:read-and-write` there."
  [group-ids {collection-id :id, collection-namespace :namespace}]
  (let [target      (or collection-id root-collection)
        writes      (perms/collection-readwrite-path target)
        reads       (perms/collection-read-path target)
        grants      (if (seq group-ids)
                      (perms/held-permission-pairs (vec group-ids) [writes reads])
                      #{})
        analysts-id (when (= collection/transforms-ns (some-> collection-namespace keyword))
                      (:id (perms/data-analyst-group)))]
    (into {}
          (map (fn [group-id]
                 [group-id (cond
                             (= group-id analysts-id)   :read-and-write
                             (grants [group-id writes]) :read-and-write
                             (grants [group-id reads])  :read
                             :else                      :none)]))
          group-ids)))

(defn- collection-summary
  "The id and name of `collection`, a Collection row (nil: the root Collection), and whether it is someone's
  personal Collection. `:rule` names what gives access to it when that is a rule and not a group: `personal` for a
  personal Collection, `in-personal` for one in it, and `tenant` for a tenant Collection or one in it."
  [collection]
  (let [personal? (some? (:personal_owner_id collection))]
    (m/assoc-some {:collection-id (:id collection)
                   :name          (if collection (:name collection) (tru "Our analytics"))
                   :personal?     personal?}
                  :rule (cond
                          personal?                 "personal"
                          (:is_personal collection) "in-personal"
                          (some-> collection
                                  collection/is-dedicated-tenant-collection-or-descendant?) "tenant"))))

(defn collection-reasons
  "What each group of the User with `user-id` gives on the Collection with `collection-id` (nil: the root Collection),
  and the User's own access. `:by-rule` is true when the User has access that no group gives, as a personal or tenant
  Collection does, and `:personal?` when the Collection is someone's personal Collection."
  [user-id collection-id]
  (let [groups     (permission-debug.db/user-groups user-id)
        names      (group-names groups)
        collection (some-> collection-id permission-debug.db/collection)
        group-read (collection-group-reads (map :id groups) collection)
        effective  (get (perms/collection-permissions-for-user (perms/user-info user-id) [collection-id]
                                                               {:root-namespace nil})
                        collection-id)
        value-of   (comp collection-values group-read)]
    (assoc (collection-summary collection)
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

(defn- group-label
  [names group-id]
  {:group-id group-id :group-name (get names group-id)})

(defn- attribute-value
  "What a person with the login `attributes` has for `attribute`. Nil for a group, which has nil `attributes`."
  [attributes attribute]
  (when attributes
    {:value    (some-> (get attributes attribute) str)
     :missing? (nil? (get attributes attribute))}))

(defn- sandbox-reasons
  "The row and column security `sandboxes` of the groups, rows of [[permission-debug.db/sandboxes]]. `:card-id` is the
  question whose results replace the Table, for a Sandbox that uses one. `opener` gives the label of the group that
  lifts a Sandbox not in effect. With the `attributes` of a person, each filter has the person's value; for a group
  they are nil, and each filter names only its attribute and column."
  [sandboxes names enforced-ids opener attributes]
  (let [field-ids    (into #{} (comp (mapcat (comp vals :attribute_remappings))
                                     (keep #(if (integer? %) % (match/match-one % [:field (id :guard pos-int?) _] id))))
                           sandboxes)
        field-labels (permission-debug.db/field-labels field-ids)]
    (mapv (fn [{:keys [id group_id table_id card_id attribute_remappings table_schema table_name table_active]
                :as   sandbox}]
            (let [enforced? (contains? enforced-ids id)]
              (m/assoc-some
               {:sandbox-id       id
                :table-id         table_id
                :table            {:schema table_schema :name table_name :active? table_active}
                :group-id         group_id
                :group-name       (get names group_id)
                :enforced?        enforced?
                :columns-limited? (some? card_id)
                :filters          (mapv (fn [[attribute target]]
                                          (merge {:attribute attribute
                                                  :column    (column-label field-labels target)}
                                                 (attribute-value attributes attribute)))
                                        attribute_remappings)}
               :card-id   card_id
               :opened-by (when-not enforced? (opener sandbox)))))
          sandboxes)))

(defn- table-header
  "The ids and names of a Table row of [[permission-debug.db/tables-with-database]]."
  [{:keys [id db_id db_name schema name]}]
  {:table-id id :db-id db_id :db-name db_name :schema schema :name name})

(defn- table-entry
  "One Table's entry: what each group gives for each kind of table permission, and its Sandboxes. `user-values` is
  `{kind {table-id value}}`, what the person has on each Table."
  [groups names user-values group-values sandboxes {:keys [id] :as table}]
  (let [permissions (into {}
                          (map (fn [[kind perm-type]]
                                 (let [effective (get-in user-values [kind id])]
                                   [kind {:value  (name effective)
                                          :groups (by-group groups names #(get-in group-values [kind % id])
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
  (let [tables    (sort-by :name (permission-debug.db/active-tables-of-database database-id))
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

(defn- impersonation-reasons
  "The ConnectionImpersonations `impersonations` of the groups, with `opener` and `attributes` as [[sandbox-reasons]]
  takes them."
  [impersonations names database-names enforced-ids opener attributes]
  (mapv (fn [{:keys [id db_id group_id attribute] :as impersonation}]
          (let [enforced? (contains? enforced-ids id)]
            (m/assoc-some (merge {:db-id      db_id
                                  :db-name    (get database-names db_id)
                                  :group-id   group_id
                                  :group-name (get names group_id)
                                  :attribute  attribute
                                  :enforced?  enforced?}
                                 (attribute-value attributes attribute))
                          :opened-by (when-not enforced? (opener impersonation)))))
        impersonations))

(defn- refusals
  "Why the policies make Metabase refuse queries, as `{:kind :db-id}` for each query on a Database, by the rules of the
  impersonation driver, and as `{:kind :table-id}` for each query on a Table. `sandboxes` and `impersonations` are the
  reasons of the policies, and `sandboxed-db?` answers for a Database id if row and column security is in effect on any
  Table of it.

  - `sandbox-and-impersonation`: row and column security is in effect, and a group has a connection impersonation.
  - `impersonation-attributes`: the connection impersonations in effect use different login attributes.
  - `two-sandboxes`: two Sandboxes are in effect on the Table."
  [sandboxes impersonations sandboxed-db?]
  (into (vec (for [[db-id rows] (group-by :db-id impersonations)
                   :let         [kind (cond
                                        (sandboxed-db? db-id)
                                        "sandbox-and-impersonation"

                                        (< 1 (count (into #{} (comp (filter :enforced?) (map :attribute)) rows)))
                                        "impersonation-attributes")]
                   :when        kind]
               {:kind kind :db-id db-id}))
        (for [[table-id n] (frequencies (map :table-id (filter :enforced? sandboxes)))
              :when        (< 1 n)]
          {:kind "two-sandboxes" :table-id table-id})))

(defn- policy-reasons
  "The `:sandboxes`, `:impersonations` and `:refusals` of a person or of a group.

  - `:group-ids` are the groups, in the order in which one is looked for that lifts a policy, and `:names` their names.
  - `:tables` name the Databases.
  - `:sandboxes` and `:impersonations` are the rows of the policies of the groups that the check shows.
    `:enforced-sandbox-ids` and `:enforced-impersonation-ids` are those in effect, as enforcement decides it.
  - `:sandboxed-db?` is as [[refusals]] takes it, and `:attributes` as [[sandbox-reasons]] takes it.

  A policy not in effect has the group that lifts it as `:opened-by`. A group with a policy of its own on the same Table
  or Database lifts nothing there."
  [{:keys [group-ids names tables sandboxes enforced-sandbox-ids impersonations enforced-impersonation-ids
           sandboxed-db? attributes]}]
  (let [lifted-tables    (into {}
                               (comp (remove #(contains? enforced-sandbox-ids (:id %))) (map (juxt :table_id :db_id)))
                               sandboxes)
        view-data        (perms/group-table-permissions (for [group-id group-ids, table-id (keys lifted-tables)]
                                                          [group-id table-id])
                                                        :perms/view-data
                                                        lifted-tables)
        sandboxed        (into #{} (map (juxt :table_id :group_id)) sandboxes)
        impersonated     (into #{} (map (juxt :db_id :group_id)) impersonations)
        unrestricted     (permission-debug.db/unrestricted-view-data-groups
                          group-ids
                          (into #{}
                                (comp (remove #(contains? enforced-impersonation-ids (:id %))) (map :db_id))
                                impersonations))
        opener           (fn [opens?] (some->> group-ids (u/seek opens?) (group-label names)))
        sandbox-opener   (fn [{:keys [table_id db_id]}]
                           (opener #(and (= :unrestricted (view-data [% table_id]))
                                         (not (sandboxed [table_id %]))
                                         (not (impersonated [db_id %])))))
        db-opener        (fn [{:keys [db_id]}]
                           (opener #(and (contains? unrestricted [db_id %])
                                         (not (impersonated [db_id %])))))
        database-names   (into {} (map (juxt :db_id :db_name)) tables)
        sandbox-rows     (sandbox-reasons sandboxes names enforced-sandbox-ids sandbox-opener attributes)
        db-rows          (impersonation-reasons impersonations names database-names enforced-impersonation-ids
                                                db-opener attributes)]
    {:sandboxes      sandbox-rows
     :impersonations db-rows
     :refusals       (refusals sandbox-rows db-rows sandboxed-db?)}))

(defn- role-refusal
  "The message of the error with which Metabase refuses each query of the current user on the Database with
  `database-id`, because their connection impersonation there gives no role that it can use. Nil when the role is good,
  and when the check fails for another reason, such as a driver that does not load: that is logged.

  Only an error about the role has `:conn-impersonations` in its data. No message of such an error holds the value of a
  login attribute. The message of another error can, so it is in neither the answer nor the log."
  [database-id]
  (try
    (binding [i18n/*user-locale* "en"]
      (perms/impersonation-token-for-db database-id))
    nil
    (catch Exception e
      (if (contains? (ex-data e) :conn-impersonations)
        (ex-message e)
        (log/warnf "Could not check the connection impersonation role on database %d: %s"
                   database-id (.getName (class e)))))))

(defn- with-role-refusals
  "`policies`, the [[policy-reasons]] of the current user, with their `:routes` and with a refusal
  `{:kind \"impersonation-role\" :db-id :message}` for each Database whose connection impersonation in effect has a
  [[role-refusal]].

  No role is looked up on a Database that already has a refusal, because its policies conflict, or that routes the user
  to no Database: some drivers read the role of the destination Database, and the error of a route that does not exist
  quotes the value of the login attribute."
  [{:keys [impersonations refusals] :as policies} routes]
  (let [skipped (into (into #{} (keep :db-id) refusals)
                      (for [{:keys [db-id status]} routes
                            :when (#{"missing-value" "no-destination"} status)]
                        db-id))]
    (-> policies
        (assoc :routes routes)
        (update :refusals into
                (for [db-id (distinct (map :db-id (filter :enforced? impersonations)))
                      :when (not (skipped db-id))
                      :let  [message (role-refusal db-id)]
                      :when message]
                  {:kind "impersonation-role" :db-id db-id :message message})))))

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
  (let [table->target (update-vals (perms/published-table-collection-ids (vec (keys table->db)))
                                   #(or % root-collection))
        grants        (perms/collection-read-grants (vec group-ids) (into [] (distinct) (vals table->target)))]
    (update-vals table->target
                 (fn [target]
                   (into #{} (filter #(contains? grants [% target])) group-ids)))))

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
  "`{kind {group-id {table-id value}}}`: what each group of `group-ids` gives alone on each Table of `table->db`,
  with the Create queries access of a published Table by `readers` of [[published-readers]]."
  [group-ids table->db readers]
  (let [pairs (for [group-id group-ids, table-id (keys table->db)] [group-id table-id])]
    (into {}
          (map (fn [[kind perm-type]]
                 [kind (m/map-kv-vals #(with-published %2 perm-type [%1] readers)
                                      (reduce-kv assoc-in
                                                 (zipmap group-ids (repeat {}))
                                                 (perms/group-table-permissions pairs perm-type table->db)))]))
          table-permission-types)))

(defn- person-reasons
  "What a check of the User with `user-id` reads on `tables`, rows of [[permission-debug.db/tables-with-database]], and
  on the Databases with `database-ids`. `database-ids` is not taken from `tables`, so a Database with no active Table
  still shows its impersonations and routing. `policy-table?` answers for a Table id if the check shows the row and
  column security on it. Call it with the User as the current user.

  `:groups` are the User's groups and `:names` their names; `:group-values`, `{kind {group-id {table-id value}}}`,
  what each gives alone; `:user-values`, `{kind {table-id value}}`, what the User has; and `:policies`, the
  [[policy-reasons]] with the `:routes`."
  [user-id tables database-ids policy-table?]
  (let [groups         (permission-debug.db/user-groups user-id)
        group-ids      (mapv :id groups)
        names          (group-names groups)
        table->db      (into {} (map (juxt :id :db_id)) tables)
        attributes     (or (api/current-user-attributes) {})
        user-info      (perms/user-info user-id)
        group-values   (values-by-group group-ids table->db (published-readers group-ids table->db))
        impersonations (permission-debug.db/impersonations (set group-ids) database-ids)]
    {:groups       groups
     :names        names
     :group-values group-values
     :user-values  (update-vals table-permission-types
                                #(perms/table-permissions-for-user user-info % table->db))
     :policies     (with-role-refusals
                     (policy-reasons
                      {:group-ids                  group-ids
                       :names                      names
                       :tables                     tables
                       :sandboxes                  (filterv (comp policy-table? :table_id)
                                                            (permission-debug.db/sandboxes (set group-ids)
                                                                                           database-ids))
                       :enforced-sandbox-ids       (into #{} (map :id) (perms/sandboxes-for-user))
                       :impersonations             impersonations
                       :enforced-impersonation-ids (when-not api/*is-superuser?*
                                                     (into #{}
                                                           (map :id)
                                                           (perms/enforced-impersonations-for-groups
                                                            impersonations group-ids)))
                       :sandboxed-db?              perms/sandboxed-user-for-db?
                       :attributes                 attributes})
                     (route-reasons database-ids attributes api/*is-superuser?*))}))

(defn table-reasons
  "The reasons for the Tables with `table-ids` for the User with `user-id`: per Table, what each group gives for View
  data, Create queries and Download results and the row and column security that applies; per Database, the connection
  impersonation and the routing; and the `:refusals` that the policies cause."
  [user-id table-ids]
  (let [tables (permission-debug.db/tables-with-database (set table-ids))
        {:keys [groups names user-values group-values policies]}
        (request/with-current-user user-id
          (person-reasons user-id tables (into #{} (map :db_id) tables) (into #{} (map :id) tables)))]
    (-> policies
        (dissoc :sandboxes)
        (assoc :tables (mapv (partial table-entry groups names user-values group-values (:sandboxes policies)) tables)))))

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
  (let [names (group-names groups)]
    (mapv #(assoc % :name (names (:id %))) groups)))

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

(defn group-collection-reasons
  "What the PermissionsGroup `group` gives on the Collection with `collection-id` (nil: the root Collection), alone and
  with its baseline group: `:value` and `:with-baseline` are `curate`, `view` or `none`."
  [group collection-id]
  (let [{:keys [baseline names]} (subject-groups group)
        collection (some-> collection-id permission-debug.db/collection)
        group-read (collection-group-reads (keep :id [group baseline]) collection)
        value      (group-read (:id group))]
    (assoc (collection-summary collection)
           :value         (name (collection-values value))
           :baseline      (some->> baseline :id (group-label names))
           :with-baseline (when baseline
                            (name (collection-values (min-key collection-ranks value (group-read (:id baseline)))))))))

(defn- group-values-by-kind
  "For each group of `group-ids`, its label and `:values`, `{kind {table-id value}}`, from `values`."
  [values names group-ids]
  (mapv (fn [group-id]
          (assoc (group-label names group-id) :values (update-vals values #(get % group-id))))
        group-ids))

(defn- native-allowed?
  "Whether a user in exactly the groups with `group-ids` may write a native query on the Database with `database-id`,
  by the grants of the groups, before row and column security."
  [group-ids database-id]
  (contains? (query-perms/native-query-database-ids-for-groups (set group-ids) [database-id]) database-id))

(defn- saved-sql-allowed?
  "Whether View data lets a user in exactly the groups with `group-ids` run a saved SQL question on the Database with
  `database-id`."
  [group-ids database-id]
  (= :unrestricted (get (perms/every-table-in-database-permissions-for-groups (set group-ids) :perms/view-data
                                                                              [database-id])
                        database-id)))

(defn- group-reasons
  "What a check of the group and the baseline group of `subject`, as [[subject-groups]] gives it, reads on `tables`, all
  of the Database with `database-id`: `:effective`, `{kind {table-id value}}`, what the group gives alone;
  `:with-baseline`, what the two groups give together, as `perms/table-permissions-for-groups` answers it for a person
  in both; `:baseline`, the label of the baseline group; and the [[policy-reasons]] with the `:routes`.

  A group's value for a Table with no row of the group is the least permissive one, but together the groups combine
  only the rows that they have, so `:with-baseline` is not taken from the values of each group.

  A policy is in effect when it applies to a member of only the two groups, as Metabase decides it for a person.
  `policy-table?` is as [[person-reasons]] takes it. A Sandbox on another Table of the Database is not shown, but it
  makes a connection impersonation conflict, as [[refusals]] says."
  [{:keys [group baseline names]} tables database-id policy-table?]
  (let [ids            (into [] (keep :id) [group baseline])
        table->db      (into {} (map (juxt :id :db_id)) tables)
        readers        (published-readers ids table->db)
        values         (values-by-group ids table->db readers)
        sandboxes      (permission-debug.db/sandboxes (set ids) #{database-id})
        enforced       (perms/enforced-sandboxes-for-groups sandboxes ids)
        impersonations (permission-debug.db/impersonations (set ids) #{database-id})]
    (merge {:effective     (update-vals values #(get % (:id group)))
            :baseline      (some->> baseline :id (group-label names))
            :with-baseline (when baseline
                             (into {}
                                   (map (fn [[kind perm-type]]
                                          [kind (with-published
                                                  (perms/table-permissions-for-groups (set ids) perm-type table->db)
                                                  perm-type ids readers)]))
                                   table-permission-types))
            :routes        (mapv (fn [{:keys [database_id name user_attribute]}]
                                   {:db-id database_id :db-name name :attribute user_attribute})
                                 (permission-debug.db/routers #{database-id}))}
           (policy-reasons
            {:group-ids                  ids
             :names                      names
             :tables                     tables
             :sandboxes                  (filterv (comp policy-table? :table_id) sandboxes)
             :enforced-sandbox-ids       (into #{} (map :id) enforced)
             :impersonations             impersonations
             :enforced-impersonation-ids (into #{}
                                               (map :id)
                                               (perms/enforced-impersonations-for-groups impersonations ids))
             :sandboxed-db?              (constantly (boolean (seq enforced)))}))))

(defn- person-answer
  "The [[person-reasons]] `reasons` in the shape of [[database-reasons]]."
  [{:keys [groups names user-values group-values policies]}]
  (merge {:effective user-values
          :groups    (group-values-by-kind group-values names (map :id groups))}
         policies))

(defn- table-summaries [tables]
  (mapv #(select-keys % [:id :schema :name]) tables))

(defn single-table-reasons
  "What a person or a group gets on the Table with `table-id`, in the shape of [[database-reasons]], with only that Table
  in `:tables` and without `:native?` and `:saved-sql?`. `subject` is `{:user-id id}` or `{:group group}`."
  [{:keys [user-id group]} table-id]
  (let [[{database-id :db_id} :as tables] (permission-debug.db/tables-with-database #{table-id})]
    (assoc (if user-id
             (request/with-current-user user-id
               (person-answer (person-reasons user-id tables #{database-id} #{table-id})))
             (group-reasons (subject-groups group) tables database-id #{table-id}))
           :tables (table-summaries tables))))

(defn database-reasons
  "What a person or a group gets on the Database with `database-id`, with every active Table of the Database in
  `:tables`. `subject` is `{:user-id id}` or `{:group group}`.

  - `:effective`: for each kind of table permission, `{table-id value}`: what the person has, or what the group gives
    alone. For a group also `:with-baseline`, what the group gives with its baseline group.
  - `:groups`: for a person, each of their groups with its values in the same shape.
  - `:native?`: whether the person may write a native query on the Database. For a group, `{:value :with-baseline}`,
    what the group's grants give on every Table, before row and column security. Nil when the Database has no
    active Table.
  - `:saved-sql?`: in the shape of `:native?`, whether View data lets the person, or a member, run a saved question or
    model that is written in SQL. One group alone must give unrestricted View data on every Table, so `:effective`,
    which combines the groups for each Table, does not answer it. When false, a question based on SQL can still run: it
    depends on what else that question reads.
  - `:sandboxes`, `:impersonations`, `:refusals` and `:routes`. For a group they hold no attribute values.
    `:sandboxes` also has those on Tables that are not active, because they count for `:native?` and `:refusals`."
  [{:keys [user-id group]} database-id]
  (let [tables (sort-by (juxt :schema :name :id) (permission-debug.db/active-tables-of-database database-id))]
    (assoc (if user-id
             (request/with-current-user user-id
               (assoc (person-answer (person-reasons user-id tables #{database-id} any?))
                      :native?    (when (seq tables)
                                    (contains? (query-perms/native-query-database-ids [database-id]) database-id))
                      :saved-sql? (when (seq tables)
                                    (= :unrestricted (get (perms/every-table-in-database-permissions-for-user
                                                           (perms/user-info user-id) :perms/view-data [database-id])
                                                          database-id)))))
             (let [{:keys [baseline] :as subject} (subject-groups group)
                   answer                         (fn [allowed?]
                                                    (when (seq tables)
                                                      (cond-> {:value (allowed? [(:id group)] database-id)}
                                                        baseline (assoc :with-baseline
                                                                        (allowed? [(:id group) (:id baseline)]
                                                                                  database-id)))))]
               (assoc (group-reasons subject tables database-id any?)
                      :native?    (answer native-allowed?)
                      :saved-sql? (answer saved-sql-allowed?))))
           :tables (table-summaries tables))))
