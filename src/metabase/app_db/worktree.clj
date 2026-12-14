(ns metabase.app-db.worktree
  "The remote sync worktree a thread works in, whose id the app DB rows it inserts through a model carry in
  `worktree_id`."
  (:require
   [metabase.app-db.connection :as mdb.connection]
   [metabase.config.core :as config]
   [metabase.funnysql.core :as funnysql]
   [metabase.funnysql.schema :as funnysql.schema]
   [metabase.models.resolution :as models.resolution]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def default-worktree-id
  "The id of the default worktree, the row the migration creates and every worktree_id column defaults to."
  1)

(mr/def ::scope
  "The remote sync worktrees a thread works in: one worktree, the default one or another, or every worktree."
  [:multi {:dispatch :type}
   [:worktree [:map {:closed true} [:type [:= :worktree]] [:worktree-id pos-int?]]]
   [:all      [:map {:closed true} [:type [:= :all]]]]])

(def default-worktree-scope
  "The [[::scope]] of the default worktree."
  {:type :worktree :worktree-id default-worktree-id})

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *scope*
  "The remote sync worktrees this thread works in, a [[::scope]]."
  default-worktree-scope)

(defn worktree-scope
  "The [[::scope]] this thread works in."
  []
  *scope*)

(defn worktree-id
  "The id of the worktree this thread works in, or nil when it works in every worktree."
  []
  (:worktree-id *scope*))

(defn non-default-worktree?
  "Whether this thread works in one worktree other than the default one."
  []
  (some-> (worktree-id) (not= default-worktree-id)))

(defn check-default-worktree
  "Throws a 400 with `message` when this thread works in one worktree other than the default one, for a write that only
  the default worktree can make."
  [message]
  (when (non-default-worktree?)
    (throw (ex-info message {:status-code 400}))))

(def all-worktrees-scope
  "The [[::scope]] of every worktree at once."
  {:type :all})

(mu/defn do-with-worktree-scope
  "Calls `thunk` in `scope`, a [[::scope]]."
  [scope :- ::scope
   thunk :- ifn?]
  (binding [*scope* scope]
    (thunk)))

(defmacro with-worktree-scope
  "Runs `body` in the remote sync worktree with `worktree-id`."
  {:style/indent 1}
  [worktree-id & body]
  `(do-with-worktree-scope {:type :worktree :worktree-id ~worktree-id} (^:once fn* [] ~@body)))

(defmacro with-default-worktree-scope
  "Runs `body` in the default remote sync worktree, the main app."
  [& body]
  `(do-with-worktree-scope default-worktree-scope (^:once fn* [] ~@body)))

(defmacro with-all-worktrees-scope
  "Runs `body` in every remote sync worktree at once."
  [& body]
  `(do-with-worktree-scope all-worktrees-scope (^:once fn* [] ~@body)))

(def ^:private worktree-tables
  "The tables of the models with `:hook/worktree-id`, nil until [[init-worktree-tables!]] has loaded every model."
  (atom nil))

(defn init-worktree-tables!
  "Load every model and record the tables of those with `:hook/worktree-id`, which the sandbox keeps to a worktree."
  []
  (models.resolution/load-all-models!)
  (reset! worktree-tables (into (sorted-set)
                                (comp (filter #(= "model" (namespace %)))
                                      (map t2/table-name))
                                (descendants :hook/worktree-id))))

(defn- overlay-flag
  "The select item of the boolean `column` of an overlay: the value that the worktree's row, aliased `u`, sets, or else
  that of the table's row, aliased `b`."
  [column]
  (let [value [:coalesce (keyword "u" (name column)) (keyword "b" (name column))]]
    ;; on MySQL and MariaDB, COALESCE of two BIT columns returns bytes, which read as true whatever the value; adding 0
    ;; makes it a number, which reads as a boolean
    [(if (= :mysql (mdb.connection/db-type)) [:+ value [:inline 0]] value) column]))

(defn- table-overlay-columns
  "The columns of the Table overlay: those of `metabase_table`, aliased `b`, with the values that the worktree's row of
  `metabase_table_user_settings`, aliased `u`, sets."
  []
  [:b.active
   :b.archived_at
   [[:coalesce :u.caveats :b.caveats] :caveats]
   :b.created_at
   [[:coalesce :u.data_authority :b.data_authority] :data_authority]
   [[:case :u.data_layer_set :u.data_layer :else :b.data_layer] :data_layer]
   [[:case :u.data_source_set :u.data_source :else :b.data_source] :data_source]
   :b.database_require_filter
   :b.db_id
   :b.deactivated_at
   [[:case :u.description_set :u.description :else :b.description] :description]
   [[:coalesce :u.display_name :b.display_name] :display_name]
   [[:coalesce :u.entity_type :b.entity_type] :entity_type]
   :b.estimated_row_count
   [[:coalesce :u.field_order :b.field_order] :field_order]
   :b.id
   :b.initial_sync_status
   :b.is_defective_duplicate
   :b.is_upload
   :b.is_writable
   :b.name
   [[:coalesce :u.owner_email :b.owner_email] :owner_email]
   [[:coalesce :u.owner_user_id :b.owner_user_id] :owner_user_id]
   [[:coalesce :u.points_of_interest :b.points_of_interest] :points_of_interest]
   :b.schema
   (overlay-flag :show_in_getting_started)
   :b.transform_target
   :b.unique_table_helper
   :b.updated_at
   :b.view_count])

(defn- field-overlay-columns
  "The columns of the Field overlay: those of `metabase_field`, aliased `b`, with the values that the worktree's row of
  `metabase_field_user_settings`, aliased `u`, sets, and the stored and the user-set FK target, which their indexes
  serve where the computed `fk_target_field_id` has none."
  []
  [:b.active
   :b.base_type
   [[:coalesce :u.caveats :b.caveats] :caveats]
   [[:case [:not= :u.effective_type nil] :u.coercion_strategy :else :b.coercion_strategy] :coercion_strategy]
   :b.created_at
   [[:coalesce :u.custom_position :b.custom_position] :custom_position]
   [[:coalesce :u.data_sensitivity :b.data_sensitivity] :data_sensitivity]
   :b.database_default
   :b.database_indexed
   :b.database_is_auto_increment
   :b.database_is_generated
   :b.database_is_nullable
   :b.database_is_pk
   :b.database_partitioned
   :b.database_position
   :b.database_required
   :b.database_type
   [[:case :u.description_set :u.description :else :b.description] :description]
   :b.dimension_interestingness
   [[:coalesce :u.display_name :b.display_name] :display_name]
   [[:coalesce :u.effective_type :b.effective_type] :effective_type]
   :b.fingerprint
   :b.fingerprint_version
   [[:case :u.fk_target_field_id_set :u.fk_target_field_id :else :b.fk_target_field_id] :fk_target_field_id]
   [[:coalesce :u.has_field_values :b.has_field_values] :has_field_values]
   :b.id
   :b.is_defective_duplicate
   (overlay-flag :json_unfolding)
   :b.last_analyzed
   :b.name
   :b.nfc_path
   :b.parent_id
   [[:coalesce :u.points_of_interest :b.points_of_interest] :points_of_interest]
   :b.position
   :b.preview_display
   [[:case :u.semantic_type_set :u.semantic_type :else :b.semantic_type] :semantic_type]
   [[:coalesce :u.settings :b.settings] :settings]
   :b.table_id
   :b.unique_field_helper
   :b.updated_at
   [[:coalesce :u.visibility_type :b.visibility_type] :visibility_type]
   [:b.fk_target_field_id :field_fk_target_field_id]
   [:u.fk_target_field_id :settings_fk_target_field_id]])

(mu/defn- overlay :- ::funnysql.schema/query.select
  "The rows of `table`, aliased `b`, as `columns` reads them, joined to the row of `settings-table`, aliased `u`, whose
  `settings-key` is the row's id and whose `worktree_id` is `worktree-id`, written into the SQL as a literal."
  [table          :- :keyword
   settings-table :- :keyword
   settings-key   :- :keyword
   columns        :- [:sequential ::funnysql.schema/select-item]
   worktree-id    :- pos-int?]
  ^:allow-subquery
  {:select    columns
   :from      [[table :b]]
   :left-join [[settings-table :u] [:and
                                    [:= (keyword "u" (name settings-key)) :b.id]
                                    [:= :u.worktree_id [:inline worktree-id]]]]})

(mu/defn- overlay-subqueries :- [:map-of :keyword ::funnysql.schema/query.select]
  "The subqueries that a query in the worktree with `worktree-id`, other than the default one, reads in place of the
  Table and Field tables, which overlay their rows with the worktree's user settings."
  [worktree-id :- pos-int?]
  {:metabase_table (overlay :metabase_table :metabase_table_user_settings :table_id (table-overlay-columns) worktree-id)
   :metabase_field (overlay :metabase_field :metabase_field_user_settings :field_id (field-overlay-columns) worktree-id)})

(mu/defn- row-filters :- [:map-of :keyword ::funnysql.schema/sandbox.row-filter]
  "A filter on `worktree_id` keeping the rows of the worktree with `worktree-id` for each of `tables`."
  [tables      :- [:sequential :keyword]
   worktree-id :- pos-int?]
  (into {} (map (fn [table] [table {:column :worktree_id :value worktree-id}])) tables))

(mu/defn- main-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of the default worktree, which reads the stored Table and Field rows."
  []
  {:row-filters (row-filters (vec @worktree-tables) default-worktree-id)})

(mu/defn- worktree-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of the worktree with `worktree-id`, reading Tables and Fields through the
  subqueries that overlay them with its user settings."
  [worktree-id :- pos-int?]
  {:table-substitutions (overlay-subqueries worktree-id)
   :row-filters         (row-filters (vec @worktree-tables) worktree-id)})

(mu/defn sandbox-worktree-query :- ::funnysql.schema/query
  "`query` kept to the rows of the worktree this thread works in, or as it is across every worktree, which outside
  production still goes through the sandbox with no options so every query keeps to its restrictions."
  [query :- ::funnysql.schema/query]
  (let [worktree-id (when @worktree-tables (worktree-id))]
    (cond
      (nil? worktree-id)                  (if config/is-prod? query (funnysql/sandbox-query (mdb.connection/db-type) query {}))
      (= default-worktree-id worktree-id) (funnysql/sandbox-query (mdb.connection/db-type) query (main-options))
      :else                               (funnysql/sandbox-query (mdb.connection/db-type) query
                                                                  (worktree-options worktree-id)))))
