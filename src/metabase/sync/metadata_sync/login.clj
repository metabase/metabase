(ns metabase.sync.metadata-sync.login
  "The values of a receiver's Database that depend on its warehouse login, the database user of its connection: the
  default schema, and whether each Table is writable. A sender does not send them, since its login can differ. The
  receiver's own sync might never run, or not have run yet, so the receiver reads them itself at the end of a copy,
  with one small warehouse query each, never one per Table."
  (:require
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.merge :as merge]
   [metabase.sync.sync-metadata.default-schema :as sync-default-schema]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(defn- writable-keys
  "The `[schema name]` keys of the Tables that the login of `database` can write, with insert, update and delete; or
  nil when its driver cannot list the privileges of every Table in one query, or the query lists none. It reads them
  when sync does: when the driver supports `:table-privileges` or `:metadata/table-writable-check`."
  [database]
  (let [driver (driver.u/database->driver database)]
    (when (or (driver.u/supports? driver :table-privileges database)
              (driver.u/supports? driver :metadata/table-writable-check database))
      (when-let [rows (seq (remove :role (driver/current-user-table-privileges driver database)))]
        (into #{}
              (comp (filter (every-pred :insert :update :delete))
                    (map (juxt :schema :table)))
              rows)))))

(defn- write-writable!
  "Set `is_writable` of each Table of the Database with `database-id` from `writable`, the keys of the writable ones.
  A transform's output Table keeps its value, as in sync: it is never made writable."
  [database-id writable]
  (let [changes (for [{:keys [id schema] table-name :name stored :is_writable authority :data_authority}
                      (sync.db/table-writability database-id)
                      :let  [writable? (contains? writable [schema table-name])]
                      :when (and (not= "computed" authority) (not= writable? stored))]
                  {:id id :is_writable writable?})]
    (when (seq changes)
      (merge/update-tables-keeping-tokens! (vec changes)))))

(mu/defn read-values!
  "Read the default schema of the Database with `database-id`, and whether each of its Tables is writable, from the
  warehouse with its own login, and store them. A value that cannot be read is logged and left as it is: the copy
  does not depend on it."
  [database-id :- ::lib.schema.id/database]
  (let [database (driver.u/lib-database database-id)]
    (try
      (sync-default-schema/sync-default-schema! database)
      (catch Exception e
        (log/warnf e "Could not read the default schema of Database %d" database-id)))
    (try
      (some->> (writable-keys database) (write-writable! database-id))
      (catch Exception e
        (log/warnf e "Could not read which Tables of Database %d are writable" database-id)))))
