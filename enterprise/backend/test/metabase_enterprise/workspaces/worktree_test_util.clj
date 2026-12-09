(ns metabase-enterprise.workspaces.worktree-test-util
  "Helpers for tests of what a remote sync worktree may change in the app DB."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.app-db.worktree :as mdb.worktree]
   [metabase.test :as mt]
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
  with the set of its columns after them, and an insert of only advanced FieldValues, which a reader finds by their hash
  key, with `:advanced`. It does not say whether that key names the worktree."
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

        :else
        [kind table]))))

(def ^:private expected-shared-writes
  "The [[shared-write]]s that work in a worktree may make, each with its reason."
  {[:insert :metabase_cluster_lock]            "the name of a lock that the nodes take, which holds no data"
   [:insert :metabase_fieldvalues :advanced]   "only a reader with the same hash key gets them;
                                                `worktree-field-values-test` checks that the key names the copy"
   [:insert :query]                            "the text and the run time of a query, by the hash of the query"
   [:update :metabase_table #{:view_count}]    "counts the uses of a Table, not what the warehouse has"})

(defn do-with-unexpected-shared-writes
  "Call `f` with a function that returns the set of [[shared-write]]s made so far that [[expected-shared-writes]] does
  not list, by threads that work in a worktree other than the default one and inherit this thread's bindings. A write
  that code makes in the default worktree's scope on purpose is not in it."
  [f]
  (let [writes        (atom #{})
        scoped-table? (worktree-tables)
        sandbox-query (mt/original-fn #'mdb.worktree/sandbox-worktree-query)]
    (mt/with-dynamic-fn-redefs [mdb.worktree/sandbox-worktree-query
                                (fn [query]
                                  (when (mdb/non-default-worktree?)
                                    (some->> (shared-write query scoped-table?) (swap! writes conj)))
                                  (sandbox-query query))]
      (f #(into #{} (remove expected-shared-writes) @writes)))))
