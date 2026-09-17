(ns metabase.search.db
  "Application database queries for the search module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (connection and transaction handling still use `toucan2.core`)."
  (:require
   [honey.sql.helpers :as sql.helpers]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.funnysql.schema :as funnysql.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.search.appdb.index-schema :as index-schema]
   [metabase.search.appdb.query :as appdb.query]
   [metabase.search.appdb.scoring :as search.scoring]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.config :as search.config]
   [metabase.search.in-place.legacy :as legacy]
   [metabase.search.ingestion.query :as ingestion.query]
   [metabase.search.schema :as search.schema]
   [metabase.search.spec :as search.spec]
   [metabase.util :as u]
   [metabase.util.connection :as u.conn]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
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
          [column {:optional true} ::funnysql.schema/expr])))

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
  (mdb/streaming-reducible-query
   (-> (ingestion.query/spec-index-query-where search-model where-clause)
       (dissoc :select)
       (assoc :select-distinct [(ingestion.query/doc-id-select-item search-model)]
              :limit           limit))))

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
  "The scored, filtered rows of the search index for the query, best first.
  The prepared `scorers` map supplies each score's SQL expression."
  [index-table   :- [:or :keyword :string]
   search-ctx    :- search.config/SearchContext
   search-string :- [:maybe :string]
   scorers       :- [:map-of (into [:enum] search.config/known-rankers) vector?]]
  (t2/query (search.scoring/with-scores search-ctx scorers
              (appdb.query/base-filtered-query index-table search-ctx search-string [:legacy_input]))))

(mu/defn distinct-model-rows
  "The distinct `:model` rows of the search index `index-table` with at least one visible result for `search-ctx`."
  [index-table :- [:or :keyword :string]
   search-ctx  :- search.config/SearchContext]
  (t2/query (appdb.query/model-set-query index-table search-ctx)))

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

(defn- postgres-batch-upsert-query
  [table entries]
  ;; The entries are not guaranteed to be homogeneous -- some may be missing nullable columns -- so
  ;; the updated columns come from the keys of *all* of them.
  (let [update-keys (vec (disj (set (mapcat keys entries)) :id :model :model_id))
        excluded-kw (fn [column] (keyword (str "excluded." (name column))))]
    {:insert-into   table
     :values        entries
     :on-conflict   [:model :model_id]
     :do-update-set (with-meta (zipmap update-keys (map excluded-kw update-keys))
                               {:allow-subquery true})}))

(mu/defn postgres-batch-upsert!
  "Upsert `entries` into the search index `table` on `conn`, overwriting every other column on a
  `(model, model_id)` conflict."
  [conn    :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   table   :- [:or :keyword :string]
   entries :- [:sequential SearchIndexRow]]
  (when (seq entries)
    (t2/query conn (postgres-batch-upsert-query table entries))))

(mu/defn mysql-batch-upsert!
  "Upsert search index entries by `(model, model_id)`, replacing every other supplied column."
  ([table   :- [:or :keyword :string]
    entries :- [:sequential SearchIndexRow]]
   (mysql-batch-upsert! nil table entries))
  ([conn    :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
    table   :- [:or :keyword :string]
    entries :- [:sequential SearchIndexRow]]
   (when (seq entries)
     (let [update-keys (disj (set (mapcat keys entries)) :id :model :model_id)]
       (t2/query conn {:insert-into             table
                       :values                  entries
                       :on-duplicate-key-update (with-meta (into {} (map (fn [column] [column [:values column]])) update-keys)
                                                           {:allow-subquery true})})))))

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

(mu/defn commit!
  "Commit the current transaction."
  []
  (t2/query ["commit"]))

(mu/defn user-exists?
  "Whether a User with `user-id` exists."
  [user-id :- ::lib.schema.id/user]
  (t2/exists? :model/User :id user-id))

(mu/defn entity-exists?
  "Whether a `model` row with `id` exists."
  [model :- :keyword
   id    :- ms/PositiveInt]
  (t2/exists? model :id id))

(mu/defn index-metadata-for-engine
  "The SearchIndexMetadata rows of `engine`."
  [engine :- :keyword]
  (t2/select :model/SearchIndexMetadata :engine engine))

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

(mu/defn delete-index-rows!
  "Delete the rows of the search index `table` for `model` and `model-ids`, on `conn` when given."
  ([table     :- [:or :keyword :string]
    model     :- [:or :keyword :string]
    model-ids :- [:or [:set [:or :string ms/PositiveInt]] [:sequential [:or :string ms/PositiveInt]]]]
   (delete-index-rows! nil table model model-ids))
  ([conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
    table     :- [:or :keyword :string]
    model     :- [:or :keyword :string]
    model-ids :- [:or [:set [:or :string ms/PositiveInt]] [:sequential [:or :string ms/PositiveInt]]]]
   (mdb/sum-batched mdb/delete-partition-size
                    #(t2/delete! :conn conn table :model model :model_id [:in %]) model-ids)))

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
  "The `:table_name`s of search index tables in the current schema with no SearchIndexMetadata."
  []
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
                      [:not [:exists ^:allow-subquery {:select [1]
                                                       :from   [[(t2/table-name :model/SearchIndexMetadata) :sim]]
                                                       :where  [:and
                                                                [:= :sim.engine "appdb"]
                                                                [:= [:lower :sim.index_name] [:lower :ist.table_name]]]}]]]}))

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
  "Delete expired pending metadata only for the requested engine, version, and locale."
  [conn           :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   {:keys [engine version lang-code]} :- ::search.schema/index-coordinate
   created-before :- ms/TemporalInstant]
  (t2/delete! :conn conn :model/SearchIndexMetadata
              {:where [:and
                       [:= :engine (name engine)]
                       [:= :version version]
                       [:= :lang_code lang-code]
                       [:= :status "pending"]
                       [:< :created_at created-before]]}))

(mu/defn pending-index-metadata-exists?
  "Whether the pending SearchIndexMetadata row of `engine`, `version`, and `lang-code` exists, read on
  `conn`."
  [conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  (t2/exists? :conn conn :model/SearchIndexMetadata
              :engine engine :version version :lang_code lang-code :status :pending))

(mu/defn lock-pending-index-metadata!
  "Lock and return the pending SearchIndexMetadata row of `engine`, `version`, and `lang-code`, if one exists.
  Must be called inside the transaction that will promote the row."
  [conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  (t2/select-one :conn conn [:model/SearchIndexMetadata :id]
                 :engine engine
                 :version version
                 :lang_code lang-code
                 :status :pending
                 {:for :update}))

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

(mu/defn activate-pending-index-metadata!
  "Activate the pending SearchIndexMetadata row of `engine`, `version`, and `lang-code`, on `conn`.
  The caller must have cleared the retired row and retired the active one first."
  [conn      :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   engine    :- :keyword
   version   :- :string
   lang-code :- :string]
  ;; `idx_search_index_metadata_unique_status` is unique on `(engine, version, lang_code, status)`, so there is at
  ;; most one pending row to promote -- and retiring before clearing would collide with the row already retired.
  (t2/update! :conn conn :model/SearchIndexMetadata
              {:engine engine, :version version, :lang_code lang-code, :status :pending}
              {:status :active}))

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

(defn- recent-index-versions-query [limit]
  {:select   [:version]
   :from     [(t2/table-name :model/SearchIndexMetadata)]
   :group-by [:version]
   ;; use pk as a tie-breaker
   :order-by [[[:max :updated_at] :desc]
              [[:max :id] :desc]]
   :limit    limit})

(mu/defn recent-index-versions
  "The `:version`s of the `limit` most recently updated SearchIndexMetadata versions, read on `conn`."
  [conn  :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   limit :- ms/PositiveInt]
  (t2/query conn (recent-index-versions-query limit)))

(defn- obsolete-index-metadata-query [recent-versions keep-versions updated-before]
  {:delete-from [(t2/table-name :model/SearchIndexMetadata)]
   :where       [:or
                 [:not-in :version recent-versions]
                 [:and
                  [:not-in :version keep-versions]
                  [:< :updated_at updated-before]]]})

(mu/defn delete-obsolete-index-metadata!
  "Delete the SearchIndexMetadata rows whose version is not in `recent-versions`, or not in `keep-versions` and last
  updated before `updated-before`, on `conn`."
  [conn            :- [:maybe (ms/InstanceOfClass java.sql.Connection)]
   recent-versions :- [:sequential :string]
   keep-versions   :- [:sequential :string]
   updated-before  :- ms/TemporalInstant]
  (t2/query-one conn (obsolete-index-metadata-query recent-versions keep-versions updated-before)))

(mu/defn lease-times
  "The app database's current time, and the lease expiry `duration-millis` later, read on `conn` without
  converting JDBC time types."
  [conn            :- (ms/InstanceOfClass java.sql.Connection)
   duration-millis :- :int]
  (t2/query-one conn {:select [[[:current-timestamp 6] :now]
                               [[:current-timestamp-plus-ms duration-millis] :expires_at]]}))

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

(mu/defn insert-lease!
  "Insert the search index lease `row` on `conn`."
  [conn :- (ms/InstanceOfClass java.sql.Connection)
   row  :- LeaseRow]
  (t2/insert! :conn conn :search_index_lease row))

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
              :expires_at [:> [:current-timestamp 6]]))

(mu/defn complete-rebuild! :- :int
  "Record successful population only if the named table is still active for its captured coordinate."
  [conn :- (ms/InstanceOfClass java.sql.Connection)
   {:keys [coordinate table]} :- ::search.schema/rebuild-context]
  (let [{:keys [engine lang-code version]} coordinate]
    (t2/update! :conn conn :model/SearchIndexMetadata
                :engine engine :version version :lang_code lang-code :index_name (name table) :status :active
                {:completed_at [:current-timestamp]})))

(mu/defn active-index-completion :- [:maybe ms/TemporalInstant]
  "The stored completion time of the active index, or nil when completion is unknown."
  [{:keys [engine lang-code version]} :- ::search.schema/index-coordinate]
  (t2/select-one-fn :completed_at :model/SearchIndexMetadata
                    :engine engine :version version :lang_code lang-code :status :active))

(mu/defn invalidate-active-completion! :- :int
  "Mark an active destination incomplete before an initial or in-place population mutates it."
  [conn :- (ms/InstanceOfClass java.sql.Connection)
   {:keys [coordinate table]} :- ::search.schema/rebuild-context]
  (let [{:keys [engine lang-code version]} coordinate]
    ;; The model's unchanged-value optimization would return zero for an already-incomplete active row.
    (t2/update! :conn conn :search_index_metadata
                :engine (name engine) :version version :lang_code lang-code :index_name (name table) :status "active"
                {:completed_at nil, :updated_at [:current-timestamp]})))

(mu/defn renew-lease!
  "Extend the unexpired lease at `coordinate` held by `owner` by `duration-millis`, on `conn`.
  Returns the number of rows updated."
  [conn            :- (ms/InstanceOfClass java.sql.Connection)
   coordinate      :- LeaseCoordinate
   owner           :- :string
   duration-millis :- :int]
  ;; One statement, so a per-batch fence costs a single round trip.
  (t2/update! :conn conn :search_index_lease
              (assoc coordinate :owner owner :expires_at [:> [:current-timestamp 6]])
              {:last_renewed_at [:current-timestamp 6]
               :expires_at      [:current-timestamp-plus-ms duration-millis]}))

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

(defn collect-expired-leases!
  "Collect at most eight expired leases other than `coordinate`, with a one-second timeout per statement."
  [^Connection conn {:keys [engine version lang_code]}]
  ;; Recheck owner and database expiry on DELETE: a selected row may have been renewed or replaced.
  (with-open [select (.prepareStatement conn
                                        (str "SELECT engine, version, lang_code, owner FROM search_index_lease "
                                             "WHERE expires_at <= CURRENT_TIMESTAMP(6) "
                                             "AND NOT (engine = ? AND version = ? AND lang_code = ?) LIMIT 8"))]
    (when-not (u.conn/set-query-timeout! select 1)
      (throw (ex-info "Skipping lease collection: database does not support a statement timeout" {})))
    (.setString select 1 engine)
    (.setString select 2 version)
    (.setString select 3 lang_code)
    (let [rows (with-open [rs (.executeQuery select)]
                 (loop [rows []]
                   (if (.next rs)
                     (recur (conj rows (mapv #(.getString rs (int %)) [1 2 3 4])))
                     rows)))]
      (doseq [row rows]
        (with-open [delete (.prepareStatement conn
                                              (str "DELETE FROM search_index_lease WHERE engine = ? AND version = ? "
                                                   "AND lang_code = ? AND owner = ? AND expires_at <= CURRENT_TIMESTAMP(6)"))]
          (when-not (u.conn/set-query-timeout! delete 1)
            (throw (ex-info "Skipping lease collection: database does not support a statement timeout" {})))
          (doseq [[i value] (map-indexed vector row)]
            (.setString delete (inc i) value))
          (.executeUpdate delete))))))

(mu/defn non-destination-database-ids
  "The ids of the Databases that are not routing destinations, or nil."
  []
  (t2/select-pks-set :model/Database :router_database_id nil))

(mu/defn user-common-names
  "A map of User id to common name for the Users with `user-ids`."
  [user-ids :- [:set ::lib.schema.id/user]]
  (mdb/select-batched-map #(t2/select-pk->fn :common_name [:model/User :id :first_name :last_name :email] :id [:in %])
                          user-ids))

(mu/defn card-result-metadata
  "A map of Card id to result metadata for the Cards with `card-ids`.

  SELECTs `report_card` directly instead of `:model/Card`, so the `:card_schema` read-time upgrade stays out of it.
  Naming a schema-governed column on the model arms the whole upgrade chain, and the upgrade to 24 recomputes a
  legacy metric's entire dimension set from its query — several app-db round trips per row, to produce columns
  search never looks at. What search wants is the stored result metadata, so all that is needed from the model is
  its `:out` transform, applied here. (The upgrade to 22 also strips `:ident` keys left by an abandoned experiment;
  a stale one reaching a search payload is harmless.)"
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
