(ns metabase.warehouses.models.database
  (:require
   [clojure.data :as data]
   [medley.core :as m]
   [metabase.analytics-interface.core :as analytics]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
   [metabase.change-log.core :as change-log]
   [metabase.config.core :as config]
   [metabase.dependencies.core :as dependencies]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.impl :as driver.impl]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.search.core :as search]
   [metabase.secrets.core :as secret]
   [metabase.secrets.models.secret :as models.secret]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.sync.schedules :as sync.schedules]
   [metabase.sync.task.sync-databases-trigger :as sync-databases-trigger]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouses.app-db-copy :as warehouses.app-db-copy]
   [metabase.warehouses.db :as warehouses.db]
   [metabase.warehouses.provider-detection :as provider-detection]
   [metabase.warehouses.schema :as warehouses.schema]
   [metabase.warehouses.serialization :as warehouses.serialization]
   [metabase.warehouses.settings :as warehouses.settings]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline]
   [toucan2.realize :as t2.realize]
   [toucan2.tools.with-temp :as t2.with-temp]))

(set! *warn-on-reflection* true)

;;; -------------------------------------------------- Model setup ---------------------------------------------------

(methodical/defmethod t2/table-name :model/Database [_model] :metabase_database)

(methodical/defmethod t2.pipeline/results-transform [:toucan.result-type/instances :model/Database]
  [query-type model]
  (comp
   (next-method query-type model)
   ;; This is for safety - if a secret ever gets stored in details we don't want it to leak.
   ;; This will also help to secure properties that we set to secret in the future.
   (map secret/clean-secret-properties-from-database)))

(t2/deftransforms :model/Database
  {:details                        (mi/transform-encrypted-json "metabase_database.details")
   :write_data_details             (mi/transform-encrypted-json "metabase_database.write_data_details")
   :admin_details                  (mi/transform-encrypted-json "metabase_database.admin_details")
   :engine                         mi/transform-keyword
   :metadata_sync_schedule         mi/transform-cron-string
   :cache_field_values_schedule    mi/transform-cron-string
   :start_of_week                  mi/transform-keyword
   :settings                       (mi/transform-encrypted-json "metabase_database.settings")
   :dbms_version                   mi/transform-json})

(methodical/defmethod t2/model-for-automagic-hydration [:default :database] [_model _k] :model/Database)

(methodical/defmethod t2/model-for-automagic-hydration [:default :db]       [_model _k] :model/Database)

(doto :model/Database
  (derive :metabase/model)
  (derive :hook/timestamped?)
  ;; Deliberately **not** deriving from `:hook/entity-id` because we should not be randomizing the `entity_id`s on
  ;; databases, tables or fields. Since the sync process can create them in multiple instances, randomizing them would
  ;; cause duplication rather than good matching if the two instances are later linked by serdes.
  #_(derive :hook/entity-id))

(defn is-destination?
  "Is this database a destination database for some router database?"
  [db]
  (boolean (:router_database_id db)))

(declare ^:private set-new-databases-permissions!)

(methodical/defmethod t2.with-temp/do-with-temp* :before :model/Database
  [_model _explicit-attributes f]
  (fn [temp-object]
    ;; Grant All Users full perms so tests don't have to set permissions — but skip destination
    ;; databases, which must never carry data_permissions rows (they are reached only via routing).
    (set-new-databases-permissions! [temp-object])
    (when-not (is-destination? temp-object)
      (perms/set-database-permission! (perms/all-users-group) temp-object :perms/view-data :unrestricted)
      (perms/set-database-permission! (perms/all-users-group) temp-object :perms/create-queries :query-builder-and-native)
      (perms/set-database-permission! (perms/all-users-group) temp-object :perms/download-results :one-million-rows)
      (perms/set-database-permission! (perms/all-external-users-group) temp-object :perms/view-data :blocked)
      (perms/set-database-permission! (perms/all-external-users-group) temp-object :perms/create-queries :no)
      (perms/set-database-permission! (perms/all-external-users-group) temp-object :perms/download-results :no))
    (f temp-object)))

(defmethod mi/non-internal-filter-clause :model/Database
  [_model alias]
  (let [maybe-alias #(u/qualified-key alias %)]
    [:not [:or (maybe-alias :is_sample) (maybe-alias :is_audit)]]))

;;; ----------------------------------------------------- Hooks ------------------------------------------------------

(defn- infer-db-schedules
  "Infer database schedule settings based on its options."
  [{:keys [details is_full_sync is_on_demand cache_field_values_schedule metadata_sync_schedule] :as database}]
  (let [user-control-scheduling (boolean (:let-user-control-scheduling details))]
    (cond (not user-control-scheduling)
          (merge
           database
           (sync.schedules/schedule-map->cron-strings
            (sync.schedules/default-randomized-schedule)))

          (and user-control-scheduling is_full_sync (not is_on_demand))
          ;; "Regularly on a schedule"
          ;; -> sync both steps, schedule should be provided
          (do
            (assert (every? some? [cache_field_values_schedule metadata_sync_schedule]))
            database)

          (and user-control-scheduling (not is_full_sync))
          ;; schedules should only contains metadata_sync, but FE might sending both
          ;; so we just manually nullify it here
          (assoc database :cache_field_values_schedule nil)

          :else (throw (ex-info "Illegal options combination."
                                (select-keys database [:let-user-control-scheduling :is_full_sync :is_on_demand]))))))

(defn should-sync?
  "Should the Database with `database-id` be synced at all? Destination (router-child) databases are never synced.
  This is the gate for *explicit*, user-requested syncs (e.g. the Sync-now button), which run
  regardless of the `disable-auto-sync` setting. For automatically-triggered syncs use
  [[should-auto-sync?]]."
  [database-id]
  (nil? (warehouses.db/router-database-id database-id)))

(defn should-auto-sync?
  "Should this database be synced *automatically* — scheduled sync/analyze, the post-add initial
  sync, and Quartz trigger registration? False when the database isn't syncable at all, or when
  auto-sync is globally suppressed via the `disable-auto-sync` setting."
  [database-id]
  (and (should-sync? database-id)
       (not (warehouses.settings/disable-auto-sync))))

(defn- auto-syncable?
  "Whether `database`, a stored row, is synced automatically, as [[should-auto-sync?]] answers it from its id."
  [database]
  (and (not (is-destination? database))
       (not (warehouses.settings/disable-auto-sync))))

(defn- check-and-schedule-tasks-for-db!
  "(Re)schedule sync operation tasks for `database`. (Existing scheduled tasks will be deleted first.)"
  [database]
  (try
    (when (auto-syncable? database)
      (sync-databases-trigger/check-and-schedule-tasks-for-db! database))
    (catch Throwable e
      (log/errorf "Error scheduling tasks for DB: %s" (ex-message e)))))

;; TODO - something like NSNotificationCenter in Objective-C would be really really useful here so things that want to
;; implement behavior when an object is deleted can do it without having to put code here

(defn- unschedule-tasks!
  "Unschedule any currently pending sync operation tasks for `database`."
  [database]
  (try
    (sync-databases-trigger/unschedule-tasks-for-db! database)
    (catch Throwable e
      (log/errorf "Error unscheduling tasks for DB: %s" (ex-message e)))))

;; TODO -- consider whether this should live HERE or inside the `permissions` module.
(defn- set-new-databases-permissions!
  "Give the groups the default permissions of the new `databases` but routing destinations, in one insert."
  [databases]
  (when-let [databases (not-empty (vec (remove is-destination? databases)))]
    (let [set-defaults! (fn []
                          (let [all-users-group          (perms/all-users-group)
                                all-external-users-group (perms/all-external-users-group)
                                non-magic-groups         (perms/non-magic-groups)
                                non-admin-groups         (conj non-magic-groups all-users-group all-external-users-group)]
                            (perms/set-default-databases-permissions! databases non-admin-groups)))]
      (if (= 1 (count databases))
        (perms/with-db-scoped-permissions-lock (u/the-id (first databases))
          (set-defaults!))
        (perms/with-global-permissions-lock
          (set-defaults!))))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *normalizing-details*
  "Track whether we're calling [[driver/normalize-db-details]] already to prevent infinite
  recursion. [[driver/normalize-db-details]] is actually done for side effects!"
  false)

(t2/define-after-select :model/Database
  [{driver :engine, :as database}]
  (letfn [(normalize-details [db]
            (binding [*normalizing-details* true]
              (driver/normalize-db-details
               driver
               (-> db
                   (m/update-existing-in [:details :auth-provider] keyword)
                   (m/update-existing-in [:write_data_details :auth-provider] keyword)
                   (m/update-existing-in [:admin_details :auth-provider] keyword)))))]
    (cond-> database
      ;; TODO - this is only really needed for API responses. This should be a `hydrate` thing instead!
      (and driver
           (:id database)
           (driver.impl/registered? driver))
      (assoc :features (driver.u/features driver (t2.realize/realize database)))

      (and driver
           (driver.impl/registered? driver)
           (map? (:details database))
           (not *normalizing-details*))
      normalize-details)))

(defn- assert-router-database-id-not-mutated!
  "Throws if `database`'s pending update changes `router_database_id`. A destination's link to its
  router is set at creation and is immutable thereafter."
  [database]
  (when (contains? (t2/changes database) :router_database_id)
    (throw (ex-info (tru "Cannot change router_database_id; a destination database is established at creation, not by updating an existing database.")
                    {:status-code 400}))))

(def ^:private details-keys
  "Every place a Database stores a set of connection details."
  [:details :write_data_details :admin_details])

(def preference-pattern
  "Matches the details that configure Metabase itself, or mark which connection they are, and not where they connect."
  (re-pattern (str "advanced-options|auto_run_queries|let-user-control-scheduling|refingerprint|json-unfolding"
                   "|multi-level-schema|schedules\\..*|cloud-ip-address-info|.*-filters-(type|patterns)"
                   "|destination-database|write-data-connection|admin-connection")))

(def ^:private form-defaults
  ;; The form sends these flags even for databases saved before the fields existed.
  {:tunnel-enabled false, :use-auth-provider false})

(mu/defn- connection-settings :- :map
  [secret-names :- [:maybe [:sequential :string]]
   details      :- [:maybe ::warehouses.schema/database.connection-details]]
  ;; The edit form expands an unchanged Secret into a masked value and an upload selector.
  (reduce (fn [settings prop]
            (let [value   (keyword (str prop "-value"))
                  options (keyword (str prop "-options"))]
              (if (and (get settings (keyword (str prop "-id")))
                       (= secret/protected-password (get settings value))
                       (= "uploaded" (get settings options "uploaded")))
                (dissoc settings value options)
                settings)))
          (cond-> (merge form-defaults (m/remove-keys #(re-matches preference-pattern (name %)) details))
            (keyword? (:auth-provider details)) (update :auth-provider u/qualified-name))
          secret-names))

(defn- as-saved
  "The imported `details` as the `stored` ones hold them: a Secret with the saved path or value as its id."
  [secret-props stored details]
  (reduce-kv (fn [details prop conn-prop]
               (let [[id path options value] (map #(keyword (str prop %)) ["-id" "-path" "-options" "-value"])]
                 (if (and (get stored id) (models.secret/saved-secret? details conn-prop (get stored id)))
                   (assoc (dissoc details path options value) id (get stored id))
                   details)))
             details
             secret-props))

(mu/defn- check-secret-references :- :nil
  [secret-names :- [:maybe [:sequential :string]]
   stored       :- [:maybe ::warehouses.schema/database.connection-details]
   proposed     :- ::warehouses.schema/database.connection-details]
  (doseq [prop secret-names
          :let [id-key (keyword (str prop "-id"))]
          :when (and (get proposed id-key) (not= (get stored id-key) (get proposed id-key)))]
    (throw (ex-info (tru "Invalid stored credential reference.") {:status-code 400}))))

(mu/defn- check-connection-passwords :- :nil
  [stored    :- ::warehouses.schema/database
   submitted :- :map
   proposed  :- :map
   k         :- :keyword]
  (let [engine (:engine stored)
        raw    (get submitted k)]
    ;; A main password cannot authorize an overlay's own password. An inherited password can be
    ;; replaced on the overlay itself, including by uploading a new value for an inherited Secret id.
    (when (or (models.secret/missing-password? engine (get stored k) raw)
              (and (not= k :details)
                   (models.secret/missing-password? engine
                                                    (merge (:details stored) (get proposed k))
                                                    (merge (:details submitted) raw))))
      (let [message (tru "Re-enter the saved passwords for this connection to change its settings.")]
        (throw (ex-info message {:status-code 400 :message message :errors {:password message}}))))))

(mu/defn check-connection-edit :- :nil
  "Check the Secret ids and, for a changed connection, the passwords of the raw `submitted`
  request. For edits, pass the stored database and the resolved detail columns in `changes`."
  ([submitted :- :map]
   (check-connection-edit nil submitted submitted))
  ([stored    :- [:maybe ::warehouses.schema/database]
    submitted :- :map
    changes   :- :map]
   (let [engine          (keyword (or (:engine submitted) (:engine stored)))
         engine-changed? (not= engine (:engine stored))
         secret-props    (secret/secret-conn-props-by-name engine)
         secret-names    (keys secret-props)
         proposed        (merge stored changes)
         with-saved      (fn [db k] (cond-> db (get db k) (update k #(as-saved secret-props (get stored k) %))))
         settings        (fn [db k]
                           (let [main (driver.conn/default-details db)]
                             (connection-settings secret-names (if (= k :details) main (merge main (get db k))))))]
     (doseq [k details-keys
             :when (and (get proposed k)
                        (or engine-changed? (contains? changes k) (contains? changes :details)))]
       (check-secret-references secret-names (when-not engine-changed? (get stored k)) (get proposed k))
       (when (and stored (or engine-changed? (not= (settings stored k) (settings (reduce with-saved proposed details-keys) k))))
         (check-connection-passwords stored submitted proposed k))))))

(defn- validate-connection-details!
  "Refuse to store details pointing at a private/internal network address, or setting a connection parameter the driver
  disallows (see [[driver/disallowed-connection-parameters]]). Enforcing this on the model, and not just on the
  endpoints that test a connection, covers the routes that write a Database without ever testing it: serialization
  import, config-file provisioning, and destination databases.

  `keys-to-check` names which of [[details-keys]] to look at. An overlay is checked the way
  [[metabase.driver.connection/effective-details]] resolves it -- merged onto `:details` -- since that, and not the
  overlay by itself, is what a connection is opened with: one holding nothing but credentials repoints nothing.

  An empty details map configures no connection, so it is not checked."
  [engine database keys-to-check]
  (when-let [engine (some-> engine keyword)]
    (driver.u/with-database-network-policy database
      (doseq [k     keys-to-check
              :let  [details (get database k)]
              :when (and (map? details) (seq details))]
        (let [details (cond->> details
                        (not= k :details) (merge (:details database)))]
          (driver.u/validate-connection-hosts! engine details)
          (when (driver.impl/registered? engine)
            (driver.u/validate-connection-parameters! engine details)))))))

(defn- driver-supports-feature?
  "Whether the driver of `database` supports `feature`, for `database` itself once it has an id."
  [database feature]
  (driver.u/supports? (keyword (:engine database)) feature (when (:id database) database)))

(defn- setting-default
  "The default value of the setting named `setting-name`, or nil when no such setting is registered."
  [setting-name]
  (when (setting/registered? setting-name)
    (setting/default-value setting-name)))

(defn changed-settings
  "The names of the settings in `settings` set to a value other than nil, the setting's default, and its value in
  `original-settings`. Settings that can't be decrypted are a string, which names none."
  [settings original-settings]
  (into []
        (keep (fn [[setting-name value]]
                (when (and (some? value)
                           (not= value (setting-default setting-name))
                           (not= value (get original-settings setting-name)))
                  setting-name)))
        (when (map? settings) settings)))

(defn- check-settings-driver-features
  "Throws a 400 unless `database`'s driver has the driver feature of each registered setting among `setting-names`."
  [database setting-names]
  (doseq [setting-name setting-names
          :when        (setting/registered? setting-name)]
    (setting/validate-driver-feature-for-db setting-name database driver-supports-feature?)))

(defn- check-destination-overlays
  "Throws a 400 when `database` is a destination and `overlays`, the overlay columns being written, hold a write or an
  admin connection, since a destination is only reached through its router."
  [database overlays]
  (when (and (:router_database_id database) (seq (:write_data_details overlays)))
    (throw (ex-info (tru "Cannot configure a write connection on a destination database.") {:status-code 400})))
  (when (and (:router_database_id database) (seq (:admin_details overlays)))
    (throw (ex-info (tru "Cannot configure an admin connection on a destination database.") {:status-code 400}))))

(defn- provider-name
  "The name of the provider hosting `database`, as its engine and host tell it, or nil."
  [{:keys [engine] :as database}]
  (when (some-> engine keyword driver.impl/registered?)
    (provider-detection/detect-provider-from-database (update database :engine keyword))))

(defn- check-provider-name-change
  "Throws a 400 when `changes` set `provider_name` to a name other than the one `database` has, as its engine and host
  tell it."
  [database changes]
  (when (and (contains? changes :provider_name)
             (not= (:provider_name changes) (provider-name database)))
    (throw (ex-info (tru "provider_name follows the engine and the host; change them instead.")
                    {:status-code 400}))))

(defn- stub-cleared
  "`database`, a stub that got connection details, as a database to sync."
  [database]
  (assoc database :is_stub false :initial_sync_status "incomplete" :initial_sync_error nil))

(t2/define-before-update :model/Database
  [database]
  (let [changes  (t2/changes database)
        original (t2/original database)]
    (assert-router-database-id-not-mutated! database)
    (check-provider-name-change database changes)
    (check-destination-overlays database changes)
    ;; An engine change can make existing detail keys acquire new meaning, so validate every details map under the new
    ;; driver. Otherwise validate only the ones being written, so an unrelated update to a grandfathered database does
    ;; not start failing. Either way the candidate is the merge, since an overlay is resolved against the `:details`
    ;; it accompanies rather than on its own.
    (validate-connection-details! (or (:engine changes) (:engine original))
                                  (merge original changes)
                                  (if (contains? changes :engine)
                                    details-keys
                                    (filterv #(contains? changes %) details-keys)))
    (when (contains? changes :engine)
      (check-settings-driver-features database (changed-settings (:settings database) nil)))
    (when (contains? changes :settings)
      (check-settings-driver-features database (changed-settings (:settings changes) (:settings original))))
    (cond-> database
      (not= (:provider_name database) (provider-name database))
      (assoc :provider_name (provider-name database))

      ;; emptied details connect to nothing, so they leave a stub a stub
      (and (:is_stub original)
           (not (contains? changes :is_stub))
           (or (contains? changes :engine) (seq (:details changes))))
      stub-cleared

      ;; If the engine doesn't support nested field columns, `json_unfolding` must be nil
      (and (some? (:details changes))
           (not (driver.u/supports? (keyword (:engine database)) :nested-field-columns database)))
      (update :details dissoc :json_unfolding)

      (or
       ;if there is any changes in user control setting
       (some? (get-in changes [:details :let-user-control-scheduling]))
       ;; if the let user control scheduling is already on, we should always try to re-infer it
       (get-in database [:details :let-user-control-scheduling])
       ;; if there is a changes in schedules, make sure it respects the settings
       (some some? [(:cache_field_values_schedule changes) (:metadata_sync_schedule changes)]))
      infer-db-schedules)))

(t2/define-before-insert :model/Database
  [{:keys [details initial_sync_status engine], :as database}]
  (validate-connection-details! engine database details-keys)
  (check-destination-overlays database database)
  (check-settings-driver-features database (changed-settings (:settings database) nil))
  (-> (merge {:is_full_sync true
              :is_on_demand false}
             database)
      (cond->
       (not details)             (assoc :details {})
       (not initial_sync_status) (assoc :initial_sync_status "incomplete"))
      (assoc :provider_name (provider-name database))
      infer-db-schedules))

;;; -------------------------------------------------- Permissions ---------------------------------------------------

(defn- should-read-audit-db?
  "Audit Database should only be fetched if audit app is enabled."
  [database-id]
  (and (not (premium-features/enable-audit-app?)) (= database-id audit/audit-db-id)))

(defn- router-database-ids
  "`{database-id router-id}` of the destinations among `databases`, read from the rows when they all have the column."
  [databases]
  (if (every? #(contains? % :router_database_id) databases)
    (into {}
          (keep (fn [{:keys [id router_database_id]}] (when router_database_id [id router_database_id])))
          databases)
    (warehouses.db/router-database-ids (into [] (comp (map :id) (distinct)) databases))))

(defn- check-permission-keys
  "Throws unless `database` has the `:id` its permission hydrations read."
  [database]
  (api/check-500 (some? (:id database)) "No :id is set for a Database."))

(defn- queryable-database-ids
  "The ids among `database-ids` of the Databases the current user can query: those with query builder access on some
  Table, and, on EE, those with a published Table in a Collection they read."
  [database-ids]
  (let [create-queries (perms/some-table-in-database-permissions-for-user (perms/user-info api/*current-user-id*)
                                                                          :perms/create-queries
                                                                          (vec database-ids))]
    (into #{}
          (filter #(or (contains? #{:query-builder :query-builder-and-native} (get create-queries %))
                       (perms/user-has-published-table-permission-for-database? %)))
          database-ids)))

(defn- readable-database-ids
  "The ids among `database-ids` of the Databases whose metadata the current user can see: those they can query, and
  those they manage or whose Table metadata they manage."
  [database-ids]
  (let [user-info       (perms/user-info api/*current-user-id*)
        database-ids    (vec database-ids)
        manage-database (perms/database-permissions-for-user user-info :perms/manage-database database-ids)
        manage-metadata (perms/some-table-in-database-permissions-for-user user-info :perms/manage-table-metadata
                                                                           database-ids)
        managed         (into #{}
                              (filter #(or (= :yes (get manage-database %)) (= :yes (get manage-metadata %))))
                              database-ids)]
    (into managed (queryable-database-ids (remove managed database-ids)))))

(defn- hydrate-database-permission
  "Sets the flag `k` on each of `databases`: whether its permission Database, never the audit Database while the audit
  app is off, is among the ids `allowed-ids`, a function of the candidate ids, returns."
  [k databases allowed-ids]
  (let [rows          (into [] (remove nil?) databases)
        _             (run! check-permission-keys rows)
        routers       (when (seq rows) (router-database-ids rows))
        permission-id (fn [database-id] (get routers database-id database-id))
        candidates    (into #{}
                            (comp (map :id) (remove should-read-audit-db?) (map permission-id)
                                  (remove should-read-audit-db?))
                            rows)
        allowed       (if (seq candidates) (allowed-ids candidates) #{})]
    (for [database databases]
      (when database
        (let [answer (boolean (and (not (should-read-audit-db? (:id database)))
                                   (contains? allowed (permission-id (:id database)))))]
          (if (= k :can_read)
            (vary-meta database assoc k answer)
            (assoc database k answer)))))))

(methodical/defmethod t2/batched-hydrate [:model/Database :can_read]
  "Whether the current user can see the metadata of each of `databases`."
  [_model k databases]
  (hydrate-database-permission k databases readable-database-ids))

(methodical/defmethod t2/batched-hydrate [:model/Database :can_query]
  "Whether the current user can run queries against each of `databases`."
  [_model k databases]
  (hydrate-database-permission k databases queryable-database-ids))

(defenterprise current-user-managed-database-ids
  "OSS implementation, the ids among `db-ids` of the Databases the current user manages, which for a superuser is all of
  them and for anyone else none."
  metabase-enterprise.advanced-permissions.common
  [db-ids]
  (if (mi/superuser?) (set db-ids) #{}))

(defn- writable-database-ids
  "The ids among `database-ids` of the Databases the current user can change: those they manage other than the audit
  Database, and the destinations of a router they manage, `routers` mapping each destination to its router."
  [database-ids routers]
  (let [candidates (into #{} (comp (remove nil?) (remove #{audit/audit-db-id})) (concat database-ids (vals routers)))
        managed    (if (seq candidates) (current-user-managed-database-ids candidates) #{})]
    (into #{}
          (filter #(or (contains? managed %) (contains? managed (get routers %))))
          database-ids)))

(defn- database-writable?
  "Whether `database`, one of the Databases with `writable-ids`, can be changed by the current user, which nobody can
  for an attached data warehouse."
  [writable-ids {:keys [is_attached_dwh] :as database}]
  (boolean (and (contains? writable-ids (u/the-id database))
                (not is_attached_dwh))))

(methodical/defmethod t2/batched-hydrate [:model/Database :can_write]
  "Whether the current user can change each of `databases`."
  [_model k databases]
  (let [rows     (into [] (remove nil?) databases)
        _        (doseq [database rows]
                   (check-permission-keys database)
                   (api/check-500 (contains? database :is_attached_dwh) "No :is_attached_dwh is set for a Database."))
        ids      (into [] (comp (map :id) (distinct)) rows)
        writable (writable-database-ids ids (if (seq rows) (router-database-ids rows) {}))]
    (for [database databases]
      (when database
        (assoc database k (database-writable? writable database))))))

(defn sample-database-locked?
  "Whether `database` is the Sample Database, which users do not edit unless the test endpoints are enabled."
  [database]
  (boolean (and (:is_sample database)
                (not (config/config-bool :mb-enable-test-endpoints)))))

(defmethod mi/can-update? :model/Database
  [database _changes]
  (boolean (and (mi/can-write? database)
                (not (sample-database-locked? database)))))

;;; --------------------------------------------------- Hydration ----------------------------------------------------

;; only used in tests
(defn tables
  "Return the `Tables` associated with this `Database`."
  [{:keys [id]}]
  ;; TODO - do we want to include tables that should be `:hidden`?
  (warehouses.db/active-tables-for-database id))

(methodical/defmethod t2/batched-hydrate [:model/Database :tables]
  "Batch hydrate `Tables` for the given `Database`."
  [_model k databases]
  (mi/instances-with-hydrated-data
   databases k
   #(group-by :db_id
              ;; TODO - do we want to include tables that should be `:hidden`?
              (warehouses.db/active-tables-for-databases (map :id databases)))
   :id
   {:default []}))

(defn pk-fields
  "Return all the primary key `Fields` associated with this `database`."
  [{:keys [id]}]
  (let [table-ids (warehouses.db/active-table-ids-for-database id)]
    (when (seq table-ids)
      (warehouses.db/pk-fields-for-tables table-ids))))

(defenterprise hydrate-router-user-attribute
  "OSS implementation. Hydrates router user attribute on the databases."
  metabase-enterprise.database-routing.models
  [_k databases]
  (for [database databases]
    (assoc database :router_user_attribute nil)))

(methodical/defmethod t2/batched-hydrate [:model/Database :router_user_attribute]
  "Batch hydrate `Tables` for the given `Database`."
  [_model k databases]
  (hydrate-router-user-attribute k databases))

(defenterprise hydrate-router-anonymous-access-granted
  "OSS implementation. Hydrates the router's anonymous-access grant on the databases."
  metabase-enterprise.database-routing.models
  [_k databases]
  (for [database databases]
    (assoc database :router_anonymous_access_granted nil)))

(methodical/defmethod t2/batched-hydrate [:model/Database :router_anonymous_access_granted]
  "Batch hydrate the router's anonymous-access grant for the given `Database`."
  [_model k databases]
  (hydrate-router-anonymous-access-granted k databases))

(defn sensitive-fields-for-db
  "Gets all sensitive fields that should be redacted in API responses for a given database. Delegates to
  driver.u/sensitive-fields using the given database's driver (if valid), so refer to that for full details. If a valid
  driver can't be clearly determined, this simply returns the default set (driver.u/default-sensitive-fields)."
  [database]
  (if (and (some? database) (not-empty database))
    (let [driver (if-let [engine (:engine database)]
                   (keyword engine)
                   (driver.u/database->driver (:id database)))]
      (if (some? driver)
        (driver.u/sensitive-fields driver)
        driver.u/default-sensitive-fields))
    driver.u/default-sensitive-fields))

(defn- json-access
  "What the JSON encoding of each of `databases` reads about the current user, answered once for all of them: whether
  they can change it, and a delay of the setting visibilities they read."
  [databases]
  (let [rows         (into [] (remove nil?) databases)
        ids          (into [] (comp (map u/the-id) (distinct)) rows)
        writable     (if (seq rows) (writable-database-ids ids (router-database-ids rows)) #{})
        visibilities (delay (setting/current-user-readable-visibilities))]
    (for [database databases]
      (when database
        {:writable?    (database-writable? writable database)
         :visibilities visibilities}))))

(defn add-json-access
  "Stores on each of `databases`, in its metadata, what its JSON encoding reads about the current user, answered once
  for all of them."
  [databases]
  (map (fn [database access]
         (cond-> database
           database (vary-meta assoc ::json-access access)))
       databases
       (json-access databases)))

(methodical/defmethod t2/batched-hydrate [:model/Database :json_access]
  "Stores on each of `databases`, in its metadata, what its JSON encoding reads about the current user, as
  [[add-json-access]] does."
  [_model _k databases]
  (add-json-access databases))

(methodical/defmethod mi/to-json :model/Database
  "When encoding a Database as JSON remove the `details`, `write_data_details`, `admin_details`, and
  `initial_sync_error` for any User without write perms for the DB. Users with write perms can see the details but remove anything resembling a
  password. No one gets to see this in an API response!

  Also remove settings that the User doesn't have read perms for. Reads what [[add-json-access]] or the `:json_access`
  hydration stored on `db`, and otherwise answers for `db` alone."
  [db json-generator]
  (letfn [(redact-sensitive-fields [details]
            (reduce
             #(m/update-existing %1 %2 (fn [v] (when v secret/protected-password)))
             details
             (sensitive-fields-for-db db)))]
    (next-method
     (let [{:keys [writable? visibilities]} (or (::json-access (meta db)) (first (json-access [db])))
           db    (if (not writable?)
                   (do (log/debug "Fully redacting database details during json encoding.")
                       (dissoc db :details :write_data_details :admin_details :initial_sync_error))
                   (do (log/debug "Redacting sensitive fields within database details during json encoding.")
                       (-> db
                           (secret/to-json-hydrate-redacted-secrets)
                           (update :details redact-sensitive-fields)
                           (m/update-existing :write_data_details redact-sensitive-fields)
                           (m/update-existing :admin_details redact-sensitive-fields))))]
       (update db :settings
               (fn [settings]
                 (when (map? settings)
                   (u/prog1
                     (m/filter-keys
                      (fn [setting-name]
                        (try
                          (setting/can-read-setting? setting-name @visibilities)
                          (catch Throwable e
                            ;; there is an known issue with exception is ignored when render API response (#32822)
                            ;; If you see this error, you probably need to define a setting for `setting-name`.
                            ;; But ideally, we should resolve the above issue, and remove this try/catch
                            (if (setting/registered? setting-name)
                              (log/errorf "Error checking the readability of %s setting. The setting will be hidden in API response. Error: %s"
                                          setting-name (ex-message e))
                              ;; a removed setting stays in the stored settings until the database is saved
                              (log/debugf "Hiding unknown setting %s in API response" setting-name))
                            ;; let's be conservative and hide it by defaults, if you want to see it,
                            ;; you need to define it :)
                            false)))
                      settings)
                     (when (not= <> settings)
                       (log/debug "Redacting non-user-readable database settings during json encoding.")))))))
     json-generator)))

;;; ------------------------------------------------- Health checks --------------------------------------------------

(declare update-databases!)

(defn maybe-test-and-migrate-details!
  "When a driver has db-details to test and migrate:
   we loop through them until we find one that works and update the database with the working details."
  [{:keys [engine] :as database}]
  (let [details (driver.conn/default-details database)
        test-and-migrate! (fn [details-to-test]
                            (log/infof "Attempting to connect to %d possible legacy details" (count details-to-test))
                            (loop [[test-details & tail] details-to-test]
                              (if test-details
                                (if (driver.u/can-connect-with-details? engine (assoc test-details :engine engine))
                                  (let [keys-remaining (-> test-details keys set)
                                        [_ removed _] (data/diff keys-remaining (-> details keys set))]
                                    (log/infof "Successfully connected, migrating to: %s" (pr-str {:keys keys-remaining :keys-removed removed}))
                                    (update-databases! [{:id (:id database) :details test-details}])
                                    test-details)
                                  (recur tail))
                                ;; if we go through the list and we can't fine a working detail to test, keep original value
                                details)))]
    (if-let [details-to-test (seq (driver/db-details-to-test-and-migrate (keyword engine) details))]
      (test-and-migrate! details-to-test)
      details)))

(defn- check-connection!
  "Checks connectivity for a set of database details. Returns true on success, false on failure.
   Reports analytics with the given connection-type label."
  [database driver engine details-map connection-type]
  (try
    (log/info (u/format-color :cyan "Health check [%s]: checking database {:id %d}"
                              connection-type (:id database)))
    (or (driver.u/can-connect-before-timeout? driver details-map)
        (throw (Exception. (format "Failed to connect to Database (%s)" connection-type))))
    (log/info (u/format-color :green "Health check [%s]: success database {:id %d}"
                              connection-type (:id database)))
    (analytics/inc! :metabase-database/status {:driver engine :healthy true :connection-type connection-type})
    true
    (catch Throwable e
      (let [humanized-message (some->> (u/all-ex-messages e)
                                       (driver/humanize-connection-error-message driver))
            reason            (if (keyword? humanized-message) "user-input" "exception")]
        (log/error (u/format-color :red "Health check [%s]: failure {:id %d :reason %s :message %s}"
                                   connection-type
                                   (:id database)
                                   reason
                                   humanized-message))
        (analytics/inc! :metabase-database/status {:driver engine :healthy false :reason reason :connection-type connection-type}))
      false)))

(defn- refresh-provider-name!
  "Stores the provider name of `database`, as its engine and host tell it, when it is not the stored one."
  [database]
  (let [provider (provider-name database)]
    (when (not= provider (:provider_name database))
      (try
        (log/infof "Provider detection: updating database {:id %d} from '%s' to '%s'"
                   (:id database) (:provider_name database) provider)
        (update-databases! [{:id (:id database) :provider_name provider}])
        (catch Throwable e
          (log/warnf "Error during provider detection for database {:id %d}: %s" (:id database) (ex-message e)))))))

(defn health-check-database!
  "Checks database health off-thread.
   - checks connectivity for the default connection
   - checks connectivity for the write connection (if configured)
   - checks connectivity for the admin connection (if configured)
   - cleans-up ambiguous legacy db-details"
  [{:keys [engine] :as database}]
  (when-not (or (:is_audit database) (:is_sample database))
    (log/info (u/format-color :cyan "Health check: queueing database {:id %d}" (:id database)))
    (quick-task/submit-task!
     (fn []
       (driver.u/with-database-log-context database
         (let [details     (maybe-test-and-migrate-details! database)
               database    (assoc database :details details)
               engine-str  (name engine)
               driver      (keyword engine-str)
               details-map (assoc details :engine engine-str)
               lib-db      (driver.u/ensure-lib-database database)]
           (when (check-connection! database driver engine-str details-map "default")
             (refresh-provider-name! database))
           (when (driver.conn/database-write-data-details lib-db)
             (let [write-details (merge details (driver.conn/details-for-exact-type lib-db :write-data))]
               (check-connection! database driver engine-str (assoc write-details :engine engine-str) "write-data")))
           (when (driver.conn/database-admin-details lib-db)
             (let [admin-details (merge details (driver.conn/details-for-exact-type lib-db :admin))]
               (check-connection! database driver engine-str (assoc admin-details :engine engine-str) "admin")))))))))

(defn- health-check-candidates
  "The databases to health check at startup: one representative per unique engine — the lowest-id regular database of
  each engine — rather than every database. The health signal feeds the per-driver `:metabase-database/status`
  metrics, so checking hundreds of same-engine databases at startup mostly re-measures the same driver stack while
  hammering the warehouses with connection attempts. Audit/sample databases are excluded here (rather than relying on
  the guard in [[health-check-database!]]) so they can never claim an engine's representative slot and starve a real
  database of its check; router destinations are excluded because they can be very numerous and are only reachable
  through their router.

  The representative ids are aggregated in the database first, and only those rows are fetched as model instances:
  instances with 3k+ databases exist in the wild, and realizing every Database row (including details decryption)
  just to pick one per engine would defeat the point."
  []
  (let [ids (map :id (warehouses.db/health-check-candidate-ids))]
    (when (seq ids)
      (warehouses.db/databases ids))))

(defn check-health!
  "Health checks databases connected to metabase asynchronously using a thread pool. Only one database per unique
  engine is checked -- see [[health-check-candidates]]."
  []
  (analytics/clear! :metabase-database/status)
  (doseq [database (health-check-candidates)]
    (health-check-database! database)))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(defn- check-routers-not-destinations
  "Throws a 400 when the router of one of the Database `rows` is itself a destination, since a destination cannot route
  on to another one: the routers are read in one query."
  [rows]
  (when-let [router-ids (not-empty (into [] (comp (keep :router_database_id) (distinct)) rows))]
    (when (seq (warehouses.db/router-database-ids router-ids))
      (throw (ex-info (tru "A destination database cannot be the router of another destination database.")
                      {:status-code 400})))))

(def ^:private uploads-disabled
  "The changes that disable uploads on a Database."
  {:uploads_enabled false :uploads_table_prefix nil :uploads_schema_name nil})

(defn- disable-uploads-changes!
  "Disable uploads on every Database that has them enabled, returning the change of each as `{id change}`, the change
  a `{:previous-object :object}` map."
  []
  (let [enabled (warehouses.db/databases-with-uploads-enabled)]
    (when (seq enabled)
      (warehouses.db/disable-uploads-for-databases! (mapv :id enabled)))
    (into {}
          (map (fn [database]
                 [(:id database) {:previous-object database
                                  :object          (merge database uploads-disabled)}]))
          enabled)))

(defn- publish-database-updates!
  "Publish the `:event/database-update` event of `changes`, `{id {:previous-object :object}}`, with the `:context` and
  `:writer` of `opts`, leaving out the changes that change nothing."
  [changes opts]
  (events/publish-event! :event/database-update
                         (events/update-event (update-vals changes :previous-object)
                                              (mapv #(hash-map :id %) (keys changes))
                                              (assoc opts :objects (update-vals changes :object)))))

(mr/def ::write-opts
  "The options of a write of Databases: `:writer` `:import` for a SerDes import, which refuses H2 and hosted SQLite and
  sanitizes connection details; `:databases`, for an update, the Databases the caller already read, as the rows
  before it, so that it reads none; `:context` for the events."
  [:maybe [:map {:closed true}
           [:writer    {:optional true} [:enum :import]]
           [:databases {:optional true} [:sequential ::warehouses.schema/database]]
           [:context   {:optional true} [:maybe :metabase.events.schema/context]]]])

(defn- check-new-databases
  "Throw unless every one of the new Database `rows` satisfies these rules, the routers read in one query:

  - in an import, `writer` `:import`, it is not H2, nor SQLite on a hosted instance, and has no stored Secret ids
  - its router is not itself a destination"
  [rows writer]
  (when (= :import writer)
    (doseq [row rows]
      (warehouses.serialization/check-imported-row row)
      (check-connection-edit row)))
  (check-routers-not-destinations rows))

(defn- insert-databases!
  "Insert the Database `rows`, sanitized in an import, `writer` `:import`, with their client secrets stored as Secrets,
  and return the inserted instances, with the default permissions of each and their sync triggers scheduled."
  [rows writer]
  (let [rows (cond->> rows (= :import writer) (mapv warehouses.serialization/sanitized-row))
        rows (mapv #(models.secret/handle-incoming-client-secrets! % nil) rows)]
    (u/prog1 (vec (warehouses.db/insert-databases! rows))
      (set-new-databases-permissions! <>)
      (run! (comp check-and-schedule-tasks-for-db! t2.realize/realize) <>))))

(defn- create-database-batch!
  "Check and insert `rows`, one batch of a call, uploads disabled on every other Database first when one of them enables
  them, and return the inserted Databases with the changes of the uploads disabled, `{id {:previous-object :object}}`."
  [rows writer]
  (check-new-databases rows writer)
  (let [disabled (when (some :uploads_enabled rows)
                   (disable-uploads-changes!))]
    {:inserted (insert-databases! rows writer)
     :disabled disabled}))

(mu/defn create-databases! :- [:sequential ::warehouses.schema/database]
  "Insert the Database `rows` in one transaction, publishing their create event, and return the inserted Databases:
  uploads disabled on every other Database when one of them enables them, the groups given the default permissions of
  each, and their sync triggers scheduled; an import refuses H2 and hosted SQLite and sanitizes the connection
  details."
  ([rows :- [:sequential ::warehouses.schema/database.create]]
   (create-databases! rows nil))
  ([rows                      :- [:sequential ::warehouses.schema/database.create]
    {:keys [writer] :as opts} :- ::write-opts]
   (t2/with-transaction [_conn]
     (let [batches  (mapv #(create-database-batch! (vec %) writer) (partition-all mdb/create-partition-size rows))
           inserted (into [] (mapcat :inserted) batches)]
       (when (seq inserted)
         (events/publish-event! :event/database-create (events/create-event inserted opts))
         (publish-database-updates! (into {} (map :disabled) batches) opts))
       inserted))))

(def ^:private trigger-columns
  "The columns whose change can move the sync triggers of a Database, as written or as its before-update derives the
  schedules from them."
  #{:details :engine :is_stub :is_full_sync :is_on_demand :metadata_sync_schedule :cache_field_values_schedule})

(defn- add-client-secrets
  "`changes` to the stored Database `stored`, with the client secrets of the connection details they change stored as
  Secrets."
  [stored changes]
  (if-let [ks (not-empty (filterv #(and (some? (get changes %)) (not= (get changes %) (get stored %))) details-keys))]
    (merge changes
           (select-keys (models.secret/handle-incoming-client-secrets!
                         (merge (select-keys stored [:name :engine]) (select-keys changes (into [:name :engine] ks)))
                         stored)
                        ks))
    changes))

(defn- add-update
  "`changes`, `{id change}`, with the update of the Database `previous` to `object` added, a Database changed twice
  keeping the row it had before the first change."
  [changes previous object]
  (update changes (:id object) (fn [change]
                                 {:previous-object (or (:previous-object change) previous)
                                  :object          object})))

(defn- databases-by-ids
  "The Databases with `ids` by id."
  [ids]
  (warehouses.db/databases-by-ids (vec ids)))

(defn- stored-databases
  "The stored Databases that `updates` change, by id: those of `held`, the Databases the caller read, and the others
  read in one query."
  [updates held]
  (let [id->held (into {} (map (juxt :id identity)) held)
        missing  (into [] (comp (map :id) (distinct) (remove id->held)) updates)]
    (cond-> id->held
      (seq missing) (merge (warehouses.db/databases-by-ids missing)))))

(defn- check-database-updates
  "Throw unless every one of `updates`, the id of one of the `id->stored` Databases and its changes, satisfies these
  rules:

  - in an import, `writer` `:import`, the Database it leaves is not H2, nor SQLite on a hosted instance
  - an imported connection change supplies its passwords and uses only its own Secret ids"
  [updates id->stored writer]
  (when (= :import writer)
    (doseq [row updates]
      (let [stored (get id->stored (:id row))]
        (warehouses.serialization/check-imported-row
         (assoc row
                :engine (or (:engine row) (:engine stored))
                :name   (or (:name row) (:name stored))))
        (when stored
          (check-connection-edit stored row (warehouses.serialization/sanitized-row row)))))))

(defn- enables-uploads?
  "Whether one of `updates`, the id of one of the `id->stored` Databases and its changes, enables uploads on it."
  [updates id->stored]
  (some (fn [{:keys [id uploads_enabled]}]
          (and uploads_enabled (not (:uploads_enabled (id->stored id)))))
        updates))

(defn- prepared-updates!
  "Each of `updates` whose Database is one of `id->stored`, sanitized in an import, `writer` `:import`, with the client
  secrets of the connection details it changes stored as Secrets."
  [updates id->stored writer]
  (into []
        (keep (fn [{:keys [id] :as row}]
                (when-let [database (id->stored id)]
                  (let [row (cond-> row (= :import writer) warehouses.serialization/sanitized-row)]
                    (assoc (add-client-secrets database (dissoc row :id)) :id id)))))
        updates))

(defn- reschedule-databases!
  "Reschedule the sync triggers of the Databases that `updates` change a trigger column of, returning those Databases
  as read again, by id."
  [updates]
  (let [trigger-ids (into []
                          (comp (filter (fn [row] (some #(contains? row %) trigger-columns)))
                                (map :id)
                                (distinct))
                          updates)]
    (u/prog1 (databases-by-ids trigger-ids)
      (run! (comp check-and-schedule-tasks-for-db! t2.realize/realize) (vals <>)))))

(defn- database-changes
  "The changes, `{id {:previous-object :object}}`, of `disabled`, the uploads the update disabled, and of each of
  `updates` over its `id->stored` Database, as `id->reread` after the update when it is there."
  [disabled id->stored id->reread updates]
  (reduce (fn [changes {:keys [id] :as row}]
            (let [previous (or (get-in changes [id :object]) (id->stored id))]
              (add-update changes (id->stored id) (or (get id->reread id) (merge previous (dissoc row :id))))))
          (or disabled {})
          updates))

(defn- update-database-batch!
  "Check and write `updates`, one batch of a call, with `held`, the Databases the caller read, uploads disabled on every
  other Database first when one of them enables them and the sync triggers rescheduled, and return the changes of the
  Databases, `{id {:previous-object :object}}`."
  [updates held writer]
  (let [id->stored (stored-databases updates held)]
    (check-database-updates updates id->stored writer)
    (let [disabled (when (enables-uploads? updates id->stored)
                     (disable-uploads-changes!))
          written  (prepared-updates! updates id->stored writer)]
      (warehouses.db/update-databases! written)
      (database-changes disabled id->stored (reschedule-databases! written) written))))

(mu/defn update-databases! :- :nil
  "Apply `updates`, each the `:id` of a Database and the columns to change, in one transaction, publishing their update
  event: the stored rows are read unless the caller gives them as `:databases`, changes of connection details store
  their client secrets as Secrets, enabling uploads disables them on every other Database, the sync triggers of the
  Databases whose schedules can have moved are rescheduled, and an import refuses H2 and hosted SQLite and sanitizes
  the connection details."
  ([updates :- [:sequential ::warehouses.schema/database.update]]
   (update-databases! updates nil))
  ([updates                             :- [:sequential ::warehouses.schema/database.update]
    {:keys [writer databases] :as opts} :- ::write-opts]
   (t2/with-transaction [_conn]
     (publish-database-updates! (into {}
                                      (map #(update-database-batch! (vec %) databases writer))
                                      (partition-all mdb/update-partition-size updates))
                                (dissoc opts :databases)))
   nil))

(mu/defn disable-uploads! :- :int
  "Disable uploads on every Database that has them enabled, returning the number updated."
  []
  (t2/with-transaction [_conn]
    (let [changes (disable-uploads-changes!)]
      (publish-database-updates! changes nil)
      (count changes))))

(defn- notify-driver!
  "Tells the driver of `database` that it changed or is being deleted, so that it releases what it holds for it, such
  as its connection pool; a failure is logged."
  [{driver :engine, :as database}]
  (try
    (driver/notify-database-updated driver (driver.u/ensure-lib-database database))
    (catch Throwable e
      (log/errorf e "Error notifying the driver of Database %s" (:id database)))))

(def ^:private stubbed
  "The changes that turn a Database into a stub: no connection details, nothing read from the warehouse over a
  connection, and nothing left to sync."
  (merge uploads-disabled
         {:details             {}
          :write_data_details  nil
          :admin_details       nil
          :dbms_version        nil
          :timezone            nil
          :is_stub             true
          :initial_sync_status "complete"
          :initial_sync_error  nil}))

(def ^:private connecting-settings
  "The Database-local settings that make Metabase connect to the Database on its own, which a stub cannot have."
  [:database-enable-actions :persist-models-enabled])

(defn- stub-update
  "The update that turns the stored `database` into a stub."
  [{:keys [id settings]}]
  (cond-> (assoc stubbed :id id)
    (some #(contains? settings %) connecting-settings)
    (assoc :settings (not-empty (apply dissoc settings connecting-settings)))))

(defmulti check-stub-for-databases
  "Throw when rows of `model` keep one of the Database rows `databases` from becoming a stub, as [[stub-databases!]]
  turns them into stubs. A model whose rows hold or depend on the connection of a Database implements it in its own
  model file."
  {:arglists '([model databases])}
  (fn [model _databases] model))

(def ^:private stub-refusing-models
  "The models that implement [[check-stub-for-databases]], which only an EE build has."
  (if config/ee-available? [:model/WorkspaceDatabase :model/DatabaseRouter] []))

(defenterprise replicated-database-ids
  "The ids among `database-ids` of the Databases with database replication. OSS has none."
  metabase-enterprise.database-replication.settings
  [_database-ids]
  #{})

(defn- check-stubbable
  "Throw unless every one of `databases` satisfies these rules, the routers read in one query:

  - it is not the Sample Database, the audit Database or an attached data warehouse (400)
  - it is not a destination database, nor the router of one (400)
  - no row of another model keeps it from becoming a stub (see [[check-stub-for-databases]])
  - unless it is a stub already, it has no database replication (400)"
  [databases]
  (let [router-ids (warehouses.db/router-ids-among (mapv :id databases))]
    (doseq [{:keys [id] :as database} databases]
      (when-let [message (cond
                           (:is_sample database)
                           (tru "The sample database cannot be turned into a stub.")

                           (:is_audit database)
                           (tru "The audit database cannot be turned into a stub.")

                           (:is_attached_dwh database)
                           (tru "An attached data warehouse cannot be turned into a stub.")

                           (is-destination? database)
                           (tru "A destination database cannot be turned into a stub.")

                           (contains? router-ids id)
                           (tru "A database with destination databases cannot be turned into a stub."))]
        (throw (ex-info message {:status-code 400 :database-id id})))))
  (doseq [model stub-refusing-models]
    (t2/resolve-model model)
    (check-stub-for-databases model databases))
  (when-let [ids (not-empty (into [] (comp (remove :is_stub) (map :id)) databases))]
    (when-let [replicated-id (first (replicated-database-ids ids))]
      (throw (ex-info (tru "A database with replication cannot be turned into a stub.")
                      {:status-code 400 :database-id replicated-id})))))

(defn- publish-stubbed!
  "Publish the update event of the Databases `id->stored` that became the stubs `id->stubbed`."
  [id->stored id->stubbed]
  (publish-database-updates! (into {}
                                   (map (fn [[id database]]
                                          [id {:previous-object database :object (id->stubbed id)}]))
                                   id->stored)
                             nil))

(mu/defn stub-databases! :- :nil
  "Turn the Databases with `database-ids` into stubs in one transaction, publishing their update event: their
  connection details are cleared and the Secrets those held are deleted, uploads and the settings that make Metabase
  connect on its own are turned off, and once the transaction commits their sync triggers are unscheduled and their
  drivers release their connections. Their Tables, their Fields and the content built on them stay. A Database that is
  already a stub stays one. Throws for a Database that cannot be a stub (see [[check-stubbable]])."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (t2/with-transaction [_conn]
    (when-let [ids (not-empty (vec (distinct database-ids)))]
      (warehouses.db/lock-databases! ids)
      (let [id->stored (databases-by-ids ids)
            databases  (vec (vals id->stored))]
        (check-stubbable databases)
        (warehouses.db/update-databases! (mapv stub-update databases))
        (models.secret/delete-secrets-for-databases! databases)
        (let [id->stubbed (databases-by-ids (keys id->stored))]
          (publish-stubbed! id->stored id->stubbed)
          ;; Quartz does not roll back with the transaction. The drivers get the stubs, never the rows that still
          ;; hold the details: a driver may write back what it derives from them.
          (mdb/do-after-commit (fn []
                                 (run! unschedule-tasks! databases)
                                 (run! notify-driver! (vals id->stubbed))))))))
  nil)

(defmulti delete-for-databases!
  "Delete the rows of `model` that belong to the Database rows `databases`, through the write functions of `model`, as
  [[delete-databases!]] deletes those Databases. Each model whose rows belong to a Database implements it in its own
  model file."
  {:arglists '([model databases])}
  (fn [model _databases] model))

(def ^:private refusing-follower-models
  "The models that implement [[delete-for-databases!]] and may refuse the delete, so they go before the sync triggers
  are unscheduled, as a WorkspaceDatabase in use refuses it, which only an EE build has."
  (if config/ee-available? [:model/WorkspaceDatabase] []))

(def ^:private follower-models
  "The other models that implement [[delete-for-databases!]], in the order their rows are deleted."
  [:model/Measure :model/Segment :model/Field :model/Action :model/Transform :model/CacheConfig :model/Card])

(defn- delete-followers!
  "Delete the rows of each of `models`, in order, that belong to the Database rows `databases`."
  [models databases]
  (doseq [model models]
    (t2/resolve-model model)
    (delete-for-databases! model databases)))

(mu/defn call-locking-databases
  "Call `thunk` in a transaction that first locks the Database rows with the ids `(database-ids)` returns, as their
  delete does, so that a write over the rows of many of their Tables never waits for that delete while holding some of
  them; within a transaction the caller opened, whose locks are its own business, call it as it is."
  [database-ids :- ifn?
   thunk        :- ifn?]
  (if (mdb/in-transaction?)
    (thunk)
    (t2/with-transaction [_conn]
      (when-let [ids (seq (database-ids))]
        (warehouses.db/lock-databases! (vec ids)))
      (thunk))))

(defn- delete-database-content-and-publish!
  "Lock the Database rows `databases`, then delete their Secrets and what else belongs to them, with their sync triggers
  unscheduled once the followers that may refuse the delete have accepted it, then publish their delete event and tell
  their drivers."
  [databases]
  (warehouses.db/lock-databases! (mapv :id databases))
  (delete-followers! refusing-follower-models databases)
  (run! unschedule-tasks! databases)
  (models.secret/delete-secrets-for-databases! databases)
  (delete-followers! follower-models databases)
  (events/publish-event! :event/database-delete (events/delete-event databases))
  (run! notify-driver! databases))

(mu/defn delete-databases! :- :nil
  "Delete the Databases with `database-ids` in one transaction, after their Secrets and what else belongs to them (see
  [[delete-for-databases!]]), publishing their delete event and telling their drivers before their own statements."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (mdb/delete-batched! :model/Database (distinct database-ids)
                       {:before-delete delete-database-content-and-publish!}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Database [_model]
  {:skip?     false
   :transform warehouses.app-db-copy/transform-database})

(defmethod dependencies/spec :model/Database [_model]
  {:default-schema-columns #{:default_schema}})

(defmethod change-log/spec :model/Database [_model]
  {:track [:name :description :details :engine :is_sample :is_full_sync :points_of_interest :caveats
           :metadata_sync_schedule :cache_field_values_schedule :timezone :is_on_demand :auto_run_queries
           :refingerprint :cache_ttl :initial_sync_status :creator_id :settings :dbms_version :is_audit
           :uploads_enabled :uploads_schema_name :uploads_table_prefix :is_attached_dwh :router_database_id
           :provider_name :write_data_details :is_stub :default_schema :initial_sync_error :admin_details]
   :skip  []})

(defmethod serialization/spec :model/Database [_]
  {:schema              ::warehouses.schema/external-database
   :identity            [:name]
   :copy                [:auto_run_queries :caveats
                         :description :engine :is_attached_dwh :is_full_sync :is_on_demand
                         :default_schema :name :points_of_interest :refingerprint :timezone :uploads_enabled
                         :uploads_schema_name :uploads_table_prefix]
   :skip                [:cache_ttl :initial_sync_error :dbms_version :provider_name]
   :transform           {:details                     serialization/import-only-transform
                         :write_data_details          serialization/import-only-transform
                         :admin_details               serialization/import-only-transform
                         :cache_field_values_schedule serialization/import-only-transform
                         :metadata_sync_schedule      serialization/import-only-transform
                         :initial_sync_status         {:import warehouses.serialization/import-complete}
                         :is_audit                    {:export serialization/export-unchanged :import warehouses.serialization/import-false}
                         :is_sample                   {:import warehouses.serialization/import-false}
                         :is_stub                     {:import warehouses.serialization/import-false}
                         :creator_id                  serialization/user-transform
                         :router_database_id          serialization/database-transform
                         :settings                    warehouses.serialization/settings-transform}
   :defaults            {:auto_run_queries true
                         :is_attached_dwh  false
                         :is_audit         false
                         :is_full_sync     true
                         :is_on_demand     false
                         :uploads_enabled  false}
   :storage-paths       warehouses.serialization/storage-paths
   :import-dependencies warehouses.serialization/import-dependencies
   :before-load         warehouses.serialization/before-load
   :insert!             #(create-databases! % {:writer :import})
   :update!             #(do (update-databases! % {:writer :import}) %)
   :delete!             delete-databases!
   :rows-by-refs        serialization/database-rows-by-refs})

(defmethod audit/spec :model/Database [_model]
  {:track            [:id :name :engine]
   :track-redacted   [:admin_details :auto_run_queries :cache_field_values_schedule :cache_ttl :caveats :creator_id
                      :default_schema :description :details :initial_sync_error :is_attached_dwh :is_audit
                      :is_full_sync :is_on_demand :is_sample :is_stub :metadata_sync_schedule :points_of_interest
                      :provider_name :refingerprint :router_database_id :settings :uploads_enabled
                      :uploads_schema_name :uploads_table_prefix :write_data_details]
   :skip             [:dbms_version :initial_sync_status :timezone]
   :context-details? true})

(defmethod search/spec :model/Database
  [_model]
  {"database"
   {:attrs        {:archived      false
                   :collection-id false
                   :creator-id    false
                   ;; not sure if this is another bug
                   :database-id   false
                   :created-at    true
                   :updated-at    true}
    :search-terms {:name        search/explode-camel-case
                   :description true}
    :where [:and [:= :router_database_id nil] [:= :is_stub false]]
    :render-terms {:initial-sync-status true}}})
