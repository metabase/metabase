(ns metabase.app-db.worktree
  "The remote sync worktree a thread works in, whose id the app DB rows it inserts through a model carry in
  `worktree_id`."
  (:refer-clojure :exclude [reduce])
  (:require
   [metabase.app-db.connection :as mdb.connection]
   [metabase.config.core :as config]
   [metabase.funnysql.core :as funnysql]
   [metabase.funnysql.schema :as funnysql.schema]
   [metabase.models.resolution :as models.resolution]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.memoize :as memo]
   [metabase.util.performance :refer [reduce]]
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

(def ^:private view-substitutions
  "The views a query in a worktree other than the default one reads in place of the Table and Field tables, which
  overlay them with the worktree's user settings."
  {:metabase_table :v_worktree_table
   :metabase_field :v_worktree_field})

(mu/defn- row-filters :- [:map-of :keyword ::funnysql.schema/sandbox.row-filter]
  "A filter on `worktree_id` keeping the rows of the worktree with `worktree-id` for each of `tables`."
  [tables      :- [:sequential :keyword]
   worktree-id :- pos-int?]
  (persistent!
   (reduce (fn [acc table] (assoc! acc table {:column :worktree_id :value worktree-id})) (transient {}) tables)))

(def ^:private main-options-memoized
  (memo/one-key-identical-memo (fn [worktree-tbls]
                                 {:row-filters (row-filters (vec worktree-tbls) default-worktree-id)})))

(mu/defn- main-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of the default worktree, which reads the stored Table and Field rows."
  []
  (main-options-memoized @worktree-tables))

(mu/defn- worktree-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of the worktree with `worktree-id`, reading Tables and Fields through the
  views that overlay them with its user settings."
  [worktree-id :- pos-int?]
  {:table-substitutions view-substitutions
   :row-filters         (row-filters (into (vec @worktree-tables) (vals view-substitutions)) worktree-id)})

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
