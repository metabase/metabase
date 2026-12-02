(ns metabase-enterprise.advanced-config.file.databases
  (:require
   [clojure.set :as set]
   [clojure.spec.alpha :as s]
   [medley.core :as m]
   [metabase-enterprise.advanced-config.db :as advanced-config.db]
   [metabase-enterprise.advanced-config.file.interface :as advanced-config.file.i]
   [metabase-enterprise.advanced-config.settings :as advanced-config.settings]
   [metabase.driver.connection.operator-supplied :as driver.operator-supplied]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.sample-data.core :as sample-data]
   [metabase.sync.core :as sync]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouses.models.database :as database]
   [metabase.warehouses.schema :as warehouses.schema]))

(s/def :metabase-enterprise.advanced-config.file.databases.config-file-spec/name
  string?)

(s/def :metabase-enterprise.advanced-config.file.databases.config-file-spec/engine
  string?)

(s/def :metabase-enterprise.advanced-config.file.databases.config-file-spec/details
  map?)

(s/def :metabase-enterprise.advanced-config.file.databases.config-file-spec/is_stub
  boolean?)

(s/def :metabase-enterprise.advanced-config.file.databases.config-file-spec/is_sample
  boolean?)

(defn- valid-regex-patterns? [patterns]
  (every? (fn [pattern]
            (try
              (boolean (re-pattern pattern))
              (catch Exception e (log/error (ex-message e)) false)))
          patterns))

(s/def :metabase-enterprise.advanced-config.file.databases.config-file-spec/settings
  (s/and
   map?
   (fn cruft-patterns-are-valid? [settings]
     (->> [(:auto-cruft-tables settings
                               ;; we access auto.cruft.* with _'s here. Because we may expect to see underscores from
                               ;; the yaml file, this is validated first then normalized into kebab-case after
                               ;; validation in [[normalize-settings]].
                               (:auto_cruft_tables settings))
           (:auto-cruft-columns settings
                                (:auto_cruft_columns settings))]
          (remove nil?)
          (every? valid-regex-patterns?)))
   ;; A schema name is a string; a number or boolean from YAML is not one.
   (fn workspace-schema-is-a-string? [settings]
     ((some-fn nil? string?) (:database-workspace-schema settings)))))

(s/def ::config-file-spec
  (s/keys :req-un [:metabase-enterprise.advanced-config.file.databases.config-file-spec/engine
                   :metabase-enterprise.advanced-config.file.databases.config-file-spec/name
                   :metabase-enterprise.advanced-config.file.databases.config-file-spec/details]
          :opt-un [:metabase-enterprise.advanced-config.file.databases.config-file-spec/settings
                   :metabase-enterprise.advanced-config.file.databases.config-file-spec/is_stub
                   :metabase-enterprise.advanced-config.file.databases.config-file-spec/is_sample]))

(defmethod advanced-config.file.i/section-spec :databases
  [_section]
  (s/spec (s/* ::config-file-spec)))

(defn- normalize-settings [db]
  (m/update-existing db :settings set/rename-keys
                     {:auto_cruft_tables :auto-cruft-tables
                      :auto_cruft_columns :auto-cruft-columns}))

(defn- strip-attached-dwh-update-ks
  "When using the MB Cloud attached DWH, we don't want all config keys to be set on every restart
  because the customer might have changed some of them meanwhile."
  [database]
  (dissoc database :uploads_enabled :uploads_schema_name :uploads_table_prefix))

(defn- init-sample-database!
  "Handle an `:is_sample true` config entry. Validates that the entry refers to
   the canonical Sample Database (name + engine), then recreates it from the
   bundled fixture if one is not already present. The entry's `:details` are
   ignored — the sample DB always uses its bundled H2 file."
  [database]
  (when (or (not= (:name database) sample-data/sample-database-name)
            (not= (:engine database) "h2"))
    (throw (ex-info (format "Invalid is_sample entry: name must be %s and engine must be \"h2\"; got name %s, engine %s"
                            (pr-str sample-data/sample-database-name)
                            (pr-str (:name database))
                            (pr-str (:engine database)))
                    {:status-code 400
                     :name        (:name database)
                     :engine      (:engine database)})))
  (if (advanced-config.db/sample-database-exists?)
    (log/info "Sample Database already present; ignoring is_sample config entry")
    (do
      (log/info (u/format-color :green "Recreating Sample Database from is_sample config entry"))
      (sample-data/extract-and-sync-sample-database!))))

(defn- sync-if-configured!
  "Kick off a sync of `database` when syncing databases from the config file is enabled."
  [database]
  (if (advanced-config.settings/config-from-file-sync-databases)
    (quick-task/submit-task! (fn [] (sync/sync-database! (u/the-id database))))
    (log/info "Sync on database creation when initializing from file is disabled. Skipping sync.")))

(defn- mark-operator-supplied!
  "Let a connection pool later built from exactly the details now saved for `database-id` skip the driver's disallowed
  connection parameters, as this load did. The details are read back rather than taken from the entry, since saving
  can change them, and a pool is built from what was saved."
  [database-id]
  (driver.operator-supplied/mark-operator-supplied-database!
   database-id (:details (advanced-config.db/database database-id))))

(defn- init-database-from-config-file!
  "Create or update the Database described by the config-file entry `database`."
  [database]
  (let [database (lib/normalize ::warehouses.schema/database.create database)]
    ;; assert that we are able to connect to this Database. Otherwise, throw an Exception.
    ;; Stubs are placeholders with no usable details, so we skip the connection test.
    (when-not (:is_stub database)
      (driver.u/with-database-network-policy database
        (driver.u/can-connect-with-details? (keyword (:engine database)) (:details database) :throw-exceptions)))
    (let [existing (advanced-config.db/database-by-name (:name database))]
      (cond
        (and existing (:is_stub database))
        ;; A stub entry only creates a missing database; it never overwrites an existing one with `:details {}`.
        (log/info (u/format-color :yellow "Database with ID %s already exists; ignoring stub entry" (:id existing)))

        existing
        (let [previous      (advanced-config.db/database (:id existing))
              stored-schema (get-in previous [:settings :database-workspace-schema])]
          (log/info (u/format-color :blue "Updating Database %s with ID %s" (:engine database) (:id existing)))
          (database/update-databases! [(assoc (cond-> (normalize-settings database)
                                                ;; The entry's `settings` replace the stored map. Keep the stored
                                                ;; `database-workspace-schema` when the entry does not name the key:
                                                ;; dropping it deletes the database's remap rows below.
                                                (and (some? stored-schema)
                                                     (:settings database)
                                                     (not (contains? (:settings database) :database-workspace-schema)))
                                                (assoc-in [:settings :database-workspace-schema] stored-schema)
                                                (:is_attached_dwh database) strip-attached-dwh-update-ks
                                                (:is_stub existing)         (assoc :is_stub             false
                                                                                   :initial_sync_status "incomplete")) :id (:id existing))])
          (mark-operator-supplied! (:id existing))
          (when (:is_stub existing)
            (sync-if-configured! (advanced-config.db/database (:id existing)))))

        :else
        (let [db (first (database/create-databases! [(cond-> (normalize-settings database)
                                                       (:is_stub database) (assoc :initial_sync_status "complete"))]))]
          (log/info (u/format-color :green "Created new %s Database" (:engine database)))
          ;; before the sync below, which builds a connection pool from these details on another thread
          (mark-operator-supplied! (:id db))
          (if (:is_stub database)
            (log/info "Created stub database; skipping sync.")
            (sync-if-configured! db)))))))

(defn- init-from-config-file!
  [database]
  (cond
    (contains? database :delete)
    ;; Databases can be managed as a service by us.  When the service is canceled, we need to delete any information
    ;; Metabase has about them, including any stored credentials.  This is a config file flag instead of a CLI command,
    ;; so we can ensure the database stays deleted even after restoring backups.
    (let [magic-request (format "DELETE_WITH_DEPENDENTS:%s" (:name database))]
      (log/info (u/format-color :blue "Deleting databases via the config file is an internal feature subject to breaking changes."))
      (when (not= magic-request (:delete database))
        (throw (ex-info (format "To delete database %s set `delete` to %s" (pr-str (:name database)) (pr-str magic-request))
                        {:database-name (:name database)})))
      (when-let [{existing-database-id :id} (advanced-config.db/database-by-name (:name database))]
        (log/info (u/format-color :blue "Deleting Database with ID %s" existing-database-id))
        (database/delete-databases! [existing-database-id])
        (driver.operator-supplied/unmark-operator-supplied-databases! [existing-database-id])))

    (:is_sample database)
    (init-sample-database! database)

    :else
    (init-database-from-config-file! database)))

(defmethod advanced-config.file.i/initialize-section! :databases
  [_section-name databases]
  ;; A config file is written by whoever runs Metabase (see [[metabase-enterprise.advanced-config.file/initialize!]]),
  ;; so the connection details in it may set parameters a driver refuses from users.
  (driver.operator-supplied/with-operator-supplied-details
    (doseq [database databases]
      (init-from-config-file! database))))
