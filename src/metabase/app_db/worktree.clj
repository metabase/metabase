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
  "The remote sync worktrees a thread works in: one worktree, the default one or another, or every worktree. With
  `:stored-rows?`, the thread reads and writes the stored rows, the Table and Field rows that describe the warehouse: no
  copy of a table in a workspace in the place of its target, and no row of a copy; another worktree reads them under
  its own user settings. With `:copy-rows?`, the thread reads and writes the Table and Field rows of the copies of the
  worktree, as they are in the tables, and no other Table or Field row."
  [:multi {:dispatch :type}
   [:worktree [:map {:closed true}
               [:type         [:= :worktree]]
               [:worktree-id  pos-int?]
               [:stored-rows? {:optional true} [:= true]]
               [:copy-rows?   {:optional true} [:= true]]]]
   [:all      [:map {:closed true} [:type [:= :all]]]]])

(def default-worktree-scope
  "The [[::scope]] of the default worktree."
  {:type :worktree :worktree-id default-worktree-id})

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *scope*
  "The remote sync worktrees this thread works in, a [[::scope]]. Bound through [[do-with-worktree-scope]], a scope of
  one worktree carries in its metadata whether that worktree has copies ([[worktree-copies?]]), which no state outside
  the scope keeps; [[worktree-scope]] gives the scope without it."
  default-worktree-scope)

(defn- copies-cell
  "The atom of the scope of this thread that holds whether its worktree has copies: nil until it is read, and after a
  write that may have deleted the last of them. Nil in the scope of every worktree, and in a thread that bound no
  scope."
  []
  (::copies (meta *scope*)))

(defn- facts-cell
  "The atom of the scope of this thread that holds, by key, the facts that [[scope-fact]] read in it. Nil in the scope
  of every worktree, and in a thread that bound no scope."
  []
  (::facts (meta *scope*)))

(defn- with-copies-cell
  "`scope` with the atoms of [[copies-cell]] and [[facts-cell]] in its metadata: those of the scope of this thread when
  that is a scope of the same worktree, and else new ones. The scope of every worktree has none."
  [scope]
  (if (= :worktree (:type scope))
    (let [same-worktree? (and (= :worktree (:type *scope*))
                              (= (:worktree-id scope) (:worktree-id *scope*)))]
      (with-meta scope {::copies (or (when same-worktree? (copies-cell)) (atom nil))
                        ::facts  (or (when same-worktree? (facts-cell)) (atom {}))}))
    scope))

(defn worktree-scope
  "The [[::scope]] this thread works in, as a plain value: without what [[worktree-copies?]] read in it, so that a
  scope stored or passed to another thread reads it again."
  []
  (with-meta *scope* nil))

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
  "Calls `thunk` in `scope`, a [[::scope]]. A scope of the worktree of the scope of this thread shares with it whether
  that worktree has copies ([[worktree-copies?]]); any other scope of one worktree reads it again."
  [scope :- ::scope
   thunk :- ifn?]
  (binding [*scope* (with-copies-cell scope)]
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

(defmacro with-stored-rows-scope
  "Runs `body` in the default remote sync worktree, reading and writing the stored Table and Field rows that describe
  the warehouse: no copy of a table in a workspace in the place of its target, and no row of a copy. For code that
  compares the stored rows with the warehouse, sends them to another Metabase, or reads a row in order to write it."
  [& body]
  `(do-with-worktree-scope (assoc default-worktree-scope :stored-rows? true) (^:once fn* [] ~@body)))

(defmacro with-stored-rows
  "Runs `body` in the worktrees this thread works in. In one worktree, `body` reads and writes the stored Table and
  Field rows that describe the warehouse, or the rows of the copies of that worktree when the thread already reads
  those ([[with-copy-rows-scope]]). In the scope of every worktree it changes nothing: `body` reads every row."
  [& body]
  `(let [scope# *scope*]
     (do-with-worktree-scope (cond-> scope#
                               (and (= :worktree (:type scope#)) (not (:copy-rows? scope#))) (assoc :stored-rows? true))
                             (^:once fn* [] ~@body))))

(defmacro with-copy-rows-scope
  "Runs `body` in the remote sync worktree with `worktree-id`, reading and writing the Table and Field rows of the
  copies of tables in the workspaces of that worktree, and no other Table or Field row. A Table or Field row that
  `body` inserts is a row of such a copy. The row of a copy has the schema and the name of its target, so `body` finds
  a copy by the names of its target. For code that syncs a copy."
  {:style/indent 1}
  [worktree-id & body]
  `(do-with-worktree-scope {:type :worktree :worktree-id ~worktree-id :copy-rows? true} (^:once fn* [] ~@body)))

(defn copy-rows-scope?
  "Whether this thread reads and writes the rows of the copies of one worktree ([[with-copy-rows-scope]])."
  []
  (boolean (:copy-rows? *scope*)))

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

;;; ------------------------------------------------- Copies fact -------------------------------------------------

(defmulti read-copies?
  "Whether the worktree with `worktree-id` has copies of tables in workspaces, read from the app DB in the scope of this
  thread, which is one of that worktree. A worktree whose remapping has no linked copy yet counts as one with copies.
  The module that writes copies implements it for `::copies`; with no implementation, no worktree has copies."
  {:arglists '([worktree-id])}
  (constantly ::copies))

(mu/defmethod read-copies? :default :- :boolean
  [_worktree-id :- pos-int?]
  false)

(mu/defn worktree-copies? :- :boolean
  "Whether the worktree this thread works in has copies of tables in workspaces, so that its readers see them in the
  place of their targets. Read from the app DB at its first use in a scope, and at most once for a scope and the scopes
  of the same worktree inside it; a thread that bound no scope reads it at each use. False in the scope of every
  worktree, with no statement."
  []
  (if-let [worktree-id (worktree-id)]
    (if-let [cell (copies-cell)]
      (let [known @cell]
        (if (some? known)
          known
          (let [read (boolean (read-copies? worktree-id))]
            (compare-and-set! cell nil read)
            read)))
      (boolean (read-copies? worktree-id)))
    false))

(mu/defn copies-written! :- :nil
  "Make the scope of this thread read that its worktree has copies. Whoever inserts a row of a copy, or inserts or links
  a remapping, calls this, so that the rest of the scope reads its own write. Inside a transaction, a rollback makes the
  scope read the app DB again."
  []
  (when-let [cell (copies-cell)]
    (reset! cell true)
    (when (mdb.connection/in-transaction?)
      (mdb.connection/do-after-rollback #(reset! cell nil))))
  nil)

(mu/defn copies-deleted! :- :nil
  "Make the scope of this thread read again, at its next use, whether its worktree has copies. Whoever deletes or
  unlinks remappings calls this."
  []
  (some-> (copies-cell) (reset! nil))
  nil)

(mu/defn scope-fact :- :any
  "What `read` returns for the fact `k` about the worktree this thread works in: `k` is a keyword, or a keyword and the
  id of what the fact is about. Read from the app DB at its first use in a scope of one worktree, then kept for that
  scope and the scopes of the same worktree inside it, until [[scope-facts-changed!]]; read at each use in the scope of
  every worktree, and in a thread that bound no scope."
  [k    :- [:or :keyword [:tuple :keyword pos-int?]]
   read :- ifn?]
  (if-let [cell (facts-cell)]
    (let [facts @cell]
      (if (contains? facts k)
        (get facts k)
        (let [value (read)]
          (swap! cell assoc k value)
          value)))
    (read)))

(mu/defn scope-facts-changed! :- :nil
  "Make the scope of this thread read again, at their next use, the facts that [[scope-fact]] kept in it. Whoever writes
  what such a fact is read from calls this."
  []
  (some-> (facts-cell) (reset! {}))
  nil)

(mu/defn copies-worktree-id :- [:maybe pos-int?]
  "The id of the worktree whose copies of tables in workspaces, and whose remappings, this thread follows, or nil when
  it follows none. Every reader of a remapping asks here, so this is the one place that decides it:

  - nil in the stored-rows scope ([[with-stored-rows-scope]], and [[with-stored-rows]] in one worktree outside the
    scope of its copies). The thread reads and writes the rows that describe the warehouse, so what it asks the
    warehouse must be about the real tables: the tables and columns that a sync lists, and the samples and list values
    of its analysis.
  - the worktree of the scope, in the scope of the copies of a worktree ([[with-copy-rows-scope]]): the sync of a
    copy finds the copy through the remappings of that worktree.
  - otherwise the worktree that the thread works in, and the default worktree in the scope of every worktree."
  []
  (let [{:keys [stored-rows? copy-rows? worktree-id]} *scope*]
    (cond
      stored-rows? nil
      copy-rows?   worktree-id
      :else        (or worktree-id default-worktree-id))))

;;; ---------------------------------------------------- Sandbox -----------------------------------------------------

(def ^:private overlay-views
  "The views that a query in a worktree other than the default one reads in place of the Table and Field tables: the
  rows that are no part of a copy, with the worktree's user settings over them."
  {:metabase_table :v_worktree_table
   :metabase_field :v_worktree_field})

(def ^:private copies-views
  "The views that a query in a worktree with copies reads in place of the Table and Field tables: each target with what
  sync writes about a table and its columns from the worktree's copy of it, if any, and no row of a copy. A worktree
  other than the default one reads its user settings over them."
  {:metabase_table :v_worktree_table_copies
   :metabase_field :v_worktree_field_copies})

(defn- views
  "The names of the views that stand in for the Table and Field tables."
  []
  (into (vec (vals overlay-views)) (vals copies-views)))

(defn reads-field-view?
  "Whether a query of this thread reads Fields through a view, which has the stored and the user-set FK target of each
  Field in columns of their own: in a worktree other than the default one, and in the default one while it has copies,
  unless the thread reads the stored rows or the rows of copies."
  []
  (let [scope *scope*]
    (boolean (and (= :worktree (:type scope))
                  (not (:copy-rows? scope))
                  (or (not= default-worktree-id (:worktree-id scope))
                      (and (not (:stored-rows? scope)) (worktree-copies?)))))))

(defn- lazy-substitutions
  "The substitutions of the Table and Field tables, each a delay of what `substitution` returns for the table and
  whether the worktree of this thread has copies, which the sandbox forces only when a query reads that table, so that
  a query that reads neither reads no fact. With `stored-rows?` the fact is never read and counts as false."
  [substitution stored-rows?]
  (into {}
        (map (fn [table]
               [table (delay (substitution table (and (not stored-rows?) (worktree-copies?))))]))
        [:metabase_table :metabase_field]))

(mu/defn- row-filters :- [:map-of :keyword ::funnysql.schema/sandbox.row-filter]
  "A filter on `worktree_id` keeping the rows of the worktree with `worktree-id` for each of `tables`."
  [tables      :- [:sequential :keyword]
   worktree-id :- pos-int?]
  (into {} (map (fn [table] [table {:column :worktree_id :value worktree-id}])) tables))

(mu/defn- copy-row-filters :- [:map-of :keyword ::funnysql.schema/sandbox.row-filter]
  "A filter on the Table and Field tables that keeps the rows of the copies of the worktree with `worktree-id`, or with
  nil the rows that are no part of a copy."
  [worktree-id :- [:maybe pos-int?]]
  {:metabase_table {:column :remapping_worktree_id :value worktree-id}
   :metabase_field {:column :remapping_worktree_id :value worktree-id}})

(mu/defn- main-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of the default worktree, and of the Table and Field tables to the rows
  that are no part of a copy. While the default worktree has copies, it reads Tables and Fields through the views that
  show them in the place of their targets, unless `stored-rows?`."
  [stored-rows? :- [:maybe :boolean]]
  {:row-filters         (merge (row-filters (into (vec @worktree-tables) (vals copies-views)) default-worktree-id)
                               (copy-row-filters nil))
   :table-substitutions (lazy-substitutions (fn [table copies?]
                                              (when copies?
                                                (copies-views table)))
                                            stored-rows?)})

(mu/defn- worktree-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of the worktree with `worktree-id`, reading Tables and Fields through the
  views that overlay them with its user settings: those show the copies of the worktree in the place of their targets
  while it has copies, unless `stored-rows?`, and else the rows that are no part of a copy. It writes only the rows
  that are no part of a copy."
  [worktree-id  :- pos-int?
   stored-rows? :- [:maybe :boolean]]
  {:table-substitutions (lazy-substitutions (fn [table copies?]
                                              ((if copies? copies-views overlay-views) table))
                                            stored-rows?)
   :row-filters         (merge (row-filters (into (vec @worktree-tables) (views)) worktree-id)
                               ;; for the writes, which no view stands in for
                               (copy-row-filters nil))})

(mu/defn- copy-rows-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of the worktree with `worktree-id` and, of the Table and Field tables, to
  the rows of its copies, as they are stored."
  [worktree-id :- pos-int?]
  {:row-filters (merge (row-filters (vec @worktree-tables) worktree-id)
                       (copy-row-filters worktree-id))})

(mu/defn sandbox-worktree-query :- ::funnysql.schema/query
  "`query` kept to the rows of the worktree this thread works in, or as it is across every worktree, which outside
  production still goes through the sandbox with no options so every query keeps to its restrictions. In one worktree
  it asks whether that worktree has copies ([[worktree-copies?]]) only when `query` reads a Table or a Field. A
  locking read (`:for`) reads the stored Table and Field rows, as in [[with-stored-rows]]: it locks the rows that a
  write changes, and an app DB cannot lock a row through the view that shows a copy in the place of its target."
  [query :- ::funnysql.schema/query]
  (let [worktree-id  (when @worktree-tables (worktree-id))
        stored-rows? (or (:stored-rows? *scope*) (contains? query :for))]
    (cond
      (nil? worktree-id)                  (if config/is-prod? query (funnysql/sandbox-query (mdb.connection/db-type) query {}))
      (:copy-rows? *scope*)               (funnysql/sandbox-query (mdb.connection/db-type) query
                                                                  (copy-rows-options worktree-id))
      (= default-worktree-id worktree-id) (funnysql/sandbox-query (mdb.connection/db-type) query
                                                                  (main-options stored-rows?))
      :else                               (funnysql/sandbox-query (mdb.connection/db-type) query
                                                                  (worktree-options worktree-id stored-rows?)))))
