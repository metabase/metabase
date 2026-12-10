(ns metabase-enterprise.metabot.doctor.tools.question
  "The doctor tool that reads one saved question: `question_status`.

  Its output holds the name, the kind and the database of the question, the state in Metabase of the source table of
  the question, and the newest runs of the question with the error of each failed run. Metabase stores that error
  text as the database wrote it, so it can hold table names, column names and values from the query.
  [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.metabot.tools.core :as tools]
   [metabase.queries.core :as queries]
   [metabase.task-history.core :as task-history]
   [metabase.warehouse-schema.core :as warehouse-schema]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [metabase.warehouses.core :as warehouses]))

(set! *warn-on-reflection* true)

(def ^:private recent-run-count
  "How many of the newest runs of a question `question_status` shows."
  10)

(defn- question
  "The saved question, model or metric with `id`. A missing one is the declared `not-found` tool error."
  [id]
  (tools/with-entity {:kind :question :id id}
    (api/check-404 (queries/card-summary id))))

(defn- question-line [{:keys [type query_type archived] :as card}]
  (str "Question: " (doctor.common/label card)
       ", " (case type :model "a model" :metric "a metric" "a saved question")
       (case query_type :native ", written in SQL" :query ", built in the query builder" "")
       (when archived ", in the trash")))

(defn- table-line
  "The state in Metabase of the source table of `card`. Only a question that is built in the query builder records a
  table, and it is the source table of the first stage only: a joined table is not in `table_id`. A SQL question names
  its tables in its SQL. A sync runs in the default worktree, and a remote sync worktree that has its own copy of the
  table reads that copy, so the line names both."
  [{:keys [table_id query_type]}]
  (let [table (when table_id
                (mdb/with-default-worktree-scope
                  (warehouse-schema/table table_id)))]
    (cond
      table
      (str "Source table: " (some-> (:schema table) (str ".")) (doctor.common/label table)
           (if (:active table)
             ", active in Metabase: the newest sync found it in the database."
             ", not active in Metabase: the newest sync did not find it in the database.")
           (when (:copy_id (first (table-workspace-copy/tables-with-copy-ids [table_id])))
             " This worktree reads its own copy of the table, which a transform run in it wrote.")
           " A join can read other tables. Read the question with read_resource to see them.")

      (= :native query_type)
      "Source table: not recorded for a SQL question. Read its SQL with read_resource."

      :else
      "Source table: not recorded.")))

(defn- newest-sync-line [database-id]
  ;; Only the end of the newest successful sync is used, so the window for failed tasks starts now.
  (let [summary (get (task-history/sync-summaries-for-databases [database-id] "sync" (t/offset-date-time))
                     database-id)]
    (str "Newest successful sync of the database ended: "
         (doctor.common/format-time (:last_sync_ended_at summary)))))

(defn- other-database-kind
  "How the run came to run on a database other than `question-database-id`, the database of the question: `:routed` when
  database routing sent it to a destination database, else `:other`, for example when the question moved to another
  database after the run. Nil when it ran on the database of the question."
  [question-database-id {:keys [database_id is_db_routed]}]
  (when (and database_id (not= database_id question-database-id))
    (if is_db_routed :routed :other)))

(defn- run-line [question-database-id {:keys [started_at context database_id error] :as run}]
  (str "- " (doctor.common/format-time started_at)
       (when context (str ", context " (name context)))
       (case (other-database-kind question-database-id run)
         :routed (str ", routed to database id " database_id)
         :other  (str ", on database id " database_id)
         nil     nil)
       (if error
         (str ": failed: " (doctor.common/error-text error))
         ": succeeded")))

(defn- other-database-notes
  "What the databases of `runs` mean, for the runs that did not run on `question-database-id`."
  [question-database-id runs]
  (let [kinds (into #{} (keep (partial other-database-kind question-database-id)) runs)]
    (cond-> []
      (:routed kinds) (conj "A run \"routed to database id\" ran on a destination database of database routing.")
      (:other kinds)  (conj (str "A run \"on database id\" ran on a database that is not the question's database now, "
                                 "for example because the question was moved to another database after that run."))
      (seq kinds)     (conj (str "The sync above is the sync of the question's database. Call database_status with the "
                                 "id of the other database for its connection and sync.")))))

(defn- question-status
  "The question with `id`, the state of its table in Metabase and its newest runs, as text for the model."
  [id]
  (let [{:keys [database_id] :as card} (question id)
        runs                           (queries/card-newest-runs id recent-run-count)]
    (str/join
     "\n"
     (concat
      [(question-line card)
       (str "Database: " (doctor.common/label (warehouses/get-database database_id
                                                                       {:include-destination-databases? true})))
       (table-line card)
       (newest-sync-line database_id)
       (str "Newest runs of this question, newest first (up to " recent-run-count "):")]
      (or (seq (map (partial run-line database_id) runs)) ["- none stored"])
      [(str "Newest successful run started: "
            (if-let [started-at (queries/card-newest-success-started-at id)]
              (doctor.common/format-time started-at)
              "none stored"))]
      (other-database-notes database_id runs)
      [(str "The runs are those of this saved question, from its page, dashboards and subscriptions, for as long as "
            "the instance keeps query history. An edited, unsaved version of the question writes no run here.")
       (str "A table stays active in Metabase until a sync does not find it. A table that was renamed or dropped "
            "after the newest sync is still active. A sync marks a table not active when the table was renamed or "
            "dropped, when the schema filter leaves it out, or when the database user of Metabase can no longer see "
            "it.")]))))

(defrecord QuestionStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "question_status"
     :description (str "Read one saved question, model or metric: its database, its source table and whether "
                       "that table is active in Metabase, when the database last synced, and its newest runs with "
                       "the error of each failed run. Call this when a question fails or shows wrong data, before "
                       "you ask the admin for its error. Use search to find the question's id from its name.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}
                   [:question_id [:int {:min         1
                                        :description "The id of the question. Use search to find it."}]]]})
  (handle [_ {:keys [question_id]} _ctx]
    (doctor.common/tool-output (question-status question_id))))

(def question-status-tool
  "The `question_status` tool."
  (->QuestionStatusTool))
