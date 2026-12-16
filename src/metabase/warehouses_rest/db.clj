(ns ^{:instrument/args true} metabase.warehouses-rest.db
  "Application database queries for the warehouses REST module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for hydration."
  (:require
   [clojure.string :as str]
   [metabase.app-db.core :as mdb]
   [metabase.funnysql.util :as funnysql.util]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn active-visible-tables-for-databases
  "The active, visible Tables of the Databases with `database-ids`, in schema then display name order within each
  Database."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched #(t2/select :model/Table
                                  :active          true
                                  :db_id           [:in %]
                                  :data_layer [:not= :hidden]
                                  {:order-by [[[:lower :schema] :asc]
                                              [[:lower :display_name] :asc]]})
                      database-ids))

(mu/defn active-top-level-fields-for-tables
  "The id, Table id, name, types and key columns of the active, top-level Fields of the Tables with `table-ids` that
  are not sensitive or retired, in position order within each Table."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select [:model/Field :id :table_id :name :base_type :position
                                   :semantic_type :database_is_pk :fk_target_field_id]
                                  :table_id        [:in %]
                                  :active          true
                                  :parent_id       nil
                                  :visibility_type [:not-in ["sensitive" "retired"]]
                                  {:order-by [[:table_id :asc] [:position :asc] [:name :asc]]})
                      table-ids))

(mu/defn active-catalog-fields-for-tables
  "Every active, non-sensitive, non-retired Field (including nested Fields with `parent_id`) of the Tables with
  `table-ids`, in Table id, position, database position, name and id order."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select [:model/Field
                                   :id :table_id :parent_id :name :display_name :nfc_path :description
                                   :database_type :base_type :effective_type :coercion_strategy :semantic_type
                                   :position :database_position :database_is_pk :database_is_nullable
                                   :database_required :database_indexed :database_partitioned
                                   :database_is_auto_increment :database_is_generated :database_default
                                   :fk_target_field_id :last_analyzed :fingerprint :has_field_values
                                   :visibility_type :preview_display]
                                  :table_id               [:in %]
                                  :active                 true
                                  :is_defective_duplicate false
                                  :visibility_type        [:not-in ["sensitive" "retired"]]
                                  {:order-by [[:table_id :asc] [:position :asc] [:database_position :asc]
                                              [:name :asc] [:id :asc]]})
                      table-ids))

(mu/defn table-constraints-for-tables
  "The TableConstraint rows of the Tables with `table-ids`, ordered by Table id, constraint type, name and id."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select :model/TableConstraint
                                  :table_id [:in %]
                                  {:order-by [[:table_id :asc] [:constraint_type :asc] [:name :asc] [:id :asc]]})
                      table-ids))

(mu/defn full-field-values-for-fields
  "The `:full` FieldValues rows (field_id, values, has_more_values, updated_at) for the Fields with `field-ids`."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (mdb/select-batched #(t2/select [:model/FieldValues :field_id :values :has_more_values :updated_at]
                                  :field_id [:in %]
                                  :type     :full
                                  {:order-by [[:updated_at :asc] [:id :asc]]})
                      field-ids))

(mu/defn database-internals-for-database
  "The `:model/DatabaseInternals` row for `database-id`, or nil when Stage 1B internals have not been collected."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/DatabaseInternals :db_id database-id))

(mu/defn table-internals-for-tables
  "The `:model/TableInternals` rows for the Tables with `table-ids`, ordered by Table id and id."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select :model/TableInternals
                                  :table_id [:in %]
                                  {:order-by [[:table_id :asc] [:id :asc]]})
                      table-ids))

(mu/defn field-internals-for-fields
  "The `:model/FieldInternals` rows for the Fields with `field-ids`, ordered by Field id and id."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (mdb/select-batched #(t2/select :model/FieldInternals
                                  :field_id [:in %]
                                  {:order-by [[:field_id :asc] [:id :asc]]})
                      field-ids))

(mu/defn active-visible-schemas-for-databases
  "The distinct Database id and schema pairs of the active, visible Tables of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched #(t2/query {:select-distinct [:db_id :schema]
                                  :from            [(t2/table-name :model/Table)]
                                  :where           [:and
                                                    [:in :db_id %]
                                                    [:= :active true]
                                                    [:not= :data_layer "hidden"]]})
                      database-ids))

(mu/defn databases-where
  "The Databases visible to the user with `user-id` (`is-superuser?`/`is-data-analyst?` further widen visibility), in
  name then engine order. Excludes stub Databases unless `include-stubs?` and the audit Database unless
  `include-analytics?`. Restricted to Databases routed from `router-database-id` when given, otherwise to non-routed
  Databases. When `filter-by-data-access?` is true, further restricted to Databases the user can query, manage, or edit
  the metadata of."
  [user-id                :- ::lib.schema.id/user
   is-superuser?          :- :boolean
   is-data-analyst?       :- :boolean
   filter-by-data-access? :- :boolean
   router-database-id     :- [:maybe ::lib.schema.id/database]
   include-analytics?     :- :boolean
   include-stubs?         :- :boolean]
  (let [user-info  {:user-id user-id :is-superuser? is-superuser? :is-data-analyst? is-data-analyst?}
        base-where [:and
                    (when-not include-stubs?
                      [:= :is_stub false])
                    (when-not include-analytics?
                      [:= :is_audit false])
                    (if router-database-id
                      [:= :router_database_id router-database-id]
                      [:= :router_database_id nil])]
        where      (if filter-by-data-access?
                     [:and base-where
                      [:or
                       (perms/visible-databases-filter-clause :id user-info {:perms/create-queries :query-builder})
                       (perms/visible-databases-filter-clause :id user-info {:perms/manage-database :yes})
                       (perms/visible-databases-filter-clause :id user-info {:perms/manage-table-metadata :yes})]]
                     base-where)]
    (t2/select :model/Database {:order-by [[[:lower :name]] [[:lower :engine]]]
                                :where where})))

(mu/defn database-exists?
  "Whether a Database with `database-id` exists."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/Database :id database-id))

(mu/defn non-destination-database-exists?
  "Whether a Database with `database-id` that is not a routing destination exists."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/Database :id database-id :router_database_id nil))

(mu/defn destination-database-exists-for-router?
  "Whether the Database with `database-id` has routing destinations."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/Database :router_database_id database-id))

(mu/defn autocomplete-tables
  "Up to `limit` id, Database id, schema, and name rows of the active, visible Tables of the Database with
  `database-id` whose lower-cased name matches the SQL LIKE `like-pattern` (a Honey SQL LIKE right-hand side, see
  `metabase.util.honey-sql-2/like-substring`/`like-prefix`), in name order."
  [database-id  :- ::lib.schema.id/database
   like-pattern :- [:or :string vector?]
   limit        :- ms/PositiveInt]
  (t2/select [:model/Table :id :db_id :schema :name]
             {:where    [:and [:= :db_id database-id]
                         [:= :active true]
                         [:like [:lower :name] like-pattern]
                         [:not= :data_layer "hidden"]]
              :order-by [[[:lower :name] :asc]]
              :limit    limit}))

(defn- autocomplete-cards-search-clause
  "`search-card-slug` should be in a format like '123-foo-bar' or '123' or 'foo-bar', where 123 is the card ID
  and foo-bar is a prefix of the card name converted into a slug.

  If the search string contains a number like '123' we match that as a prefix against the card IDs.
  If the search string contains a number at the start AND text like '123-foo' we match do an exact match on card ID,
  and a substring match on the card name.
  If the search string does not start with a number, and is text like 'foo' we match that as a substring on the card
  name."
  [search-card-slug]
  (let [search-id   (re-find #"\d*" search-card-slug)
        search-name (-> (re-matches #"\d*-?(.*)" search-card-slug)
                        second
                        (str/replace #"-" " ")
                        u/lower-case-en)]
    (cond
      ;; e.g. search-string = "123"
      (and (not-empty search-id) (empty? search-name))
      [:like
       [:cast (u/qualified-key (t2/table-name :model/Card) :id) (if (= (mdb/db-type) :mysql) :char :text)]
       (str search-id "%")]

      ;; e.g. search-string = "123-foo"
      (and (not-empty search-id) (not-empty search-name))
      [:and
       [:= (u/qualified-key (t2/table-name :model/Card) :id) (parse-long search-id)]
       ;; this is a prefix match to be consistent with substring matches on the entire slug
       [:like [:lower (u/qualified-key (t2/table-name :model/Card) :name)] (funnysql.util/like-prefix search-name)]]

      ;; e.g. search-string = "foo"
      (and (empty? search-id) (not-empty search-name))
      [:like [:lower (u/qualified-key (t2/table-name :model/Card) :name)] (funnysql.util/like-substring search-name)])))

(mu/defn autocomplete-cards
  "Up to 50 unarchived Cards of the Database with `database-id` matching `search-card-slug` (see
  [[autocomplete-cards-search-clause]]), with their Collection name, models first then newest first. Dashboard
  questions are excluded unless `include-dashboard-questions?`."
  [database-id                    :- ::lib.schema.id/database
   search-card-slug               :- :string
   include-dashboard-questions?   :- [:maybe :boolean]]
  (t2/select [:model/Card :id :type :database_id :name :collection_id
              [:collection.name :collection_name]]
             {:where    [:and
                         [:= (u/qualified-key (t2/table-name :model/Card) :database_id) database-id]
                         [:= (u/qualified-key (t2/table-name :model/Card) :archived) false]
                         (when-not include-dashboard-questions?
                           [:= (u/qualified-key (t2/table-name :model/Card) :dashboard_id) nil])
                         (autocomplete-cards-search-clause search-card-slug)]
              :left-join [[(t2/table-name :model/Collection) :collection] [:= :collection.id (u/qualified-key (t2/table-name :model/Card) :collection_id)]]
              ;; prioritize models. This relies of `model` coming before `question` alphabetically, and Tamas pointed
              ;; out this is a little brittle. He's right -- once we put v2 Metrics in then we can replace this with a
              ;; fancy `CASE` expression or something so we can sort things exactly how we like.
              :order-by [[:type :asc]
                         [(u/qualified-key (t2/table-name :model/Card) :id) :desc]] ; sort by most recently created after sorting by type
              :limit    50}))

(mu/defn autocomplete-fields
  "Up to `limit` name, type, id, and Table of the active, non-sensitive Fields of active Tables of the Database with
  `database-id` whose lower-cased name matches the SQL LIKE `like-pattern` (a Honey SQL LIKE right-hand side, see
  `metabase.util.honey-sql-2/like-substring`/`like-prefix`), in field then table name order."
  [database-id  :- ::lib.schema.id/database
   like-pattern :- [:or :string vector?]
   limit        :- ms/PositiveInt]
  ;; NOTE: measuring showed that this query performance is improved ~4x when adding trgm index in pgsql and ~10x when
  ;; adding a index on `lower(metabase_field.name)` for ordering (trgm index having on impact on queries with index).
  ;; Pgsql now has an index on that (see migration `v49.2023-01-24T12:00:00`) as other dbms do not support indexes on
  ;; expressions.
  (t2/select [:model/Field :name :base_type :semantic_type :id :table_id [:table.name :table_name]]
             (u/qualified-key (t2/table-name :model/Field) :active)          true
             (u/qualified-key (t2/table-name :model/Field) :visibility_type) [:not-in ["sensitive" "retired"]]
             :table.db_id                    database-id
             {:where      [:like [:lower (u/qualified-key (t2/table-name :model/Field) :name)] like-pattern]
              :order-by   [[[:lower (u/qualified-key (t2/table-name :model/Field) :name)] :asc]
                           [[:lower :table.name] :asc]]
              ;; checking for table.active in join makes query faster when there are a lot of inactive tables
              :inner-join [[(t2/table-name :model/Table) :table] [:and :table.active
                                                                  [:= :table.id (u/qualified-key (t2/table-name :model/Field) :table_id)]]]
              :limit      limit}))

(mu/defn table-ids-for-database
  "The ids of the Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select-fn-set :id :model/Table, :db_id database-id))

(mu/defn non-sensitive-fields-for-tables
  "The id, name, display name, Table id, and types of the non-sensitive Fields of the Tables with `table-ids`."
  [table-ids :- [:set ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select [:model/Field :id :name :display_name :table_id :base_type :semantic_type]
                                  :table_id        [:in %]
                                  :visibility_type [:not-in ["sensitive" "retired"]])
                      table-ids))

(mu/defn sample-database
  "The sample Database, or nil."
  []
  (t2/select-one :model/Database :is_sample true))

(mu/defn database
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn databases-named
  "The Databases named `db-name`, as the app DB's collation compares names, that are not routing destinations, oldest
  first."
  [db-name :- :string]
  (t2/select :model/Database :name db-name :router_database_id nil {:order-by [[:id :asc]]}))

(mu/defn destination-database-ids :- [:sequential ::lib.schema.id/database]
  "The ids of the routing destination Databases of the Database with `router-database-id`."
  [router-database-id :- ::lib.schema.id/database]
  (vec (t2/select-pks-vec :model/Database :router_database_id router-database-id)))

(mu/defn active-tables-for-database
  "The active Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select :model/Table :db_id database-id :active true))

(mu/defn active-table-schemas
  "The distinct schemas of the active Tables of the Database with `database-id`, in schema order. Unless
  `include-hidden?`, Tables whose `data_layer` is hidden are left out."
  [database-id     :- ::lib.schema.id/database
   include-hidden? :- :boolean]
  (let [clauses (cond-> []
                  (not include-hidden?) (conj [:not= :data_layer "hidden"]))]
    (t2/select-fn-set :schema :model/Table :db_id database-id :active true
                      (merge {:order-by [[[:lower :schema] :asc]]}
                             (when clauses
                               {:where (into [:and] clauses)})))))

(mu/defn active-tables-in-schema
  "The active Tables in `schema` of the Database with `database-id`, in display name order."
  [database-id :- ::lib.schema.id/database
   schema      :- [:maybe :string]]
  (t2/select :model/Table
             :db_id database-id
             :schema schema
             :active true
             {:order-by [[:display_name :asc]]}))

(mu/defn active-visible-tables-in-schema
  "The active, visible Tables in `schema` of the Database with `database-id`, in display name order."
  [database-id :- ::lib.schema.id/database
   schema      :- [:maybe :string]]
  (t2/select :model/Table
             :db_id database-id
             :schema schema
             :active true
             :data_layer [:not= :hidden]
             {:order-by [[:display_name :asc]]}))

(defn- card-usage-count-subquery
  [database-id model type-str]
  ^:allow-subquery {:select [[[:count :*] model]]
                    :from   [(t2/table-name :model/Card)]
                    :where  [:and
                             [:= :database_id database-id]
                             [:= :type type-str]]})

(mu/defn database-usage-counts
  "A single row with the count of Questions (`:question`), Models (`:dataset`), Metrics (`:metric`), Segments
  (`:segment`), and Transforms (`:transform`) that use the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (mdb/query
   {:select [:*]
    :from   [[(card-usage-count-subquery database-id :question "question") :question]
             [(card-usage-count-subquery database-id :dataset "model") :dataset]
             [(card-usage-count-subquery database-id :metric "metric") :metric]
             [^:allow-subquery {:select [[[:count :*] :segment]]
                                :from   [(t2/table-name :model/Segment)]
                                :where  [:in :table_id ^:allow-subquery {:select [:id]
                                                                         :from   [(t2/table-name :model/Table)]
                                                                         :where  [:= :db_id database-id]}]}
              :segment]
             [^:allow-subquery {:select [[[:count :*] :transform]]
                                :from   [(t2/table-name :model/Transform)]
                                :where  [:or
                                         [:= :source_database_id database-id]
                                         [:= :target_db_id database-id]]}
              :transform]]}))
