(ns metabase.warehouses-rest.api
  "/api/database endpoints."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.analytics.core :as analytics]
   [metabase.api-scope.data-app :as api-scope]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.database-routing.core :as database-routing]
   [metabase.documents.schema :as documents.schema]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.funnysql.util :as funnysql.util]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata.fingerprint :as lib.schema.metadata.fingerprint]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.public-sharing.core :as public-sharing]
   [metabase.request.core :as request]
   [metabase.sample-data.core :as sample-data]
   [metabase.secrets.core :as secret]
   [metabase.settings.core :as setting]
   [metabase.sync.core :as sync]
   [metabase.sync.schedules :as sync.schedules]
   [metabase.sync.util :as sync-util]
   [metabase.upload.core :as upload]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :as i18n :refer [deferred-tru tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.models.field :refer [readable-fields-only]]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.table :as schema.table]
   [metabase.warehouses-rest.catalog :as warehouses-rest.catalog]
   [metabase.warehouses-rest.db :as warehouses-rest.db]
   [metabase.warehouses-rest.inventory :as warehouses-rest.inventory]
   [metabase.warehouses.core :as warehouses]
   [metabase.warehouses.models.database :as database]
   [metabase.warehouses.schema :as warehouses.schema]
   [metabase.workspaces.core :as workspaces]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def DBEngine
  "Schema for a valid database engine, e.g. `:h2` or `:postgres`, normalized from its name."
  (mu/with-api-error-message
   [:and
    ::lib.schema.common/keyword
    [:fn
     {:error/message "Valid database engine"}
     #(u/ignore-exceptions (driver/the-driver %))]]
   (deferred-tru "value must be a valid database engine.")))

;;; ----------------------------------------------- GET /api/database ------------------------------------------------

(defn- add-tables
  "Hydrate tables for each database. An optional `can-query?` filter keeps only the tables the user can query."
  [dbs & {:keys [can-query?]}]
  (let [all-tables (warehouses-rest.db/active-visible-tables-for-databases (map :id dbs))
        filtered-tables (cond->> (mi/readable all-tables)
                          can-query?          (#(t2/hydrate % :can_query))
                          can-query?          (filter mi/can-query?))
        db-id->tables (group-by :db_id filtered-tables)]
    (for [db dbs]
      (assoc db :tables (get db-id->tables (:id db) [])))))

(defn- add-schemas
  "Hydrate a `:schemas` field on each database with the list of schemas that
   have visible tables and that the current user can read — the same filtering
   rules the single-DB `/api/database/:id/schemas` endpoint applies. One SQL
   query covers the whole list so this is cheaper than the N round-trips a
   client would otherwise make to populate a database-picker dropdown."
  [dbs]
  (if (empty? dbs)
    dbs
    (let [db-ids        (map :id dbs)
          rows          (warehouses-rest.db/active-visible-schemas-for-databases db-ids)
          schemas-by-db (reduce
                         (fn [m {:keys [db_id schema]}]
                           (update m db_id (fnil conj []) schema))
                         {} rows)
          readable-ones (schema.table/readable-schemas (map (juxt :db_id :schema) rows))]
      (for [db dbs]
        (let [db-id       (:id db)
              raw-schemas (get schemas-by-db db-id [])
              readable    (->> raw-schemas
                               (filter #(contains? readable-ones [db-id %]))
                               (map #(if (nil? %) "" %))
                               distinct
                               sort
                               vec)]
          (assoc db :schemas readable))))))

(mu/defn- add-native-perms-info :- [:maybe
                                    [:sequential
                                     [:map
                                      [:native_permissions [:enum :write :none]]]]]
  "For each database in DBS add a `:native_permissions` field describing the current user's permissions for running
  native (e.g. SQL) queries. Will be either `:write` or `:none`. `:write` means you can run ad-hoc native queries,
  and save new Cards with native queries; `:none` means you can do neither.

  For the curious: the use of `:write` and `:none` is mainly for legacy purposes, when we had data-access-based
  permissions; there was a specific option where you could give a Perms Group permissions to run existing Cards with
  native queries, but not to create new ones. With the advent of what is currently being called 'Space-Age
  Permissions', all Cards' permissions are based on their parent Collection, removing the need for native read perms."
  [dbs :- [:maybe [:sequential ::warehouses.schema/database]]]
  (let [create-queries (when (seq dbs)
                         (perms/every-table-in-database-permissions-for-user
                          (perms/user-info api/*current-user-id*) :perms/create-queries (mapv u/the-id dbs)))]
    (for [db dbs]
      (assoc db
             :native_permissions
             (if (= :query-builder-and-native (get create-queries (u/the-id db)))
               :write
               :none)))))

(mu/defn- add-transforms-perms-info :- [:maybe
                                        [:sequential
                                         [:map
                                          [:transforms_permissions [:enum :write :none]]]]]
  "For each database in DBS add a `:transforms_permissions` field describing the current user's permissions for
  creating/running Transforms. Will be either `:write` or `:none`."
  [dbs :- [:maybe [:sequential ::warehouses.schema/database]]]
  (let [transforms (when (seq dbs)
                     (perms/database-permissions-for-user
                      (perms/user-info api/*current-user-id*) :perms/transforms (mapv u/the-id dbs)))]
    (for [db dbs]
      (assoc db
             :transforms_permissions
             (if (perms/at-least-as-permissive? :perms/transforms (get transforms (u/the-id db)) :yes)
               :write
               :none)))))

(defn- filter-databases-by-data-model-perms
  "Filters the provided list of databases by data model perms, returning only the databases for which the current user
  can fully or partially edit the data model. If the user does not have data access for any databases, returns only the
  name and ID of these databases, removing all other fields."
  [dbs]
  (map
   (fn [db] (if (mi/can-read? db)
              db
              (select-keys db [:id :name :tables])))
   (t2/hydrate (schema.table/filter-databases-by-data-model-perms dbs) :can_read)))

(defn- check-db-data-model-perms
  "Given a DB, checks that *current-user* has any data model editing perms for the DB. If yes, returns the DB,
  with its tables also filtered by data model editing perms. If it does not, throws a permissions exception."
  [db]
  (let [filtered-dbs (filter-databases-by-data-model-perms [db])]
    (api/check-403 (first filtered-dbs))))

(defn- uploadable-db?
  "Are uploads supported for this database?"
  [db]
  (driver.u/supports? (driver.u/database->driver db) :uploads db))

(defn- add-can-upload
  "Adds :can_upload boolean, which is true if the user can create a new upload to this DB."
  [db]
  (assoc db :can_upload (upload/can-create-upload? db (:uploads_schema_name db))))

(defn- add-can-upload-to-dbs
  "Add an entry to each DB about whether the user can upload to it."
  [dbs]
  (for [db dbs]
    (add-can-upload db)))

(defn- dbs-list
  [& {:keys [include-tables?
             include-schemas?
             include-editable-data-model?
             include-analytics?
             include-stubs?
             exclude-uneditable-details?
             include-only-uploadable?
             router-database-id
             can-query?]}]
  (let [filter-on-router-database-id (when (and router-database-id
                                                (perms/user-has-permission-for-databases?
                                                 (perms/user-info api/*current-user-id*)
                                                 :perms/manage-database :yes [router-database-id]))
                                       router-database-id)
        filter-by-data-access? (not (or include-editable-data-model?
                                        exclude-uneditable-details?
                                        filter-on-router-database-id))
        dbs (warehouses-rest.db/databases-where api/*current-user-id* (mi/superuser?) api/*is-data-analyst?*
                                                filter-by-data-access? filter-on-router-database-id
                                                include-analytics? include-stubs?)]
    (cond-> (-> dbs add-native-perms-info add-transforms-perms-info)
      include-tables?              (add-tables :can-query? can-query?)
      can-query?                   (#(filter mi/can-query? (t2/hydrate % :can_query)))
      true                         add-can-upload-to-dbs
      true                         (t2/hydrate :router_user_attribute :router_anonymous_access_granted)
      include-editable-data-model? filter-databases-by-data-model-perms
      exclude-uneditable-details?  (#(filter (some-fn :is_attached_dwh mi/can-write?) (t2/hydrate % :can_write)))
      ;; Perms checks for uploadable DBs are handled by exclude-uneditable-details? (see below)
      include-only-uploadable?     (#(filter uploadable-db? %))
      include-schemas?             add-schemas
      true                         database/add-json-access)))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Fetch all `Databases`.

  * `include=tables` means we should hydrate the Tables belonging to each DB. Default: `false`.

  * `include=schemas` hydrates a `:schemas` list on each DB (only schemas with visible
    tables the current user can read), matching the per-DB `/api/database/:id/schemas`
    response. Lets clients avoid N round-trips when populating a database/schema picker.

  * `include_editable_data_model` will only include DBs for which the current user has data model editing
    permissions. (If `include=tables`, this also applies to the list of tables in each DB). Granting those
    permissions to non-admins requires Enterprise Edition code and the advanced-permissions feature; without both,
    this is admin-only.

  * `exclude_uneditable_details` will only include DBs for which the current user can edit the DB details. Has no
    effect unless Enterprise Edition code is available and the advanced-permissions feature is enabled.

  * `include_only_uploadable` will only include DBs into which Metabase can insert new data.

  * `include_stubs` includes stub DBs, which serialization creates for missing databases. Default: `false`.

  * `can-query` will only include DBs for which the current user has query permissions. Default: `false`.

  Independently of these flags, the implementation of [[metabase.models.interface/to-json]] for `:model/Database` in
  [[metabase.warehouses.models.database]] uses the implementation of [[metabase.models.interface/can-write?]] for
  `:model/Database` in [[metabase.warehouses.models.database]] to exclude the `details` field, if the requesting user
  lacks permission to change the database details."
  {:scope api-scope/data-app}
  [_route-params
   {:keys [include include_editable_data_model exclude_uneditable_details include_only_uploadable include_analytics
           include_stubs router_database_id can-query]}
   :- [:map {:closed true}
       [:include                     {:optional true} (mu/with-api-error-message
                                                       [:maybe [:enum "tables" "schemas"]]
                                                       (deferred-tru "include must be either empty, ''tables'', or ''schemas''"))]
       [:include_analytics           {:default false} [:maybe :boolean]]
       [:include_stubs               {:default false} [:maybe :boolean]]
       [:include_editable_data_model {:default false} [:maybe :boolean]]
       [:exclude_uneditable_details  {:default false} [:maybe :boolean]]
       [:include_only_uploadable     {:default false} [:maybe :boolean]]
       [:router_database_id          {:optional true} [:maybe ms/PositiveInt]]
       [:can-query                   {:optional true} [:maybe :boolean]]]]
  (let [include-tables?                 (= include "tables")
        include-schemas?                (= include "schemas")
        only-editable?                  (or include_only_uploadable exclude_uneditable_details)
        db-list-res                     (or (dbs-list :include-tables?                 include-tables?
                                                      :include-schemas?                include-schemas?
                                                      :include-editable-data-model?    include_editable_data_model
                                                      :exclude-uneditable-details?     only-editable?
                                                      :include-analytics?              include_analytics
                                                      :include-stubs?                  include_stubs
                                                      :include-only-uploadable?        include_only_uploadable
                                                      :router-database-id              router_database_id
                                                      :can-query?                      can-query)
                                            [])]
    {:data  db-list-res
     :total (count db-list-res)}))

;;; --------------------------------------------- GET /api/database/:id ----------------------------------------------

(mu/defn- expanded-schedules [db :- (ms/InstanceOf :model/Database)]
  {:metadata_sync      (u.cron/cron-string->schedule-map (:metadata_sync_schedule db))
   :cache_field_values (some-> (:cache_field_values_schedule db) u.cron/cron-string->schedule-map)})

(defn- add-expanded-schedules
  "Add 'expanded' versions of the cron schedules strings for DB in a format that is appropriate for frontend
  consumption."
  [db]
  (assoc db :schedules (expanded-schedules db)))

(defn- filter-sensitive-fields
  [fields]
  (remove #(= :sensitive (:visibility_type %)) fields))

(defn- apply-sandbox-column-filter
  "Remove from each table in `tables` the fields that the current user's column-restricting sandbox hides.
  No-op for OSS and for users with no sandbox on a given table."
  [tables]
  (let [fields-by-table (into {} (map (juxt :id :fields)) tables)
        filtered        (schema.table/batch-filter-sandboxed-fields fields-by-table)]
    (mapv (fn [t] (assoc t :fields (get filtered (:id t) (:fields t)))) tables)))

(defn- get-database-hydrate-include
  "If URL param `?include=` was passed to `GET /api/database/:id`, hydrate the Database appropriately."
  [db include]
  (if-not include
    db
    (-> (case include
          "tables"        (t2/hydrate db :tables)
          "tables.fields" (t2/hydrate db [:tables [:fields [:target :has_field_values] :has_field_values]]))
        (update :tables (fn [tables]
                          (cond->> tables
                            ; filter hidden tables
                            true                        (#(t2/hydrate % :can_read))
                            true                        (filter (every-pred #(not= :hidden (:data_layer %)) mi/can-read?))
                            true                        (map (fn [table] (update table :schema str)))
                            ; filter hidden fields
                            (= include "tables.fields") (map #(update % :fields filter-sensitive-fields))
                            ; filter columns the user's column-restricting sandbox hides
                            (= include "tables.fields") apply-sandbox-column-filter))))))

(mu/defn- check-database-exists
  ([id :- ms/PositiveInt] (check-database-exists id {}))
  ([id :- ms/PositiveInt
    {:keys [include-destination-databases?]}
    :- [:map {:closed true}
        [:include-destination-databases? {:optional true :default false} ms/MaybeBooleanValue]]]
   (api/check-404 (if (and include-destination-databases? api/*is-superuser?*)
                    (warehouses-rest.db/database-exists? id)
                    (warehouses-rest.db/non-destination-database-exists? id)))))

(defn- present-database
  "Get a single Database with `id`."
  [db {:keys [include include-editable-data-model?]}]
  (cond-> db
    true                         (t2/hydrate :router_user_attribute :router_anonymous_access_granted)
    true                         add-expanded-schedules
    true                         (get-database-hydrate-include include)
    true                         add-can-upload
    include-editable-data-model? check-db-data-model-perms
    (mi/can-write? (t2/hydrate db :can_write))           (assoc :can-manage true)))

;; Plain `def`s rather than `mr/def`s for the schemas below: a registered query schema documents no params in the
;; OpenAPI spec, and a registered body schema becomes a named component of it.

(def ^:private GetDatabaseQuery
  "The query params of `GET /api/database/:id`, which `GET /api/database/by-name` takes too."
  [:map {:closed true}
   [:include {:optional true} [:maybe [:enum "tables" "tables.fields"]]]
   [:include_editable_data_model {:optional true} ms/MaybeBooleanValue]
   [:exclude_uneditable_details {:optional true} ms/MaybeBooleanValue]])

(defn- fetch-database
  "The Database with `id`, presented as `GET /api/database/:id` returns it."
  [id {:keys [include include_editable_data_model exclude_uneditable_details]}]
  (present-database
   (warehouses/get-database id {:include-editable-data-model? include_editable_data_model
                                :exclude-uneditable-details? exclude_uneditable_details
                                :include-destination-databases? true})
   {:include include
    :include-editable-data-model? include_editable_data_model
    :exclude-uneditable-details? exclude_uneditable_details}))

(defn- database-id-by-name
  "The id of the Database named `db-name` that is not a routing destination, which serialization never names. See
  [[api/read-check-named]] for `write?` and what it throws."
  [db-name write?]
  ;; the name is compared again here: the collation of a MySQL or MariaDB app DB ignores case and trailing spaces
  (:id (api/read-check-named (filterv #(= db-name (:name %)) (warehouses-rest.db/databases-named db-name))
                             write?
                             (tru "More than one Database has this name."))))

(def ^:private by-name-entry
  "The entry of the query param naming a Database by its name."
  [:db ms/NonBlankString])

(def ^:private ByNameQuery
  "The query params naming a Database, and nothing else."
  [:map {:closed true} by-name-entry])

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/by-name"
  "Get the Database named `db`, as `GET /api/database/:id` does, taking its query params too. A name names only a
  Database the user can read and never a routing destination, as in serialization; when several share it, the oldest."
  {:scope api-scope/data-app}
  [_route-params
   {:keys [db] :as query-params} :- (conj GetDatabaseQuery by-name-entry)]
  (fetch-database (database-id-by-name db false) query-params))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id"
  "Get a single Database with `id`. Optionally pass `?include=tables` or `?include=tables.fields` to include the Tables
  belonging to this database, or the Tables and Fields, respectively. If the requestor has write permissions for the
  DB
   (i.e. is an admin or has data model permissions), then certain inferred secret values will also be included in the
   returned details (see [[metabase.secrets.models.secret/expand-db-details-inferred-secret-values]] for full details).

   Passing include_editable_data_model will only return tables for which the current user has data model editing
   permissions. Granting data model permissions to non-admins requires Enterprise Edition code and a token with the
   advanced-permissions feature; without both, this is admin-only. In addition, if the user has no data access for the
   DB (aka block permissions), it will return only the DB name, ID and tables, with no additional metadata.

   Independently of these flags, the implementation of [[metabase.models.interface/to-json]] for `:model/Database` in
   [[metabase.warehouses.models.database]] uses the implementation of [[metabase.models.interface/can-write?]] for `:model/Database`
   in [[metabase.warehouses.models.database]] to exclude the `details` field, if the requesting user lacks permission to change the
   database details."
  {:scope api-scope/data-app}
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   query-params :- GetDatabaseQuery]
  (fetch-database id query-params))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/usage_info"
  "Get usage info for a database.
  Returns a map with keys are models and values are the number of entities that use this database."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  (check-database-exists id)
  (first (warehouses-rest.db/database-usage-counts id)))

(def ^:private max-anonymously-reachable
  "How many rows `GET /api/database/:id/anonymous-reach` returns."
  100)

(mr/def ::anonymously-reachable-entity
  [:map {:closed true}
   [:id
    {:description "Id of the published card (question, model or metric), dashboard or document."}
    [:or ::lib.schema.id/card ::lib.schema.id/dashboard ::documents.schema/document.id]]
   [:model
    {:description "What kind of thing it is, in the same vocabulary search and collection items use."}
    [:enum "card" "dataset" "metric" "dashboard" "document"]]
   [:name
    {:description "Its name, as an admin would recognise it."}
    :string]
   [:surfaces
    {:description (str "The anonymous surfaces through which it reaches this database: a public link, a published"
                       " guest embed, or both.")}
    [:sequential {:min 1} [:enum "guest-embed" "public-link"]]]
   [:reaches_indirectly
    {:description (str "True where the connection to this database is not self-evident: nothing this entity shows"
                       " is saved against the database, and it reaches it by running a question's query to fill a"
                       " filter's value list.")}
    :boolean]])

(mr/def ::anonymous-reach
  [:map {:closed true}
   [:total
    {:description "How many anonymously reachable entities reach this database."}
    ms/IntGreaterThanOrEqualToZero]
   [:data
    {:description (str "The first " max-anonymously-reachable " of those entities by name. `total` says how many there"
                       " are in all.")}
    [:sequential ::anonymously-reachable-entity]]])

(defn- present-anonymously-reachable-entity
  "One row of the anonymous-reach response."
  [{:keys [id model surfaces indirect?], entity-name :name}]
  {:id                 id
   :model              model
   :name               entity-name
   :surfaces           (vec (sort (map u/qualified-name surfaces)))
   :reaches_indirectly indirect?})

(api.macros/defendpoint :get "/:id/anonymous-reach" :- ::anonymous-reach
  "The public links and published guest embeds through which anonymous traffic can get data from this database."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::lib.schema.id/database]]]
  (api/check-superuser)
  (check-database-exists id)
  (let [reachable (public-sharing/anonymously-reachable-entities id)]
    {:total (count reachable)
     :data  (mapv present-anonymously-reachable-entity (take max-anonymously-reachable reachable))}))

;;; ----------------------------------------- GET /api/database/:id/metadata -----------------------------------------

;; Since the normal `:id` param in the normal version of the endpoint will never match with negative numbers
(defn- db-metadata [id include-hidden? include-sensitive-fields? include-editable-data-model? remove_inactive? skip-fields?]
  (let [db (-> (warehouses/get-database id {:include-editable-data-model? include-editable-data-model?})
               ((if skip-fields?
                  #(t2/hydrate % [:tables :segments :metrics])
                  #(t2/hydrate % [:tables [:fields :has_field_values [:target :has_field_values]] :segments :metrics]))))
        db (if include-editable-data-model?
             ;; We need to check data model perms after hydrating tables, since this will also filter out tables for
             ;; which the *current-user* does not have data model perms
             (check-db-data-model-perms db)
             db)
        ;; Filter out columns hidden by the current user's column-restricting sandbox source card. No-op for
        ;; non-sandboxed users.
        db (if skip-fields?
             db
             (update db :tables apply-sandbox-column-filter))]
    (-> db
        (update :tables (if include-hidden? identity (partial remove #(= :hidden (:data_layer %)))))
        (update :tables (fn [tables]
                          (let [sensitive-table-ids (schema.table/sensitive-fields-table-ids include-sensitive-fields? tables)]
                            (for [table tables]
                              (cond-> table
                                (not (sensitive-table-ids (:id table))) (m/update-existing :fields filter-sensitive-fields))))))
        (update :tables (fn [tables]
                          (if-not include-editable-data-model?
                            ;; If we're filtering by data model perms, table perm checks were already done by
                            ;; check-db-data-model-perms
                            (mi/readable tables)
                            tables)))
        (update :tables (fn [tables]
                          (let [readable (into #{} (map :id) (mi/readable (mapcat :segments tables)))]
                            (for [table tables]
                              (update table :segments (partial filter #(contains? readable (:id %))))))))
        (update :tables (fn [tables]
                          (for [table tables]
                            (update table :schema str))))
        (update :tables (if remove_inactive?
                          (fn [tables]
                            (filter :active tables))
                          identity)))))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/metadata"
  "Get metadata about a `Database`, including all of its `Tables` and `Fields`. Returns DB, fields, and field values.
  By default only non-hidden tables are returned. Passing include_hidden=true includes them.

  Passing include_sensitive_fields=true includes fields with visibility_type sensitive, for tables whose data model the
  current user can edit.

  Passing include_editable_data_model will only return tables for which the current user has data model editing
  permissions. Granting data model permissions to non-admins requires Enterprise Edition code and a token with the
  advanced-permissions feature; without both, this is admin-only. In addition, if the user has no data access for the
  DB (aka block permissions), it will return only the DB name, ID and tables, with no additional metadata."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [include_hidden include_sensitive_fields include_editable_data_model remove_inactive skip_fields]}
   :- [:map {:closed true}
       [:include_hidden              {:default false} [:maybe ms/BooleanValue]]
       [:include_sensitive_fields    {:default false} [:maybe ms/BooleanValue]]
       [:include_editable_data_model {:default false} [:maybe ms/BooleanValue]]
       [:remove_inactive             {:default false} [:maybe ms/BooleanValue]]
       [:skip_fields                 {:default false} [:maybe ms/BooleanValue]]]]
  (db-metadata id
               include_hidden
               include_sensitive_fields
               include_editable_data_model
               remove_inactive
               skip_fields))

;;; ----------------------------------------- GET /api/database/:id/inventory -----------------------------------------

(mr/def ::inventory
  [:map {:closed true}
   [:inventory         {:description "The compressed text inventory of the schemas, tables and columns."} :string]
   [:schemas           {:description "Number of schemas in the inventory."} :int]
   [:tables            {:description "Number of tables in the inventory."} :int]
   [:entries           {:description "Number of table lines in the text. One line can stand for many tables."} :int]
   [:estimated_tokens  {:description "Length of the text in characters, divided by four."} :int]
   [:signatures_folded {:description "True when column types were left out to fit max-tokens."} :boolean]
   [:schemas_folded    {:description "Number of schemas whose tables were folded to one line to fit max-tokens."} :int]
   [:truncated         {:description "True when lines were cut from the end to fit max-tokens."} :boolean]
   [:structure         {:optional    true
                        :description (str "With include-structure: the schema groups and table families behind the text. A schema "
                                          "that the text writes as differences from a base has all its families here, so "
                                          "there can be more families than entries.")}
    [:map {:closed true}
     [:schema_groups
      [:sequential
       [:map {:closed true}
        [:schemas  {:description "The schemas that have exactly these table families."} [:sequential :string]]
        [:families [:sequential ::inventory-family]]]]]]]])

(mr/def ::inventory-table-ref
  [:map {:closed true}
   [:id     ::lib.schema.id/table]
   [:schema [:maybe :string]]
   [:name   :string]])

(mr/def ::inventory-family
  [:map {:closed true}
   [:template         {:description "The line of the text inventory that stands for these tables."} :string]
   [:tables           {:description "Number of tables of the family in one schema."} :int]
   [:members          {:description "The first, middle and last table by name. The first is the representative."}
    [:sequential ::inventory-table-ref]]
   [:copies           {:description "The representative table in up to two other schemas of the group."}
    [:sequential ::inventory-table-ref]]
   [:columns          {:description "The columns of the representative table."}
    [:sequential
     [:map {:closed true}
      [:name           :string]
      [:base_type      :string]
      [:semantic_type  {:optional true} :string]
      [:pk             {:optional    true
                        :description (str "True for a primary key declared in the database or marked as an entity key "
                                          "in Metabase.")}
       :boolean]
      [:database_is_pk {:optional    true
                        :description (str "True only for a primary key declared in the database. Many warehouses do "
                                          "not enforce it.")}
       :boolean]
      [:pk_enforced    {:optional    true
                        :description "Whether the warehouse enforces this primary key, when known from table constraints."}
       :boolean]
      [:fk_target      {:optional true}
       [:map {:closed true}
        [:table_id ::lib.schema.id/table]
        [:schema   [:maybe :string]]
        [:table    :string]
        [:field    :string]]]]]]
   [:estimated_rows          {:optional true, :description "Sum of the row estimates of the tables in one schema."} :int]
   [:estimated_bytes         {:optional true, :description "Sum of the byte size estimates of the tables in one schema."} :int]
   [:table_type              {:optional true, :description "Normalized physical relation type of the representative table."} :string]
   [:database_require_filter {:optional true, :description "True when queries against the representative table require a partition filter."} :boolean]
   [:entity_type             {:optional true} :string]
   [:data_layer              {:optional true} :string]
   [:data_authority          {:optional true} :string]
   [:data_source             {:optional true} :string]
   [:transform_target        {:optional true} :boolean]])

(defn- inventory-tables
  "The Tables of Database `id` that the current user can read, each with the `:fields` the user can see."
  [id include-hidden?]
  (let [tables           (cond->> (mi/readable (warehouses-rest.db/active-tables-for-database id))
                           (not include-hidden?) (remove #(= :hidden (:data_layer %)))
                           true                  vec)
        table-ids        (mapv :id tables)
        fields           (warehouses-rest.db/active-top-level-fields-for-tables table-ids)
        constraints      (warehouses-rest.db/table-constraints-for-tables table-ids)
        pk-enforced      (into {}
                               (keep (fn [{:keys [table_id constraint_type is_enforced]}]
                                       (when (and (= "primary_key" constraint_type)
                                                  (boolean? is_enforced))
                                         [table_id is_enforced])))
                               constraints)
        id->table        (m/index-by :id tables)
        ;; a foreign key to a field the user cannot see has no target here
        id->target       (into {}
                               (map (fn [{field-id :id, :keys [table_id], field-name :name}]
                                      (let [table (id->table table_id)]
                                        [field-id {:table_id table_id
                                                   :schema   (:schema table)
                                                   :table    (:name table)
                                                   :field    field-name}])))
                               fields)
        table-id->fields (group-by :table_id
                                   (for [field fields]
                                     (m/assoc-some field
                                                   :fk_target   (id->target (:fk_target_field_id field))
                                                   :pk_enforced (when (:database_is_pk field)
                                                                  (get pk-enforced (:table_id field))))))]
    (apply-sandbox-column-filter
     (for [table tables]
       (assoc table :fields (get table-id->fields (:id table) []))))))

(api.macros/defendpoint :get "/:id/inventory" :- ::inventory
  "A compressed text inventory of the schemas, tables and columns of a `Database`, made to fit in the context window
  of an LLM. It holds the same structure as `GET /api/database/:id/metadata` in far fewer tokens: tables with the same
  columns whose names differ only in a number or a date are written as one template, schemas with the same tables
  are written once, and similar schemas are written as differences from a shared base.

  Only tables the current user can read are included, without sensitive columns. Hidden tables are left out unless
  `include-hidden=true`.

  When the text is longer than `max-tokens`, column types are left out first (`signatures_folded`), then the longest
  schemas are folded to one line of table names each (`schemas_folded`), then lines are cut from the end
  (`truncated`).

  With `include-structure=true` the response also has `structure`: the same schema groups and table families as data,
  each family with a representative table, its columns and keys, and the row estimate. It is never cut."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::lib.schema.id/database]]
   {:keys [include-hidden include-structure max-tokens]}
   :- [:map {:closed true}
       [:include-hidden    {:default false} [:maybe ms/BooleanValue]]
       [:include-structure {:default false} [:maybe ms/BooleanValue]]
       [:max-tokens        {:default warehouses-rest.inventory/default-max-tokens} ms/PositiveInt]]]
  (let [db (warehouses/get-database id)]
    (warehouses-rest.inventory/inventory (:name db)
                                         (inventory-tables id (boolean include-hidden))
                                         :max-tokens max-tokens
                                         :structure? (boolean include-structure))))

;;; ------------------------------------------ GET /api/database/:id/catalog ------------------------------------------

(mr/def ::catalog-fk-target
  [:map {:closed true}
   [:table_id ::lib.schema.id/table]
   [:schema   [:maybe :string]]
   [:table    :string]
   [:column   :string]])

(mr/def ::catalog-constraint
  [:map {:closed true}
   [:name            [:maybe :string]]
   [:constraint_type [:enum "primary_key" "unique" "foreign_key" "check"]]
   [:columns         [:sequential :string]]
   [:target_schema   [:maybe :string]]
   [:target_table    [:maybe :string]]
   [:target_columns  [:maybe [:sequential :string]]]
   [:check_clause    [:maybe :string]]
   [:is_enforced     [:maybe :boolean]]
   [:is_rely         [:maybe :boolean]]])

(mr/def ::catalog-capability-status
  [:map {:closed true}
   [:status      [:enum "available" "unavailable" "unsupported"]]
   [:source_view [:maybe :string]]
   [:reason      [:maybe :string]]])

(mr/def ::catalog-governance-tag
  [:map {:closed true}
   [:key   :string]
   [:value [:maybe :string]]])

(mr/def ::catalog-most-common-value
  [:map {:closed true}
   [:value     :any]
   [:frequency number?]])

(mr/def ::catalog-column-stats
  [:map {:closed true}
   [:null_fraction           {:optional true} [:maybe number?]]
   [:distinct_count_estimate {:optional true} [:maybe number?]]
   [:most_common_values      {:optional true} [:maybe [:sequential ::catalog-most-common-value]]]
   [:min_value               {:optional true} :any]
   [:max_value               {:optional true} :any]
   [:histogram_bounds        {:optional true} [:maybe [:sequential :any]]]
   [:native_enum_values      {:optional true} [:maybe [:sequential :string]]]
   [:default_expression      {:optional true} [:maybe :string]]
   [:compressed_bytes        {:optional true} [:maybe :int]]
   [:uncompressed_bytes      {:optional true} [:maybe :int]]
   [:check_definitions       {:optional true} [:maybe [:sequential :string]]]])

(mr/def ::catalog-field-governance
  [:map {:closed true}
   [:tags             {:optional true} [:sequential ::catalog-governance-tag]]
   [:is_masked        {:optional true} [:maybe :boolean]]
   [:policy_name      {:optional true} [:maybe :string]]
   [:masking_function {:optional true} [:maybe :string]]
   [:policy_tags      {:optional true} [:sequential :string]]])

(mr/def ::catalog-observed-join
  [:map {:closed true}
   [:target_schema   {:optional true} [:maybe :string]]
   [:target_table    :string]
   [:local_columns   {:optional true} [:sequential :string]]
   [:target_columns  {:optional true} [:sequential :string]]
   [:query_count_30d {:optional true} [:maybe :int]]])

(mr/def ::catalog-table-usage
  [:map {:closed true}
   [:external_read_count_30d  {:optional true} [:maybe :int]]
   [:distinct_query_users_30d {:optional true} [:maybe :int]]
   [:last_queried_at          {:optional true} [:maybe :string]]
   [:last_updated_at          {:optional true} [:maybe :string]]
   [:live_tuple_estimate      {:optional true} [:maybe :int]]
   [:last_analyzed_at         {:optional true} [:maybe :string]]
   [:observed_joins           {:optional true} [:sequential ::catalog-observed-join]]
   [:observed_filter_columns  {:optional true} [:sequential :string]]
   [:observed_read_columns    {:optional true} [:map-of [:or :keyword :string] :int]]])

(mr/def ::catalog-table-lineage
  [:map {:closed true}
   [:upstream_tables   {:optional true} [:sequential :string]]
   [:downstream_tables {:optional true} [:sequential :string]]])

(mr/def ::catalog-table-governance
  [:map {:closed true}
   [:tags                  {:optional true} [:sequential ::catalog-governance-tag]]
   [:has_row_access_policy {:optional true} [:maybe :boolean]]
   [:policy_names          {:optional true} [:sequential :string]]])

(mr/def ::catalog-field
  [:map {:closed true}
   [:id                         ::lib.schema.id/field]
   [:parent_id                  [:maybe ::lib.schema.id/field]]
   [:name                       :string]
   [:display_name               [:maybe :string]]
   [:nfc_path                   [:maybe [:sequential :string]]]
   [:description                [:maybe :string]]
   [:database_type              [:maybe :string]]
   [:base_type                  :string]
   [:effective_type             [:maybe :string]]
   [:coercion_strategy          [:maybe :string]]
   [:semantic_type              [:maybe :string]]
   [:position                   [:maybe :int]]
   [:database_position          [:maybe :int]]
   [:database_is_pk             :boolean]
   [:database_is_nullable       [:maybe :boolean]]
   [:database_required          [:maybe :boolean]]
   [:database_indexed           [:maybe :boolean]]
   [:database_partitioned       [:maybe :boolean]]
   [:database_is_auto_increment [:maybe :boolean]]
   [:database_is_generated      [:maybe :boolean]]
   [:database_default           [:maybe :string]]
   [:visibility_type            [:maybe :string]]
   [:preview_display            [:maybe :boolean]]
   [:fk_target_field_id         [:maybe ::lib.schema.id/field]]
   [:fk_target                  [:maybe ::catalog-fk-target]]
   [:last_analyzed              [:maybe ms/TemporalInstant]]
   [:fingerprint                [:maybe ::lib.schema.metadata.fingerprint/fingerprint]]
   [:has_field_values           [:maybe :string]]
   [:values                     [:maybe ms/FieldValues]]
   [:column_stats               [:maybe ::catalog-column-stats]]
   [:governance                 [:maybe ::catalog-field-governance]]])

(mr/def ::catalog-table
  [:map {:closed true}
   [:id                      ::lib.schema.id/table]
   [:schema                  [:maybe :string]]
   [:name                    :string]
   [:display_name            [:maybe :string]]
   [:description             [:maybe :string]]
   [:entity_type             [:maybe :string]]
   [:table_type              [:maybe :string]]
   [:view_definition         [:maybe :string]]
   [:estimated_row_count     [:maybe :int]]
   [:estimated_bytes         [:maybe :int]]
   [:table_last_altered_at   [:maybe ms/TemporalInstant]]
   [:database_require_filter [:maybe :boolean]]
   [:partition_by            [:maybe :string]]
   [:clustering_columns      [:maybe [:sequential :string]]]
   [:view_count              [:maybe :int]]
   [:data_layer              [:maybe :string]]
   [:data_authority          [:maybe :string]]
   [:data_source             [:maybe :string]]
   [:transform_target        [:maybe :boolean]]
   [:is_writable             [:maybe :boolean]]
   [:table_stats             [:maybe :map]]
   [:usage                   [:maybe ::catalog-table-usage]]
   [:lineage                 [:maybe ::catalog-table-lineage]]
   [:governance              [:maybe ::catalog-table-governance]]
   [:constraints             [:sequential ::catalog-constraint]]
   [:fields                  [:sequential ::catalog-field]]])

(mr/def ::catalog
  [:map {:closed true}
   [:id                     ::lib.schema.id/database]
   [:name                   :string]
   [:engine                 :string]
   [:timezone               [:maybe :string]]
   [:initial_sync_status    [:maybe :string]]
   [:has_fingerprints       {:description "True when at least one returned Field has a stored Stage 1B fingerprint."}
    :boolean]
   [:internals_collected_at {:description "Timestamp when Stage 1B warehouse catalog internals were last collected."}
    [:maybe ms/TemporalInstant]]
   [:capabilities           {:description "Stage 1B system-catalog capability availability map for this Database."}
    [:maybe [:map-of [:or :keyword :string] ::catalog-capability-status]]]
   [:tables                 [:sequential ::catalog-table]]])

(defn- catalog-response
  "Build the lossless catalog response for Database `db`."
  [db include-hidden? include-field-values?]
  (let [tables           (cond->> (mi/readable (warehouses-rest.db/active-tables-for-database (:id db)))
                           (not include-hidden?) (remove #(= :hidden (:data_layer %)))
                           true                  vec)
        table-ids        (mapv :id tables)
        fields           (warehouses-rest.db/active-catalog-fields-for-tables table-ids)
        table-id->fields (group-by :table_id fields)
        tables-w-fields  (apply-sandbox-column-filter
                          (for [table tables]
                            (assoc table :fields (get table-id->fields (:id table) []))))
        surviving-fids   (into []
                               (comp (mapcat (comp warehouses-rest.catalog/prune-orphaned-nested-fields :fields))
                                     (map :id)
                                     (distinct))
                               tables-w-fields)
        constraints      (warehouses-rest.db/table-constraints-for-tables table-ids)
        field-values     (if (and include-field-values? (seq surviving-fids))
                           (warehouses-rest.db/full-field-values-for-fields surviving-fids)
                           [])
        db-internals     (warehouses-rest.db/database-internals-for-database (:id db))
        table-internals  (if (seq table-ids)
                           (warehouses-rest.db/table-internals-for-tables table-ids)
                           [])
        field-internals  (if (seq surviving-fids)
                           (warehouses-rest.db/field-internals-for-fields surviving-fids)
                           [])]
    (warehouses-rest.catalog/catalog db tables-w-fields constraints field-values
                                     {:database-internals   db-internals
                                      :table-internals-rows table-internals
                                      :field-internals-rows field-internals})))

(api.macros/defendpoint :get "/:id/catalog" :- ::catalog
  "Complete, unfolded, zero-drop metadata catalog of a `Database` from the Metabase application database.

  Returns every readable active Table (with Stage 1A relation type, view SQL definition, storage/layout metadata, and
  table constraints) and every visible active Field (including nested Fields with `parent_id` and `nfc_path`, Stage 1B
  fingerprints, and inline cached FieldValues when the list has at most 200 distinct values). Hidden tables are left
  out unless `include-hidden=true`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::lib.schema.id/database]]
   {:keys [include-hidden include-field-values]}
   :- [:map {:closed true}
       [:include-hidden       {:default false} [:maybe ms/BooleanValue]]
       [:include-field-values {:default true}  [:maybe ms/BooleanValue]]]]
  (let [db (warehouses/get-database id)]
    (catalog-response db (boolean include-hidden) (boolean include-field-values))))

;;; --------------------------------- GET /api/database/:id/autocomplete_suggestions ---------------------------------

(defn- autocomplete-tables [db-id like-pattern limit]
  (warehouses-rest.db/autocomplete-tables db-id like-pattern limit))

(defn- autocomplete-cards
  "Returns cards that match the search string in the given database, ordered by id.
  `search-card-slug` should be in a format like '123-foo-bar' or '123' or 'foo-bar', where 123 is the card ID
   and foo-bar is a prefix of the card name converted into a slug.

   If the search string contains a number like '123' we match that as a prefix against the card IDs.
   If the search string contains a number at the start AND text like '123-foo' we match do an exact match on card ID, and a substring match on the card name.
   If the search string does not start with a number, and is text like 'foo' we match that as a substring on the card name."
  [database-id search-card-slug include-dashboard-questions?]
  (warehouses-rest.db/autocomplete-cards database-id search-card-slug include-dashboard-questions?))

(defn- autocomplete-fields [db-id like-pattern limit]
  (warehouses-rest.db/autocomplete-fields db-id like-pattern limit))

(defn- autocomplete-results [tables fields limit]
  (let [tbl-count   (count tables)
        fld-count   (count fields)
        take-tables (min tbl-count (- limit (/ fld-count 2)))
        take-fields (- limit take-tables)]
    (concat (for [{table-name :name} (take take-tables tables)]
              [table-name "Table"])
            (for [{:keys [table_name base_type semantic_type name]} (take take-fields fields)]
              [name (str table_name
                         " "
                         base_type
                         (when semantic_type
                           (str " " semantic_type)))]))))

(defn- autocomplete-suggestions
  "`like-pattern` is a `LIKE` right-hand side (see [[funnysql.util/like-substring]] and [[funnysql.util/like-prefix]]) matched against
  lowercased table and field names."
  [db-id like-pattern]
  (let [limit  50
        tables (mi/readable (autocomplete-tables db-id like-pattern limit))
        fields (readable-fields-only (autocomplete-fields db-id like-pattern limit))]
    (autocomplete-results tables fields limit)))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/autocomplete_suggestions"
  "Return a list of autocomplete suggestions for a given `prefix`, or `substring`. Should only specify one, but
  `substring` will have priority if both are present.

  This is intended for use with the ACE Editor when the User is typing raw SQL. Suggestions include matching `Tables`
  and `Fields` in this `Database`.

  Tables are returned in the format `[table_name \"Table\"]`;
  When Fields have a semantic_type, they are returned in the format `[field_name \"table_name base_type semantic_type\"]`
  When Fields lack a semantic_type, they are returned in the format `[field_name \"table_name base_type\"]`"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [prefix substring]} :- [:map {:closed true}
                                  [:prefix    {:optional true} [:maybe ms/NonBlankString]]
                                  [:substring {:optional true} [:maybe ms/NonBlankString]]]]
  (api/read-check (warehouses/get-database id))
  (when (and (str/blank? prefix) (str/blank? substring))
    (throw (ex-info (tru "Must include prefix or search") {:status-code 400})))
  (try
    {:status  200
     ;; Presumably user will repeat same prefixes many times writing the query,
     ;; so let them cache response to make autocomplete feel fast. 60 seconds
     ;; is not enough to be a nuisance when schema or permissions change. Cache
     ;; is user-specific since we're checking for permissions.
     :headers {"Cache-Control" "public, max-age=60"
               "Vary"          "Cookie"}
     :body    (cond
                substring (autocomplete-suggestions id (funnysql.util/like-substring substring))
                prefix    (autocomplete-suggestions id (funnysql.util/like-prefix prefix)))}
    (catch Throwable e
      (log/warnf "Error with autocomplete: %s" (ex-message e)))))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/card_autocomplete_suggestions"
  "Return a list of `Card` autocomplete suggestions for a given `query` in a given `Database`.

  This is intended for use with the ACE Editor when the User is typing in a template tag for a `Card`, e.g. {{#...}}."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [query include_dashboard_questions]} :- [:map {:closed true}
                                                   [:query                       ms/NonBlankString]
                                                   [:include_dashboard_questions {:optional true} ms/BooleanValue]]]
  (api/read-check (warehouses/get-database id))
  (try
    (->> (autocomplete-cards id query include_dashboard_questions)
         mi/readable
         (map #(select-keys % [:id :name :type :collection_name])))
    (catch Throwable e
      (log/warnf "Error with autocomplete: %s" (ex-message e)))))

;;; ------------------------------------------ GET /api/database/:id/fields ------------------------------------------

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/fields"
  "Get a list of all `Fields` in `Database`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (warehouses/get-database id)
  (let [fields (mi/readable (-> (warehouses-rest.db/non-sensitive-fields-for-tables (warehouses-rest.db/table-ids-for-database id))
                                (t2/hydrate :table)))]
    (for [{:keys [id name display_name table table_id base_type semantic_type]} fields]
      {:id            id
       :name          name
       :display_name  display_name
       :base_type     base_type
       :semantic_type semantic_type
       :table_name    (:name table)
       :table_id      table_id
       :schema        (:schema table "")})))

;;; ----------------------------------------- GET /api/database/:id/idfields -----------------------------------------

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/idfields"
  "Get a list of all primary key `Fields` for `Database`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [include_editable_data_model]} :- [:map {:closed true}
                                             [:include_editable_data_model {:default false} [:maybe ms/BooleanValue]]]]
  (let [db-perm-check (if include_editable_data_model check-db-data-model-perms api/read-check)
        _             (db-perm-check (warehouses/get-database id {:include-editable-data-model? true}))
        fields        (-> (database/pk-fields {:id id})
                          (t2/hydrate :table))
        fields        (if include_editable_data_model
                        (let [table-ids (into #{} (map :id) (schema.table/filter-tables-by-data-model-perms
                                                             (distinct (map :table fields))))]
                          (filter (comp table-ids :table_id) fields))
                        (mi/readable fields))]
    (sort-by (comp u/lower-case-en :name :table) fields)))

;;; ----------------------------------------------- POST /api/database -----------------------------------------------

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Add a new `Database`."
  [_route-params
   _query-params
   {:keys [name engine details is_full_sync is_on_demand schedules auto_run_queries cache_ttl connection_source]
    :as   body}
   :- [:map {:closed true}
       [:name              ms/NonBlankString]
       [:engine            DBEngine]
       [:details           ::warehouses.schema/database.connection-details]
       [:is_full_sync      {:default true}   [:maybe ms/BooleanValue]]
       [:is_on_demand      {:default false}  [:maybe ms/BooleanValue]]
       [:schedules         {:optional true}  [:maybe sync.schedules/ExpandedSchedulesMap]]
       [:auto_run_queries  {:optional true}  [:maybe :boolean]]
       [:cache_ttl         {:optional true}  [:maybe ms/PositiveInt]]
       [:connection_source {:default :admin} [:maybe [:enum :admin :setup]]]
       [:is_stub           {:optional true}  [:maybe :boolean]]]]
  (api/check-superuser)
  (when (true? (:is_stub body))
    (throw (ex-info (tru "is_stub may not be set via the API")
                    {:status-code 400})))
  (when cache_ttl
    (api/check (premium-features/enable-cache-granular-controls?)
               [402 (tru (str "The cache TTL database setting is only enabled if you have a premium token with the "
                              "cache granular controls feature."))]))
  (let [details-or-error (warehouses/test-connection-details engine details)
        valid?           (not= (:valid details-or-error) false)]
    (if valid?
      ;; no error, proceed with creation. If record is inserted successfully, publish a `:database-create` event.
      ;; Throw a 500 if nothing is inserted
      (u/prog1 (api/check-500 (first (database/create-databases! [(merge
                                                                   {:name         name
                                                                    :engine       engine
                                                                    :details      details-or-error
                                                                    :is_full_sync is_full_sync
                                                                    :is_on_demand is_on_demand
                                                                    :cache_ttl    cache_ttl
                                                                    :creator_id   api/*current-user-id*}
                                                                   (when schedules
                                                                     (sync.schedules/schedule-map->cron-strings schedules))
                                                                   (when (some? auto_run_queries)
                                                                     {:auto_run_queries auto_run_queries}))])))
        (sync/start-initial-sync! <> nil)
        (analytics/track-event! :snowplow/database
                                {:event        :database-connection-successful
                                 :database     (u/qualified-name engine)
                                 :database-id  (u/the-id <>)
                                 :source       connection_source
                                 :dbms-version (:version (driver/dbms-version (keyword engine) (driver.u/lib-database (u/the-id <>))))}))
      ;; failed to connect, return error
      (do
        (analytics/track-event! :snowplow/database
                                {:event    :database-connection-failed
                                 :database (u/qualified-name engine)
                                 :source   connection_source})
        {:status 400
         :body   (dissoc details-or-error :valid)}))))

(defn- upsert-sensitive-fields
  "Replace any sensitive values the client left redacted with the original values.
  `details-key` is the key in the database map to use (e.g., :details or :write_data_details).
  When `engine-changed?` is truthy, the existing details belong to a different driver, so they are not merged into the
  new details (#77480)."
  ([database new-details]
   (upsert-sensitive-fields database new-details :details false))
  ([database new-details details-key]
   (upsert-sensitive-fields database new-details details-key false))
  ([database new-details details-key engine-changed?]
   (when new-details
     (let [existing-details (get database details-key)
           details (reduce
                    (fn [details k]
                      (if (= secret/protected-password (get details k))
                        (m/update-existing details k (constantly (get-in database [details-key k])))
                        details))
                    new-details
                    (database/sensitive-fields-for-db database))]
       (if engine-changed?
         details
         (merge existing-details details))))))

(defn- redact-sensitive-details
  "Redact `database`'s sensitive values in `details` so secrets resolved server-side are never echoed back."
  [database details]
  (reduce (fn [details k]
            (m/update-existing details k (fn [v] (when v secret/protected-password))))
          details
          (database/sensitive-fields-for-db database)))

(defn- test-existing-database-details
  "Like [[warehouses/test-connection-details]], but for `details` that are an edit of the existing `database`."
  [database engine details]
  (let [engine-changed? (not= (keyword engine) (:engine database))
        details         (upsert-sensitive-fields database details :details engine-changed?)]
    ;; testing an existing Database's own engine is fine; we only want to prevent creating new H2/SQLite Databases
    (binding [driver.settings/*allow-testing-h2-connections*     (or (not engine-changed?)
                                                                     driver.settings/*allow-testing-h2-connections*)
              driver.settings/*allow-testing-sqlite-connections* (or (not engine-changed?)
                                                                     driver.settings/*allow-testing-sqlite-connections*)]
      (redact-sensitive-details database (warehouses/test-connection-details engine details)))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/validate"
  "Validate that we can connect to a database given a set of details.

  Pass the `id` of an existing Database to test edited details against it: sensitive values the client left redacted
  are resolved from the stored Database, and its own engine may be tested even when creating new Databases of that
  engine is disallowed."
  ;; TODO - why do we pass the DB in under the key `details`?
  [_route-params
   _query-params
   {{:keys [engine details id]} :details} :- [:map {:closed true}
                                              [:details [:map {:closed true}
                                                         [:engine  DBEngine]
                                                         [:details ::warehouses.schema/database.connection-details]
                                                         [:id {:optional true} [:maybe ms/PositiveInt]]]]]]
  (api/check-superuser)
  (let [database         (when id (api/write-check (warehouses-rest.db/database id)))
        details-or-error (if database
                           (test-existing-database-details database engine details)
                           (warehouses/test-connection-details engine details))]
    ;; details that come back without a `:valid` key at all are... valid!
    (update details-or-error :valid (comp not false?))))

;;; --------------------------------------- POST /api/database/sample_database ----------------------------------------

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/sample_database"
  "Add the sample database as a new `Database`."
  []
  (api/check-superuser)
  (sample-data/extract-and-sync-sample-database!)
  (warehouses-rest.db/sample-database))

;;; --------------------------------------------- PUT /api/database/:id ----------------------------------------------

(def ^:private connection-marker-key->details-column
  {:write-data-connection "write_data_details"
   :admin-connection      "admin_details"})

(defn- validate-overlay-details!
  "Common guardrails for overlay-details (write_data_details, admin_details).
   Throws 400 on violation."
  [existing-database overlay-details
   {:keys [marker-key article+noun hidden-fields-fn]}]
  (let [[article noun] article+noun
        marker-name    (name marker-key)
        column-name    (connection-marker-key->details-column marker-key)
        article-noun   (str article " " noun)]
    (api/check-400 (not (warehouses-rest.db/destination-database-exists-for-router? (:id existing-database)))
                   (tru "Cannot configure {0} connection on a router database" article-noun))
    (when-not (get overlay-details marker-key)
      (throw (ex-info (tru "{0} must be set in {1}" marker-name column-name)
                      {:status-code 400})))
    (when (:destination-database overlay-details)
      (throw (ex-info (tru "destination-database must be false in {0}" column-name)
                      {:status-code 400})))
    (when-let [hidden-fields (not-empty (hidden-fields-fn (keyword (:engine existing-database))))]
      (let [hidden-kws      (into #{} (map keyword) hidden-fields)
            disallowed-keys (filterv #(contains? hidden-kws %) (keys overlay-details))]
        (when (seq disallowed-keys)
          (throw (ex-info (tru "{0} must not contain fields hidden for {1} connections: {2}"
                               column-name noun (str/join ", " (sort (map name disallowed-keys))))
                          {:status-code     400
                           :disallowed-keys disallowed-keys})))))))

(defn- validate-write-data-details!
  "Validates write_data_details guardrails. Throws 400 on violation."
  [existing-database write-data-details]
  (validate-overlay-details!
   existing-database write-data-details
   {:marker-key       :write-data-connection
    :article+noun     ["a" "write"]
    :hidden-fields-fn driver.u/fields-hidden-for-write-data-connection}))

(defn- validate-admin-details!
  "Validates admin_details guardrails. Throws 400 on violation."
  [existing-database admin-details]
  (validate-overlay-details!
   existing-database admin-details
   {:marker-key       :admin-connection
    :article+noun     ["an" "admin"]
    :hidden-fields-fn driver.u/fields-hidden-for-admin-connection}))

(def ^:private UpdateDatabaseBody
  "The body of `PUT /api/database/:id` and `PUT /api/database/by-name`."
  [:map {:closed true}
   [:name               {:optional true} [:maybe ms/NonBlankString]]
   [:engine             {:optional true} [:maybe DBEngine]]
   [:refingerprint      {:optional true} [:maybe :boolean]]
   [:details            {:optional true} [:maybe ::warehouses.schema/database.connection-details]]
   [:write_data_details {:optional true} [:maybe ::warehouses.schema/database.connection-details]]
   [:admin_details      {:optional true} [:maybe ::warehouses.schema/database.connection-details]]
   [:schedules          {:optional true} [:maybe sync.schedules/ExpandedSchedulesMap]]
   [:is_full_sync       {:optional true} [:maybe ms/BooleanValue]]
   [:is_on_demand       {:optional true} [:maybe ms/BooleanValue]]
   [:description        {:optional true} [:maybe :string]]
   [:caveats            {:optional true} [:maybe :string]]
   [:points_of_interest {:optional true} [:maybe :string]]
   [:auto_run_queries   {:optional true} [:maybe :boolean]]
   [:cache_ttl          {:optional true} [:maybe ms/PositiveInt]]
   [:settings           {:optional true} [:maybe ::warehouses.schema/database.local-settings]]
   [:is_stub            {:optional true} [:maybe :boolean]]])

(mu/defn- update-database!
  "Update the Database with `id` from `body`, returning what `PUT /api/database/:id` returns."
  [id :- ::lib.schema.id/database
   {:keys [name engine details write_data_details admin_details is_full_sync is_on_demand description caveats
           points_of_interest schedules auto_run_queries refingerprint cache_ttl settings]
    :as   body} :- UpdateDatabaseBody]
  (when (true? (:is_stub body))
    (throw (ex-info (tru "is_stub may not be set via the API")
                    {:status-code 400})))
  ;; TODO - ensure that custom schedules and let-user-control-scheduling go in lockstep
  (when (some? write_data_details)
    (premium-features/assert-has-any-features [:writable-connection :writable-connection-basic]
                                              (tru "Writable Connection")))
  (when (some? admin_details)
    (premium-features/assert-has-feature :workspaces (tru "Admin Connection")))
  (when (:write-data-connection details)
    (throw (ex-info (tru "write-data-connection must not be set in details")
                    {:status-code 400})))
  (when (:admin-connection details)
    (throw (ex-info (tru "admin-connection must not be set in details")
                    {:status-code 400})))
  (let [existing-database               (api/write-check (warehouses-rest.db/database id))
        _                               (when (database/sample-database-locked? existing-database)
                                          (throw (ex-info (tru "The sample database cannot be edited.")
                                                          {:status-code 400})))
        _                               (api/update-check existing-database body)
        _                               (when write_data_details
                                          (validate-write-data-details! existing-database write_data_details))
        _                               (when admin_details
                                          (validate-admin-details! existing-database admin_details))
        incoming-details                details
        incoming-write-data-details     write_data_details
        incoming-admin-details          admin_details
        engine-changed?                 (some-> engine keyword (not= (:engine existing-database)))
        details-with-secrets            (when incoming-details
                                          (upsert-sensitive-fields existing-database incoming-details :details engine-changed?))
        write-data-details-with-secrets (when  write_data_details
                                          (upsert-sensitive-fields existing-database write_data_details :write_data_details engine-changed?))
        admin-details-with-secrets      (when admin_details
                                          (upsert-sensitive-fields existing-database admin_details :admin_details engine-changed?))
        ;; verify that we can connect to the database if details OR `:engine` have changed.
        details-changed?                (some-> details-with-secrets (not= (:details existing-database)))
        write-details-changed?          (some-> write-data-details-with-secrets (not= (:write_data_details existing-database)))
        admin-details-changed?          (some-> admin-details-with-secrets (not= (:admin_details existing-database)))
        main-conn-error                 (when (or details-changed? engine-changed?)
                                          (warehouses/test-database-connection (or engine (:engine existing-database))
                                                                               (or details-with-secrets (driver.conn/default-details existing-database))))
        write-conn-error                (when (or write-details-changed? engine-changed?)
                                          (let [would-be-database (cond-> existing-database
                                                                    details-with-secrets            (assoc :details details-with-secrets)
                                                                    write-data-details-with-secrets (assoc :write_data_details write-data-details-with-secrets))]
                                            (warehouses/test-database-connection (or engine (:engine would-be-database))
                                                                                 (merge (driver.conn/details-for-exact-type would-be-database :default)
                                                                                        (driver.conn/details-for-exact-type would-be-database :write-data)))))
        admin-conn-error                (when (or admin-details-changed? engine-changed?)
                                          (let [would-be-database (cond-> existing-database
                                                                    details-with-secrets       (assoc :details details-with-secrets)
                                                                    admin-details-with-secrets (assoc :admin_details admin-details-with-secrets))]
                                            (warehouses/test-database-connection (or engine (:engine would-be-database))
                                                                                 (merge (driver.conn/details-for-exact-type would-be-database :default)
                                                                                        (driver.conn/details-for-exact-type would-be-database :admin)))))
        full-sync?                      (some-> is_full_sync boolean)
        on-demand?                      (boolean is_on_demand)]
    (if-let [conn-error (or main-conn-error write-conn-error admin-conn-error)]
      ;; failed to connect, return error
      {:status 400
       :body   conn-error}
      ;; no error, proceed with update
      (let [existing-settings (:settings existing-database)
            ;; Setting names are kebab-case, and readers look them up that way. Normalize once, so a snake_case key
            ;; can't skip the checks below and land beside the real one.
            settings          (some-> settings (update-keys #(keyword (u/->kebab-case-en (clojure.core/name %)))))
            pending-settings  (into {}
                                    ;; upsert settings with a PATCH-style update. `nil` key means unset the Setting.
                                    (remove (fn [[_k v]] (nil? v)))
                                    (merge existing-settings settings))
            updates           (merge
                               ;; TODO - is there really a reason to let someone change the engine on an existing database?
                               ;;       that seems like the kind of thing that will almost never work in any practical way
                               ;; TODO - this means one cannot unset the description. Does that matter?
                               (u/select-keys-when
                                {:name               name
                                 :engine             engine
                                 :details            details-with-secrets
                                 :refingerprint      refingerprint
                                 :is_full_sync       full-sync?
                                 :is_on_demand       on-demand?
                                 :description        description
                                 :caveats            caveats
                                 :points_of_interest points_of_interest
                                 :auto_run_queries   auto_run_queries
                                 :settings           (when (seq settings) pending-settings)}
                                :non-nil #{:name :engine :details :refingerprint :is_full_sync :is_on_demand
                                           :description :caveats :points_of_interest :auto_run_queries :settings})
                               ;; these fields can be nil
                               (when (contains? body :write_data_details)
                                 {:write_data_details write-data-details-with-secrets})
                               (when (contains? body :admin_details)
                                 {:admin_details admin-details-with-secrets})
                               (when schedules
                                 (sync.schedules/schedule-map->cron-strings schedules)))
            pending-db        (merge existing-database updates)
            driver-supports?  (fn [db feature] (driver.u/supports? (driver.u/database->driver db) feature db))]
        (when (some #(and (setting/registered? %) (setting/admin-write-only? %))
                    (keys settings))
          (api/check-superuser))
        (workspaces/check-database-workspace-schema-write! (:database-workspace-schema existing-settings)
                                                           (:database-workspace-schema pending-settings))
        (doseq [setting-kw (database/changed-settings settings existing-settings)]
          (try
            (setting/validate-settable setting-kw)
            (setting/validate-settable-for-db setting-kw pending-db driver-supports?)
            (catch Exception e
              (throw (ex-info (ex-message e) (assoc (ex-data e) :status-code 400) e)))))
        (database/update-databases! [(assoc (cond-> updates
                                              (premium-features/enable-cache-granular-controls?) (assoc :cache_ttl cache_ttl)) :id (:id existing-database))] {:databases [existing-database]})
        (let [db (warehouses-rest.db/database id)]
          (sync/start-initial-sync! db existing-database)
          (-> db
              ;; return the DB with the expanded schedules back in place
              add-expanded-schedules
              ;; return the DB with the passed in details in place
              (m/update-existing :details #(merge incoming-details %))
              (m/update-existing :write_data_details #(merge incoming-write-data-details %))
              (m/update-existing :admin_details #(merge incoming-admin-details %))))))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update a `Database`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- UpdateDatabaseBody]
  (update-database! id body))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/by-name"
  "Update the Database named `db`, as `PUT /api/database/:id` does. See `GET /api/database/by-name`. A 409 refuses a
  name that several Databases the user can read share."
  [_route-params
   {:keys [db]} :- ByNameQuery
   body :- UpdateDatabaseBody]
  (update-database! (database-id-by-name db true) body))

;;; ------------------------------------------ POST /api/database/:id/stub ------------------------------------------

(api.macros/defendpoint :post "/:id/stub" :- ::warehouses.schema/database
  "Turn a `Database` into a stub: a placeholder with no connection details that keeps its Tables, its Fields and the
  content built on them. Its connection details and their secrets are deleted, and it is no longer synced. Giving it
  connection details again with `PUT /api/database/:id` makes it a Database to sync. A Database that is already a stub
  stays one. Returns the Database as `GET /api/database/:id` does."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  (api/check-404 (warehouses-rest.db/database-exists? id))
  (database/stub-databases! [id])
  (present-database (warehouses-rest.db/database id) {}))

;;; -------------------------------------------- DELETE /api/database/:id --------------------------------------------

(api.macros/defendpoint :delete "/:id" :- ::api/generic-204-no-content
  "Delete a `Database`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  (t2/with-transaction [_conn]
    (api/let-404 [db (warehouses-rest.db/database id)]
      (api/check-403 (mi/can-write? (t2/hydrate db :can_write)))
      (database/delete-databases! (warehouses-rest.db/destination-database-ids id))
      (database-routing/delete-database-routers-for-databases! [id])
      (database/delete-databases! [id])
      nil))
  api/generic-204-no-content)

;;; ------------------------------------------ POST /api/database/:id/sync_schema -------------------------------------------

;; Should somehow trigger sync-database/sync-database!
;;
;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case]}
(api.macros/defendpoint :post "/:id/sync_schema" :- [:map {:closed true} [:status [:= :ok]]]
  "Trigger a manual update of the schema metadata for this `Database`. Pass `scan=schema` to run structural metadata
  sync only (Stage 1A), or `scan=full` to run metadata sync followed by Stage 1B analysis. When `scan` is omitted,
  Databases configured with `is_full_sync=false` run metadata sync only."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [scan]} :- [:map {:closed true}
                      [:scan {:optional true} [:maybe [:enum "full" "schema"]]]]]
  (let [db (api/write-check (warehouses/get-database id {:exclude-uneditable-details? true}))]
    (if-let [ex (try
                  (driver.u/check-not-stub db)
                  ;; it's okay to allow testing H2 connections during sync. We only want to disallow you from testing them for the
                  ;; purposes of creating a new H2 database.
                  (binding [driver.settings/*allow-testing-h2-connections* true
                            driver.settings/*allow-testing-sqlite-connections* true]
                    (driver.u/can-connect-with-details? (:engine db) (driver.conn/default-details db) :throw-exceptions))
                  nil
                  (catch Throwable e
                    e))]
      (throw (ex-info (ex-message ex) {:status-code 422}))
      (do
        (events/publish-event! :event/database-manual-sync {:object db :user-id api/*current-user-id*})
        (analytics/track-event! :snowplow/simple_event {:event "database_manual_sync" :target_id id})
        (if scan
          (sync/schedule-database-sync! (u/the-id db) {:scan (keyword scan)})
          (sync/schedule-database-sync! (u/the-id db)))
        {:status :ok}))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *analyze-async*
  "Boolean indicating whether `POST /api/database/:id/analyze` runs asynchronously. Defaults to `true`. Rebind to
  `false` in tests to run Stage 1B analysis synchronously."
  true)

(api.macros/defendpoint :post "/:id/analyze" :- [:map {:closed true} [:status [:= :ok]]]
  "Trigger an explicit Stage 1B analysis for this `Database` without blocking Stage 1A metadata readers. By default
  (`scan-rows=true`), collects zero-data-scan engine internals and runs row-sampling fingerprints and classification;
  pass `scan-rows=false` to collect zero-data-scan engine internals only."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [scan-rows]} :- [:map {:closed true}
                           [:scan-rows {:default true} [:maybe ms/BooleanValue]]]]
  (let [db         (api/write-check (warehouses/get-database id {:exclude-uneditable-details? true}))
        scan-rows? (not (false? scan-rows))]
    (if-let [ex (try
                  (binding [driver.settings/*allow-testing-h2-connections* true
                            driver.settings/*allow-testing-sqlite-connections* true]
                    (driver.u/can-connect-with-details? (:engine db) (driver.conn/default-details db) :throw-exceptions))
                  nil
                  (catch Throwable e
                    e))]
      (throw (ex-info (ex-message ex) {:status-code 422}))
      (do
        (request/as-admin
          (database-routing/with-anonymous-router-access
            (if *analyze-async*
              (sync/schedule-database-analyze! (u/the-id db) {:scan-rows scan-rows?})
              (if scan-rows?
                (sync/analyze-db-explicit! (u/the-id db))
                (sync/analyze-internals-db-explicit! (u/the-id db))))))
        {:status :ok}))))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case]}
(api.macros/defendpoint :post "/:id/dismiss_spinner" :- [:map {:closed true} [:status [:= :ok]]]
  "Manually set the initial sync status of the `Database` and corresponding
  tables to be `complete` (see #20863)"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  ;; manual full sync needs to be async, but this is a simple update of `Database`
  (let [db     (api/write-check (warehouses/get-database id {:exclude-uneditable-details? true}))
        tables (map api/write-check (t2/hydrate (:tables (first (add-tables [db]))) :can_write))]
    (sync-util/set-initial-database-sync-complete! db)
    ;; avoid n+1
    (when-let [table-ids (seq (map :id tables))]
      (table/update-tables! (for [id (vec (distinct table-ids))] {:id id :initial_sync_status "complete"}))))
  {:status :ok})

;;; ------------------------------------------ POST /api/database/:id/rescan_values -------------------------------------------

;; TODO - do we also want an endpoint to manually trigger analysis. Or separate ones for classification/fingerprinting?

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *rescan-values-async*
  "Boolean indicating whether the rescan_values job should be done async or not. Defaults to `true`. Should only be rebound
  in tests to force the scan to block."
  true)

;; Should somehow trigger cached-values/cache-field-values-for-database!
;;
;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case]}
(api.macros/defendpoint :post "/:id/rescan_values" :- [:map {:closed true} [:status [:= :ok]]]
  "Trigger a manual scan of the field values for this `Database`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  ;; just wrap this is a future so it happens async
  (let [db (api/write-check (warehouses/get-database id {:exclude-uneditable-details? true}))]
    (events/publish-event! :event/database-manual-scan {:object db :user-id api/*current-user-id*})
    (analytics/track-event! :snowplow/simple_event {:event "database_manual_scan" :target_id id})
    ;; Grant full permissions so that permission checks pass during sync. If a user has DB detail perms
    ;; but no data perms, they should stll be able to trigger a sync of field values. This is fine because we don't
    ;; return any actual field values from this API. (#21764)
    (request/as-admin
      (database-routing/with-anonymous-router-access
        (if *rescan-values-async*
          (quick-task/submit-task!
           (fn []
             (sync/update-field-values! (u/the-id db))))
          (sync/update-field-values! (u/the-id db))))))
  {:status :ok})

(defn- delete-all-field-values-for-database! [database-or-id]
  (field-values/delete-field-values! (field-values/ids-of-database (u/the-id database-or-id))))

;; TODO - should this be something like DELETE /api/database/:id/field_values instead?
;;
;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case]}
(api.macros/defendpoint :post "/:id/discard_values" :- [:map {:closed true} [:status [:= :ok]]]
  "Discards all saved field values for this `Database`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [db (api/write-check (warehouses/get-database id {:exclude-uneditable-details? true}))]
    (events/publish-event! :event/database-discard-field-values {:object db :user-id api/*current-user-id*})
    (analytics/track-event! :snowplow/simple_event {:event "database_discard_field_values" :target_id id})
    (delete-all-field-values-for-database! db))
  {:status :ok})

;;; ------------------------------------------ GET /api/database/:id/schemas -----------------------------------------

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/syncable_schemas"
  "Returns a list of all syncable schemas found for the database `id`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [db (warehouses/get-database id)]
    (api/check-403 (or (:is_attached_dwh db)
                       (perms/user-has-transforms-permission-for-database? (perms/user-info api/*current-user-id*) (:id db))
                       (and (mi/can-write? (t2/hydrate db :can_write))
                            (mi/can-read? (t2/hydrate db :can_read)))))
    (->> (driver.u/lib-database (:id db))
         (driver/syncable-schemas (:engine db))
         (vec)
         (sort))))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case]}
(api.macros/defendpoint :get "/:id/schemas" :- [:sequential :string]
  "Returns a list of all the schemas with tables found for the database `id`. Excludes schemas with no tables.

  Optional filters:
  - `can-query=true` - filter to only schemas containing tables the user can query"
  {:scope api-scope/data-app}
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [include_editable_data_model
           include_hidden
           can-query]} :- [:map {:closed true}
                           [:include_editable_data_model {:default false} [:maybe ms/BooleanValue]]
                           [:include_hidden              {:default false} [:maybe ms/BooleanValue]]
                           [:can-query                   {:optional true} [:maybe :boolean]]]]
  (schema.table/database-schemas id {:include-editable-data-model? include_editable_data_model
                                     :include-hidden?              include_hidden
                                     :can-query?                   can-query}))

;;; ------------------------------------- GET /api/database/:id/schema/:schema ---------------------------------------

(def ^:private SchemaTablesQuery
  "The query params of `GET /api/database/:id/schema/`, which `GET /api/database/by-name/schema` takes too."
  [:map {:closed true}
   [:schema                      {:optional true} [:maybe :string]]
   [:include_hidden              {:default false} [:maybe ms/BooleanValue]]
   [:include_editable_data_model {:default false} [:maybe ms/BooleanValue]]
   [:can-query                   {:optional true} [:maybe :boolean]]
   [:include_measures            {:optional true} [:maybe :boolean]]])

(defn- schema-tables
  "The Tables of the Database with `db-id` whose schema is exactly `schema`, or no schema or an empty one when
  `no-schema?` holds for `schema`, as `GET /api/database/:id/schema/` returns them; throws a 404 when there are none."
  [db-id {:keys [schema include_hidden include_editable_data_model can-query include_measures]} no-schema?]
  (let [opts    {:include-hidden?              include_hidden
                 :include-editable-data-model? include_editable_data_model
                 :can-query?                   can-query
                 :include-measures?            include_measures}
        schemas (if (no-schema? schema) [nil ""] [schema])
        ;; the schema is compared again here: the collation of a MySQL or MariaDB app DB ignores trailing spaces
        exact?  (comp (partial contains? (set schemas)) :schema)]
    (api/check-404 (seq (into []
                              (comp (mapcat #(schema.table/schema-tables-list db-id % opts)) (filter exact?))
                              schemas)))))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/schema/:schema"
  "Returns a list of Tables for the given Database `id` and `schema`.

  Schema names containing slashes, backslashes, or percent signs are rejected at the HTTP layer when
  percent-encoded in the URL path; pass those as the `schema` query parameter of `GET /:id/schema/`
  instead (#77353).

  Optional filters:
  - `can-query=true` - filter to only tables the user can query"
  {:scope api-scope/data-app}
  [{:keys [id schema]} :- [:map {:closed true}
                           [:id ms/PositiveInt]
                           [:schema ms/NonBlankString]]
   query-params :- [:map {:closed true}
                    [:include_hidden              {:default false} [:maybe ms/BooleanValue]]
                    [:include_editable_data_model {:default false} [:maybe ms/BooleanValue]]
                    [:can-query                   {:optional true} [:maybe :boolean]]
                    [:include_measures            {:optional true} [:maybe :boolean]]]]
  (schema-tables id (assoc query-params :schema schema) (constantly false)))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/schema/"
  "Return a list of Tables for a Database whose schema is the `schema` query parameter, or `nil` or an
  empty string when no `schema` is given. Unlike the `/:id/schema/:schema` route, the query parameter
  supports schema names containing slashes, which are rejected at the HTTP layer when percent-encoded in
  the URL path (#77353).

  Optional filters:
  - `can-query=true` - filter to only tables the user can query"
  ;; Tagged for the same reason as the `/:id/schema/:schema` sibling, and it is this route the SDK
  ;; usually reaches: `GET /:id/schemas` reports a nil schema as "", and the sibling's `NonBlankString`
  ;; route regex cannot match an empty segment, so every schemaless warehouse lands here.
  {:scope api-scope/data-app}
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   query-params :- SchemaTablesQuery]
  (schema-tables id query-params str/blank?))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/by-name/schema"
  "Return the Tables of the Database named `db` whose schema is `schema`, as `GET /api/database/:id/schema/` does,
  taking its query params too. No `schema`, or an empty one, names the Tables with no schema; unlike by id, a schema
  of whitespace is a schema, as in `GET /api/table/by-name` and serialization. See `GET /api/database/by-name` for
  which Database a name names."
  {:scope api-scope/data-app}
  [_route-params
   {:keys [db] :as query-params} :- (conj SchemaTablesQuery by-name-entry)]
  (schema-tables (database-id-by-name db false) query-params #(contains? #{nil ""} %)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/healthcheck"
  "Reports whether the database can currently connect"
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   {:keys [connection-type]} :- [:map {:closed true} [:connection-type {:optional true} ::driver.conn/connection-type]]]
  (api/check-superuser)
  (let [{:as database :keys [engine]} (api/check-404 (warehouses-rest.db/database id))
        connection-type               (or connection-type :default)
        connection-details            (driver.conn/details-for-exact-type database connection-type)]
    (api/check-400 connection-details (tru "No {0} connection configured for this database" (name connection-type)))
    (if (:is_stub database)
      {:status  "error"
       :message (tru "This database has placeholder connection details. Replace that with actual connection details to make this connection Active.")}
      ;; we only want to prevent creating new H2 databases. Testing the existing database is fine.
      (binding [driver.settings/*allow-testing-h2-connections* true
                driver.settings/*allow-testing-sqlite-connections* true]
        (if-let [err-map (warehouses/test-database-connection engine connection-details)]
          (merge err-map {:status "error"})
          {:status "ok"})))))

;;; -------------------------------- GET /api/database/:id/settings-available ------------------------------------

(defn- database-local-settings
  "Return a sorted map of all database-local settings with their enabled status for the given database.
   Settings that require unavailable premium features are omitted entirely."
  [database]
  (let [settings         @setting/registered-settings
        driver           (driver.u/database->driver database)
        driver-supports? (fn [feature] (driver.u/supports? driver feature database))]
    (into (sorted-map)
          (for [[setting-name {:keys [feature database-local driver-feature enabled?] :as setting-def}] settings
                :when (and  (not= :never database-local)
                            (or (nil? feature) (premium-features/has-feature? feature)))]
            [setting-name
             (let [reasons (cond-> []
                             (and enabled? (not (enabled?)))
                             (conj {:key     :setting-disabled
                                    :type    :error
                                    :message "This setting is disabled for all databases."})

                             (and driver-feature (not (driver-supports? driver-feature)))
                             (conj {:key     :driver-feature-missing
                                    :type    :error
                                    :message (format "The %s driver does not support the `%s` feature"
                                                     (driver/display-name driver)
                                                     (name driver-feature))})

                             true
                             (into (setting/disabled-for-db-reasons setting-def database)))
                   enabled? (every? (comp #{:warning} :type) reasons)]
               (if (empty? reasons)
                 {:enabled enabled?}
                 {:enabled enabled?, :reasons reasons}))]))))

(mr/def ::available-settings
  [:map-of
   :keyword
   [:map
    [:enabled :boolean]
    [:reasons {:optional true}
     [:sequential [:map
                   [:key :keyword]
                   [:type [:enum :error :warning]]
                   [:message [:or :string [:fn {:json-schema {:type "string"}} i18n/localized-string?]]]]]]]])

(api.macros/defendpoint :get "/:id/settings-available" :- [:map [:settings ::available-settings]]
  "Get all database-local settings and their availability for the given database."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [database (api/read-check (warehouses/get-database id))]
    {:settings (database-local-settings database)}))
