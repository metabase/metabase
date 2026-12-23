(ns metabase.warehouse-schema-rest.api.table
  "/api/table endpoints."
  (:require
   [clojure.java.io :as io]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.api-scope.data-app :as api-scope]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.collections.core :as collections]
   [metabase.database-routing.core :as database-routing]
   [metabase.dependencies.core :as dependencies]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.core :as qp]
   ;; legacy usage -- don't do things like this going forward
   ^{:clj-kondo/ignore [:deprecated-namespace :discouraged-namespace]}
   [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.streaming :as qp.streaming]
   [metabase.request.core :as request]
   [metabase.sync.core :as sync]
   [metabase.types.core :as types]
   [metabase.upload.core :as upload]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema-rest.db :as warehouse-schema-rest.db]
   [metabase.warehouse-schema-rest.natural-keys :as natural-keys]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-user-settings :as schema.table-user-settings]
   [metabase.warehouse-schema.table :as schema.table]
   [metabase.warehouses.models.database :as database]
   [metabase.xrays.core :as xrays]
   [steffan-westcott.clj-otel.api.trace.span :as span]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(events/derive! :event/table-update :metabase/event)

(def ^:private FieldOrder
  "Schema for a valid table field ordering."
  (into [:enum {:decode/normalize lib.schema.common/normalize-keyword}] table/field-orderings))

(def ^:private EntityType
  "Schema for a valid table entity type, normalized from its name."
  (mu/with-api-error-message
   [:fn {:json-schema {:type "string"} :decode/normalize lib.schema.common/normalize-keyword}
    #(and (keyword? %) (isa? types/entity-hierarchy % :entity/*))]
   (deferred-tru "value must be a valid entity type.")))

(mr/def ::data-authority-write
  "Schema for writing a valid table data authority."
  (into [:enum {:decode/string keyword}] table/writable-data-authority-types))

(mr/def ::data-authority-read
  "Schema for returning a table data authority type."
  (into [:enum] table/readable-data-authority-types))

(mr/def ::data-layers
  (into [:enum {:decode/string keyword}] table/data-layers))

(mr/def ::data-sources
  (into [:enum {:decode/string keyword}] table/data-sources))

(mr/def ::data-source-write
  (into [:enum {:decode/string keyword}] table/writable-data-sources))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Get all `Tables`.

  Optional filters:
  - `can-query=true` - filter to only tables the user can execute queries against
  - `include-editable-data-model=true` - filter to only tables the user can edit the data model of, instead of the
    tables the user can read"
  [_
   {:keys [term data-layer data-source owner-user-id owner-email orphan-only unused-only
           published-only can-query include-editable-data-model include-transform-targets]}
   :- [:map {:closed true}
       [:term {:optional true} :string]
       [:data-layer {:optional true} ::data-layers]
       [:data-source {:optional true} ::data-sources]
       [:owner-user-id {:optional true} [:maybe :int]]
       [:owner-email {:optional true} :string]
       [:orphan-only {:optional true} [:maybe ms/BooleanValue]]
       [:unused-only {:optional true} [:maybe ms/BooleanValue]]
       [:published-only {:optional true} [:maybe ms/BooleanValue]]
       [:can-query {:optional true} [:maybe ms/BooleanValue]]
       [:include-editable-data-model {:optional true} [:maybe ms/BooleanValue]]
       [:include-transform-targets {:optional true} [:maybe ms/BooleanValue]]]]
  (let [hydrations (cond-> [:db :collection :default_segment_id]
                     (premium-features/any-transforms-enabled?) (conj :transform))]
    (as-> (warehouse-schema-rest.db/matching-tables
           {:term                       term
            :data-layer                 data-layer
            :data-source                data-source
            :owner-user-id              owner-user-id
            :owner-email                owner-email
            :orphan-only?               orphan-only
            :published-only?            published-only
            ;; an edge from a saved test does not make a Table used
            :use-types                  (when (and unused-only (premium-features/has-feature? :dependencies))
                                          (vec (sort (dependencies/use-types :table))))
            :include-transform-targets? include-transform-targets})
          tables
      (apply t2/hydrate tables hydrations)
      (if include-editable-data-model
        (schema.table/filter-tables-by-data-model-perms tables)
        (mi/readable tables))
      (cond->> (cond-> tables can-query (t2/hydrate :can_query))
        can-query (filter mi/can-query?))
      (schema.table/present-tables tables)
      (mapv (fn [table db] (assoc table :db db)) tables (database/add-json-access (map :db tables))))))

(def ^:private GetTableQuery
  "The query params of `GET /api/table/:id`, which `GET /api/table/by-name` takes too."
  [:map {:closed true}
   [:include_editable_data_model {:optional true} [:maybe :boolean]]])

(defn- fetch-table
  "The Table with `id`, as `GET /api/table/:id` returns it."
  [id {:keys [include_editable_data_model]}]
  (let [api-perm-check-fn (if include_editable_data_model
                            schema.table/check-data-model-perms
                            api/read-check)
        hydrations        (cond-> [:db :pk_field :collection :default_segment_id]
                            (premium-features/any-transforms-enabled?) (conj :transform))]
    (as-> (api/check-404 (warehouse-schema-rest.db/table id)) table
      (api-perm-check-fn table)
      (apply t2/hydrate table hydrations)
      (schema.table/present-table table))))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
(api.macros/defendpoint :get "/by-name"
  ;; partial schema only
  :- [:map {:closed false}
      [:data_authority ::data-authority-read]]
  "Get the Table named by `db`, its Database's name, `schema`, its schema, left out or empty for none, and `table`, its
  name, as `GET /api/table/:id` does, taking its query params too. These are the names serialization and remote sync
  name a Table by. A name names only a Table the user can read; when several share it, the one of the oldest Database
  with the name."
  {:scope api-scope/data-app}
  [_route-params
   query-params :- (into GetTableQuery natural-keys/table-entries)]
  (fetch-table (natural-keys/table-id query-params false) query-params))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
(api.macros/defendpoint :get "/:id"
  ;; partial schema only
  :- [:map {:closed false}
      [:data_authority ::data-authority-read]]
  "Get `Table` with ID."
  {:scope api-scope/data-app}
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   query-params :- GetTableQuery]
  (fetch-table id query-params))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:table-id/data"
  "Get the data for the given table"
  [{:keys [table-id]} :- [:map {:closed true} [:table-id ms/PositiveInt]]]
  (let [table (warehouse-schema-rest.db/table table-id)
        db-id (:db_id table)]
    (api/query-check table)
    (qp.store/with-metadata-provider db-id
      (let [mp        (qp.store/metadata-provider)
            new-query (lib/query mp (lib.metadata/table mp table-id))
            violation (lib/required-filter-violation new-query)
            ;; the default filter would show a field that the user's column sandbox hides
            hidden?   (some-> violation :field perms/sandbox-keeps-field? not)
            {query       :query
             needs-value :needs-value} (if hidden?
                                         {:needs-value violation}
                                         (lib/apply-new-query-defaults new-query))
            _         (when needs-value
                        (analytics/inc! :metabase-required-filter/rejections {:source "table-data"})
                        (throw (lib/required-filter-violation-error needs-value (not hidden?))))
            query     (-> query
                          (update-in [:middleware :js-int-to-string?] (fnil identity true))
                          qp/userland-query-with-default-constraints
                          (update :info merge {:executed-by api/*current-user-id*
                                               :context     :table-grid
                                               :card-id     nil}))]
        (events/publish-event! :event/table-read {:object  table
                                                  :user-id api/*current-user-id*})
        (span/with-span!
          {:name "query-table-async"}
          (qp.streaming/streaming-response [rff :api]
            (qp/process-query query
                              ;; For now, doing this transformation here makes it easy to iterate on our payload shape.
                              ;; In the future, we might want to implement a new export-type, say `:api/table`, instead.
                              ;; Then we can avoid building non-relevant fields, only to throw them away again.
                              (qp.streaming/transforming-query-response
                               rff
                               (fn [response]
                                 (dissoc response :json_query :context :cached :average_execution_time))))))))))

(def ^:private table-update-entries
  "User-settable Table columns, as optional `:map` entries."
  [[:display_name            {:optional true} [:maybe ms/NonBlankString]]
   [:entity_type             {:optional true} [:maybe EntityType]]
   [:description             {:optional true} [:maybe :string]]
   [:caveats                 {:optional true} [:maybe :string]]
   [:points_of_interest      {:optional true} [:maybe :string]]
   [:show_in_getting_started {:optional true} [:maybe :boolean]]
   [:field_order             {:optional true} [:maybe FieldOrder]]
   [:data_authority          {:optional true} ::data-authority-write]
   [:data_source             {:optional true} [:maybe ::data-source-write]]
   [:data_layer              {:optional true} ::lib.schema.common/keyword]
   [:owner_email             {:optional true} [:maybe :string]]
   [:owner_user_id           {:optional true} [:maybe :int]]
   [:collection_id           {:optional true} [:maybe ms/PositiveInt]]])

(def ^:private required-filter-entries
  "The required filter and default segment of a Table, as optional `:map` entries, which the bulk update leaves out."
  [[:required_filter_field_id {:optional true} [:maybe ms/PositiveInt]]
   [:required_filter_default  {:optional true} [:maybe ::lib.schema.metadata/table.required-filter-default]]
   [:default_segment_id       {:optional true} [:maybe ms/PositiveInt]]])

(def ^:private TableUpdateBodySingle
  "Body of `PUT /api/table/:id`."
  (into [:map {:closed true}] (concat table-update-entries required-filter-entries)))

(def ^:private TableUpdateBodyBulk
  "Body of the deprecated `PUT /api/table/`."
  (into [:map {:closed true}
         [:ids [:sequential ms/PositiveInt]]]
        table-update-entries))

(defn- with-required-filter
  "`changes` with all three required filter columns, which a settings row records together, from the request `body`
  and the stored `table`, or without them when they equal what `table` holds. Clearing the field clears the default
  and the time; the time moves only when the field changes."
  [changes body {stored-field :required_filter_field_id
                 stored-default :required_filter_default
                 stored-set-at :required_filter_set_at}]
  (let [field-id (get body :required_filter_field_id stored-field)
        columns  (if (nil? field-id)
                   {:required_filter_field_id nil :required_filter_default nil :required_filter_set_at nil}
                   {:required_filter_field_id field-id
                    :required_filter_default  (get body :required_filter_default (when stored-field stored-default))
                    :required_filter_set_at   (if (= field-id stored-field) stored-set-at (t/offset-date-time))})]
    (if (= columns {:required_filter_field_id stored-field
                    :required_filter_default  stored-default
                    :required_filter_set_at   stored-set-at})
      (apply dissoc changes (keys columns))
      (merge changes columns))))

(mu/defn ^:private update-existing-tables!
  "Takes the existing tables and the changes, updates them all in the database with one write of their user settings,
  and returns them as the database holds them, read once, hydrating the Fields of those whose field order changed.
  Only the body of one Table sets its required filter."
  [existing-tables :- [:sequential :metabase.warehouse-schema.schema/table]
   body            :- [:or TableUpdateBodySingle TableUpdateBodyBulk]]
  (when-let [changes (-> body
                         (u/select-keys-when
                          :non-nil [:display_name :show_in_getting_started :entity_type :field_order :collection_id]
                          :present [:description :caveats :points_of_interest
                                    :data_layer :data_authority :data_source :owner_email :owner_user_id
                                    :required_filter_field_id :required_filter_default :default_segment_id])
                         (u/update-some :data_layer keyword)
                         (u/update-some :data_source keyword)
                         (cond-> (some #(contains? body %) [:required_filter_field_id :required_filter_default])
                           (with-required-filter body (first existing-tables)))
                         not-empty)]
    (schema.table-user-settings/upsert-table-user-settings-for-tables! (into #{} (map :id) existing-tables) changes))
  (let [updated-by-id (u/index-by :id (warehouse-schema-rest.db/tables-by-ids (mapv :id existing-tables)))
        reordered-ids (into #{}
                            (comp (filter #(not= (:field_order (updated-by-id (:id %))) (:field_order %)))
                                  (map :id))
                            existing-tables)
        hydrated      (when (seq reordered-ids)
                        (u/index-by :id (t2/hydrate (mapv updated-by-id reordered-ids)
                                                    [:fields [:target :has_field_values] :dimensions :has_field_values])))]
    (mapv (fn [{:keys [id]}] (get hydrated id (updated-by-id id))) existing-tables)))

(defn- check-can-publish-tables-to-collection!
  [tables collection-id]
  (api/check-data-studio-access)
  (let [collection (api/check-404 (warehouse-schema-rest.db/collection collection-id))]
    (api/check-400 (= (:type collection) collections/library-data-collection-type)
                   (tru "Tables can only be published to Semantic layer/Data collections."))
    (api/check-403 (every? mi/can-query? (t2/hydrate tables :can_query)))))

(defn- check-required-filter
  "Throws a 400 unless the required filter and default segment that `body` sets on `table` satisfy these rules:

  - the required field is a Field of the Table, active, and neither sensitive nor retired
  - a default value has a required field, and matches the field's effective type
  - the default segment is a Segment of the Table, and not archived"
  [{table-id :id :as table} body]
  (when (or (contains? body :required_filter_field_id) (contains? body :required_filter_default))
    (let [field-id (get body :required_filter_field_id (:required_filter_field_id table))
          field    (when field-id (warehouse-schema-rest.db/field field-id))
          ;; a Table whose required field is gone has no default
          stored   (when (:required_filter_field_id table) (:required_filter_default table))
          default  (if (and (contains? body :required_filter_field_id) (nil? field-id))
                     (:required_filter_default body)
                     (get body :required_filter_default stored))]
      (when (some? (:required_filter_field_id body))
        (api/check-400 (= table-id (:table_id field))
                       (tru "The required filter field must be a field of this table."))
        (api/check-400 (:active field)
                       (tru "The required filter field must be active."))
        (api/check-400 (not= :sensitive (keyword (:visibility_type field)))
                       (tru "The required filter field must not be sensitive."))
        (api/check-400 (not= :retired (keyword (:visibility_type field)))
                       (tru "The required filter field must not be retired.")))
      (when (some? default)
        (api/check-400 field
                       (tru "A default value needs a required filter field."))
        (api/check-400 (lib/valid-required-filter-default-for-type? (:effective_type field) default)
                       (tru "The default value does not match the required filter field type.")))))
  (when-let [segment-id (:default_segment_id body)]
    (let [segment (warehouse-schema-rest.db/segment segment-id)]
      (api/check-400 (= table-id (:table_id segment))
                     (tru "The default segment must be a segment of this table."))
      (api/check-400 (not (:archived segment))
                     (tru "The default segment must not be archived.")))))

(defn- update-tables!
  [ids {:keys [collection_id data_layer] :as body}]
  (let [existing-tables (warehouse-schema-rest.db/tables-by-ids ids)]
    (api/check-404 (= (count existing-tables) (count ids)))
    (run! api/write-check (t2/hydrate existing-tables :can_write))
    (when collection_id
      (check-can-publish-tables-to-collection! existing-tables collection_id))
    (run! #(check-required-filter % body) existing-tables)
    (let [updated-tables (t2/hydrate (t2/with-transaction [_conn] (update-existing-tables! existing-tables body))
                                     :default_segment_id)
          newly-unhidden (when (and (contains? body :data_layer) (not= :hidden (keyword data_layer)))
                           (into [] (filter #(= :hidden (:data_layer %))) existing-tables))]
      (sync/sync-tables-in-background! newly-unhidden)
      updated-tables)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update `Table` with ID."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- TableUpdateBodySingle]
  (first (update-tables! [id] body)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/by-name"
  "Update the Table named by `db`, `schema` and `table`, as `PUT /api/table/:id` does. See `GET /api/table/by-name`.
  A 409 refuses a name that several Tables the user can read share."
  [_route-params
   query-params :- natural-keys/TableQuery
   body :- TableUpdateBodySingle]
  (first (update-tables! [(natural-keys/table-id query-params true)] body)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/"
  "Update all `Table` in `ids`.

  Deprecated: use `POST /api/data-studio/table/edit`."
  [_route-params
   _query-params
   {:keys [ids], :as body} :- TableUpdateBodyBulk]
  (update-tables! ids body))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/query_metadata"
  "Get metadata about a `Table` useful for running queries.
   Returns DB, fields, field FKs, and field values.

   Passing `include_hidden_fields=true` will include any hidden `Fields` in the response. Defaults to `false`.
   Passing `include_sensitive_fields=true` will include any sensitive `Fields` in the response if the current user has
   data model editing permissions for the table. Defaults to `false`.

   Passing `include_editable_data_model=true` will check that the current user has data model editing permissions for
   the table, even when Remote Sync makes the table read-only, while `false` checks that they can read the table.
   Defaults to `false`.

   The response includes `can_write`, which is false when the user cannot edit the table's metadata right now.

   These options are provided for use in the data model pages."
  {:scope api-scope/data-app}
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   {:keys [include_sensitive_fields include_hidden_fields include_editable_data_model]}
   :- [:map {:closed true}
       [:include_sensitive_fields    {:default false} [:maybe ms/BooleanValue]]
       [:include_hidden_fields       {:default false} [:maybe ms/BooleanValue]]
       [:include_editable_data_model {:default false} [:maybe ms/BooleanValue]]]]
  (schema.table/fetch-table-query-metadata id {:include-sensitive-fields?    include_sensitive_fields
                                               :include-hidden-fields?       include_hidden_fields
                                               :include-editable-data-model? include_editable_data_model}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/fks"
  "Get all foreign keys whose destination is a `Field` that belongs to this `Table`."
  {:scope api-scope/data-app}
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/read-check :model/Table id)
  (when-let [field-ids (seq (warehouse-schema-rest.db/active-unretired-field-ids-for-table id))]
    (let [origin-fields     (t2/hydrate (warehouse-schema-rest.db/active-fields-targeting field-ids) [:table :db] :can_read)
          origin-fields     (map (fn [field db] (cond-> field (:table field) (assoc-in [:table :db] db)))
                                 origin-fields
                                 (database/add-json-access (map (comp :db :table) origin-fields)))
          readable-origins  (filterv (fn [origin-field]
                                       (and (-> origin-field :table :active)
                                            (mi/can-read? origin-field)))
                                     origin-fields)
          presented-origins (when (seq readable-origins)
                              (mapv (fn [field table] (assoc field :table table))
                                    readable-origins
                                    (schema.table/present-tables (map :table readable-origins))))
          destinations      (when (seq readable-origins)
                              (let [dest-fields     (t2/hydrate (warehouse-schema-rest.db/fields-by-ids
                                                                 (into [] (comp (map :fk_target_field_id) (distinct))
                                                                       readable-origins))
                                                                :table)
                                    redacted-tables (schema.table/redact-required-filters (map :table dest-fields))]
                                (u/index-by :id (map (fn [field table] (assoc field :table table))
                                                     dest-fields
                                                     redacted-tables))))]
      (for [origin-field presented-origins]
        {:relationship   :Mt1
         :origin_id      (:id origin-field)
         :origin         origin-field
         :destination_id (:fk_target_field_id origin-field)
         :destination    (get destinations (:fk_target_field_id origin-field))}))))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case]}
(api.macros/defendpoint :post "/:id/rescan_values" :- [:map {:closed true} [:status [:= :success]]]
  "Manually trigger an update for the FieldValues for the Fields belonging to this Table. Only applies to Fields that
   are eligible for FieldValues."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [table (api/write-check (warehouse-schema-rest.db/table id))]
    (events/publish-event! :event/table-manual-scan {:object table :user-id api/*current-user-id*})
    ;; Grant full permissions so that permission checks pass during sync. If a user has DB detail perms
    ;; but no data perms, they should stll be able to trigger a sync of field values. This is fine because we don't
    ;; return any actual field values from this API. (#21764)
    (request/as-admin
      ;; async so as not to block the UI
      (quick-task/submit-task!
       (fn []
         (sync/rescan-field-values-for-table! table))))
    {:status :success}))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case]}
(api.macros/defendpoint :post "/:id/discard_values" :- [:map {:closed true} [:status [:= :success]]]
  "Discard the FieldValues belonging to the Fields in this Table. Only applies to fields that have FieldValues. If
   this Table's Database is set up to automatically sync FieldValues, they will be recreated during the next cycle."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/write-check (warehouse-schema-rest.db/table id))
  (when-let [field-ids (warehouse-schema-rest.db/field-ids-for-table id)]
    (field-values/delete-field-values! (field-values/ids-of-fields (vec field-ids))))
  {:status :success})

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id/related"
  "Return related entities."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (-> (warehouse-schema-rest.db/table id) api/read-check xrays/related))

(api.macros/defendpoint :put "/:id/fields/order" :- [:map
                                                     [:success [:= true]]]
  "Reorder fields"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   ;; Accept either a bare sequential (legacy) or a wrapped {:field_order [...]} body.
   body :- [:or
            [:sequential ms/PositiveInt]
            [:map {:closed true} [:field_order [:sequential ms/PositiveInt]]]]]
  (let [field-order (if (map? body) (:field_order body) body)]
    (-> (warehouse-schema-rest.db/table id) api/write-check (schema.table-user-settings/custom-order-fields! field-order)))
  {:success true})

(mu/defn- update-csv!
  "This helper function exists to make testing the POST /api/table/:id/{action}-csv endpoints easier."
  [options :- [:map {:closed true}
               [:table-id ms/PositiveInt]
               [:filename :string]
               [:file (ms/InstanceOfClass java.io.File)]
               [:action upload/update-action-schema]]]
  (try
    (upload/update-csv! options)
    api/generic-204-no-content
    (catch Throwable e
      {:status (or (-> e ex-data :status-code)
                   500)
       :body   {:message (or (ex-message e)
                             (tru "There was an error uploading the file"))}})
    (finally (io/delete-file (:file options) :silently))))

(mr/def ::csv-upload.parts
  "The multipart parts of a CSV upload, open so that a part under any other name is kept for [[CsvUploadParts]] to refuse."
  [:map {:closed false, :description "CSV upload multipart parts"}
   [:file
    [:map {:closed true}
     [:filename :string]
     [:tempfile (ms/InstanceOfClass java.io.File)]]]
   [:collection_id {:optional true} :string]])

(def ^:private CsvUploadParts
  "The multipart parts a CSV upload may carry. A part under any other name is rejected rather than dropped, so a second
  file cannot be smuggled past the upload."
  [:and
   ::csv-upload.parts
   (mu/with-api-error-message
    [:fn (fn [parts] (every? #{:file :collection_id} (keys parts)))]
    (deferred-tru "unexpected multipart part"))])

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/:id/append-csv"
  "Inserts the rows of an uploaded CSV file into the table identified by `:id`. The table must have been created by
  uploading a CSV file.

  The file may be at most 50 MB; larger uploads are rejected with a 413 response."
  {:multipart {:max-file-size  upload/max-upload-size-bytes
               :max-file-count upload/max-upload-part-count}}
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   {:keys [file]} :- CsvUploadParts]
  (update-csv! {:table-id id
                :filename (:filename file)
                :file     (:tempfile file)
                :action   :metabase.upload/append}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/:id/replace-csv"
  "Replaces the contents of the table identified by `:id` with the rows of an uploaded CSV file. The table must have
  been created by uploading a CSV file.

  The file may be at most 50 MB; larger uploads are rejected with a 413 response."
  {:multipart {:max-file-size  upload/max-upload-size-bytes
               :max-file-count upload/max-upload-part-count}}
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   {:keys [file]} :- CsvUploadParts]
  (update-csv! {:table-id id
                :filename (:filename file)
                :file     (:tempfile file)
                :action   :metabase.upload/replace}))

(defn- sync-schema-async!
  [table user-id]
  (events/publish-event! :event/table-manual-sync {:object table :user-id user-id})
  (quick-task/submit-task! #(database-routing/with-anonymous-router-access (sync/sync-table! table))))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case]}
(api.macros/defendpoint :post "/:id/sync_schema" :- [:map {:closed true} [:status [:= :ok]]]
  "Trigger a manual update of the schema metadata for this `Table`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [table    (api/check-404 (warehouse-schema-rest.db/table id))
        database (api/check-404 (warehouse-schema-rest.db/non-destination-database (:db_id table)))]
    (api/check-403
     (perms/user-has-permission-for-tables? (perms/user-info api/*current-user-id*) :perms/manage-table-metadata :yes {id (:id database)}))
    ;; it's okay to allow testing H2 connections during sync. We only want to disallow you from testing them for the
    ;; purposes of creating a new H2 database.
    (if-let [ex (driver.u/with-database-log-context database
                  (try
                    (driver.u/check-not-stub database)
                    (binding [driver.settings/*allow-testing-h2-connections* true
                              driver.settings/*allow-testing-sqlite-connections* true]
                      (driver.u/can-connect-with-details? (:engine database) (:details database) :throw-exceptions))
                    nil
                    (catch Throwable e
                      (log/warn (u/format-color :red "Cannot connect to database %s in order to sync table '%s'"
                                                (:id database) (:name table)))
                      e)))]
      (throw (ex-info (ex-message ex) {:status-code 422}))
      (do
        (sync-schema-async! table api/*current-user-id*)
        {:status :ok}))))
