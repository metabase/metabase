(ns metabase-enterprise.workspaces.worktree-test-util
  "Helpers for tests of remote sync worktrees that have a workspace of their own in an H2 warehouse, and of what a
  worktree may change in the app DB."
  (:require
   [clojure.java.jdbc :as jdbc]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.worktree :as mdb.worktree]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private write-clauses
  "The Honey SQL clauses that name the table a statement writes, by the kind of write."
  {:insert-into :insert, :merge-into :insert, :update :update, :delete-from :delete, :delete :delete, :truncate :delete})

(defn- worktree-tables
  "The app DB tables whose rows belong to a worktree."
  []
  (into #{}
        (comp (filter #(= "model" (namespace %))) (map t2/table-name))
        (descendants :hook/worktree-id)))

(defn- written-table
  "The table that `clause-value`, the value of a clause of [[write-clauses]], names, without an alias or columns."
  [clause-value]
  (if (sequential? clause-value)
    (recur (first clause-value))
    clause-value))

(defn- shared-write
  "The write that the Honey SQL `query` makes to a table shared by every worktree, or nil: `[kind table]`, an update
  with the set of its columns after them, an insert of only inactive Tables or Fields with `:inactive`, and an insert of
  only advanced FieldValues, which a reader finds by their hash key, with `:advanced`. It does not say whether that key
  names the worktree."
  [query scoped-table?]
  (when-let [[kind table] (some (fn [[clause kind]]
                                  (when-let [value (get query clause)]
                                    [kind (written-table value)]))
                                write-clauses)]
    (when-not (scoped-table? table)
      (cond
        (= :update kind)
        [kind table (set (keys (:set query)))]

        (and (= [:insert :metabase_fieldvalues] [kind table])
             (seq (:values query))
             (every? #(= "advanced" (some-> (:type %) name)) (:values query)))
        [kind table :advanced]

        (and (= :insert kind)
             (contains? #{:metabase_table :metabase_field} table)
             (seq (:values query))
             (every? #(false? (:active %)) (:values query)))
        [kind table :inactive]

        :else
        [kind table]))))

(def ^:private expected-shared-writes
  "The [[shared-write]]s that work in a worktree may make, each with its reason."
  {[:insert :metabase_cluster_lock]            "the name of a lock that the nodes take, which holds no data"
   [:insert :metabase_fieldvalues :advanced]   "only a reader with the same hash key gets them;
                                                `worktree-field-values-test` checks that the key names the copy"
   [:insert :metabase_field :inactive]         "a column that only a copy has: no other worktree lists it"
   [:insert :metabase_table :inactive]         "a table that only a copy has: no other worktree lists it"
   [:insert :query]                            "the text and the run time of a query, by the hash of the query"
   [:update :metabase_table #{:view_count}]    "counts the uses of a Table, not what the warehouse has"})

(defn do-with-unexpected-shared-writes
  "Call `f` with a function that returns the set of [[shared-write]]s made so far that [[expected-shared-writes]] does
  not list, in any worktree's scope, by threads that inherit this thread's bindings."
  [f]
  (let [writes        (atom #{})
        scoped-table? (worktree-tables)
        sandbox-query (mt/original-fn #'mdb.worktree/sandbox-worktree-query)]
    (mt/with-dynamic-fn-redefs [mdb.worktree/sandbox-worktree-query
                                (fn [query]
                                  (some->> (shared-write query scoped-table?) (swap! writes conj))
                                  (sandbox-query query))]
      (f #(into #{} (remove expected-shared-writes) @writes)))))

(defn exec!
  "Run the SQL `statements` in the H2 warehouse with connection `details`, each on a plain connection of its own, which
  may create the warehouse: the connections of the H2 driver refuse to."
  [details & statements]
  (doseq [statement statements]
    (jdbc/execute! {:classname "org.h2.Driver" :subprotocol "h2" :subname (:db details)}
                   [statement]
                   {:transaction? false})))

(defn do-with-warehouse!
  "Call `f` with a new Database of an in-memory H2 warehouse in which `statements` ran, and drop the warehouse after."
  [statements f]
  (let [details {:db (str "mem:wtws_" (u/generate-nano-id) ";DB_CLOSE_DELAY=-1")}]
    (apply exec! details statements)
    (try
      (mt/with-temp [:model/Database database {:engine :h2 :details details}]
        (try
          (f database)
          (finally
            (sql-jdbc.conn/invalidate-pool-for-db! (:id database)))))
      (finally
        (exec! details "SHUTDOWN")))))

(defn own-workspaces!
  "Give the worktree with `worktree-id` a workspace whose output schema in each of `databases` is `schema`."
  [worktree-id databases schema]
  (mdb/with-worktree-scope worktree-id
    (ws/set-worktree-workspace! (for [{:keys [id details]} databases]
                                  {:database_id id :schema schema :details details}))))

(defn own-workspace!
  "Give the worktree with `worktree-id` a workspace whose output schema in `database` is `schema`."
  [worktree-id database schema]
  (own-workspaces! worktree-id [database] schema))

(defn remap!
  "Remap `PUBLIC.<table-name>` to `<schema>.PUBLIC__<table-name>` in the worktree with `worktree-id`."
  [worktree-id database schema table-name]
  (mdb/with-worktree-scope worktree-id
    (ws.table-remapping/add-mapping! (:id database)
                                     {:db "" :schema "PUBLIC" :table table-name}
                                     {:db "" :schema schema :table (str "PUBLIC__" table-name)})))

(defn record-copy!
  "What a run in the worktree with `worktree-id` does after it wrote its copy of `PUBLIC.<table-name>`."
  [worktree-id database table-name]
  (mdb/with-worktree-scope worktree-id
    (sync/record-worktree-copy! (lib.metadata/database (lib-be/application-database-metadata-provider (:id database)))
                                {:schema "PUBLIC" :name table-name}
                                (fn [save-records!]
                                  (save-records!)
                                  true))))

(defn statement-count
  "The number of app-DB statements that `thunk` runs: the least of three calls, since a cache that expires by time, such
  as that of the driver of a Database, adds some to a call now and then."
  [thunk]
  (apply min (repeatedly 3 #(t2/with-call-count [call-count]
                              (thunk)
                              (call-count)))))
