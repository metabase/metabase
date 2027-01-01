(ns ^{:instrument/args true} metabase.search.db
  "Application database statements for the search module. Callers handle connections, transactions and business logic."
  (:require
   [honey.sql.helpers :as sql.helpers]
   [java-time.api :as t]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.collections.curation :as collections.curation]
   [metabase.collections.schema :as collections.schema]
   [metabase.funnysql.schema :as funnysql.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.search.appdb.index-schema :as index-schema]
   [metabase.search.appdb.query :as appdb.query]
   [metabase.search.appdb.scoring :as search.scoring]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.config :as search.config]
   ;; the in-place engine's queries, until the engine is removed (BOT-2874)
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.search.in-place.legacy :as legacy]
   [metabase.search.ingestion.query :as ingestion.query]
   [metabase.search.schema :as search.schema]
   [metabase.search.spec :as search.spec]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [next.jdbc :as next.jdbc]
   [toucan2.core :as t2]
   [toucan2.jdbc.options :as jdbc.options])
  (:import
   (java.sql Connection)))

(set! *warn-on-reflection* true)

(def ^:private SearchIndexRow
  "A row of the search index table: `search.spec/attr-columns` (with `:id`/`:created_at`/`:updated_at` renamed the
  way `metabase.search.appdb.index/document->entry` renames them), the base columns, and the extra columns the
  active engine specialization adds, each value a Honey SQL 2 expression."
  (into [:map {:closed true}]
        (for [column (into #{:display_data
                             :legacy_input
                             :model
                             :model_created_at
                             :model_id
                             :model_updated_at
                             :name_terms
                             :native_search_terms
                             :prefix_terms
                             :search_terms
                             :search_vector
                             :updated_at
                             :with_native_query_vector}
                           (remove #{:id :created_at :updated_at} search.spec/attr-columns))]
          ;; with `:ref`, expressions nested in a column reuse the column's compiled expression schema; with a bare
          ;; keyword, each nested position compiles its own
          [column {:optional true} [:ref ::funnysql.schema/expr]])))

(def ^:private boolean-columns
  "The ingestion query columns of the attributes typed `:boolean`."
  (into []
        (keep (fn [[attr attr-type]]
                (when (= :boolean attr-type)
                  (keyword (u/->snake_case_en (name attr))))))
        search.spec/attr-types))

;; MySQL and MariaDB return a boolean expression as a number, such as `0` for a comparison or `1M` for a `COALESCE`
;; over a `BIT` column, and MariaDB sometimes as the byte `"0"` or `"1"`. Clojure treats each of them as true.
;; PostgreSQL and H2 return booleans.
(defn- coerce-booleans
  "The row, with [[api/bit->boolean]] applied to each boolean attribute it has."
  [row]
  (reduce (fn [row column]
            (cond-> row
              (contains? row column) (update column api/bit->boolean)))
          row
          boolean-columns))

(mu/defn spec-index-reducible-rows
  "A reducible of the indexable rows of `search-model` (see `metabase.search.ingestion.query/spec-index-query`)
  matching `where-clause`, or every row when it is nil.
  Boolean attributes come back as booleans on every app DB.

  `where-clause` is the one Honey SQL argument left in this namespace. It is the search-spec generated `:where`
  fragment of `metabase.search.spec/search-models-to-update`, which is the payload of the ingestion queue itself:
  `metabase.search.util/impossible-condition?` drops entries by inspecting it, `metabase.search.ingestion` ORs the
  distinct clauses of a batch together and parses `[model id]` pairs back out of them to decide what to purge.
  Turning it into plain data means redesigning that queue, not restructuring a caller."
  [search-model :- :string
   where-clause :- [:maybe vector?]]
  (let [query (ingestion.query/spec-index-query-where search-model where-clause)]
    (cond->> (mdb/streaming-reducible-query query)
      (= :mysql (mdb/db-type)) (eduction (map coerce-booleans)))))

(defn- doc-ids-query
  "The query for the distinct document ids `search-model` produces under `where-clause`."
  [search-model where-clause]
  ;; A spec join can repeat a row, so select distinct ids.
  (-> (ingestion.query/spec-index-query-where search-model where-clause)
      (dissoc :select)
      (assoc :select-distinct [(ingestion.query/doc-id-select-item search-model)])))

(mu/defn spec-index-doc-ids-reducible
  "A reducible of at most `limit` distinct document ids `search-model` produces under `where-clause`, each row as
  `{:id id}`.
  Each id comes once, even when a spec join repeats its row, so `limit` counts documents rather than rows.
  The where-clause is a search-spec fragment, as for [[spec-index-reducible-rows]].
  Reducing it runs the query in its own transaction, a savepoint inside an enclosing one, so a failed query leaves
  the enclosing transaction usable."
  [search-model :- :string
   where-clause :- vector?
   limit        :- pos-int?]
  (mdb/streaming-reducible-query (assoc (doc-ids-query search-model where-clause) :limit limit)))

(mu/defn spec-index-doc-ids :- [:set :any]
  "The distinct ids of the documents `search-model` produces under `where-clause`, by one plain query on the current
  connection.
  For a bounded where-clause, such as one batch's ids. It opens no transaction of its own, so a failure inside an
  enclosing transaction aborts that transaction on PostgreSQL."
  [search-model :- :string
   where-clause :- vector?]
  (into #{} (map :id) (t2/query (doc-ids-query search-model where-clause))))

(mu/defn spec-index-row
  "A probe row when the `search-model` row with the underlying model PK `id` is indexable, or nil."
  [search-model :- :string
   id           :- ms/PositiveInt]
  (t2/query-one (-> (ingestion.query/spec-index-query-where search-model [:= :this.id id])
                    (assoc :select [[[:inline 1] :one]] :limit 1))))

(mu/defn spec-index-count
  "The number of indexable rows of `search-model`."
  [search-model :- :string]
  (:count (t2/query-one (assoc (ingestion.query/spec-index-query search-model) :select [[[:count :*] :count]]))))

(mu/defn in-place-model-set-rows
  "The `:model` rows of the in-place search engine's model-set query for `search-ctx`, or nil when no model applies."
  [search-ctx :- search.config/SearchContext]
  (some-> (legacy/model-set-query search-ctx) mdb/query))

(mu/defn in-place-search-reducible
  "A reducible of the in-place (index-free) search results for `search-ctx`."
  [search-ctx :- search.config/SearchContext]
  (mdb/streaming-reducible-query (legacy/full-search-query search-ctx)))

(mu/defn scored-search-rows
  "At most [[search.config/db-fetch-limit]] scored, filtered index rows, best first, with `is_curated`: whether the
  row is curated when, of the official signals, only those in `counted` count. Kept to the rows `restriction`, a WHERE
  clause over `search_index`, admits when given.
  The prepared `scorers` map supplies each score's SQL expression."
  [index-table   :- [:or :keyword :string]
   search-ctx    :- search.config/SearchContext
   search-string :- [:maybe :string]
   scorers       :- [:map-of (into [:enum] search.config/known-rankers) vector?]
   counted       :- ::collections.schema/official-signals
   restriction   :- [:maybe vector?]]
  ;; On PostgreSQL, bound textless sorts with a SQL LIMIT, which turns the full sort into a top-N heapsort. The JDBC
  ;; `:max-rows` cap only limits the rows returned: the server still sorts every match. A SQL LIMIT can produce a
  ;; slower join plan for keyword searches, so those keep the JDBC cap alone.
  (when (pos? search.config/*db-max-results*)
    (mdb/query (cond-> (search.scoring/with-scores search-ctx scorers
                         (appdb.query/base-filtered-query index-table search-ctx search-string
                                                          [:legacy_input
                                                           [(collections.curation/curated-index-honeysql
                                                             #(keyword (str "search_index." (name %)))
                                                             counted)
                                                            :is_curated]]))
                 restriction                                            (sql.helpers/where restriction)
                 (and (nil? search-string) (= :postgres (mdb/db-type))) (assoc :limit (search.config/db-fetch-limit)))
               :max-rows (search.config/db-fetch-limit))))

(mu/defn distinct-model-rows
  "The distinct `:model` rows of the search index `index-table` with at least one visible result for `search-ctx`,
  among the rows `restriction`, a WHERE clause over `search_index`, admits when given."
  [index-table :- [:or :keyword :string]
   search-ctx  :- search.config/SearchContext
   restriction :- [:maybe vector?]]
  (t2/query (cond-> (appdb.query/model-set-query index-table search-ctx)
              restriction (sql.helpers/where restriction))))

(mu/defn search-index-probe-row
  "A probe row when the `model`/`id` row of the search index `index-table` survives the first `layer-count`
  `metabase.search.appdb.query/filter-layers` (nil = every layer) for `search-ctx` and `search-string`, or nil."
  [index-table   :- [:or :keyword :string]
   search-ctx    :- search.config/SearchContext
   search-string :- [:maybe :string]
   model         :- :string
   id            :- [:or :string ms/PositiveInt]
   layer-count   :- [:maybe nat-int?]]
  (t2/query-one (appdb.query/probe-query index-table search-ctx search-string model id layer-count)))

(defn- index-search-query
  "The Honey SQL query selecting `select-items` from the search index `table-name`, matching `search-term` (or every
  row, when blank/nil), honoring `search-native-query?` (see `metabase.search.appdb.specialization.postgres/base-query`
  and `.h2/base-query`)."
  [table-name search-term search-native-query? select-items]
  (specialization/base-query table-name search-term {:search-native-query search-native-query?} select-items))

(mu/defn search-index-rows
  "The `select-items` rows of the search index `table-name` matching `search-term`, honoring
  `search-native-query?`."
  [table-name           :- [:or :keyword :string]
   search-term          :- [:maybe :string]
   search-native-query? :- [:maybe :boolean]
   select-items         :- [:sequential :keyword]]
  (t2/query (index-search-query table-name search-term search-native-query? select-items)))

(mu/defn view-count-percentile-rows
  "The Model to view-count-percentile rows for the search index table `index-table` at percentile `p-value`."
  [index-table :- [:or :keyword :string]
   p-value     :- number?]
  (t2/query (specialization/view-count-percentile-query index-table p-value)))

(mu/defn drop-search-index-table-if-exists!
  "Drop the search index table named `table-name` on `conn`, if it exists."
  ([table-name :- [:or :keyword :string]]
   (drop-search-index-table-if-exists! nil table-name))
  ([conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
    table-name :- [:or :keyword :string]]
   (t2/query conn (sql.helpers/drop-table :if-exists table-name))))

(mu/defn drop-search-index-table!
  "Drop the search index table named `table-name` on `conn`, throwing if it is already gone."
  [conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   table-name :- [:or :keyword :string]]
  ;; `IF EXISTS` cannot reliably report whether it dropped a table.
  ;; PostgreSQL emits only a JDBC warning, which Toucan does not expose, and H2 emits nothing.
  ;; Let an absent table throw so callers can detect races.
  (t2/query conn (sql.helpers/drop-table table-name)))

(mu/defn create-search-index-table!
  "Create the search index table named `table-name` on `conn`: the columns of
  `metabase.search.appdb.index-schema/base-schema` as shaped by the active search engine specialization,
  then that specialization's post-creation statements (index creation and the like)."
  [conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   table-name :- [:or :keyword :string]]
  (t2/query conn (merge (-> (sql.helpers/create-table table-name)
                            (sql.helpers/with-columns (specialization/table-schema index-schema/base-schema)))
                        (specialization/table-options)))
  (let [table-name (name table-name)]
    (doseq [statement (specialization/post-create-statements table-name table-name)]
      (t2/query conn statement))))

(mu/defn analyze-search-index-table!
  "Run `ANALYZE` on the search index table `table-name` (Postgres only)."
  [table-name :- [:or :keyword :string]]
  (t2/query (str "ANALYZE " (name table-name))))

(mu/defn analyze-mysql-search-index-table!
  "Refresh InnoDB statistics for the search index table."
  [table-name :- [:or :keyword :string]]
  (t2/query {:analyze-table (keyword (name table-name))}))

(mu/defn mysql-table-statistics
  "The engine, default collation, and estimated row count for a table in the current MySQL database, or nil."
  [table-name :- :string]
  (t2/query-one {:select [:engine :table_collation :table_rows]
                 :from   [:information_schema.tables]
                 :where  [:and
                          [:= :table_schema [:database]]
                          [:= :table_name table-name]]}))

(defn- unless-newer
  "The value to assign a column of an existing row: `new-value`, unless `since` is given and the row's `updated_at` is
  at or after it, in which case the row's `current-value`."
  [current-value new-value updated-at since]
  (if since
    [:case [:< updated-at since] new-value :else current-value]
    new-value))

(defn- postgres-batch-upsert-query
  [table entries since]
  ;; The entries are not guaranteed to be homogeneous -- some may be missing nullable columns -- so
  ;; the updated columns come from the keys of *all* of them.
  (let [update-keys (vec (disj (set (mapcat keys entries)) :id :model :model_id))
        qualified   (fn [prefix column] (keyword (str prefix "." (name column))))]
    {:insert-into   table
     :values        entries
     :on-conflict   [:model :model_id]
     ;; PostgreSQL evaluates every assignment against the row as it was before the update.
     :do-update-set (with-meta (into {}
                                     (map (fn [column]
                                            [column (unless-newer (qualified (name table) column)
                                                                  (qualified "excluded" column)
                                                                  (qualified (name table) :updated_at)
                                                                  since)]))
                                     update-keys)
                               {:allow-subquery true})}))

(mu/defn postgres-batch-upsert!
  "Upsert `entries` into the search index `table` on `conn`, overwriting every other column on a
  `(model, model_id)` conflict.
  Given `since`, leave a conflicting row whose `updated_at` is at or after it."
  [conn    :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   table   :- [:or :keyword :string]
   entries :- [:sequential SearchIndexRow]
   since   :- [:maybe (ms/InstanceOfClass java.time.temporal.Temporal)]]
  (when (seq entries)
    (t2/query conn (postgres-batch-upsert-query table entries since))))

(mu/defn mysql-batch-upsert!
  "Upsert search index entries by `(model, model_id)`, replacing every other supplied column.
  Given `since`, leave an existing row whose `updated_at` is at or after it.
  Call this in a transaction, since a failure can leave some of the entries written.
  Interrupting the thread fails the write. Each entry waits for its row lock in turn, so a blocked write can take many
  times `innodb_lock_wait_timeout` to fail."
  [conn    :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   table   :- [:or :keyword :string]
   entries :- [:sequential SearchIndexRow]
   since   :- [:maybe (ms/InstanceOfClass java.time.temporal.Temporal)]]
  (when (seq entries)
    (let [columns      (vec (into #{} (mapcat keys) entries))
          ;; MySQL applies the assignments in order, and each later one reads the values set before it. Assign
          ;; `updated_at` last, so every column's condition reads the row's own time.
          updated      (sort-by #(= :updated_at %) (remove #{:id :model :model_id} columns))
          assignment   (fn [column] (unless-newer column [:values column] :updated_at since))
          on-duplicate (with-meta (apply array-map (mapcat (juxt identity assignment) updated))
                                  {:allow-subquery true})
          ;; Write one row per statement. When a statement updates an existing row, MySQL 8.4.13 and 9.7.4 leave the
          ;; rows it wrote before that one out of the full-text indexes, and searches miss them.
          ;; Bind every value, nil included, so that the statements share their SQL and can go in one JDBC batch.
          ;; Select the model in a subquery, because the driver option `rewriteBatchedStatements` would merge plain
          ;; `VALUES` statements into one multi-row statement. `INSERT ... SELECT` would prevent that too, but with
          ;; `innodb_autoinc_lock_mode=1`, the MariaDB default, it locks the whole table's auto-increment counter, and
          ;; concurrent writers deadlock.
          ->value      (fn [column value]
                         (cond
                           (= :model column) ^:allow-subquery {:select [[[:lift value]]]}
                           (vector? value)   value
                           :else             [:lift value]))
          statements   (for [entry entries]
                         (mdb/compile
                          {:insert-into             table
                           :columns                 columns
                           :values                  [(mapv #(->value % (get entry %)) columns)]
                           :on-duplicate-key-update on-duplicate}))]
      (t2/with-connection [^Connection conn conn]
        ;; The driver sends 100 statements at a time by default. With `autoReconnect` on, a connection lost during a
        ;; larger batch can leave it waiting for a reply that never comes.
        (next.jdbc/execute-batch! conn (ffirst statements) (map rest statements) {:batch-size 100})))))

(mu/defn index-keys :- [:set [:tuple :string :string]]
  "The `[model model_id]` keys of `entries` that have a row in the search index `table`, matching `where` when given."
  [conn    :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   table   :- [:or :keyword :string]
   entries :- [:sequential SearchIndexRow]
   where   :- [:maybe vector?]]
  (into #{}
        (map (juxt :model :model_id))
        (t2/query conn {:select [:model :model_id]
                        :from   [(keyword table)]
                        :where  [:and
                                 (into [:or]
                                       (for [[model model-entries] (group-by :model entries)]
                                         [:and
                                          [:= :model model]
                                          [:in :model_id (mapv (comp str :model_id) model-entries)]]))
                                 where]})))

(mu/defn current-timestamp :- (ms/InstanceOfClass java.time.temporal.Temporal)
  "The app DB's clock, on the same base as the `updated_at` of search index rows.
  Reads it on `conn` when given, otherwise on a connection of its own."
  ([]
   (t2/with-connection [conn (mdb/app-db)]
     (current-timestamp conn)))
  ([conn :- (ms/InstanceOfClass java.sql.Connection)]
   ;; H2's clock is finer than the column, so a row stamped with its value would not compare equal to it.
   (t/truncate-to (:now (t2/query-one conn {:select [[[:clock-timestamp] :now]]})) :micros)))

(mu/defn mysql-fulltext-options
  "The session stopword flag and server token-size limits for InnoDB full-text indexes."
  []
  (t2/query-one {:select [[[:system-variable :innodb_ft_enable_stopword] :stopwords]
                          [[:system-variable :innodb_ft_min_token_size] :min_size]
                          [[:system-variable :innodb_ft_max_token_size] :max_size]]}))

(mu/defn mysql-max-allowed-packet :- pos-int?
  "The largest statement, in bytes, the MySQL server accepts."
  []
  ;; MariaDB returns the variable as an unsigned BIGINT, which reads as a BigInteger.
  (long (:max_allowed_packet (t2/query-one {:select [[[:system-variable :max_allowed_packet] :max_allowed_packet]]}))))

(mu/defn set-mysql-fulltext-stopwords!
  "Enable or disable stopwords for full-text indexes created on the current connection."
  [enabled? :- :boolean]
  (t2/query [(if enabled? "SET SESSION innodb_ft_enable_stopword = ON" "SET SESSION innodb_ft_enable_stopword = OFF")]))

(mu/defn user-exists?
  "Whether a User with `user-id` exists."
  [user-id :- ::lib.schema.id/user]
  (t2/exists? :model/User :id user-id))

(mu/defn entity-exists?
  "Whether a `model` row with `id` exists."
  [model :- :keyword
   id    :- ms/PositiveInt]
  (t2/exists? model :id id))

(mu/defn index-row
  "The row of the search index `table` for `model` and `model-id`, or nil."
  [table    :- [:or :keyword :string]
   model    :- [:or :keyword :string]
   model-id :- [:or :string ms/PositiveInt]]
  (t2/select-one table :model model :model_id model-id))

(mu/defn delete-all-rows!
  "Delete every row of the search index `table`, on `conn`."
  [conn  :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   table :- [:or :keyword :string]]
  (t2/delete! :conn conn table))

(mu/defn delete-index-batch! :- nat-int?
  "Delete one batch of search index rows, on `conn` when given, and return the number deleted.
  Given `where`, delete only the rows that match it too."
  [conn   :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   target :- ::funnysql.schema/clause.delete-from
   model  :- :string
   ids    :- [:sequential :string]
   where  :- [:maybe vector?]]
  ;; A preliminary SELECT can miss a concurrent uncommitted insert of the same key.
  (let [statement {:delete-from target
                   :where       (cond-> [:and [:= :model model] [:in :model_id ids]]
                                  where (conj where))}]
    (if conn
      (t2/query-one conn statement)
      (t2/query-one statement))))

(mu/defn insert-rows!
  "Insert `entries` into the search index `table`, on `conn`."
  [conn    :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   table   :- [:or :keyword :string]
   entries :- [:sequential SearchIndexRow]]
  (t2/insert! :conn conn table entries))

(mu/defn index-entry-count
  "The number of entries in the search index table `index-table`."
  [index-table :- [:or :keyword :string]]
  (t2/count index-table))

(defn- current-schema
  "The SQL expression for the schema, or the MySQL database, that holds the app DB's tables."
  []
  (if (= :mysql (mdb/db-type)) [:database] [:current_schema]))

(mu/defn table-exists?
  "Whether a table named `table-name` exists in the app DB, read on `conn`."
  [conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   table-name :- :string]
  (t2/exists? :conn conn :information_schema.tables :table_schema [:= (current-schema)] :table_name table-name))

(mu/defn mysql-index-names :- [:set :string]
  "The names of the indexes on the table `table-name` in the current MySQL database."
  [table-name :- :string]
  ;; MySQL labels an `information_schema` column in upper case unless it is aliased.
  (into #{}
        (map :index_name)
        (t2/query {:select-distinct [[:index_name :index_name]]
                   :from            [:information_schema.statistics]
                   :where           [:and
                                     [:= :table_schema [:database]]
                                     [:= :table_name table-name]]})))

(mu/defn mysql-table-older-than? :- :boolean
  "Whether the table `table-name` in the current MySQL database was created more than `minutes` ago, by the server's
  clock."
  [table-name :- :string
   minutes    :- pos-int?]
  (boolean
   (some-> (t2/query-one {:select [[[:< :create_time [:date-add [:now] (- minutes) :minute]] :old]]
                          :from   [:information_schema.tables]
                          :where  [:and
                                   [:= :table_schema [:database]]
                                   [:= :table_name table-name]]})
           :old
           pos?)))

(mu/defn orphan-index-table-names
  "The `:table_name`s of search index tables in the current schema with no SearchIndexMetadata in any worktree."
  []
  (mdb/with-all-worktrees-scope
    (t2/query {:select [:ist.table_name]
               :from   [[:information_schema.tables :ist]]
               :where  [:and
                        [:= :ist.table_schema (current-schema)]
                        [:or
                         [:like [:lower :ist.table_name] "search\\_index\\_\\_%"]
                         ;; legacy table names
                         [:in [:lower :ist.table_name]
                          ["search_index" "search_index_next" "search_index_retired"]]]
                        ;; Exclude temp tables — they are managed by with-temp-index-table
                        [:not-like [:lower :ist.table_name] "%\\_temp"]
                        [:not [:exists ^:allow-subquery
                               {:select [1]
                                :from   [[(t2/table-name :model/SearchIndexMetadata) :sim]]
                                :where  [:and
                                         [:= :sim.engine "appdb"]
                                         [:= [:lower :sim.index_name] [:lower :ist.table_name]]]}]]]})))

(mu/defn pg-class-estimate
  "The planner's `:reltuples` and `:relpages` estimate for `table-name` (Postgres only), or nil."
  [table-name :- :string]
  (t2/query-one {:select [:reltuples :relpages]
                 :from   [:pg_class]
                 :where  [:= :oid [:to_regclass table-name]]}))

(mu/defn pg-text-search-configs
  "The `:cfgname`s of the Postgres text search configurations."
  []
  (t2/query {:select [:cfgname]
             :from   [:pg_ts_config]}))

(mu/defn active-index-created-at
  "When the active `appdb` search index for `version` and `lang-code` was created, or nil."
  [version   :- :string
   lang-code :- :string]
  (t2/select-one-fn :created_at
                    :model/SearchIndexMetadata
                    :engine :appdb
                    :version version
                    :lang_code lang-code
                    :status :active
                    {:order-by [[:created_at :desc]]}))

(mu/defn insert-index-metadata!
  "Insert the SearchIndexMetadata `row`, on `conn` when given."
  ([row  :- ::search.schema/search-index-metadata.create]
   (insert-index-metadata! nil row))
  ([conn :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
    row  :- ::search.schema/search-index-metadata.create]
   (t2/insert! :conn conn :model/SearchIndexMetadata row)))

(mu/defn delete-index-metadata-by-version!
  "Delete the SearchIndexMetadata rows of `version`."
  [version :- :string]
  (t2/delete! :model/SearchIndexMetadata :version version))

(mu/defn delete-index-metadata-by-locale!
  "Delete the SearchIndexMetadata rows of `engine` and `lang-code`, of every version and in every worktree."
  [engine    :- :keyword
   lang-code :- :string]
  (mdb/with-all-worktrees-scope
    (t2/delete! :model/SearchIndexMetadata :engine engine :lang_code lang-code)))

(mu/defn delete-index-metadata-by-name!
  "Delete the SearchIndexMetadata rows named `index-name` using `conn`."
  [conn       :- (ms/InstanceOfClass java.sql.Connection)
   index-name :- :string]
  (t2/delete! :conn conn :model/SearchIndexMetadata :index_name index-name))

(mu/defn delete-pending-index-metadata!
  "Delete the pending SearchIndexMetadata row of `engine`, `version`, and `lang-code`, on `conn`."
  [conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  (t2/delete! :conn conn :model/SearchIndexMetadata
              :engine engine :version version :lang_code lang-code :status :pending))

(mu/defn delete-non-active-index-metadata!
  "Delete the pending or retired SearchIndexMetadata rows of `engine`, `version`, `lang-code`, and `index-name`.
  Writes on `conn`."
  [conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine     :- :keyword
   version    :- :string
   lang-code  :- :string
   index-name :- :string]
  (t2/delete! :conn conn :model/SearchIndexMetadata
              :engine engine
              :version version
              :lang_code lang-code
              :index_name index-name
              :status [:not= :active]))

(mu/defn index-metadata
  "The name, status, and creation time of the active and pending SearchIndexMetadata rows of `engine`,
  `version`, and `lang-code`, read on `conn`."
  [conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  (t2/select :conn conn [:model/SearchIndexMetadata :index_name :status :created_at]
             :engine engine
             :version version
             :lang_code lang-code
             :status [:in [:active :pending]]))

(mu/defn delete-expired-pending-index-metadata!
  "Delete the pending SearchIndexMetadata rows of the coordinate's engine, version and locale created before
  `created-before`, in every worktree, since a worktree that abandoned its pending index may never create another."
  [conn           :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   {:keys [engine version lang-code]} :- ::search.schema/index-coordinate
   created-before :- ms/TemporalInstant]
  (mdb/with-all-worktrees-scope
    (t2/delete! :conn conn :model/SearchIndexMetadata
                {:where [:and
                         [:= :engine (name engine)]
                         [:= :version version]
                         [:= :lang_code lang-code]
                         [:= :status "pending"]
                         [:< :created_at created-before]]})))

(mu/defn pending-index-metadata-exists?
  "Whether the pending SearchIndexMetadata row of `engine`, `version`, and `lang-code` exists, read on
  `conn`."
  [conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  (t2/exists? :conn conn :model/SearchIndexMetadata
              :engine engine :version version :lang_code lang-code :status :pending))

(mu/defn lock-named-pending-index-metadata!
  "Lock and return the pending SearchIndexMetadata row of `engine`, `version`, `lang-code`, and
  `index-name`, if one exists. Must be called inside the transaction that will promote the row."
  [conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine     :- :keyword
   version    :- :string
   lang-code  :- :string
   index-name :- :string]
  (t2/select-one :conn conn [:model/SearchIndexMetadata :id]
                 :engine engine
                 :version version
                 :lang_code lang-code
                 :index_name index-name
                 :status :pending
                 {:for :update}))

;; A thread that works in every worktree, such as setup, still acts on the default worktree's index metadata.
(defmacro ^:private with-own-worktree-scope
  "Run `body` in the DB scope of the worktree this thread works in, or the default one when it works in every worktree,
  so that it reads and writes only the SearchIndexMetadata of that worktree."
  [& body]
  `(mdb/with-worktree-scope (or (mdb/worktree-id) mdb/default-worktree-id) ~@body))

(mu/defn touch-active-index-metadata! :- :int
  "Record that a node still serves the active index at `coordinate`, when the record is older than `older-than-millis`.
  The marker is `updated_at`, which [[delete-unused-index-metadata!]] reads.
  Returns the number of rows updated."
  [conn                               :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   {:keys [engine version lang-code]} :- ::search.schema/index-coordinate
   older-than-millis                  :- ms/PositiveInt]
  (with-own-worktree-scope
    (t2/update! :conn conn :search_index_metadata
                :engine (name engine) :version version :lang_code lang-code :status "active"
                :updated_at [:< [:current-timestamp-plus-ms (- older-than-millis)]]
                {:updated_at [:current-timestamp]})))

(mu/defn delete-unused-index-metadata! :- :int
  "Delete the metadata of every `engine` index coordinate other than `coordinate` that no node has used for
  `grace-millis`, and that holds no unexpired rebuild lease.
  A coordinate is unused when none of its rows was updated within the grace; nodes serving it keep its active row fresh
  with [[touch-active-index-metadata!]], and its rebuilds update its rows too.
  Covers every worktree, since only the default worktree's rebuilds sweep. Each worktree's use of a coordinate counts on
  its own, so a coordinate still used in one worktree does not keep the rows of another that stopped using it.
  The tables those rows named are left as orphans for the sweep to drop.
  Returns the number of rows deleted."
  [conn                               :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   {:keys [engine version lang-code]} :- ::search.schema/index-coordinate
   grace-millis                       :- ms/PositiveInt]
  (mdb/with-all-worktrees-scope
    (let [engine (name engine)
          cutoff [:current-timestamp-plus-ms (- grace-millis)]]
      (reduce
       +
       0
       (for [{:keys [worktree_id], unused-version :version, unused-locale :lang_code}
             (t2/query conn {:select   [:worktree_id :version :lang_code]
                             :from     [:search_index_metadata]
                             :where    [:and
                                        [:= :engine engine]
                                        [:not [:and [:= :version version] [:= :lang_code lang-code]]]]
                             :group-by [:worktree_id :version :lang_code]
                             :having   [:< [:max :updated_at] cutoff]})]
         ;; Repeat the age test, so a row a node touched or activated since the SELECT survives.
         ;; MySQL cannot read the table it deletes from in a subquery, so the whole coordinate is not re-checked.
         (t2/delete! :conn conn :search_index_metadata
                     :worktree_id worktree_id :engine engine :version unused-version :lang_code unused-locale
                     {:where [:and
                              [:< :updated_at cutoff]
                              [:not [:exists ^:allow-subquery {:select [1]
                                                               :from   [:search_index_lease]
                                                               :where  [:and
                                                                        [:= :search_index_lease.engine engine]
                                                                        [:= :search_index_lease.version unused-version]
                                                                        [:= :search_index_lease.lang_code unused-locale]
                                                                        [:> :search_index_lease.expires_at [:clock-timestamp :utc]]]}]]]}))))))

(mu/defn delete-retired-index-metadata!
  "Delete the retired SearchIndexMetadata rows of `engine`, `version`, and `lang-code`, on `conn`."
  [conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  (t2/delete! :conn conn :model/SearchIndexMetadata
              :engine engine :version version :lang_code lang-code :status :retired))

(mu/defn retire-active-index-metadata!
  "Retire the active SearchIndexMetadata rows of `engine`, `version`, and `lang-code`, on `conn`."
  [conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  (t2/update! :conn conn :model/SearchIndexMetadata
              {:engine engine :version version :lang_code lang-code :status :active}
              {:status :retired}))

(mu/defn activate-named-pending-index-metadata!
  "Activate the pending SearchIndexMetadata row of `engine`, `version`, `lang-code`, and `index-name`, on
  `conn`."
  [conn       :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine     :- :keyword
   version    :- :string
   lang-code  :- :string
   index-name :- :string]
  (t2/update! :conn conn :model/SearchIndexMetadata
              {:engine engine, :version version, :lang_code lang-code, :index_name index-name, :status :pending}
              {:status :active}))

(mu/defn active-index-name
  "The name of the active SearchIndexMetadata row of `engine`, `version`, and `lang-code` on `conn`, or nil."
  [conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  (t2/select-one-fn :index_name :conn conn :model/SearchIndexMetadata
                    :engine engine :version version :lang_code lang-code :status :active))

(mu/defn non-default-worktree-ids :- [:set pos-int?]
  "The ids of the remote sync worktrees other than the default one."
  []
  (into #{}
        (map :id)
        (t2/query {:select [:id]
                   :from   [:remote_sync_worktree]
                   :where  [:<> :id mdb/default-worktree-id]})))

(mu/defn worktree-exists? :- :boolean
  "Whether the remote sync worktree with `worktree-id` exists."
  [worktree-id :- pos-int?]
  (boolean (seq (t2/query {:select [[[:inline 1] :one]]
                           :from   [:remote_sync_worktree]
                           :where  [:= :id worktree-id]
                           :limit  [:inline 1]}))))

(mu/defn indexed-worktree-ids :- [:set pos-int?]
  "The ids of the remote sync worktrees, other than the default one, with an active or pending index of
  `engine`, `version` and `lang-code`."
  [engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  (mdb/with-all-worktrees-scope
    (into #{}
          (map :worktree_id)
          (t2/query {:select-distinct [:worktree_id]
                     :from            [(t2/table-name :model/SearchIndexMetadata)]
                     :where           [:and
                                       [:= :engine (name engine)]
                                       [:= :version version]
                                       [:= :lang_code lang-code]
                                       [:in :status ["active" "pending"]]
                                       [:not= :worktree_id mdb/default-worktree-id]]}))))

(mu/defn own-table-ids :- [:set pos-int?]
  "The ids of the Tables with a TableUserSettings row in the default worktree or the one with `worktree-id`,
  whose search documents can differ between the two.
  With `table-ids`, a bounded and non-empty batch, only those among them."
  ([worktree-id :- pos-int?]
   (own-table-ids worktree-id nil))
  ([worktree-id :- pos-int?
    table-ids   :- [:maybe [:sequential {:min 1} pos-int?]]]
   (mdb/with-all-worktrees-scope
     (into #{}
           (map :table_id)
           (t2/query {:select-distinct [:table_id]
                      :from            [(t2/table-name :model/TableUserSettings)]
                      :where           [:and
                                        [:in :worktree_id [mdb/default-worktree-id worktree-id]]
                                        (when table-ids [:in :table_id table-ids])]})))))

(mu/defn lease-times
  "The app database's current time, and the lease expiry `duration-millis` later, read on `conn` without
  converting JDBC time types."
  [conn            :- (ms/InstanceOfClass java.sql.Connection)
   duration-millis :- :int]
  (t2/query-one conn {:select [[[:clock-timestamp :utc] :now]
                               [[:current-timestamp-plus-ms duration-millis :utc] :expires_at]]}))

(defn postgres-fence-timeouts-ms
  "Read the PostgreSQL idle transaction and lock timeouts on `conn`. Zero means unlimited."
  [^Connection conn]
  (with-open [statement (.createStatement conn)
              result    (.executeQuery statement "SELECT max(setting::bigint) FILTER (WHERE name = 'idle_in_transaction_session_timeout'),
                                                         max(setting::bigint) FILTER (WHERE name = 'lock_timeout')
                                                  FROM pg_catalog.pg_settings
                                                  WHERE name IN ('idle_in_transaction_session_timeout', 'lock_timeout')")]
    (.next result)
    {:idle-ms (.getLong result 1), :lock-ms (.getLong result 2)}))

(defn set-local-postgres-fence-timeouts!
  "Set the supplied PostgreSQL idle transaction and lock timeouts in the current transaction on `conn`."
  [^Connection conn {:keys [idle-ms lock-ms]}]
  ;; Use literal SET LOCAL so transaction pooling proxies can recognize its scope.
  (when (or idle-ms lock-ms)
    (with-open [statement (.createStatement conn)]
      (when idle-ms
        (.execute statement (str "SET LOCAL idle_in_transaction_session_timeout = " (long idle-ms))))
      (when lock-ms
        (.execute statement (str "SET LOCAL lock_timeout = " (long lock-ms)))))))

(def ^:private LeaseCoordinate
  [:map {:closed true}
   [:engine :string]
   [:version :string]
   [:lang_code :string]])

(def ^:private LeaseClaimUpdate
  [:map {:closed true}
   [:owner :string]
   [:acquired_at ms/TemporalInstant]
   [:last_renewed_at ms/TemporalInstant]
   [:expires_at ms/TemporalInstant]])

(def ^:private LeaseRow
  [:map {:closed true}
   [:engine :string]
   [:version :string]
   [:lang_code :string]
   [:owner :string]
   [:acquired_at ms/TemporalInstant]
   [:last_renewed_at ms/TemporalInstant]
   [:expires_at ms/TemporalInstant]])

(mu/defn insert-lease! :- :boolean
  "Insert the search index lease `row` on `conn`, and return true.
  On PostgreSQL, return false when a lease already holds the coordinate.
  Other app databases throw a duplicate-key error then."
  [conn :- (ms/InstanceOfClass java.sql.Connection)
   row  :- LeaseRow]
  (if (= :postgres (mdb/db-type))
    ;; A failed INSERT would abort the caller's transaction.
    (pos? (t2/query-one conn {:insert-into :search_index_lease
                              :values      [row]
                              :on-conflict [:engine :version :lang_code]
                              :do-nothing  true}))
    (do
      (t2/insert! :conn conn :search_index_lease row)
      true)))

(mu/defn lease-status
  "Return the lease status at the sampled database time. Return nil when the row is absent."
  [conn :- (ms/InstanceOfClass java.sql.Connection)
   {:keys [engine version lang_code]} :- LeaseCoordinate
   now :- ms/TemporalInstant]
  (:status (t2/query-one conn {:select [[[:case [:<= :expires_at now] "expired" :else "live"] :status]]
                               :from   [:search_index_lease]
                               :where  [:and [:= :engine engine] [:= :lang_code lang_code] [:= :version version]]})))

(mu/defn take-over-expired-lease!
  "Take over the lease at `coordinate` on `conn`, if it expired at or before `now`, by writing `claim`.
  Returns the number of rows updated."
  [conn       :- (ms/InstanceOfClass java.sql.Connection)
   coordinate :- LeaseCoordinate
   now        :- ms/TemporalInstant
   claim      :- LeaseClaimUpdate]
  (t2/update! :conn conn :search_index_lease (assoc coordinate :expires_at [:<= now]) claim))

(mu/defn live-lease? :- :boolean
  "Whether `owner` still owns an unexpired lease at `coordinate`, using current database time."
  [conn :- (ms/InstanceOfClass java.sql.Connection)
   {:keys [engine lang_code version]} :- LeaseCoordinate
   owner :- :string]
  (t2/exists? :conn conn :search_index_lease
              :engine engine :lang_code lang_code :version version :owner owner
              :expires_at [:> [:clock-timestamp :utc]]))

(mu/defn lock-lease-owner!
  "Lock the lease row on `conn` if it still belongs to `owner`. Requires an open transaction."
  [conn :- (ms/InstanceOfClass java.sql.Connection)
   {:keys [engine version lang_code]} :- LeaseCoordinate
   owner :- :string]
  (t2/select-one-fn :owner :conn conn :search_index_lease
                    :engine engine :version version :lang_code lang_code :owner owner {:for :update}))

(defn- set-active-completion! [conn {:keys [coordinate table]} completed-at]
  (let [{:keys [engine lang-code version]} coordinate]
    ;; Callers check the count. An update through the model skips an unchanged row, and would return 0 for it.
    (with-own-worktree-scope
      (t2/update! :conn conn :search_index_metadata
                  :engine (name engine) :version version :lang_code lang-code :index_name (name table) :status "active"
                  {:completed_at completed-at, :updated_at [:current-timestamp]}))))

(mu/defn record-active-completion! :- :int
  "Set the completion time of the table of `rebuild` to now, if it is still active for its captured coordinate.
  Returns the number of rows updated."
  [conn    :- (ms/InstanceOfClass java.sql.Connection)
   rebuild :- ::search.schema/rebuild-context]
  (set-active-completion! conn rebuild [:clock-timestamp :utc]))

(mu/defn invalidate-active-completion! :- :int
  "Clear the completion time of the table of `rebuild`, if it is still active for its captured coordinate.
  Returns the number of rows updated."
  [conn    :- (ms/InstanceOfClass java.sql.Connection)
   rebuild :- ::search.schema/rebuild-context]
  (set-active-completion! conn rebuild nil))

(mu/defn active-index-completion :- [:maybe (ms/InstanceOfClass java.time.Instant)]
  "When the active index was last fully populated, or nil when that is unknown."
  [{:keys [engine lang-code version]} :- ::search.schema/index-coordinate]
  (when-let [completed-at (with-own-worktree-scope
                            (t2/select-one-fn :completed_at :model/SearchIndexMetadata
                                              :engine engine :version version :lang_code lang-code :status :active))]
    ;; MySQL has the UTC time in a column without a time zone.
    (t/instant (cond-> completed-at
                 (instance? java.time.LocalDateTime completed-at) (t/offset-date-time (t/zone-offset 0))))))

(mu/defn renew-lease!
  "Extend the unexpired lease at `coordinate` held by `owner` by `duration-millis`, on `conn`.
  Returns the number of rows updated."
  [conn            :- (ms/InstanceOfClass java.sql.Connection)
   coordinate      :- LeaseCoordinate
   owner           :- :string
   duration-millis :- :int]
  (t2/update! :conn conn :search_index_lease
              (assoc coordinate :owner owner :expires_at [:> [:clock-timestamp :utc]])
              {:last_renewed_at [:clock-timestamp :utc]
               :expires_at      [:current-timestamp-plus-ms duration-millis :utc]}))

(mu/defn delete-lease!
  "Delete the lease of `engine`, `version`, and `lang-code` on `conn`, if `owner` still holds it.
  Returns the number of rows deleted."
  [conn      :- (ms/InstanceOfClass java.sql.Connection)
   engine    :- [:maybe :string]
   version   :- [:maybe :string]
   lang-code :- [:maybe :string]
   owner     :- [:maybe :string]]
  (t2/delete! :conn conn :search_index_lease
              :engine engine :version version :lang_code lang-code :owner owner))

(mu/defn delete-leases-by-locale!
  "Delete the leases of `engine` and `lang-code`, of every version, whoever holds them.
  Runs on the caller's transaction, if there is one."
  [engine    :- :string
   lang-code :- :string]
  (t2/delete! :search_index_lease :engine engine :lang_code lang-code))

(mu/defn collect-expired-leases!
  "Collect at most eight expired leases other than `coordinate`.
  The scan has a one-second query timeout. Servers that reject the JDBC timeout get MySQL's native limits instead."
  [conn :- (ms/InstanceOfClass java.sql.Connection)
   {engine :engine, version :version, lang-code :lang_code} :- LeaseCoordinate]
  (let [now     [:clock-timestamp :utc]
        expired (binding [jdbc.options/*options* (assoc jdbc.options/*options* :timeout 1)]
                  (t2/query conn {:select [:engine :version :lang_code :owner]
                                  :from   [:search_index_lease]
                                  :where  [:and [:<= :expires_at now]
                                           [:not [:and [:= :engine engine]
                                                  [:= :version version]
                                                  [:= :lang_code lang-code]]]]
                                  :limit  8}))]
    ;; The caller limits the deletes' lock waits.
    (doseq [{expired-engine :engine, expired-version :version, expired-locale :lang_code, owner :owner} expired]
      ;; An owner may have renewed or been replaced since the SELECT ran.
      (t2/delete! :conn conn :search_index_lease
                  :engine expired-engine :version expired-version :lang_code expired-locale
                  :owner owner :expires_at [:<= now]))))

(mu/defn user-common-names
  "A map of User id to common name for the Users with `user-ids`."
  [user-ids :- [:set ::lib.schema.id/user]]
  (mdb/select-batched-map #(t2/select-pk->fn :common_name [:model/User :id :first_name :last_name :email] :id [:in %])
                          user-ids))

(mu/defn card-result-metadata
  "A map of Card id to result metadata for the Cards with `card-ids`.

  SELECTs `report_card` directly instead of `:model/Card`, so the model's after-select stays out of it. What search
  wants is the stored result metadata, so all that is needed from the model is its `:out` transform, applied here."
  [card-ids :- [:set ::lib.schema.id/card]]
  (let [result-metadata-out (:out mi/transform-result-metadata)]
    (into {}
          (map (juxt :id (comp result-metadata-out :result_metadata)))
          (mdb/select-batched #(t2/select [(t2/table-name :model/Card) :id :result_metadata] :id [:in %]) card-ids))))

(mu/defn collection-permission-rows
  "The Collections with `collection-ids`, with the columns their `:can_write` hydration reads, which search results
  don't carry."
  [collection-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select [:model/Collection :id :type :namespace :location :is_remote_synced] :id [:in %])
                      collection-ids))

(mu/defn document-exploration-ids
  "A map of the id of each Document in `document-ids` to its `:exploration_id`, nil for a Document in no Exploration."
  [document-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched-map #(t2/select-pk->fn :exploration_id [:model/Document :id :exploration_id] :id [:in %])
                          document-ids))
