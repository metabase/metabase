(ns metabase.app-db.db
  "Application database queries for the app-db module's encryption and setting storage. Every function here is a direct
  Toucan 2 call with no additional logic, so no other namespace in the module runs a query itself -- except the custom
  migrations, which keep their own, frozen at the version they shipped in. Every write is a plain `t2/query` rather
  than a Toucan DML statement: the cloud-migration guard on Toucan DML reads `read-only-mode` through the Setting model
  first, and while rows are being re-encrypted a setting row can be plaintext under a key, or ciphertext under a key
  not yet in effect, which that model's strict read rejects."
  (:require
   [metabase.app-db.connection :as mdb.connection]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (java.sql Blob)))

(set! *warn-on-reflection* true)

(mu/defn current-timestamp-string
  "The application DB's own current timestamp, as a string, for app DB type `db-type`."
  ^String [db-type :- [:enum :h2 :mysql :postgres]]
  ;; for MySQL, cast(current_timestamp AS char); for H2 & Postgres, cast(current_timestamp AS text)
  (let [cast-form (h2x/cast (if (= db-type :mysql) :char :text) (h2x/current-datetime-honeysql-form db-type))]
    (:timestamp (t2/query-one {:select [[cast-form :timestamp]]}))))

;;; ------------------------------------------------ Liquibase ------------------------------------------------

(mu/defn changelog-by-id
  "The Liquibase changelog row with `changelog-id` in the app DB of type `db-type`, or nil."
  [db-type      :- [:enum :h2 :mysql :postgres]
   changelog-id :- :string]
  (let [table-name (case db-type
                     (:postgres :h2) "databasechangelog"
                     :mysql          "DATABASECHANGELOG")]
    (t2/query-one [(format "select * from %s where id = ?" table-name) changelog-id])))

;;; ------------------------------------------------ Settings ------------------------------------------------

(def ^:private unmigrated-settings-where
  [:and [:= :value_with_aad nil] [:not= :value nil] [:not= :value ""]])

(mu/defn setting-value
  "The legacy `value` of the setting row with `setting-key`, or nil."
  [setting-key :- :string]
  (t2/select-one-fn :value :setting :key setting-key))

(mu/defn settings
  "Every setting row, raw."
  []
  (t2/select :setting))

(mu/defn reducible-setting-values-with-aad
  "A reducible of the key and `value_with_aad` of every setting row that has one."
  []
  (t2/reducible-select [:setting :key :value_with_aad] {:where [:!= :value_with_aad nil]}))

(mu/defn unmigrated-settings?
  "Whether any setting row has a non-blank `value` but no `value_with_aad`."
  []
  (t2/exists? :setting {:where unmigrated-settings-where}))

(mu/defn unmigrated-settings
  "Every setting row with a non-blank `value` but no `value_with_aad`, locked for update."
  []
  (t2/select :setting {:where unmigrated-settings-where, :for :update}))

(mu/defn insert-setting!
  "Insert a setting row for `setting-key` holding `value` and `value-with-aad`, returning the number inserted (as a
  one-element sequence -- `t2/query` on an INSERT, unlike `t2/insert!`, does not unwrap it)."
  [setting-key    :- :string
   value          :- [:maybe :string]
   value-with-aad :- [:maybe :string]]
  (t2/query {:insert-into :setting
             :values      [{:key setting-key, :value value, :value_with_aad value-with-aad}]}))

(mu/defn update-setting-values!
  "Set the columns in `changes` -- `:value` and/or `:value_with_aad`, nil writing NULL -- of the setting row with
  `setting-key`, returning the number updated (as a one-element sequence -- `t2/query` on an UPDATE, unlike
  `t2/update!`, does not unwrap it)."
  [setting-key :- :string
   changes     :- [:map {:closed true}
                   [:value          {:optional true} [:maybe :string]]
                   [:value_with_aad {:optional true} [:maybe :string]]]]
  (t2/query {:update :setting
             :set    (select-keys changes [:value :value_with_aad])
             :where  [:= :key setting-key]}))

(mu/defn delete-setting!
  "Delete the setting row with `setting-key`, returning the number deleted (as a one-element sequence -- `t2/query`
  on a DELETE, unlike `t2/delete!`, does not unwrap it)."
  [setting-key :- :string]
  (t2/query {:delete-from :setting, :where [:= :key setting-key]}))

(mu/defn reducible-column-values
  "A reducible of the id and `column` value of every row of `table`."
  [table  :- :keyword
   column :- :keyword]
  (t2/reducible-select [table :id [column :value]]))

(mu/defn update-column-value!
  "Set `column` of the row of `table` with `id` to `value`, returning the number updated (as a one-element
  sequence -- `t2/query` on an UPDATE, unlike `t2/update!`, does not unwrap it)."
  [table  :- :keyword
   column :- :keyword
   id     :- ms/PositiveInt
   value  :- [:maybe [:or :string bytes?]]]
  (t2/query {:update table, :set {column value}, :where [:= :id id]}))

(mu/defn delete-query-cache!
  "Delete every cached query result, returning the number deleted (as a one-element sequence -- `t2/query` on a
  DELETE, unlike `t2/delete!`, does not unwrap it)."
  []
  (t2/query {:delete-from :query_cache}))

;;; ---------------------------------------------------- Quartz ------------------------------------------------------

(defn quartz-table
  "The Quartz table `table`, upper case on MySQL and lower case elsewhere, as Quartz's schema creates it."
  [table]
  (if (= :mysql (mdb.connection/db-type)) table (keyword (u/lower-case-en (name table)))))

(defn- blob-bytes
  "The bytes of `x`, a BLOB column value as the JDBC driver returns it: a byte array, a `java.sql.Blob`, or nil."
  ^bytes [x]
  (if (instance? Blob x)
    (let [^Blob blob x]
      (.getBytes blob 1 (int (.length blob))))
    x))

(defn- quartz-trigger-page
  "Up to `page-size` of the triggers [[reducible-quartz-trigger-job-data]] returns, in key order, after the trigger
  `after`, or from the first when `after` is nil."
  [sched-name page-size {after-name :trigger_name, after-group :trigger_group, :as after}]
  ;; The bytes are read inside the reduction, while the result set that holds a `Blob` is still open.
  (into []
        (map (fn [row]
               {:trigger_name  (:trigger_name row)
                :trigger_group (:trigger_group row)
                :trigger_state (:trigger_state row)
                :job_name      (:job_name row)
                :job_data      (blob-bytes (:job_data row))}))
        (t2/reducible-query {:select   [:trigger_name :trigger_group :trigger_state :job_name :job_data]
                             :from     [(quartz-table :QRTZ_TRIGGERS)]
                             :where    [:and
                                        [:= :sched_name sched-name]
                                        [:in :trigger_state ["ERROR" "WAITING" "BLOCKED"]]
                                        ;; `(trigger_name, trigger_group) > (after-name, after-group)`, spelled out:
                                        ;; MySQL cannot seek on a row-value comparison over trailing key columns
                                        (when after [:>= :trigger_name after-name])
                                        (when after
                                          [:or [:> :trigger_name after-name] [:> :trigger_group after-group]])]
                             :order-by [[:trigger_name :asc] [:trigger_group :asc]]
                             :limit    page-size})))

(mu/defn reducible-quartz-trigger-job-data
  "A reducible of the `ERROR`, `WAITING` and `BLOCKED` triggers of Quartz scheduler `sched-name`, in every group, each
  a map of `:trigger_name`, `:trigger_group`, `:trigger_state`, `:job_name` and `:job_data`, the stored job data as a
  byte array or nil.
  It reads the triggers `page-size` at a time, 500 by default, ordered by name and group, so it holds at most that many
  triggers' job data at once on every app DB."
  ([sched-name :- :string]
   (reducible-quartz-trigger-job-data sched-name 500))
  ([sched-name :- :string
    page-size  :- pos-int?]
   ;; Paged by key rather than streamed: MySQL's driver ignores the fetch size unless `useCursorFetch` is set, and
   ;; would read every trigger's job data, queued message payloads included, before the first row.
   ;; The pages follow the primary key, `(sched_name, trigger_name, trigger_group)`, so each query seeks into it rather
   ;; than sorting what is left, and no trigger is skipped or read twice. The last page costs one more query, which
   ;; finds nothing.
   (eduction cat (iteration #(quartz-trigger-page sched-name page-size %)
                            :somef seq
                            :kf    peek))))

(mu/defn set-quartz-trigger-error-state! :- [:maybe [:map [:job-name :string] [:error (ms/InstanceOfClass Throwable)]]]
  "Move a waiting or blocked trigger to `ERROR` when `job-data-error` returns an error for its current job data.
  Call `job-data-error` with the stored bytes while holding the row lock.
  Return the job name and error if quarantined, or nil if the trigger was left alone."
  [sched-name     :- :string
   trigger-name   :- :string
   trigger-group  :- :string
   job-data-error :- fn?]
  (let [table (quartz-table :QRTZ_TRIGGERS)
        where [:and
               [:= :sched_name sched-name]
               [:= :trigger_name trigger-name]
               [:= :trigger_group trigger-group]
               [:in :trigger_state ["WAITING" "BLOCKED"]]]]
    (t2/with-transaction [conn]
      ;; Quartz can replace a trigger under the same key after the startup scan.
      ;; Read the BLOB while the result set is open and keep the lock through the update.
      (when-let [{:keys [job-name job-data]}
                 (reduce (fn [_ row]
                           (reduced {:job-name (:job_name row)
                                     :job-data (blob-bytes (:job_data row))}))
                         nil
                         (t2/reducible-query conn {:select [:job_name :job_data]
                                                   :from   [table]
                                                   :where  where
                                                   :for    :update}))]
        (when-let [error (job-data-error job-data)]
          (t2/query conn {:update table, :set {:trigger_state "ERROR"}, :where where})
          {:job-name job-name, :error error})))))
