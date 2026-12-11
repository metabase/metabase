(ns metabase-enterprise.workspaces.output-schemas
  "The schemas that workspaces write to. Two workspaces with one schema of a Database would replace each other's copies
  and read each other's rows, so each workspace takes a schema of its own: the instance's, which the default worktree
  uses while `workspaces-enabled` is on, from the Database's `database-workspace-schema`, and that of each other remote
  sync worktree from its `:model/WorkspaceInstanceDatabase` rows. The instance's schemas stay stored while its
  workspace is off, and then belong to nobody."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as app-db]
   [metabase.driver :as driver]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn normalize-schema
  "`schema` trimmed, or nil when it is blank or not a string, as an edit of the app DB can store it."
  [schema]
  (when (string? schema)
    (not-empty (str/trim schema))))

(defn database-workspace-schema
  "The trimmed, non-blank `database-workspace-schema` database-local setting of `database`, or nil."
  [database]
  (normalize-schema (get-in database [:settings :database-workspace-schema])))

;;; ----------------------------------------------------- Locks ------------------------------------------------------

;; Two kinds of lock. One for the instance is held to take an output schema, so that no two workspaces take the same
;; one. One for each worktree is held to write its workspace, and to record in the app DB what one of its runs wrote
;; there. A thread that needs both takes the worktree's first.

(defn- worktree-lock
  "The name of the lock of the remote sync worktree this thread works in."
  []
  (keyword "metabase-enterprise.workspaces.output-schemas" (str "worktree-" (app-db/worktree-id))))

(defn- do-with-locks [opts thunk]
  (cluster-lock/with-cluster-lock opts
    ;; on H2 the lock opens no transaction
    (t2/with-transaction [_conn]
      (thunk))))

(defn do-with-output-schemas-lock
  "Call `thunk`, which gives the instance's workspace an output schema or turns that workspace on, in an app-DB
  transaction and return its value, while no other thread or node takes an output schema."
  [thunk]
  (do-with-locks {:lock ::output-schemas} thunk))

(defn do-with-worktree-workspace-lock
  "Call `thunk`, which takes output schemas for the workspace of the remote sync worktree this thread works in, in an
  app-DB transaction and return its value, while no other thread or node takes an output schema or changes or records
  anything of that workspace."
  [thunk]
  (do-with-locks {:locks [(worktree-lock) ::output-schemas]} thunk))

(defn do-with-worktree-deletion-lock
  "Like [[do-with-worktree-workspace-lock]], for a `thunk` that takes no output schema."
  [thunk]
  (do-with-locks {:lock (worktree-lock)} thunk))

(def ^:private record-lock-options
  "How long a run waits to record in the app DB what it wrote: about ten minutes. Its rows are in the warehouse, so a
  run that gives up leaves them there, and the next incremental run appends them again. A pull holds the rows of the
  transforms that it changes until it ends, which takes minutes for a large one. MySQL stops a wait for such a row
  after a time of its own, and `:retry-transient?` starts that wait again."
  {:timeout-seconds  30
   :retry-config     {:max-retries 20, :delay-ms 500}
   :retry-transient? true})

(defn do-with-worktree-record-lock
  "Call `thunk` in an app-DB transaction and return its value, while no write of the workspace of the remote sync
  worktree this thread works in commits. For a run that records what it wrote: waits minutes for the lock and for the
  rows that `thunk` writes. Can call `thunk` again after its transaction rolled back, so `thunk` must write to the app
  DB only."
  [thunk]
  (do-with-locks (assoc record-lock-options :lock (worktree-lock)) thunk))

;;; ----------------------------------------------------- Checks -----------------------------------------------------

(defn- comparison-key
  "What [[check-output-schemas-free]] compares of an `[database-id schema]` pair. Some warehouses ignore case in the
  name of a schema, so it does too."
  [[database-id schema]]
  [database-id (u/lower-case-en schema)])

(defn- instance-output-schemas
  "The `[database-id schema]` pairs of those of `databases` that have a `database-workspace-schema`."
  [databases]
  (for [database databases
        :let     [schema (database-workspace-schema database)]
        :when    schema]
    [(:id database) schema]))

(defn check-output-schemas-free
  "Throw a 400 when another workspace writes to one of `outputs`, a sequence of `[database-id schema]` pairs that the
  workspace of the remote sync worktree this thread works in is to have. The other workspaces are those of the other
  worktrees, with the instance's while it is on as the default worktree's."
  [outputs]
  (when-let [database-ids (not-empty (into [] (comp (map first) (distinct)) outputs))]
    (let [taken (into #{}
                      (map comparison-key)
                      (concat (ws.db/output-schemas-of-other-worktrees database-ids)
                              (when (and (app-db/non-default-worktree?)
                                         (setting/get-value-of-type :boolean :workspaces-enabled))
                                (instance-output-schemas (vals (ws.db/database-id->database database-ids))))))]
      (when-let [[database-id schema] (some #(when (taken (comparison-key %)) %) outputs)]
        (throw (ex-info (tru "Another workspace already writes to schema {0} of database {1}." schema database-id)
                        {:status-code 400 :database_id database-id :schema schema}))))))

(defn check-instance-output-schemas-free
  "Throw a 400 when the workspace of a remote sync worktree writes to a schema that the instance's workspace, once on,
  would write to: a worktree can take a schema of the instance while the instance's workspace is off."
  []
  (app-db/with-default-worktree-scope
    (check-output-schemas-free (instance-output-schemas (ws.db/all-databases)))))

(defn- name-length-limit
  "The number of bytes that the warehouse of `engine` keeps of a name, or nil when that is not known."
  [engine]
  (let [driver (driver/the-initialized-driver engine)]
    (when (get-method driver/table-name-length-limit driver)
      (driver/table-name-length-limit driver))))

(defn check-output-schema-lengths
  "Throw a 400 when one of `outputs`, a sequence of `[database-id schema]` pairs, has a name of more bytes than its
  warehouse keeps. PostgreSQL cuts such a name, so two that differ only in what it cuts off name one schema."
  [outputs]
  (when (seq outputs)
    (let [id->database (ws.db/database-id->database (into [] (comp (map first) (distinct)) outputs))]
      (doseq [[database-id schema] outputs
              :let                 [limit (some-> (id->database database-id) :engine name-length-limit)]
              :when                (and limit (> (u/string-byte-count schema) limit))]
        (throw (ex-info (tru "The name of schema {0} is longer than the {1} bytes that database {2} keeps of a name."
                             (pr-str schema) limit database-id)
                        {:status-code 400 :database_id database-id :schema schema}))))))
