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
  "The remote sync worktrees a thread works in: one worktree, the default one or another, or every worktree.
  `:main-app?` marks the default worktree as a person in the main app sees it (see [[main-app-scope]])."
  [:multi {:dispatch :type}
   [:worktree [:map {:closed true}
               [:type [:= :worktree]]
               [:worktree-id pos-int?]
               [:main-app? {:optional true} :boolean]]]
   [:all      [:map {:closed true} [:type [:= :all]]]]])

(def default-worktree-scope
  "The [[::scope]] of the default worktree, with every stored Table and Field."
  {:type :worktree :worktree-id default-worktree-id})

(def main-app-scope
  "The [[::scope]] of the default worktree without the Tables and Fields that replace others in a worktree: the
  default worktree read through the views. The worktree middleware binds it for the request of a signed-in person in
  the main app while another worktree exists. Search, jobs and requests without a user don't run in it, so they still
  find those Tables."
  {:type :worktree :worktree-id default-worktree-id :main-app? true})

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

(defn reads-table-views?
  "Whether the queries of this thread read Tables and Fields through the views: in one worktree other than the default
  one, and in the [[main-app-scope]]."
  []
  (boolean (or (non-default-worktree?) (:main-app? *scope*))))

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

(defmacro with-main-app-scope
  "Runs `body` in the [[main-app-scope]]."
  [& body]
  `(do-with-worktree-scope main-app-scope (^:once fn* [] ~@body)))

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

(def ^:private view-substitutions
  "The views a query reads in place of the Table and Field tables in a worktree other than the default one and in the
  [[main-app-scope]]. They overlay the tables with the worktree's user settings and its table remappings, and leave
  out the replacements of other worktrees."
  {:metabase_table :v_worktree_table
   :metabase_field :v_worktree_field})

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
  views."
  [worktree-id :- pos-int?]
  {:table-substitutions view-substitutions
   :row-filters         (row-filters (into (vec @worktree-tables) (vals view-substitutions)) worktree-id)})

(mu/defn sandbox-worktree-query :- ::funnysql.schema/query
  "`query` kept to the rows of the worktree this thread works in, or as it is across every worktree, which outside
  production still goes through the sandbox with no options so every query keeps to its restrictions."
  [query :- ::funnysql.schema/query]
  (let [worktree-id (when @worktree-tables (worktree-id))]
    (cond
      (nil? worktree-id)   (if config/is-prod? query (funnysql/sandbox-query (mdb.connection/db-type) query {}))
      (reads-table-views?) (funnysql/sandbox-query (mdb.connection/db-type) query (worktree-options worktree-id))
      :else                (funnysql/sandbox-query (mdb.connection/db-type) query (main-options)))))
