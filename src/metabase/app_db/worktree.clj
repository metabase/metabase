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
  "Which app DB rows a thread works with:

  - `:worktree`, those of one remote sync worktree, the default one or another, with its workspace if it has one;
  - `:all`, those of every worktree;
  - `:stored`, those of the default worktree without its workspace: the Tables and Fields of the real tables;
  - `:warehouse`, as `:stored`, and the Tables and Fields of workspace isolation schemas, which the scopes above leave
    out: what sync works with;
  - `:unfiltered`, every row, for the setup of the app DB."
  [:multi {:dispatch :type}
   [:worktree   [:map {:closed true} [:type [:= :worktree]] [:worktree-id pos-int?]]]
   [:all        [:map {:closed true} [:type [:= :all]]]]
   [:stored     [:map {:closed true} [:type [:= :stored]]]]
   [:warehouse  [:map {:closed true} [:type [:= :warehouse]]]]
   [:unfiltered [:map {:closed true} [:type [:= :unfiltered]]]]])

(def default-worktree-scope
  "The [[::scope]] of the default worktree."
  {:type :worktree :worktree-id default-worktree-id})

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *scope*
  "The app DB rows this thread works with, a [[::scope]]."
  default-worktree-scope)

(defn worktree-scope
  "The [[::scope]] this thread works in."
  []
  *scope*)

(defn worktree-id
  "The id of the worktree this thread works in, or nil when it works in every worktree."
  []
  (case (:type *scope*)
    :worktree             (:worktree-id *scope*)
    (:stored :warehouse)  default-worktree-id
    (:all :unfiltered)    nil))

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

(def unfiltered-scope
  "The [[::scope]] of every app DB row."
  {:type :unfiltered})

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

(defmacro with-stored-tables
  "Runs `body` in the default remote sync worktree on the Tables and Fields as stored and with the Databases' own logins,
  as if the worktree had no workspace: for what keeps those rows the way the warehouses are."
  [& body]
  `(do-with-worktree-scope {:type :stored} (^:once fn* [] ~@body)))

(defmacro with-warehouse-tables
  "Runs `body` as [[with-stored-tables]] does, reading and writing the Tables of workspace isolation schemas and their
  Fields too, which every other scope leaves out: for sync, and for the delete of a Database."
  [& body]
  `(do-with-worktree-scope {:type :warehouse} (^:once fn* [] ~@body)))

(defn transforms-require-workspace?
  "Whether the transforms of the default worktree need a workspace to run, as those of any other worktree do, so that
  this instance never writes the target of a transform itself. Set with the environment variable
  `MB_TRANSFORMS_REQUIRE_WORKSPACE`, by default false."
  []
  (boolean (config/config-bool :mb-transforms-require-workspace)))

(defn workspace-worktree?
  "Whether this thread works in one worktree whose transforms write to its workspace, and that shows what they wrote in
  place of the real tables: any worktree other than the default one, and the default one of an instance whose
  [[transforms-require-workspace?]], but for a thread that works with the stored rows. True without a workspace too:
  nothing can write to a warehouse in the worktree then."
  []
  (boolean
   (or (non-default-worktree?)
       (and (= default-worktree-scope *scope*)
            (transforms-require-workspace?)))))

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

(def ^:private view-substitutions
  "The views a query in a [[workspace-worktree?]] reads in place of the Table, Field and FieldValues tables,
  which overlay them with the worktree's user settings and its copies of tables."
  {:metabase_table       :v_worktree_table
   :metabase_field       :v_worktree_field
   :metabase_fieldvalues :v_worktree_fieldvalues})

(mu/defn- row-filters :- [:map-of :keyword [:sequential ::funnysql.schema/sandbox.row-filter]]
  "A filter on `worktree_id` keeping the rows of the worktree with `worktree-id` for each of `tables`."
  [tables      :- [:sequential :keyword]
   worktree-id :- pos-int?]
  (into {} (map (fn [table] [table [{:column :worktree_id :value worktree-id}]])) tables))

;; WARNING: Do NOT change this prefix. It is baked into existing workspace schemas in production databases.
;; Changing it would require extreme care for backwards compatibility. To match against it outside this module, use
;; `workspace-isolated-schema?` or `workspace-isolated-schema-clause` of `metabase.driver.util`.
(def isolated-schema-prefix
  "The prefix of the names of the schemas and users that workspaces have in a warehouse."
  "mb__isolation_")

(def ^:private isolated-schema-filters
  "The row filters that leave out the Tables of workspace isolation schemas, and the Fields of those Tables. A
  [[workspace-worktree?]] reads views in place of the two tables, and the sandbox looks filters up by the name that is
  read, so each view has an entry too."
  {:metabase_table   [{:column :schema :not-prefix isolated-schema-prefix}]
   :v_worktree_table [{:column :schema :not-prefix isolated-schema-prefix}]
   :metabase_field   [{:column :table_id :references :metabase_table}]
   :v_worktree_field [{:column :table_id :references :metabase_table}]})

(mu/defn- scope-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of [[*scope*]]. A [[workspace-worktree?]] reads Tables and Fields through
  the views that overlay them with its user settings and copies; every other scope reads the stored rows."
  []
  (let [worktree-id   (worktree-id)
        substitutions (when (workspace-worktree?) view-substitutions)
        tables        (into (vec @worktree-tables) (vals substitutions))]
    (cond-> {:row-filters (cond->> (if worktree-id (row-filters tables worktree-id) {})
                            (not= :warehouse (:type *scope*)) (merge-with into isolated-schema-filters))}
      substitutions (assoc :table-substitutions substitutions))))

(mu/defn sandbox-worktree-query :- ::funnysql.schema/query
  "`query` kept to the app DB rows this thread works with, a [[::scope]].

  Two kinds of query need no filter: one before the worktree tables are known, and an unfiltered one. A production
  build runs them unchanged. A development or test build passes them through the sandbox with no options, so that they
  keep to its restrictions."
  [query :- ::funnysql.schema/query]
  (if (and @worktree-tables (not= :unfiltered (:type *scope*)))
    (funnysql/sandbox-query (mdb.connection/db-type) query (scope-options))
    (if config/is-prod? query (funnysql/sandbox-query (mdb.connection/db-type) query {}))))
