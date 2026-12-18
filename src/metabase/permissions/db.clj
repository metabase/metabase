(ns ^{:instrument/args true} metabase.permissions.db
  "Application database queries for the permissions module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions, hydration methods,
  and transactions."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.published-tables :as published-tables]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (clojure.lang PersistentVector)))

(set! *warn-on-reflection* true)

;;; --------------------------------------------- DataPermissions ---------------------------------------------

(mr/def ::scope
  "Which `perm-type` rows count, never those of inactive Tables: within `:db-id`, outside `:exclude-db-ids`, and of the
  Database itself plus the Tables in one `:schema-name`, nil and the empty string being one schema unless
  `:exact-schema?`."
  [:map {:closed true}
   [:db-id          {:optional true} ::lib.schema.id/database]
   [:exclude-db-ids {:optional true} [:maybe [:sequential ::lib.schema.id/database]]]
   [:schema-name    {:optional true} [:maybe :string]]
   [:exact-schema?  {:optional true} :boolean]])

(defn- scope-clauses
  "The WHERE clauses for the `perm-type` rows in `scope` of `p` left-joined to its table `mt`, see [[::scope]]."
  [perm-type {:keys [db-id exclude-db-ids] :as scope}]
  [[:= :p.perm_type (u/qualified-name perm-type)]
   [:or [:= :p.table_id nil] [:= :mt.active true]]
   (when db-id
     [:= :p.db_id db-id])
   (when (seq exclude-db-ids)
     [:not-in :p.db_id exclude-db-ids])
   (when (contains? scope :schema-name)
     [:or
      [:= :p.table_id nil]
      (if (and (not (:exact-schema? scope)) (contains? #{nil ""} (:schema-name scope)))
        [:or [:= :p.schema_name nil] [:= :p.schema_name ""]]
        [:= :p.schema_name (:schema-name scope)])])])

(defn- user-group-ids-query
  "The ids of the groups of the User with `user-id`."
  [user-id]
  ^:allow-subquery {:select [:group_id]
                    :from   [(t2/table-name :model/PermissionsGroupMembership)]
                    :where  [:= :user_id user-id]})

(defn- user-rows-query
  "The `perm-type` rows in `scope` of the User with `user-id`'s groups."
  [user-id perm-type scope]
  ^:allow-subquery {:from      [[(t2/table-name :model/DataPermissions) :p]]
                    :left-join [[(t2/table-name :model/Table) :mt] [:= :mt.id :p.table_id]]
                    :where     (into [:and [:in :p.group_id (user-group-ids-query user-id)]]
                                     (scope-clauses perm-type scope))})

(mu/defn user-has-perm-value?
  "Whether a `perm-type` row in `scope` of the User with `user-id`'s groups has exactly `perm-value`."
  [user-id    :- [:maybe ::lib.schema.id/user]
   perm-type  :- ::permissions.schema/data-permission-type
   perm-value :- ::permissions.schema/data-permission-value
   scope      :- ::scope]
  (some? (t2/query-one (-> (user-rows-query user-id perm-type scope)
                           (assoc :select [[[:inline 1] :one]]
                                  :limit  [:inline 1])
                           (update :where conj [:= :p.perm_value (u/qualified-name perm-value)])))))

(mu/defn database-best-value-indexes :- [:sequential [:map [:db_id :int] [:i [:maybe :int]]]]
  "The index in `values` of the first value that a `perm-type` row of the User with `user-id`'s groups holds on each of
  the Databases with `db-ids`, probed in the order of `values`."
  [user-id   :- [:maybe ::lib.schema.id/user]
   perm-type :- ::permissions.schema/data-permission-type
   values    :- [:sequential ::permissions.schema/data-permission-value]
   db-ids    :- [:sequential ::lib.schema.id/database]]
  (let [holds (fn [v]
                [:exists (-> (user-rows-query user-id perm-type {})
                             (assoc :select [[[:inline 1] :one]])
                             (update :where conj [:= :p.db_id :d.id] [:= :p.perm_value (u/qualified-name v)]))])]
    (mdb/select-batched
     (fn [ids]
       (t2/query {:select [[:d.id :db_id]
                           [(into [:case] cat (for [[i v] (map-indexed vector values)] [(holds v) [:inline i]])) :i]]
                  :from   [[(t2/table-name :model/Database) :d]]
                  :where  [:in :d.id ids]}))
     db-ids)))

(defn- worst-rank-case
  "A CASE giving the rank of the most restrictive `perm-type` value of the group `pgm` on the rows of `p` that match
  `clauses`, probing values from the least permissive."
  [perm-type clauses]
  (let [has-value (fn [v]
                    [:exists ^:allow-subquery
                     {:select    [1]
                      :from      [[(t2/table-name :model/DataPermissions) :p]]
                      :left-join [[(t2/table-name :model/Table) :mt] [:= :mt.id :p.table_id]]
                      :where     (into [:and
                                        [:= :p.group_id :pgm.group_id]
                                        [:= :p.perm_value (u/qualified-name v)]]
                                       clauses)}])]
    (into [:case]
          cat
          (reverse (for [[i v] (map-indexed vector (-> permissions.schema/data-permissions perm-type :values))]
                     [(has-value v) [:inline i]])))))

(mu/defn most-restrictive-rank-pair :- [:map [:mn [:maybe :int]] [:mx [:maybe :int]]]
  "The lowest and highest, across the User with `user-id`'s groups, of each group's most restrictive value rank among
  its `perm-type` rows in `scope`."
  [user-id   :- [:maybe ::lib.schema.id/user]
   perm-type :- ::permissions.schema/data-permission-type
   scope     :- ::scope]
  (t2/query-one {:select [[[:min :i.worst] :mn] [[:max :i.worst] :mx]]
                 :from   [[^:allow-subquery
                           {:select [[(worst-rank-case perm-type (scope-clauses perm-type scope)) :worst]]
                            :from   [[(t2/table-name :model/PermissionsGroupMembership) :pgm]]
                            :where  [:= :pgm.user_id user-id]}
                           :i]]}))

(defn- database-most-restrictive-rank-pairs-query
  "The query of [[database-most-restrictive-rank-pairs]] on the Databases with `ids`, for the groups that the rows of
  `groups`, a FROM item aliased `pgm` with a `group_id` column, filtered by `where`, give."
  [groups where perm-type ids]
  {:select   [:i.db_id [[:min :i.worst] :mn] [[:max :i.worst] :mx]]
   :from     [[^:allow-subquery
               {:select [[:d.id :db_id] [(worst-rank-case perm-type (conj (scope-clauses perm-type {}) [:= :p.db_id :d.id])) :worst]]
                :from   [groups]
                :join   [[(t2/table-name :model/Database) :d] [:in :d.id ids]]
                :where  where}
               :i]]
   :group-by [:i.db_id]})

(mu/defn database-most-restrictive-rank-pairs :- [:sequential [:map [:db_id :int] [:mn [:maybe :int]] [:mx [:maybe :int]]]]
  "[[most-restrictive-rank-pair]] of the scope of each of the Databases with `db-ids`, probed for all of them at once."
  [user-id   :- [:maybe ::lib.schema.id/user]
   perm-type :- ::permissions.schema/data-permission-type
   db-ids    :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched
   #(t2/query (database-most-restrictive-rank-pairs-query [(t2/table-name :model/PermissionsGroupMembership) :pgm]
                                                          [:= :pgm.user_id user-id]
                                                          perm-type
                                                          %))
   db-ids))

(mu/defn groups-database-most-restrictive-rank-pairs :- [:sequential [:map [:db_id :int] [:mn [:maybe :int]] [:mx [:maybe :int]]]]
  "[[database-most-restrictive-rank-pairs]] for the groups with `group-ids` in place of the groups of a User."
  [group-ids :- [:set ms/PositiveInt]
   perm-type :- ::permissions.schema/data-permission-type
   db-ids    :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched
   #(t2/query (database-most-restrictive-rank-pairs-query [^:allow-subquery
                                                           {:select [[:id :group_id]]
                                                            :from   [(t2/table-name :model/PermissionsGroup)]
                                                            :where  [:in :id group-ids]}
                                                           :pgm]
                                                          nil
                                                          perm-type
                                                          %))
   db-ids))

(defn- database-level-values-query
  "The distinct Database and value of the database-level `perm-type` rows of the groups `group-ids-clause` selects on
  the Databases with `db-ids`."
  [group-ids-clause perm-type db-ids]
  {:select-distinct [:p.db_id :p.perm_value]
   :from            [[(t2/table-name :model/DataPermissions) :p]]
   :where           [:and
                     [:= :p.perm_type (u/qualified-name perm-type)]
                     [:in :p.db_id db-ids]
                     [:= :p.table_id nil]
                     [:in :p.group_id group-ids-clause]]})

(mu/defn user-database-level-values :- [:sequential [:map [:db_id :int] [:perm_value :string]]]
  "The distinct Database and value of the database-level `perm-type` rows of the User with `user-id`'s groups on the
  Databases with `db-ids`."
  [user-id   :- [:maybe ::lib.schema.id/user]
   perm-type :- ::permissions.schema/data-permission-type
   db-ids    :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched #(t2/query (database-level-values-query (user-group-ids-query user-id) perm-type %)) db-ids))

(mu/defn groups-database-level-values :- [:sequential [:map [:db_id :int] [:perm_value :string]]]
  "The distinct Database and value of the database-level `perm-type` rows of the groups with `group-ids` on the
  Databases with `db-ids`."
  [group-ids :- [:set ms/PositiveInt]
   perm-type :- ::permissions.schema/data-permission-type
   db-ids    :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched #(t2/query (database-level-values-query group-ids perm-type %)) db-ids))

(mu/defn user-table-level-values :- [:sequential [:map [:table_id :int] [:db_id :int] [:perm_value :string]]]
  "The distinct Table, Database and value of the `perm-type` rows of the User with `user-id`'s groups on the active
  Tables among `table-ids`."
  [user-id   :- [:maybe ::lib.schema.id/user]
   perm-type :- ::permissions.schema/data-permission-type
   table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched
   (fn [ids]
     (t2/query {:select-distinct [:p.table_id :mt.db_id :p.perm_value]
                :from            [[(t2/table-name :model/DataPermissions) :p]]
                :join            [[(t2/table-name :model/Table) :mt] [:and [:= :mt.id :p.table_id] [:= :mt.active true]]]
                :where           [:and
                                  [:= :p.perm_type (u/qualified-name perm-type)]
                                  [:in :p.table_id ids]
                                  [:in :p.group_id (user-group-ids-query user-id)]]}))
   table-ids))

(mu/defn user-schema-level-values :- [:sequential [:map {:closed true}
                                                   [:db_id       ::lib.schema.id/database]
                                                   [:schema_name [:maybe :string]]
                                                   [:perm_value  :string]]]
  "The distinct Database, schema and value of the `perm-type` rows of the User with `user-id`'s groups on the active
  Tables of the Databases with `db-ids`."
  [user-id   :- [:maybe ::lib.schema.id/user]
   perm-type :- ::permissions.schema/data-permission-type
   db-ids    :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched
   (fn [ids]
     (t2/query {:select-distinct [:p.db_id :p.schema_name :p.perm_value]
                :from            [[(t2/table-name :model/DataPermissions) :p]]
                :join            [[(t2/table-name :model/Table) :mt] [:and [:= :mt.id :p.table_id] [:= :mt.active true]]]
                :where           [:and
                                  [:= :p.perm_type (u/qualified-name perm-type)]
                                  [:in :p.db_id ids]
                                  [:in :p.group_id (user-group-ids-query user-id)]]}))
   db-ids))

(mu/defn groups-table-level-values :- [:sequential [:map [:table_id :int] [:db_id :int] [:perm_value :string]]]
  "The distinct Table, Database and value of the `perm-type` rows of the groups with `group-ids` on the Tables among
  `table-ids`, active or not."
  [group-ids :- [:set ms/PositiveInt]
   perm-type :- ::permissions.schema/data-permission-type
   table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched
   (fn [ids]
     (t2/query {:select-distinct [:p.table_id :p.db_id :p.perm_value]
                :from            [[(t2/table-name :model/DataPermissions) :p]]
                :where           [:and
                                  [:= :p.perm_type (u/qualified-name perm-type)]
                                  [:in :p.table_id ids]
                                  [:in :p.group_id group-ids]]}))
   table-ids))

(mu/defn table-level-values-of-groups :- [:sequential [:map {:closed true}
                                                       [:group_id   ms/PositiveInt]
                                                       [:table_id   ::lib.schema.id/table]
                                                       [:db_id      ::lib.schema.id/database]
                                                       [:perm_value :string]]]
  "The distinct group, Table, Database and value of the `perm-type` rows of the groups with `group-ids` on the Tables
  among `table-ids`, active or not."
  [group-ids :- [:sequential {:min 1} ms/PositiveInt]
   perm-type :- ::permissions.schema/data-permission-type
   table-ids :- [:sequential {:min 1} ::lib.schema.id/table]]
  (mdb/select-batched
   (fn [ids]
     (t2/query {:select-distinct [:p.group_id :p.table_id :p.db_id :p.perm_value]
                :from            [[(t2/table-name :model/DataPermissions) :p]]
                :where           [:and
                                  [:= :p.perm_type (u/qualified-name perm-type)]
                                  [:in :p.table_id ids]
                                  [:in :p.group_id (vec (distinct group-ids))]]}))
   table-ids))

(mu/defn user-data-permissions
  "The permission type, group, value, database, and table of every DataPermissions row of the groups the User with
  `user-id` belongs to, optionally narrowed to `database-id` and/or `perm-type`."
  [user-id     :- ::lib.schema.id/user
   database-id :- [:maybe ::lib.schema.id/database]
   perm-type   :- [:maybe [:or :keyword :string]]]
  (t2/select :model/DataPermissions
             {:select [[:p.perm_type :perm-type]
                       [:p.group_id :group-id]
                       [:p.perm_value :value]
                       [:p.db_id :db-id]
                       [:p.table_id :table-id]]
              :from   [[(t2/table-name :model/PermissionsGroupMembership) :pgm]]
              :join   [[(t2/table-name :model/PermissionsGroup) :pg] [:= :pg.id :pgm.group_id]
                       [(t2/table-name :model/DataPermissions) :p]   [:= :p.group_id :pg.id]]
              :where  [:and
                       [:= :pgm.user_id user-id]
                       (when database-id [:= :db_id database-id])
                       (when perm-type [:= :perm_type (u/qualified-name perm-type)])]}))

(mu/defn data-permissions-for-groups-and-databases
  "The DataPermissions of `group-ids` on the Databases with `database-ids`."
  [group-ids    :- [:sequential ms/PositiveInt]
   database-ids :- [:or [:set ::lib.schema.id/database] [:sequential ::lib.schema.id/database]]]
  (mdb/select-batched #(t2/select :model/DataPermissions :group_id [:in group-ids] :db_id [:in %]) database-ids))

(mu/defn database-level-permission
  "The database-level `perm-type` DataPermissions row of the group with `group-id` on the Database with
  `database-id`, or nil."
  [perm-type   :- [:or :keyword :string]
   group-id    :- ms/PositiveInt
   database-id :- ::lib.schema.id/database]
  (t2/select-one :model/DataPermissions
                 {:where [:and
                          [:= :perm_type (u/qualified-name perm-type)]
                          [:= :group_id  group-id]
                          [:= :db_id     database-id]
                          [:= :table_id  nil]]}))

(mu/defn database-level-permissions
  "The database-level DataPermissions rows of `perm-types` for `group-ids` on the Database with `database-id`."
  [database-id :- ::lib.schema.id/database
   group-ids   :- [:sequential ms/PositiveInt]
   perm-types  :- [:sequential [:or :keyword :string]]]
  (mdb/select-batched #(t2/select :model/DataPermissions
                                  {:where [:and [:= :db_id database-id] [:= :table_id nil]
                                           [:in :group_id %] [:in :perm_type (mapv u/qualified-name perm-types)]]})
                      group-ids))

(mu/defn database-level-values-of-groups :- [:sequential [:map {:closed true}
                                                          [:group_id   ms/PositiveInt]
                                                          [:db_id      ::lib.schema.id/database]
                                                          [:perm_type  :keyword]
                                                          [:perm_value :keyword]]]
  "The group, Database, type and value of the database-level DataPermissions of `perm-types` that the groups with
  `group-ids` hold on the Databases with `database-ids`."
  [group-ids    :- [:sequential {:min 1} ms/PositiveInt]
   database-ids :- [:sequential {:min 1} ::lib.schema.id/database]
   perm-types   :- [:sequential {:min 1} :string]]
  (mdb/select-batched
   (fn [ids]
     (t2/select [:model/DataPermissions :group_id :db_id :perm_type :perm_value]
                {:where [:and
                         [:in :group_id (vec (distinct group-ids))]
                         [:in :db_id ids]
                         [:= :table_id nil]
                         [:in :perm_type (vec perm-types)]]}))
   database-ids))

(mu/defn distinct-table-level-permission-values
  "The distinct group, permission type, schema, and value combinations of the table-level DataPermissions rows of
  `perm-types` for `group-ids` on the Database with `database-id`."
  [database-id :- ::lib.schema.id/database
   group-ids   :- [:sequential ms/PositiveInt]
   perm-types  :- [:sequential [:or :keyword :string]]]
  (mdb/select-batched #(t2/select :model/DataPermissions
                                  {:select-distinct [:group_id :perm_type :schema_name :perm_value]
                                   :where           [:and [:= :db_id database-id] [:not= :table_id nil]
                                                     [:in :group_id %] [:in :perm_type perm-types]]})
                      group-ids))

(mu/defn distinct-database-permission-values-for-group
  "The distinct database, permission type, and value combinations of the DataPermissions rows of the group with
  `group-id`."
  [group-id :- ms/PositiveInt]
  (t2/select :model/DataPermissions
             {:select-distinct [:db_id :perm_type :perm_value]
              :where           [:= :group_id group-id]}))

(mu/defn other-table-permission-values
  "The distinct `perm-type` values of the group with `group-id` on tables of the Database with `database-id` other
  than `table-ids`."
  [group-id    :- ms/PositiveInt
   database-id :- ::lib.schema.id/database
   perm-type   :- [:or :keyword :string]
   table-ids   :- [:set ms/IntGreaterThanOrEqualToZero]]
  (let [where [:and
               [:= :group_id group-id]
               [:= :db_id database-id]
               [:= :perm_type perm-type]
               [:not= :table_id nil]]]
    (if (<= (count table-ids) mdb/select-partition-size)
      (t2/query {:select-distinct [:perm_value]
                 :from            [(t2/table-name :model/DataPermissions)]
                 :where           (conj where [:not [:in :table_id table-ids]])})
      (into []
            (comp (remove (comp table-ids :table_id))
                  (map :perm_value)
                  (distinct)
                  (map (fn [perm-value] {:perm_value perm-value})))
            (t2/query {:select [:table_id :perm_value]
                       :from   [(t2/table-name :model/DataPermissions)]
                       :where  where})))))

(mu/defn table-permission-ids
  "The IDs of the `perm-type` DataPermissions rows of the group with `group-id` on the Tables with `table-ids`."
  [perm-type :- [:or :keyword :string]
   group-id  :- ms/PositiveInt
   table-ids :- [:set ms/IntGreaterThanOrEqualToZero]]
  (mdb/select-batched #(t2/select [:model/DataPermissions :id]
                                  {:where [:and
                                           [:= :perm_type perm-type]
                                           [:= :group_id group-id]
                                           [:in :table_id %]]})
                      table-ids))

(mu/defn non-audit-permission-values-for-groups
  "The distinct group, permission type, and value combinations of the DataPermissions rows of `group-ids` for
  `perm-types`, excluding rows on the audit Database."
  [group-ids  :- [:sequential ms/PositiveInt]
   perm-types :- [:sequential [:or :keyword :string]]]
  (mdb/select-batched
   (fn [ids]
     (t2/query {:select-distinct [:group_id :perm_type :perm_value]
                :from            [[(t2/table-name :model/DataPermissions)]]
                :where           [:and
                                  [:in :group_id ids]
                                  [:in :perm_type perm-types]
                                  [:not [:exists ^:allow-subquery {:select [1]
                                                                   :from   [[(t2/table-name :model/Database) :audit_db]]
                                                                   :where  [:and
                                                                            [:= :audit_db.is_audit true]
                                                                            [:= :audit_db.id (u/qualified-key (t2/table-name :model/DataPermissions) :db_id)]]}]]]}))
   group-ids))

(mu/defn insert-data-permissions!
  "Insert the DataPermissions `rows`."
  [rows :- [:sequential ::permissions.schema/data-permissions.create]]
  (t2/insert! :model/DataPermissions rows))

;;; ------------------------------------------ Data permission filters ------------------------------------------

(def ^:private ColumnOrExp
  "A HoneySQL column reference, or an expression over one, to filter on."
  [:or :keyword vector?])

(def ^:private every-row-clause
  "The filter for a user who sees every row."
  [:= [:inline 1] [:inline 1]])

(mu/defn- value-rank
  "The index of `value` among the values of `perm-type`, 0 being the most permissive."
  [perm-type :- ::permissions.schema/data-permission-type
   value     :- ::permissions.schema/data-permission-value]
  (let [^PersistentVector values (-> permissions.schema/data-permissions perm-type :values)]
    (.indexOf values value)))

(mu/defn- rank-case
  "A CASE giving the rank (see [[value-rank]]) of the `perm-type` value in `column`."
  [perm-type :- ::permissions.schema/data-permission-type
   column    :- :keyword]
  (into [:case]
        cat
        (for [value (-> permissions.schema/data-permissions perm-type :values)]
          [[:= column [:literal value]] [:inline (value-rank perm-type value)]])))

(defn- sees-every-row?
  "Whether the user of `user-info` sees every Table and Database for `permission-mapping` without asking."
  [{:keys [is-superuser? is-data-analyst?]} permission-mapping]
  (or is-superuser?
      (and is-data-analyst?
           (contains? permission-mapping :perms/manage-table-metadata))))

(def ^:private view-data-priority
  "The view-data values in the order the best of several rows is picked: `:blocked` beats `:legacy-no-self-service`."
  [:unrestricted :blocked :legacy-no-self-service])

(mu/defn- grant-clause
  "A clause holding when the best `perm-type` value of the user's rows is `level` or more permissive, given `holds`, a
  function of a sequence of values returning a clause holding when the user has a row with one of them."
  [perm-type :- ::permissions.schema/data-permission-type
   level     :- ::permissions.schema/data-permission-value
   holds     :- fn?]
  (let [enough? #(<= (value-rank perm-type %) (value-rank perm-type level))]
    (if (= perm-type :perms/view-data)
      ;; the best value is the first one held in priority order, so `v` wins when held and no earlier one is
      (into [:or]
            (keep-indexed (fn [i v]
                            (when (enough? v)
                              (into [:and (holds [v])]
                                    (for [earlier (take i view-data-priority)
                                          :when   (not (enough? earlier))]
                                      [:not (holds [earlier])])))))
            view-data-priority)
      (holds (filter enough? (-> permissions.schema/data-permissions perm-type :values))))))

(defn- grant-rows-query
  "Select permission rows of the user's groups with the given values and scope."
  [user-id perm-type values scope-where]
  ^:allow-subquery
  {:select [[[:inline 1] :one]]
   :from   [[(t2/table-name :model/DataPermissions) :dp]]
   :where  [:and
            [:= :dp.perm_type [:literal perm-type]]
            [:in :dp.perm_value (mapv (fn [s] [:literal s]) values)]
            [:in :dp.group_id ^:allow-subquery {:select [:group_id]
                                                :from   [(t2/table-name :model/PermissionsGroupMembership)]
                                                :where  [:= :user_id [:inline user-id]]}]
            scope-where]})

(defn- rows-exist-clause
  "A clause holding when the user with `user-id` has a `perm-type` row with one of `values` matching `scope-where`."
  [user-id perm-type values scope-where]
  [:exists (grant-rows-query user-id perm-type values scope-where)])

(mu/defn visible-tables-filter-clause :- [:fn vector?]
  "A HoneySQL where-clause holding when `column-or-exp` is a Table on which the user of `user-info` has, for each type
  of `permission-mapping`, the required value or a more permissive one.
  With `:use-grant-sets?`, each Table checks membership in the user's table and database grant sets.
  `metabase-enterprise.data-studio.db/published-table-clause` makes the same set-or-EXISTS choice: change both
  together. See `::permissions.schema/table-filter-options` for `options`."
  [column-or-exp      :- ColumnOrExp
   user-info          :- ::permissions.schema/data-user-info
   permission-mapping :- ::permissions.schema/permission-mapping
   {:keys [active-only? include-published-via-collection? use-grant-sets?]}
   :- ::permissions.schema/table-filter-options]
  (if (sees-every-row? user-info permission-mapping)
    every-row-clause
    (let [user-id          (:user-id user-info)
          published-clause (when (and include-published-via-collection?
                                      (contains? permission-mapping :perms/create-queries))
                             (published-tables/published-table-clause user-info :mt :use-grant-sets? use-grant-sets?))
          matches-grant    (fn [perm-type values table-col grant-col scope]
                             (let [id-clause (if use-grant-sets?
                                               ;; Keep NULL out of the set so its absence works under NOT as well.
                                               [:not= grant-col nil]
                                               [:= grant-col table-col])
                                   rows      (grant-rows-query user-id perm-type values
                                                               (if scope [:and id-clause scope] id-clause))]
                               (if use-grant-sets?
                                 [:in table-col (assoc rows :select [grant-col])]
                                 [:exists rows])))
          holds            (fn [perm-type]
                             (fn [values]
                               [:or
                                (matches-grant perm-type values :mt.id :dp.table_id nil)
                                (matches-grant perm-type values :mt.db_id :dp.db_id [:= :dp.table_id nil])
                                (when (and (= perm-type :perms/create-queries)
                                           (some #{:query-builder} values))
                                  published-clause)]))]
      [:in column-or-exp
       ^:allow-subquery
       {:select [:mt.id]
        :from   [[(t2/table-name :model/Table) :mt]]
        :where  (into [:and (when active-only? [:= :mt.active true])]
                      (map (fn [[perm-type level]] (grant-clause perm-type level (holds perm-type))))
                      permission-mapping)}])))

(mu/defn visible-databases-filter-clause :- [:fn vector?]
  "A HoneySQL where-clause holding when `column-or-exp` is a Database on which the user of `user-info` has, for each
  type of `permission-mapping`, the required value or a more permissive one on some row: the Database's own, or one of
  a Table of it. Each Database is probed on its own."
  [column-or-exp      :- ColumnOrExp
   user-info          :- ::permissions.schema/data-user-info
   permission-mapping :- ::permissions.schema/permission-mapping]
  (if (sees-every-row? user-info permission-mapping)
    every-row-clause
    (let [user-id (:user-id user-info)
          holds   (fn [perm-type]
                    (fn [values]
                      (rows-exist-clause user-id perm-type values [:= :dp.db_id :md.id])))]
      [:in column-or-exp
       ^:allow-subquery
       {:select [:md.id]
        :from   [[(t2/table-name :model/Database) :md]]
        :where  (into [:and]
                      (map (fn [[perm-type level]] (grant-clause perm-type level (holds perm-type))))
                      permission-mapping)}])))

(mu/defn select-tables-and-groups-granting-perm
  "Selects the id of each Table, and the group, type and value of each `data_permissions` row of the user of
  `user-info` that applies to it with the required value of its type in `permission-mapping` or a more permissive one,
  for telling which group grants a Table."
  [{:keys [user-id is-superuser?]} :- ::permissions.schema/data-user-info
   permission-mapping              :- ::permissions.schema/permission-mapping]
  ^:allow-subquery
  {:select [:mt.id :dp.group_id :dp.perm_type :dp.perm_value]
   :from   [[(t2/table-name :model/Table) :mt]]
   :join   [[(t2/table-name :model/DataPermissions) :dp] [:or
                                                          [:and
                                                           [:= :mt.db_id :dp.db_id]
                                                           [:= :dp.table_id nil]]
                                                          [:= :mt.id :dp.table_id]]
            [(t2/table-name :model/PermissionsGroup) :pg] [:= :pg.id :dp.group_id]
            [(t2/table-name :model/PermissionsGroupMembership) :pgm] [:and
                                                                      [:= :pgm.group_id :pg.id]
                                                                      [:= :pgm.user_id [:inline user-id]]]]
   :where  (if is-superuser?
             every-row-clause
             (into [:or]
                   (map (fn [[perm-type level]]
                          [:and
                           [:= :dp.perm_type [:literal perm-type]]
                           [:>= [:inline (value-rank perm-type level)] (rank-case perm-type :dp.perm_value)]]))
                   permission-mapping))})

;;; ----------------------------------------------- Permissions -----------------------------------------------

(mu/defn group-ids-with-permission-objects
  "The set of group IDs holding a Permissions row for one of `objects`."
  [objects :- [:sequential :string]]
  (mdb/select-batched-set #(t2/select-fn-set :group_id :model/Permissions {:where [:in :object %]}) objects))

(mu/defn held-permission-pairs
  "The `[group-id object]` pairs of the Permissions rows of the groups with `group-ids` for one of `objects`."
  [group-ids :- [:sequential ms/PositiveInt]
   objects   :- [:sequential :string]]
  (into #{}
        (map (juxt :group_id :object))
        (mdb/select-batched #(t2/select [:model/Permissions :group_id :object]
                                        {:where [:and [:in :group_id group-ids] [:in :object %]]})
                            objects)))

(mu/defn related-permissions-where
  "The HoneySQL `where` clause matching the Permissions rows held by the group with `group-id` that are ancestors or
  descendants of `path` (also checking each of `also-under-paths`, e.g. a v2-equivalent path)."
  [group-id          :- ms/PositiveInt
   path              :- :string
   also-under-paths  :- [:sequential :string]]
  [:and
   [:= :group_id group-id]
   (into [:or [:like path [:concat :object [:literal "%"]]]]
         (map (fn [path-form] [:like :object (str path-form "%")]))
         also-under-paths)])

(mu/defn related-permission-objects
  "The Permissions objects held by the group with `group-id` that are ancestors or descendants of `path` (also
  checking each of `also-under-paths`, e.g. a v2-equivalent path)."
  [group-id          :- ms/PositiveInt
   path              :- :string
   also-under-paths  :- [:sequential :string]]
  (t2/select-fn-set :object :model/Permissions
                    {:where (related-permissions-where group-id path also-under-paths)}))

(mu/defn related-permission-ids
  "The ids of the Permissions rows held by the group with `group-id` that are ancestors or descendants of `path` (also
  checking each of `also-under-paths`, e.g. a v2-equivalent path)."
  [group-id         :- ms/PositiveInt
   path             :- :string
   also-under-paths :- [:sequential :string]]
  (t2/select-pks-vec :model/Permissions {:where (related-permissions-where group-id path also-under-paths)}))

(mu/defn related-permission-rows :- [:sequential [:map {:closed true}
                                                  [:id       ms/PositiveInt]
                                                  [:group_id ms/PositiveInt]
                                                  [:object   :string]]]
  "The `:id`, `:group_id` and `:object` of the Permissions rows related, as [[related-permission-ids]] matches them, to
  any of `related`, `[group-id path also-under-paths]` triples."
  [related :- [:sequential {:min 1} [:tuple ms/PositiveInt :string [:sequential :string]]]]
  (into []
        (m/distinct-by :id)
        (mdb/select-batched #(t2/select [:model/Permissions :id :group_id :object]
                                        {:where (into [:or] (map (partial apply related-permissions-where)) %)})
                            related)))

(mu/defn collection-permission-ids
  "The ids of the Permissions rows of the Collection with `collection-id`."
  [collection-id :- ms/PositiveInt]
  (t2/select-pks-vec :model/Permissions :collection_id collection-id))

(mu/defn database-permission-ids
  "The ids of the Permissions rows whose object is a path under the Database with `database-id`."
  [database-id :- ms/PositiveInt]
  (t2/select-pks-vec :model/Permissions {:where [:like :object (str "%/db/" database-id "/%")]}))

(mu/defn delete-permissions-with-objects!
  "Delete the Permissions rows for `objects` with raw statements, which run no Permissions hook, returning the number
  deleted."
  [objects :- [:sequential :string]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/query-one {:delete-from (t2/table-name :model/Permissions)
                                                             :where       [:in :object %]}) objects))

(mu/defn set-database-table-permissions-schema-name!
  "Set the `schema_name` of the table-level DataPermissions rows of the Database with `database-id`, via a raw table
  update because the model's before-update rejects all updates."
  [database-id :- ::lib.schema.id/database
   schema-name :- [:maybe :string]]
  (t2/query {:update (t2/table-name :model/DataPermissions)
             :set    {:schema_name schema-name}
             :where  [:and
                      [:= :db_id database-id]
                      [:not= :table_id nil]]}))

(mu/defn default-worktree-collections-exist? :- :boolean
  "Whether every one of `collection-ids` names a Collection of the default worktree."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (let [collection-ids (distinct collection-ids)]
    (= (count collection-ids)
       (t2/count :model/Collection :id [:in collection-ids] :worktree_id mdb/default-worktree-id))))

(mu/defn insert-permissions!
  "Insert the Permissions `rows`."
  [rows :- [:sequential ::permissions.schema/permissions.create]]
  (t2/insert! :model/Permissions rows))

(mu/defn permission-objects-for-user
  "The Permissions objects granted, via group membership, to the User with `user-id`."
  [user-id :- ::lib.schema.id/user]
  (map :object (mdb/query {:select [:p.object]
                           :from   [[(t2/table-name :model/PermissionsGroupMembership) :pgm]]
                           :join   [[(t2/table-name :model/PermissionsGroup) :pg] [:= :pgm.group_id :pg.id]
                                    [(t2/table-name :model/Permissions) :p]        [:= :p.group_id :pg.id]]
                           :where  [:= :pgm.user_id user-id]})))

;;; --------------------------------------------- PermissionsGroup ---------------------------------------------

(mu/defn magic-group
  "The ID, name, type, and tenant flag of the magic PermissionsGroup of `magic-group-type`, or nil."
  [magic-group-type :- :string]
  (t2/select-one [:model/PermissionsGroup :id :name :magic_group_type :is_tenant_group]
                 :magic_group_type magic-group-type))

(mu/defn group-id-by-magic-type
  "The ID of the PermissionsGroup of `magic-group-type`, or nil."
  [magic-group-type :- :string]
  (t2/select-one-pk :model/PermissionsGroup :magic_group_type magic-group-type))

(mu/defn lower-names-taken-outside :- [:set :string]
  "The lower-cased names among `lower-names` that a PermissionsGroup other than those with `excluded-ids` has."
  [lower-names  :- [:sequential {:min 1} :string]
   excluded-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (let [excluded (set excluded-ids)]
    (into #{}
          (comp (remove (comp excluded :id))
                (map (comp u/lower-case-en :name)))
          (mdb/select-batched #(t2/select [:model/PermissionsGroup :id :name]
                                          {:where [:in [:lower :name] %]})
                              (distinct lower-names)))))

(mu/defn group-exists-with-lower-names? :- :boolean
  "Whether a PermissionsGroup exists whose lower-cased name is one of `lower-names`."
  [lower-names :- [:sequential {:min 1} :string]]
  (boolean (some #(t2/exists? :model/PermissionsGroup {:where [:in [:lower :name] %]})
                 (mdb/select-partitions (distinct lower-names)))))

(mu/defn groups-except-magic-type
  "The PermissionsGroups other than the magic group of `magic-group-type`."
  [magic-group-type :- :string]
  (t2/select :model/PermissionsGroup :magic_group_type [:not= magic-group-type]))

(mu/defn non-magic-groups
  "The PermissionsGroups that are not magic groups."
  []
  (t2/select :model/PermissionsGroup {:where [:= :magic_group_type nil]}))

(mu/defn tenant-group?
  "Whether the PermissionsGroup with `group-id` is a tenant group."
  [group-id :- ms/PositiveInt]
  (t2/select-one-fn :is_tenant_group :model/PermissionsGroup :id group-id))

(mu/defn tenant-group-ids
  "The IDs of every tenant PermissionsGroup."
  []
  (t2/select-pks-set :model/PermissionsGroup :is_tenant_group true))

(mu/defn group-tenant-flags
  "A map of group ID to `:is_tenant_group` for `group-ids`."
  [group-ids :- [:set ms/PositiveInt]]
  (mdb/select-batched-map #(t2/select-pk->fn :is_tenant_group [:model/PermissionsGroup :id :is_tenant_group] :id [:in %])
                          group-ids))

(mu/defn groups-by-ids
  "The ID, name, magic type, and tenant flag of the requested groups, ordered by name within each partition of
  [[mdb/select-partition-size]] ids."
  [group-ids :- [:set ms/PositiveInt]]
  (mdb/select-batched #(t2/select [:model/PermissionsGroup :id :name :magic_group_type :is_tenant_group]
                                  :id [:in %]
                                  {:order-by [[[:lower :name]]]})
                      group-ids))

(mu/defn group-members
  "The active Users in the PermissionsGroups with `group-ids`, ordered by name within each group, each with the
  membership's `:is_group_manager` flag when `include-group-manager?`."
  [group-ids              :- [:sequential ms/PositiveInt]
   include-group-manager? :- :boolean]
  (mdb/select-batched
   #(t2/select :model/User {:select    (cond-> [:u.id
                                                [:u.id :user_id]
                                                :u.first_name
                                                :u.last_name
                                                :u.email
                                                :u.is_superuser
                                                :u.type
                                                :pgm.group_id
                                                [:pgm.id :membership_id]]
                                         include-group-manager?
                                         (conj [:pgm.is_group_manager :is_group_manager]))
                            :from      [[(t2/table-name :model/User) :u]]
                            :left-join [[(t2/table-name :model/PermissionsGroupMembership) :pgm] [:= :u.id :pgm.user_id]]
                            :where     [:and
                                        [:= :u.is_active true]
                                        [:in :pgm.group_id %]]
                            :order-by  [[[:lower :u.first_name] :asc]
                                        [[:lower :u.last_name] :asc]]})
   group-ids))

(mu/defn group-member-counts
  "A map of PermissionsGroup ID to number of active members in the group. Groups with no active members have no
  entry."
  []
  (let [results (mdb/query {:select    [[:pgm.group_id :group_id] [[:count :pgm.id] :members]]
                            :from      [[(t2/table-name :model/PermissionsGroupMembership) :pgm]]
                            :left-join [[(t2/table-name :model/User) :user] [:= :pgm.user_id :user.id]]
                            :where     [:= :user.is_active true]
                            :group-by  [:pgm.group_id]})]
    (zipmap
     (map :group_id results)
     (map :members results))))

;;; ---------------------------------------- PermissionsGroupMembership ----------------------------------------

(mu/defn other-active-member-count
  "The number of active superusers other than those with `user-ids` in the PermissionsGroup with `group-id`: all of
  them less those among `user-ids`, read `mdb/delete-partition-size` ids at a time."
  [group-id :- ms/PositiveInt
   user-ids :- [:set {:min 1} ::lib.schema.id/user]]
  (let [active-superusers (fn [& conditions]
                            (t2/count :model/PermissionsGroupMembership
                                      {:join  [[(t2/table-name :model/User) :user] [:= :user.id :user_id]]
                                       :where (into [:and
                                                     [:= :group_id group-id]
                                                     [:= :user.is_active true]
                                                     [:= :user.is_superuser true]]
                                                    conditions)}))]
    (- (active-superusers)
       (mdb/sum-batched mdb/delete-partition-size #(active-superusers [:in :user.id %]) user-ids))))

(mu/defn managed-group-ids :- [:maybe [:set ms/PositiveInt]]
  "The IDs of the PermissionsGroups the User with `user-id` manages, or nil when they manage none."
  [user-id :- ::lib.schema.id/user]
  (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id user-id :is_group_manager true))

(mu/defn memberships-for-users-in-groups
  "The PermissionsGroupMemberships of the Users with `user-ids` in the PermissionsGroups with `group-ids`."
  [user-ids  :- [:sequential {:min 1} ::lib.schema.id/user]
   group-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/PermissionsGroupMembership :user_id [:in %] :group_id [:in group-ids]) user-ids))

(mu/defn existing-membership-pairs :- [:set [:tuple ms/PositiveInt ms/PositiveInt]]
  "The `[user-id group-id]` pairs among `pairs` that already have a PermissionsGroupMembership."
  [pairs :- [:sequential [:tuple ms/PositiveInt ms/PositiveInt]]]
  (if (empty? pairs)
    #{}
    (let [wanted (set pairs)]
      (into #{}
            (comp (mapcat #(t2/select [:model/PermissionsGroupMembership :user_id :group_id]
                                      :user_id  [:in (vec %)]
                                      :group_id [:in (vec (distinct (map second pairs)))]))
                  (map (juxt :user_id :group_id))
                  (filter wanted))
            (partition-all mdb/create-partition-size (distinct (map first pairs)))))))

(mu/defn delete-group-memberships!
  "Delete the PermissionsGroupMemberships with `ids` through the model, returning the number deleted."
  [ids :- [:sequential {:min 1} ms/PositiveInt]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! :model/PermissionsGroupMembership :id [:in %]) ids))

;;; ------------------------------------------------ Revisions ------------------------------------------------

(mu/defn latest-permissions-revision-id
  "The highest ID of any PermissionsRevision, or nil."
  []
  (:id (t2/select-one [:model/PermissionsRevision [[:max :id] :id]])))

(mu/defn latest-collection-permission-graph-revision-id
  "The highest ID of any CollectionPermissionGraphRevision, or nil."
  []
  (:id (t2/select-one [:model/CollectionPermissionGraphRevision [[:max :id] :id]])))

(mu/defn latest-application-permissions-revision-id
  "The highest ID of any ApplicationPermissionsRevision, or nil."
  []
  (:id (t2/select-one [:model/ApplicationPermissionsRevision [[:max :id] :id]])))

;;; ----------------------------------------------- Collections -----------------------------------------------

(mu/defn collection
  "The Collection with `collection-id`, or nil."
  [collection-id :- ::lib.schema.id/collection]
  (t2/select-one :model/Collection :id collection-id))

(mu/defn collections-by-id :- [:map-of ::lib.schema.id/collection (ms/InstanceOf :model/Collection)]
  "The Collections with `collection-ids`, by id."
  [collection-ids :- [:sequential {:min 1} ::lib.schema.id/collection]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/Collection :id [:in %]) collection-ids))

(mu/defn personal-or-descendant-collection-ids
  "The IDs among `collection-ids` that are personal Collections, or descendants of one."
  [collection-ids :- [:set ::lib.schema.id/collection]]
  (mdb/select-batched-set
   (fn [ids]
     (t2/select-pks-set :model/Collection
                        {:where [:and
                                 [:in :id ids]
                                 [:or [:not= :personal_owner_id nil]
                                  [:exists ^:allow-subquery
                                   {:select [1]
                                    :from   [[(t2/table-name :model/Collection) :pc]]
                                    :where  [:and
                                             [:not= :pc.personal_owner_id nil]
                                             [:like (u/qualified-key (t2/table-name :model/Collection) :location)
                                              [:concat "/" :pc.id "/%"]]]}]]]}))
   collection-ids))

(mu/defn collection-ids-in-other-namespace
  "The IDs among `collection-ids` that do not belong to `namespace` (nil meaning the default namespace)."
  [collection-ids :- [:set ::lib.schema.id/collection]
   namespace      :- [:maybe [:or :keyword :string]]]
  (mdb/select-batched-set #(t2/select-pks-set :model/Collection
                                              {:where [:and [:in :id %]
                                                       (cond->> [[:not= :namespace (some-> namespace name)]]
                                                         (nil? namespace)  (into [:and [:not= :namespace "analytics"]])
                                                         (some? namespace) (into [:or [:= :namespace nil]]))]})
                          collection-ids))

(mu/defn library-collection-ids
  "The IDs of the library Collections."
  []
  (t2/select-pks-set :model/Collection :type [:in ["library" "library-data" "library-metrics" "library-dashboards"]]))

(mu/defn namespace-clause
  "Honey SQL clause to filter `namespace-keyword` by `namespace-val`, also matching the audit-app and tenant
  namespaces when applicable."
  [namespace-keyword             :- :keyword
   namespace-val                 :- [:maybe [:or :keyword :string]]
   & [include-tenant-namespaces?] :- [:* [:maybe :boolean]]]
  [:or
   [:= namespace-keyword namespace-val]
   (when (and (nil? namespace-val)
              (premium-features/enable-audit-app?))
     [:= namespace-keyword "analytics"])
   (when (and include-tenant-namespaces? (nil? namespace-val) (setting/get :use-tenants))
     [:= namespace-keyword "shared-tenant-collection"])
   (when (and include-tenant-namespaces? (nil? namespace-val) (setting/get :use-tenants))
     [:= namespace-keyword "tenant-specific"])])

(defn- collection-graph-partition-rows
  "The reducible rows [[collection-graph-rows]] gives for one partition of `ids-without-root`."
  [collection-namespace include-root? root-object ids-without-root group-ids admin-group-id]
  (t2/reducible-query
   {:with [[:eligible_collections
            ^:allow-subquery
            {:select [:id]
             :from   [(t2/table-name :model/Collection)]
             :where  [:and
                      [:or [:= :type nil] [:not= :type "trash"]]
                      (namespace-clause :namespace (u/qualified-name collection-namespace))
                      [:not :archived]
                      [:= :personal_owner_id nil]
                      (when (seq ids-without-root)
                        [:in :id ids-without-root])
                      [:not [:exists ^:allow-subquery
                             {:select [1]
                              :from   [[(t2/table-name :model/Collection) :pc]]
                              :where  [:and
                                       [:not= :pc.personal_owner_id nil]
                                       [:like (u/qualified-key (t2/table-name :model/Collection) :location)
                                        [:concat "/" :pc.id "/%"]]]}]]]}]
           [:relevant_permissions
            ^:allow-subquery
            {:select [:group_id :collection_id :perm_value]
             :from   [(t2/table-name :model/Permissions)]
             :where  (into [:and
                            [:= :perm_type "perms/collection-access"]
                            [:not= :collection_id nil]]
                           (when (seq group-ids)
                             [[:in :group_id group-ids]]))}]]
    :union-all
    [;; Query 1: Root collection permissions, exclude this query if collection-ids are supplied
     ;; and :root is not present in that collection
     ^:allow-subquery
     {:select   [[:pg.id :group_id]
                 [nil :collection_id]
                 [[:max [:case [:= :p.object root-object]
                         [:inline 1]
                         :else [:inline 0]]] :writable]
                 [[:max [:case [:= :p.object (str root-object "read/")]
                         [:inline 1]
                         :else [:inline 0]]] :readable]]
      :from     [[(t2/table-name :model/PermissionsGroup) :pg]]
      :join     [[(t2/table-name :model/Permissions) :p] [:and
                                                          [:= :p.group_id :pg.id]
                                                          [:or [:= :p.object root-object]
                                                           [:= :p.object (str root-object "read/")]]]]
      :where    (into [:and [:inline include-root?]]
                      (when (seq group-ids)
                        [[:in :pg.id group-ids]]))
      :group-by [:pg.id]}
     ;; Query 2: Regular collection permissions
     ^:allow-subquery
     {:select   [[:pg.id :group_id]
                 [:c.id :collection_id]
                 [[:max [:case [:= :p.perm_value "read-and-write"]
                         [:inline 1]
                         :else [:inline 0]]] :writable]
                 [[:max [:case [:or [:= :p.perm_value "read-and-write"]
                                [:= :p.perm_value "read"]]
                         [:inline 1]
                         :else [:inline 0]]] :readable]]
      :from     [[(t2/table-name :model/PermissionsGroup) :pg]]
      :join     [[:relevant_permissions :p] [:= :p.group_id :pg.id]
                 [:eligible_collections :c] [:= :p.collection_id :c.id]]
      :where    [:not= :c.id nil]
      :group-by [:pg.id :c.id]}
     ;; Query 3: The Administrators group has write access to all collections
     ;; but does not have any explicit permissions.
     ^:allow-subquery
     {:select [[admin-group-id :group_id]
               [:c.id :collection_id]
               [[:inline 1] :writable]
               [[:inline 1] :readable]]
      :from   [[:eligible_collections :c]]}]}))

(mu/defn collection-graph-rows
  "Reducible group/collection/writable/readable rows of the collection permissions graph for `collection-namespace`,
  restricted to `ids-without-root` (or every Collection when empty) and `group-ids` (or every group when empty).
  `include-root?` controls whether the root-collection rows are included, and `admin-group-id` is the id of the
  Administrators group, which implicitly has write access to every Collection."
  [collection-namespace :- [:maybe [:or :keyword :string]]
   include-root?        :- :boolean
   root-object           :- :string
   ids-without-root      :- [:maybe [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]
   group-ids             :- [:maybe [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]
   admin-group-id        :- [:maybe ms/PositiveInt]]
  (eduction
   (mapcat (fn [[i ids-without-root]]
             (collection-graph-partition-rows collection-namespace (and include-root? (zero? i)) root-object
                                              ids-without-root group-ids admin-group-id)))
   (map-indexed vector (if (seq ids-without-root)
                         (mdb/select-partitions ids-without-root)
                         [ids-without-root]))))

;;; ------------------------------------------- Collection permissions -------------------------------------------

(mr/def ::collection-user
  "What the Collection clauses read about the user they answer for: a nil `:user-id` in a superuser context without a
  user, such as `request/as-admin`, the Collections of their tenant, and whether the instance uses tenants."
  [:map {:closed true}
   [:user-id               [:maybe ::lib.schema.id/user]]
   [:is-superuser?         :boolean]
   [:is-data-analyst?      :boolean]
   [:tenant-collection-ids [:sequential ms/PositiveInt]]
   [:use-tenants?          :boolean]])

(mr/def ::root-objects
  "The read-and-write and read permission objects of the root Collection a nil collection id stands for."
  [:map {:closed true}
   [:write-object :string]
   [:read-object  :string]])

(defn- user-groups-query
  "The ids of the groups of the user with `user-id`, inlined like every value of the Collection clauses, as in the data
  permission clauses they are combined with: H2 loses the parameters of a CTE that another CTE reads."
  [user-id]
  ^:allow-subquery {:select [:group_id]
                    :from   [(t2/table-name :model/PermissionsGroupMembership)]
                    :where  [:= :user_id [:inline user-id]]})

(defn- collection-rows-clause
  "Whether a group of the user with `user-id` holds a permission row of the Collection aliased `perms_collection` for
  `permission-level`: a `read-and-write` one for write, and also a `read` one for read, looked up by the Collection id
  the row carries."
  [user-id permission-level]
  [:exists ^:allow-subquery {:select [[[:inline 1]]]
                             :from   [[(t2/table-name :model/Permissions) :perms_row]]
                             :where  [:and
                                      [:= :perms_row.collection_id :perms_collection.id]
                                      [:= :perms_row.perm_type [:literal :perms/collection-access]]
                                      [:in :perms_row.perm_value (cond-> [[:literal :read-and-write]]
                                                                   (= permission-level :read) (conj [:literal :read]))]
                                      [:in :perms_row.group_id (user-groups-query user-id)]]}])

(defn- own-collection-clause
  "Whether the user of `user` writes the Collection aliased `perms_collection` whatever their groups hold: their personal
  Collection and its descendants, their tenant Collections, and the transforms namespace for a data analyst."
  [{:keys [user-id tenant-collection-ids] :as user}]
  (when user-id
    [:or
     [:= :perms_collection.personal_owner_id [:inline user-id]]
     [:exists ^:allow-subquery {:select [[[:inline 1]]]
                                :from   [[(t2/table-name :model/Collection) :perms_personal]]
                                :where  [:and
                                         [:= :perms_personal.personal_owner_id [:inline user-id]]
                                         [:like :perms_collection.location [:concat [:literal "/"] :perms_personal.id [:literal "/%"]]]]}]
     (when (seq tenant-collection-ids)
       [:in :perms_collection.id (mapv (fn [id] [:inline id]) tenant-collection-ids)])
     (when (:is-data-analyst? user)
       [:= :perms_collection.namespace [:literal "transforms"]])]))

(defn- collection-level-clause
  "A HoneySQL clause holding when `user` has `permission-level` on the Collection aliased `perms_collection`."
  [{:keys [user-id is-superuser?] :as user} permission-level]
  (if is-superuser?
    every-row-clause
    [:or
     (own-collection-clause user)
     (collection-rows-clause user-id permission-level)]))

(defn- collection-rank-case
  "A HoneySQL CASE giving, for the Collection aliased `perms_collection`, 2 when the user of `user` writes it, 1 when they only
  read it, and 0 otherwise."
  [user]
  [:case
   (collection-level-clause user :write) [:inline 2]
   (collection-level-clause user :read)  [:inline 1]
   :else                                      [:inline 0]])

(defn- trash-clause
  "Whether the Collection aliased `perms_collection` is the trash."
  []
  [:= :perms_collection.type [:literal "trash"]])

(defn- listed-collection-clause
  "The clause over the Collection aliased `perms_collection` applying the criteria of `options` beyond permissions: the trash,
  archived Collections, shared tenant Collections on an instance without tenants, and an archive operation."
  [{:keys [use-tenants?]}
   {:keys [include-trash-collection? include-archived-items archive-operation-id]}]
  [:and
   (when-not include-trash-collection?
     [:or [:= :perms_collection.type nil] [:not= :perms_collection.type [:literal "trash"]]])
   (case include-archived-items
     :exclude [:= :perms_collection.archived false]
     ;; the trash is included when viewing archived items only
     :only    [:or [:= :perms_collection.archived true] (trash-clause)]
     :all     nil)
   (when-not use-tenants?
     [:or [:= :perms_collection.namespace nil] [:not= :perms_collection.namespace [:literal "shared-tenant-collection"]]])
   (when archive-operation-id
     ;; the trash is part of every archive operation
     [:or [:= :perms_collection.archive_operation_id archive-operation-id] (trash-clause)])])

(defn- object-literal
  "The permission object `object` as a literal when it holds nothing but the characters of a path of a known namespace,
  and otherwise as it is, for a parameter: a namespace can come from a request."
  [object]
  (if (re-matches #"[a-z0-9/_-]+" object)
    [:literal object]
    object))

(defn- root-collection-clause
  "A clause holding when `user` has `permission-level` on the root Collection of `root-namespace`, whose permission
  objects are `root-objects`, and which nothing archived or archived together lists."
  [{:keys [user-id is-superuser?] :as user}
   {:keys [write-object read-object]}
   {:keys [permission-level include-archived-items archive-operation-id root-namespace]}]
  (when-not (or (= include-archived-items :only) archive-operation-id)
    (cond
      is-superuser?
      every-row-clause

      (and (= (some-> root-namespace name) "transforms") (:is-data-analyst? user))
      every-row-clause

      user-id
      [:exists ^:allow-subquery
       {:select [[[:inline 1]]]
        :from   [[(t2/table-name :model/Permissions) :perms_row]]
        :where  [:and
                 [:in :perms_row.object (cond-> [(object-literal write-object)]
                                          (= permission-level :read) (conj (object-literal read-object)))]
                 [:in :perms_row.group_id (user-groups-query user-id)]]}])))

(defn- visible-collection-where
  "The HoneySQL where-clause over the Collection aliased `perms_collection` holding when it is listed to the user of
  `user` with `options` (see `::permissions.schema/collection-filter-options`)."
  [user options]
  (let [options (merge {:permission-level :read, :include-archived-items :exclude} options)]
    [:and
     [:or
      (collection-level-clause user (:permission-level options))
      (when (:include-trash-collection? options) (trash-clause))]
     (listed-collection-clause user options)]))

(defn- qualified-column?
  "Whether `column` names its table, as in `:report_card.collection_id`."
  [column]
  (and (keyword? column) (str/includes? (name column) ".")))

(def ^:private QualifiedColumn
  "A column keyword naming its table, so that it can't refer to a column of a table in the clause's subqueries."
  [:fn {:error/message "a column qualified with its table, such as :report_card.collection_id"} qualified-column?])

(defn- check-qualified-column
  "Throws unless `column` is qualified with its table, also where schemas aren't checked: a bare `:id` would compare the
  probed Collection with itself."
  [column]
  (when-not (qualified-column? column)
    (throw (ex-info (str "The column must be qualified with its table: " column) {:column column}))))

(mu/defn visible-collections-filter-clause :- [:fn vector?]
  "A HoneySQL where-clause holding when `collection-id-field` is a Collection listed to the user of `user` with
  `options` (see `::permissions.schema/collection-filter-options`), or nil when they have the permission on the root Collection of its namespace. A
  correlated `EXISTS` probes the Collection of each row, so a query asking about a few rows doesn't work out every
  visible Collection."
  [collection-id-field :- QualifiedColumn
   user                :- ::collection-user
   root-objects        :- ::root-objects
   options             :- ::permissions.schema/collection-filter-options]
  (check-qualified-column collection-id-field)
  (let [options (merge {:permission-level :read, :include-archived-items :exclude} options)]
    [:or
     (when-let [root (root-collection-clause user root-objects options)]
       [:and [:= collection-id-field nil] root])
     [:exists
      ^:allow-subquery
      {:select [[[:inline 1]]]
       :from   [[(t2/table-name :model/Collection) :perms_collection]]
       :where  [:and
                [:= :perms_collection.id collection-id-field]
                (visible-collection-where user options)]}]]))

(mu/defn collection-ranks :- [:sequential [:map [:id ms/PositiveInt] [:rank :int]]]
  "For each of the Collections with `collection-ids`, 2 when `user` writes it, 1 when they only read it, and 0
  otherwise."
  [user           :- ::collection-user
   collection-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/query {:select [:perms_collection.id [(collection-rank-case user) :rank]]
                                  :from   [[(t2/table-name :model/Collection) :perms_collection]]
                                  :where  [:in :perms_collection.id %]})
                      collection-ids))

(mu/defn collection-ranks-for-users :- [:sequential [:map {:closed true}
                                                     [:user-id ms/PositiveInt]
                                                     [:id      ms/PositiveInt]
                                                     [:rank    :int]]]
  "For each of `users`, each with a user id, and each of the Collections with `collection-ids`, the rank
  [[collection-ranks]] gives, from one statement."
  [users          :- [:sequential [:and ::collection-user [:map [:user-id ms/PositiveInt]]]]
   collection-ids :- [:sequential ms/PositiveInt]]
  (into []
        (map (fn [{:keys [user_id] :as row}] (-> row (dissoc :user_id) (assoc :user-id user_id))))
        (t2/query {:union-all (mapv (fn [{:keys [user-id] :as user}]
                                      ^:allow-subquery {:select [[[:inline user-id] :user_id]
                                                                 :perms_collection.id
                                                                 [(collection-rank-case user) :rank]]
                                                        :from   [[(t2/table-name :model/Collection) :perms_collection]]
                                                        :where  [:in :perms_collection.id collection-ids]})
                                    users)})))

(mu/defn root-collection-objects-for-users :- [:sequential [:map {:closed true}
                                                            [:user-id ms/PositiveInt]
                                                            [:object  :string]]]
  "The permission objects among `objects` that a group of each of the Users with `user-ids` holds a row for, from one
  statement per partition of `user-ids`."
  [user-ids :- [:sequential ms/PositiveInt]
   objects  :- [:sequential :string]]
  (mapv (fn [{:keys [user_id object]}] {:user-id user_id :object object})
        (mdb/select-batched #(t2/query {:select-distinct [[:pgm.user_id :user_id] :p.object]
                                        :from            [[(t2/table-name :model/Permissions) :p]]
                                        :join            [[(t2/table-name :model/PermissionsGroupMembership) :pgm]
                                                          [:= :pgm.group_id :p.group_id]]
                                        :where           [:and
                                                          [:in :pgm.user_id %]
                                                          [:in :p.object objects]]})
                            user-ids)))

(mu/defn some-collection-rank :- :int
  "2 when `user` writes a listed Collection, 1 when they only read one, and 0 otherwise, stopping at the first match."
  [user :- ::collection-user]
  (let [some-collection (fn [permission-level]
                          [:exists ^:allow-subquery
                           {:select [[[:inline 1]]]
                            :from   [[(t2/table-name :model/Collection) :perms_collection]]
                            :where  (visible-collection-where user {:permission-level permission-level})}])]
    (:rank (t2/query-one {:select [[[:case
                                     (some-collection :write) [:inline 2]
                                     (some-collection :read)  [:inline 1]
                                     :else                    [:inline 0]]
                                    :rank]]}))))

(mu/defn user-permission-objects :- [:set :string]
  "The permission objects among `objects` that a group of the User with `user-id` holds a row for."
  [user-id :- ::lib.schema.id/user
   objects :- [:sequential :string]]
  (into #{}
        (map :object)
        (mdb/select-batched #(t2/query {:select-distinct [:p.object]
                                        :from            [[(t2/table-name :model/Permissions) :p]]
                                        :join            [[(t2/table-name :model/PermissionsGroupMembership) :pgm]
                                                          [:= :pgm.group_id :p.group_id]]
                                        :where           [:and
                                                          [:= :pgm.user_id user-id]
                                                          [:in :p.object %]]})
                            objects)))

(mu/defn root-collection-rank :- :int
  "2 when a group of the user with `user-id` holds the permission row `write-object` of a root Collection, 1 when one
  holds its `read-object`, and 0 otherwise."
  [user-id      :- ::lib.schema.id/user
   write-object :- :string
   read-object  :- :string]
  (let [objects (into #{}
                      (map :object)
                      (t2/query {:select [:p.object]
                                 :from   [[(t2/table-name :model/Permissions) :p]]
                                 :join   [[(t2/table-name :model/PermissionsGroupMembership) :pgm]
                                          [:= :pgm.group_id :p.group_id]]
                                 :where  [:and
                                          [:= :pgm.user_id user-id]
                                          [:in :p.object [write-object read-object]]]}))]
    (cond
      (contains? objects write-object) 2
      (contains? objects read-object)  1
      :else                            0)))

;;; ------------------------------------------------- Users -------------------------------------------------

(mu/defn user-superuser?
  "Whether the User with `user-id` is a superuser."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one-fn :is_superuser :model/User :id user-id))

(mu/defn user-data-analyst?
  "Whether the User with `user-id` is a data analyst."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one-fn :is_data_analyst :model/User :id user-id))

(mu/defn member-flags-by-user-ids :- [:map-of ::lib.schema.id/user [:map {:closed true}
                                                                    [:id           ::lib.schema.id/user]
                                                                    [:tenant_id    [:maybe ms/PositiveInt]]
                                                                    [:is_superuser :boolean]]]
  "The map from id to the id, tenant id and superuser flag of the Users with `user-ids`."
  [user-ids :- [:set ::lib.schema.id/user]]
  (mdb/select-batched-map #(t2/select-pk->fn identity [:model/User :id :tenant_id :is_superuser] :id [:in %]) user-ids))

(mu/defn earliest-user-join-date
  "The earliest `date_joined` of any User, or nil."
  []
  (:min (t2/select-one [:model/User [[:min :date_joined] :min]])))

;;; --------------------------------------------- Databases and Tables ---------------------------------------------

(mu/defn non-destination-database-ids
  "The IDs of the Databases that are not routing destinations."
  []
  (t2/select-pks-vec :model/Database :router_database_id nil))

(mu/defn destination-database-ids :- [:set ::lib.schema.id/database]
  "The ids among `database-ids` of the Databases that are routing destinations."
  [database-ids :- [:sequential {:min 1} ::lib.schema.id/database]]
  (into #{} (mdb/select-batched #(t2/select-pks-set :model/Database
                                                    :id                 [:in %]
                                                    :router_database_id [:not= nil])
                                database-ids)))

(mu/defn table-location
  "The ID, Database ID, schema, and data source of the Table with `table-id`.

  `:data_source` is included because new-table permission defaults branch on whether the table came from an upload;
  see [[metabase.permissions.data-permissions/set-default-table-permissions!]]."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one [:model/Table :id :db_id :schema :data_source] :id table-id))

(mu/defn table-database-id
  "The Database ID of the Table with `table-id`."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one-fn :db_id :model/Table :id table-id))

(mu/defn table-database-ids
  "The ID and Database ID of the Tables with `table-ids`."
  [table-ids :- [:set ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select [:model/Table :id :db_id] :id [:in %]) table-ids))

(mu/defn active-table-locations-for-database
  "The ID, Database ID, and schema of the active Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select [:model/Table :id :db_id :schema] :db_id database-id :active true))

(mu/defn table-ids-and-schemas-excluding
  "The ID and schema of the Tables of the Database with `database-id` other than `excluded-table-ids`."
  [database-id        :- ::lib.schema.id/database
   excluded-table-ids :- [:sequential ::lib.schema.id/table]]
  (let [excluded (set excluded-table-ids)]
    (into [] (remove (comp excluded :id)) (t2/select [:model/Table :id :schema] :db_id database-id))))

(mu/defn field-visibility-info
  "The ID, visibility type, and Table ID of the Fields with `field-ids`."
  [field-ids :- [:set ::lib.schema.id/field]]
  (mdb/select-batched #(t2/select [:model/Field :id :visibility_type :table_id] :id [:in %]) field-ids))

(mu/defn instance-by-id
  "The instance of `model` with `id`, or nil."
  [model :- :keyword
   id    :- ms/PositiveInt]
  (t2/select-one model :id id))
