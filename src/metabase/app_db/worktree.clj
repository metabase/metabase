(ns metabase.app-db.worktree
  "The remote sync worktree a thread works in, whose id the app DB rows it inserts through a model carry in
  `worktree_id`."
  (:require
   [metabase.app-db.connection :as mdb.connection]
   [metabase.config.core :as config]
   [metabase.funnysql.core :as funnysql]
   [metabase.funnysql.schema :as funnysql.schema]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.models.resolution :as models.resolution]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline]))

(set! *warn-on-reflection* true)

(def default-worktree-id
  "The id of the default worktree, the row the migration creates and every worktree_id column defaults to."
  1)

(mr/def ::scope
  "The remote sync worktrees a thread works in: one worktree, the default one or another, or every worktree. With
  `:stored-rows?`, the thread reads the stored Table and Field rows, which describe the warehouse, and not the copy
  records of the default worktree; another worktree reads them under its own user settings."
  [:multi {:dispatch :type}
   [:worktree [:map {:closed true}
               [:type         [:= :worktree]]
               [:worktree-id  pos-int?]
               [:stored-rows? {:optional true} [:= true]]]]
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

(defmacro with-stored-rows-scope
  "Runs `body` in the default remote sync worktree, reading the stored Table and Field rows: what the warehouse has,
  without the worktree's copy records. For code that compares the stored rows with the warehouse, sends them to another
  Metabase, or reads a row in order to write it."
  [& body]
  `(do-with-worktree-scope (assoc default-worktree-scope :stored-rows? true) (^:once fn* [] ~@body)))

(defmacro with-stored-rows
  "Runs `body` in the worktrees this thread works in, reading the stored Table and Field rows, without the copy records
  of the default worktree."
  [& body]
  `(let [scope# *scope*]
     (do-with-worktree-scope (cond-> scope#
                               (= :worktree (:type scope#)) (assoc :stored-rows? true))
                             (^:once fn* [] ~@body))))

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

;;; ------------------------------------------- Worktrees with copy records ------------------------------------------

(def ^:private copy-worktrees
  "What this process knows about which worktrees have copy records of Tables, as a map of

  - `:read-ids`: a function that reads the ids of those worktrees, or nil until [[set-copy-worktrees-reader!]].
  - `:read-at`: the `System/nanoTime` of the last read, or nil before the first one.
  - `:seen-at`: the `System/nanoTime` of the last read or write that showed a record of each of those worktrees, by id.
  - `:pending`: the number of copy writes of each worktree, by id, whose transaction has not ended yet.
  - `:refreshing?`: whether a thread is reading the ids again."
  (system/mutable-component-handle ::copy-worktrees
                                   (constantly {:read-ids nil, :read-at nil, :seen-at {}, :pending {}})))

(def ^:private copy-worktrees-max-age-ns
  "How long one read of [[copy-worktrees]] is used outside a transaction: how long another node can miss the first
  record of a worktree. Inside a transaction the last read is used, however old."
  (* 60 1000 1000 1000))

(mu/defn set-copy-worktrees-reader! :- :nil
  "Make `read-ids`, a function that returns the ids of the worktrees that have copy records of Tables, the way to read
  them from the app DB. It runs in the scope of every worktree."
  [read-ids :- ifn?]
  (mc/swap! copy-worktrees assoc :read-ids read-ids)
  nil)

(defn- end-copy-write!
  "Forget one pending copy write of the worktree with `worktree-id`, and remember its record when it `committed?`."
  [worktree-id committed?]
  (mc/swap! copy-worktrees (fn [state]
                             (let [n (dec (get-in state [:pending worktree-id] 1))]
                               (cond-> (if (pos? n)
                                         (assoc-in state [:pending worktree-id] n)
                                         (update state :pending dissoc worktree-id))
                                 committed? (assoc-in [:seen-at worktree-id] (System/nanoTime)))))))

(mu/defn add-copy-worktree! :- :nil
  "Make this process read Tables and Fields with the copy records of the default worktree, when `worktree-id` is the
  default worktree; for another worktree nothing that is read changes. Whoever inserts the copy record of a Table
  calls this before the insert, in the transaction of the insert if there is one. The effect lasts from the call until
  that transaction ends, and after it commits."
  [worktree-id :- pos-int?]
  (if (mdb.connection/in-transaction?)
    (do
      (mc/swap! copy-worktrees update-in [:pending worktree-id] (fnil inc 0))
      ;; a refresh that runs before the commit cannot see the record, so the pending count, which no refresh prunes,
      ;; keeps the worktree until the transaction ends
      (mdb.connection/do-after-commit #(end-copy-write! worktree-id true))
      (mdb.connection/do-after-rollback #(end-copy-write! worktree-id false)))
    (mc/swap! copy-worktrees assoc-in [:seen-at worktree-id] (System/nanoTime)))
  nil)

(defn- expired?
  "Whether `nano-time` is nil or at least [[copy-worktrees-max-age-ns]] before `now`."
  [nano-time now]
  (or (nil? nano-time)
      (>= (- (long now) (long nano-time)) (long copy-worktrees-max-age-ns))))

(defn- claim-refresh!
  "Whether this thread is now the one that reads [[copy-worktrees]] again: true when the last answer is too old at `now`
  and no other thread is reading it."
  [now]
  (let [[before after] (mc/swap-vals! copy-worktrees (fn [{:keys [read-at refreshing?] :as state}]
                                                       (cond-> state
                                                         (and (not refreshing?) (expired? read-at now))
                                                         (assoc :refreshing? true))))]
    (boolean (and (:refreshing? after) (not (:refreshing? before))))))

(defn- refresh-copy-worktrees!
  "Read [[copy-worktrees]] again with `read-ids`, keeping the worktrees that [[add-copy-worktree!]] named recently."
  [read-ids]
  (let [now      (System/nanoTime)
        read-ids #(with-all-worktrees-scope (read-ids))
        ;; outside production, leave the read out of `t2/with-call-count`: it falls on whichever statement comes first
        ;; once the last answer is too old
        ids      (if config/is-prod?
                   (read-ids)
                   (binding [t2.pipeline/*call-count-thunk* nil]
                     (read-ids)))]
    (mc/swap! copy-worktrees (fn [{:keys [seen-at] :as state}]
                               (assoc state
                                      :read-at now
                                      :seen-at (into (into {} (remove (fn [[_id at]] (expired? at now))) seen-at)
                                                     (map (fn [id] [id now]))
                                                     ids))))))

(defn- app-db-set-up?
  "Whether the bound app DB is set up. Before that it can lack the tables and views of copy records."
  []
  (some? @(:status (mdb.connection/current-application-db))))

(defn- copies?
  "Whether the worktree with `worktree-id` has copy records of Tables, as far as this process knows. Nil while the app
  DB is not set up. True when it may have some: while this process has not asked the app DB yet, or while a copy write
  of the worktree has not ended. Asks the app DB when the last answer is too old, unless another thread is asking it or
  this thread is inside a transaction: a writer in the transaction has already told this process of its records with
  [[add-copy-worktree!]]."
  [worktree-id]
  (when (app-db-set-up?)
    (let [{:keys [read-ids read-at]} @copy-worktrees
          now                        (System/nanoTime)]
      (when (and read-ids
                 (expired? read-at now)
                 (not (mdb.connection/in-transaction?))
                 (claim-refresh! now))
        (try
          (refresh-copy-worktrees! read-ids)
          (finally
            (mc/swap! copy-worktrees assoc :refreshing? false)))))
    (let [{:keys [read-at seen-at pending]} @copy-worktrees]
      (or (nil? read-at)
          (contains? seen-at worktree-id)
          (contains? pending worktree-id)))))

(mu/defn default-worktree-copies? :- :boolean
  "Whether the default worktree may have copy records of Tables, so that its users read Tables and Fields through a
  view that the scope of every worktree does not read."
  []
  (boolean (copies? default-worktree-id)))

;;; ---------------------------------------------------- Sandbox -----------------------------------------------------

(def ^:private default-worktree-copy-views
  "The views a query in the default worktree reads in place of the Table and Field tables while that worktree has copy
  records, which they lay over the stored rows. They hold no `worktree_id`."
  {:metabase_table :v_workspace_table
   :metabase_field :v_workspace_field})

(def ^:private view-substitutions
  "The views a query in a worktree other than the default one reads in place of the Table and Field tables, which
  overlay them with the worktree's user settings."
  {:metabase_table :v_worktree_table
   :metabase_field :v_worktree_field})

(def ^:private worktree-copy-views
  "The views a query in a worktree other than the default one reads in place of the Table and Field tables while the
  default worktree has copy records, which such a worktree reads too, under its own user settings."
  {:metabase_table :v_worktree_workspace_table
   :metabase_field :v_worktree_workspace_field})

(mu/defn- row-filters :- [:map-of :keyword ::funnysql.schema/sandbox.row-filter]
  "A filter on `worktree_id` keeping the rows of the worktree with `worktree-id` for each of `tables`."
  [tables      :- [:sequential :keyword]
   worktree-id :- pos-int?]
  (into {} (map (fn [table] [table {:column :worktree_id :value worktree-id}])) tables))

(mu/defn- main-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of the default worktree, which reads the stored Table and Field rows, or
  the views with its copy records on top while it has any, unless `stored-rows?`."
  [stored-rows? :- [:maybe :boolean]]
  (cond-> {:row-filters (row-filters (vec @worktree-tables) default-worktree-id)}
    ;; with no copy record these views return the stored rows, at a higher cost
    (and (not stored-rows?) (default-worktree-copies?))
    (assoc :table-substitutions default-worktree-copy-views)))

(mu/defn- worktree-options :- ::funnysql.schema/sandbox.options
  "The options that keep a query to the rows of the worktree with `worktree-id`, reading Tables and Fields through the
  views that overlay them with its user settings, and with the copy records of the default worktree while it has any,
  unless `stored-rows?`."
  [worktree-id  :- pos-int?
   stored-rows? :- [:maybe :boolean]]
  (let [views (if (and (not stored-rows?) (default-worktree-copies?)) worktree-copy-views view-substitutions)]
    {:table-substitutions views
     :row-filters         (row-filters (into (vec @worktree-tables) (vals views)) worktree-id)}))

(mu/defn sandbox-worktree-query :- ::funnysql.schema/query
  "`query` kept to the rows of the worktree this thread works in, or as it is across every worktree, which outside
  production still goes through the sandbox with no options so every query keeps to its restrictions."
  [query :- ::funnysql.schema/query]
  (let [worktree-id  (when @worktree-tables (worktree-id))
        stored-rows? (:stored-rows? *scope*)]
    (cond
      (nil? worktree-id)                  (if config/is-prod? query (funnysql/sandbox-query (mdb.connection/db-type) query {}))
      (= default-worktree-id worktree-id) (funnysql/sandbox-query (mdb.connection/db-type) query
                                                                  (main-options stored-rows?))
      :else                               (funnysql/sandbox-query (mdb.connection/db-type) query
                                                                  (worktree-options worktree-id stored-rows?)))))
