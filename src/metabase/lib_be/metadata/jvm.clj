(ns metabase.lib-be.metadata.jvm
  "Implementation(s) of [[metabase.lib.metadata.protocols/MetadataProvider]] only for the JVM."
  (:refer-clojure :exclude [get-in])
  (:require
   [clj-yaml.core]
   [clojure.core.cache :as cache]
   [clojure.core.cache.wrapped :as cache.wrapped]
   [clojure.string :as str]
   [malli.core :as mc]
   [metabase.lib-be.db :as lib-be.db]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.cached-provider :as lib.metadata.cached-provider]
   [metabase.lib.metadata.invocation-tracker :as lib.metadata.invocation-tracker]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.normalize :as lib.normalize]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.util :as lib.util]
   [metabase.models.interface :as mi]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.memoize :as u.memo]
   [metabase.util.performance :as perf :refer [get-in]]
   [metabase.util.snake-hating-map :as u.snake-hating-map]
   [methodical.core :as methodical]
   [potemkin :as p]
   [pretty.core :as pretty]
   [toucan2.core :as t2]
   [toucan2.model :as t2.model]
   [toucan2.pipeline :as t2.pipeline]
   [toucan2.query :as t2.query]))

(set! *warn-on-reflection* true)

(defn- qualified-key? [k]
  (or (qualified-keyword? k)
      (str/includes? k ".")))

;;; TODO (Cam 8/8/25) -- this is duplicated with [[metabase.lib.schema.common/memoized-kebab-key]]... should we use that
;;; here too? Or is it better if this keeps its own cache, which presumably has a smaller set of keys to deal with?
(def ^{:private true
       :arglists '([k])} memoized-kebab-key
  "Calculating the kebab-case version of a key every time is pretty slow (even with the LRU caching
  [[u/->kebab-case-en]] has), since the keys here are static and finite we can just memoize them forever and
  get a nice performance boost."
  (u.memo/fast-memo u/->kebab-case-en))

(mr/def ::metadata-column-row
  "A Field row as the `:metadata/column` select returns it, with the columns of its Dimension and FieldValues."
  [:merge
   :metabase.warehouse-schema.schema/field
   [:map {:closed true}
    [:dimension/human_readable_field_id [:maybe ::lib.schema.id/field]]
    [:dimension/id                      [:maybe pos-int?]]
    [:dimension/name                    [:maybe :string]]
    [:dimension/type                    [:maybe :string]]
    [:values/human_readable_values      [:maybe :string]]
    [:values/values                     [:maybe :string]]]])

(mr/def ::model-field
  "A `:model/Field` instance: a Field row, or a Card result metadata column X-Rays tags as a Field."
  [:or
   :metabase.warehouse-schema.schema/field
   :metabase.legacy-mbql.schema/legacy-column-metadata])

(mr/def ::instance
  "A Toucan 2 instance [[instance->metadata]] converts, by its model, or a legacy result metadata column."
  [:multi {:dispatch (fn [instance] (or (t2/model instance)
                                        (when (= (:lib/type instance) :metadata/column) ::lib-column)
                                        ::legacy-column))
           :lazy-refs true}
   [::legacy-column                :metabase.legacy-mbql.schema/legacy-column-metadata]
   [::lib-column                   ::lib.schema.metadata/column]
   [:metadata/database             :metabase.warehouses.schema/database]
   [:metadata/table                :metabase.warehouse-schema.schema/table]
   [:metadata/native-query-snippet :metabase.native-query-snippets.schema/native-query-snippet]
   [:metadata/transform            :metabase.transforms.schema/transform]
   [:metadata/column               ::metadata-column-row]
   [:metadata/card                 :metabase.queries.schema/card]
   [:metadata/metric               :metabase.queries.schema/card]
   [:metadata/segment              :metabase.segments.schema/segment]
   [:metadata/measure              :metabase.measures.schema/measure]
   [:model/Database                :metabase.warehouses.schema/database]
   [:model/Table                   :metabase.warehouse-schema.schema/table]
   [:model/Field                   ::model-field]
   [:model/Card                    :metabase.queries.schema/card]
   [:model/Segment                 :metabase.segments.schema/segment]
   [:model/Measure                 :metabase.measures.schema/measure]
   [:model/NativeQuerySnippet      :metabase.native-query-snippets.schema/native-query-snippet]
   [:model/Transform               :metabase.transforms.schema/transform]])

(def ^:private metadata-type->schema
  {:metadata/card   ::lib.schema.metadata/card
   :metadata/column ::lib.schema.metadata/column})

(def ^:private metadata-type->lib-schema
  {:metadata/card                 ::lib.schema.metadata/card
   :metadata/database             ::lib.schema.metadata/database
   :metadata/measure              ::lib.schema.metadata/measure
   :metadata/metric               ::lib.schema.metadata/metric
   :metadata/native-query-snippet ::lib.schema.metadata/native-query-snippet
   :metadata/segment              ::lib.schema.metadata/segment
   :metadata/table                ::lib.schema.metadata/table
   :metadata/transform            ::lib.schema.metadata/transform})

(defn- schema-keys
  [schema]
  (let [schema (mc/deref-all (mr/resolve-schema schema))]
    (case (mc/type schema)
      :map (into #{} (map first) (mc/children schema))
      :and (perf/some schema-keys (mc/children schema))
      nil)))

(def ^:private metadata-type->keys
  "The keys the Lib metadata schema of a metadata type declares, by metadata type."
  (u.memo/fast-memo (fn [metadata-type]
                      (some-> (metadata-type->lib-schema metadata-type) schema-keys))))

(defn- drop-undeclared-columns
  "`instance` without the unqualified keys the Lib metadata schema of `metadata-type` doesn't declare."
  [instance metadata-type]
  (if-let [declared (metadata-type->keys metadata-type)]
    (reduce-kv (fn [m k _v]
                 (if (or (qualified-keyword? k) (contains? declared k))
                   m
                   (dissoc m k)))
               instance
               instance)
    instance))

;; TODO (Cam 2026-08-27) Consider whether we should just have this be the normal behavior for normalizing
;; application-database-style metadata to Lib-style metadata, e.g. why can't we just use
;;
;;    (metabase.lib.core/normalize :metabase.lib.schema.metadata/table table-metadata)
;;
;; to do this? Seems like these rules can be rolled into the schemas themselves
(mu/defn instance->metadata
  "Convert a (presumably) Toucan 2 instance of an application database model with `snake_case` keys to a Lib style
  metadata instance with `:lib/type` and `kebab-case` keys."
  [instance      :- ::instance
   metadata-type :- :keyword]
  (let [normalize (if-let [schema (get metadata-type->schema metadata-type)]
                    (fn [instance]
                      (lib.normalize/normalize schema instance))
                    identity)]
    (-> instance
        (perf/update-keys memoized-kebab-key)
        (assoc :lib/type metadata-type)
        (drop-undeclared-columns metadata-type)
        normalize
        u.snake-hating-map/snake-hating-map
        (vary-meta assoc :metabase/toucan-instance instance))))

;;;
;;; Database
;;;

(derive :metadata/database :model/Database)

(methodical/defmethod t2.model/resolve-model :metadata/database
  [model]
  (t2/resolve-model :model/Database) ; for side-effects
  model)

(methodical/defmethod t2.query/apply-kv-arg [#_model          :metadata/database
                                             #_resolved-query clojure.lang.IPersistentMap
                                             #_k              :default]
  "Qualify unqualified kv-args when fetching a `:metadata/database`."
  [model honeysql k v]
  (let [k (if (not (qualified-key? k))
            (keyword "database" (name k))
            k)]
    (next-method model honeysql k v)))

(methodical/defmethod t2.pipeline/build [#_query-type     :toucan.query-type/select.*
                                         #_model          :metadata/database
                                         #_resolved-query clojure.lang.IPersistentMap]
  [query-type model parsed-args honeysql]
  (merge
   (next-method query-type model parsed-args honeysql)
   {:select    [:database/id
                :database/engine
                :database/name
                :database/dbms_version
                :database/settings
                :database/is_audit
                :database/is_attached_dwh
                :database/is_stub
                :database/details
                :database/write_data_details
                :database/admin_details
                :database/timezone
                :database/default_schema
                :database/router_database_id
                [:router/user_attribute :router_user_attribute]]
    :from      [[(t2/table-name :model/Database) :database]]
    :left-join [[:db_router :router]
                [:= :router/database_id :database/id]]}))

(t2/define-after-select :metadata/database
  [database]
  ;; ignore encrypted details that we cannot decrypt, because that breaks schema
  ;; validation
  (let [database (instance->metadata database :metadata/database)]
    (cond-> database
      (not (map? (:details database))) (dissoc :details))))

;;;
;;; Table
;;;

(derive :metadata/table :model/Table)

(methodical/defmethod t2.model/resolve-model :metadata/table
  [model]
  (t2/resolve-model :model/Table)
  model)

(methodical/defmethod t2.pipeline/build [#_query-type     :toucan.query-type/select.*
                                         #_model          :metadata/table
                                         #_resolved-query clojure.lang.IPersistentMap]
  [query-type model parsed-args honeysql]
  (merge (next-method query-type model parsed-args honeysql)
         {:select [:id :db_id :name :display_name :schema :active :data_layer :database_require_filter]
          :from   [(t2/table-name :model/Table)]}))

(t2/define-after-select :metadata/table
  [table]
  (instance->metadata table :metadata/table))

;;;
;;; Field
;;;

(derive :metadata/column :model/Field)

(methodical/defmethod t2.model/resolve-model :metadata/column
  [model]
  (t2/resolve-model :model/Dimension) ; for side-effects
  (t2/resolve-model :model/Field)
  (t2/resolve-model :model/FieldValues)
  (t2/resolve-model :model/Table)
  model)

(methodical/defmethod t2.model/model->namespace :metadata/column
  ":metadata/column joins Dimension and FieldValues by default; namespace their columns so we can distinguish them from
  the columns coming back from Field."
  [_model]
  {:model/Dimension   "dimension"
   :model/FieldValues "values"})

(methodical/defmethod t2.query/apply-kv-arg [#_model          :metadata/column
                                             #_resolved-query clojure.lang.IPersistentMap
                                             #_k              :default]
  "Qualify unqualified kv-args when fetching a `:metadata/column`."
  [model honeysql k v]
  (let [k (if (not (qualified-key? k))
            (keyword "field" (name k))
            k)]
    (next-method model honeysql k v)))

(methodical/defmethod t2.pipeline/build [#_query-type     :toucan.query-type/select.*
                                         #_model          :metadata/column
                                         #_resolved-query clojure.lang.IPersistentMap]
  [query-type model parsed-args honeysql]
  (merge
   (next-method query-type model parsed-args honeysql)
   {:select    [:field/active
                :field/base_type
                :field/coercion_strategy
                :field/data_sensitivity
                :field/database_partitioned
                :field/database_type
                :field/description
                :field/display_name
                :field/effective_type
                :field/fingerprint
                :field/fk_target_field_id
                :field/id
                :field/name
                :field/nfc_path
                :field/parent_id
                :field/position
                :field/semantic_type
                :field/settings
                :field/table_id
                :field/visibility_type
                :dimension/human_readable_field_id
                :dimension/id
                :dimension/name
                :dimension/type
                :values/human_readable_values
                :values/values]
    :from      [[(t2/table-name :model/Field) :field]]
    :left-join [[(t2/table-name :model/Table) :table]
                [:= :field/table_id :table/id]
                [(t2/table-name :model/Dimension) :dimension]
                [:and
                 [:= :dimension/field_id :field/id]
                 [:in :dimension/type ["external" "internal"]]]
                [(t2/table-name :model/FieldValues) :values]
                [:and
                 [:= :values/field_id :field/id]
                 [:= :values/type "full"]]]}))

(t2/define-after-select :metadata/column
  [field]
  (let [field          (instance->metadata field :metadata/column)
        dimension-type (some-> (:dimension/type field) keyword)]
    (merge
     (dissoc field
             :table
             :dimension/human-readable-field-id :dimension/id :dimension/name :dimension/type
             :values/human-readable-values :values/values)
     (when (and (= dimension-type :external)
                (:dimension/human-readable-field-id field))
       {:lib/external-remap {:lib/type :metadata.column.remapping/external
                             :id       (:dimension/id field)
                             :name     (:dimension/name field)
                             :field-id (:dimension/human-readable-field-id field)}})
     (when (and (= dimension-type :internal)
                (:values/values field)
                (:values/human-readable-values field))
       {:lib/internal-remap {:lib/type              :metadata.column.remapping/internal
                             :id                    (:dimension/id field)
                             :name                  (:dimension/name field)
                             :values                (mi/json-out-with-keywordization
                                                     (:values/values field))
                             :human-readable-values (mi/json-out-without-keywordization
                                                     (:values/human-readable-values field))}}))))

;;;
;;; Card
;;;

(derive :metadata/card :model/Card)

(methodical/defmethod t2.model/resolve-model :metadata/card
  [model]
  (t2/resolve-model :model/Card)
  (t2/resolve-model :model/PersistedInfo)
  model)

(methodical/defmethod t2.model/model->namespace :metadata/card
  [_model]
  {:model/PersistedInfo "persisted"})

(methodical/defmethod t2.query/apply-kv-arg [#_model          :metadata/card
                                             #_resolved-query clojure.lang.IPersistentMap
                                             #_k              :default]
  [model honeysql k v]
  ()
  (let [k (if (not (qualified-key? k))
            (keyword "card" (name k))
            k)]
    (next-method model honeysql k v)))

(methodical/defmethod t2.pipeline/build [#_query-type     :toucan.query-type/select.*
                                         #_model          :metadata/card
                                         #_resolved-query clojure.lang.IPersistentMap]
  [query-type model parsed-args honeysql]
  (merge
   (next-method query-type model parsed-args honeysql)
   {:select    [:card/collection_id
                :card/created_at   ; Needed for backfilling :entity_id on demand; see [[metabase.queries.models.card]].
                :card/database_id
                :card/dataset_query
                :card/id
                :card/entity_id
                :card/name
                :card/result_metadata
                :card/table_id
                :card/type
                :card/visualization_settings
                :persisted/active
                :persisted/state
                :persisted/definition
                :persisted/query_hash
                :persisted/table_name]
    :from      [[(t2/table-name :model/Card) :card]]
    :left-join [[(t2/table-name :model/PersistedInfo) :persisted]
                [:= :persisted/card_id :card/id]]}))

(defn- parse-persisted-info-definition [x]
  ((get-in (t2/transforms :model/PersistedInfo) [:definition :out] identity) x))

(t2/define-after-select :metadata/card
  [card]
  (let [card (instance->metadata card :metadata/card)]
    (merge
     (dissoc card :persisted/active :persisted/state :persisted/definition :persisted/query-hash :persisted/table-name)
     (when (:persisted/definition card)
       {:lib/persisted-info {:active     (:persisted/active card)
                             :state      (:persisted/state card)
                             :definition (parse-persisted-info-definition (:persisted/definition card))
                             :query-hash (:persisted/query-hash card)
                             :table-name (:persisted/table-name card)}}))))

;;;
;;; Metric
;;;

(derive :metadata/metric :model/Card)

(t2/define-after-select :metadata/metric
  [metric]
  (instance->metadata metric :metadata/metric))

;;;
;;; Segment
;;;

(derive :metadata/segment :model/Segment)

(methodical/defmethod t2.model/resolve-model :metadata/segment
  [model]
  (t2.model/resolve-model :model/Segment)
  (t2.model/resolve-model :model/Table)
  model)

(methodical/defmethod t2.query/apply-kv-arg [#_model          :metadata/segment
                                             #_resolved-query clojure.lang.IPersistentMap
                                             #_k              :default]
  [model honeysql k v]
  (let [k (if (not (qualified-key? k))
            (keyword "segment" (name k))
            k)]
    (next-method model honeysql k v)))

(methodical/defmethod t2.pipeline/build [#_query-type     :toucan.query-type/select.*
                                         #_model          :metadata/segment
                                         #_resolved-query clojure.lang.IPersistentMap]
  [query-type model parsed-args honeysql]
  (merge
   (next-method query-type model parsed-args honeysql)
   {:select    [:segment/id
                :segment/table_id
                :segment/name
                :segment/description
                :segment/archived
                :segment/definition]
    :from      [[(t2/table-name :model/Segment) :segment]]
    :left-join [[(t2/table-name :model/Table) :table]
                [:= :segment/table_id :table/id]]}))

(t2/define-after-select :metadata/segment
  [segment]
  (instance->metadata segment :metadata/segment))

;;;
;;; Measure
;;;

(derive :metadata/measure :model/Measure)

(methodical/defmethod t2.model/resolve-model :metadata/measure
  [model]
  (t2.model/resolve-model :model/Measure)
  (t2.model/resolve-model :model/Table)
  model)

(methodical/defmethod t2.query/apply-kv-arg [#_model          :metadata/measure
                                             #_resolved-query clojure.lang.IPersistentMap
                                             #_k              :default]
  [model honeysql k v]
  (let [k (if (not (qualified-key? k))
            (keyword "measure" (name k))
            k)]
    (next-method model honeysql k v)))

(methodical/defmethod t2.pipeline/build [#_query-type     :toucan.query-type/select.*
                                         #_model          :metadata/measure
                                         #_resolved-query clojure.lang.IPersistentMap]
  [query-type model parsed-args honeysql]
  (merge
   (next-method query-type model parsed-args honeysql)
   {:select    [:measure/id
                :measure/table_id
                :measure/name
                :measure/description
                :measure/archived
                :measure/definition]
    :from      [[(t2/table-name :model/Measure) :measure]]
    :left-join [[(t2/table-name :model/Table) :table]
                [:= :measure/table_id :table/id]]}))

(t2/define-after-select :metadata/measure
  [measure]
  (instance->metadata measure :metadata/measure))

;;;
;;; Native Query Snippet
;;;

(derive :metadata/native-query-snippet :model/NativeQuerySnippet)

(methodical/defmethod t2.model/resolve-model :metadata/native-query-snippet
  [model]
  (t2/resolve-model :model/NativeQuerySnippet) ; for side-effects
  model)

(methodical/defmethod t2.pipeline/build [#_query-type     :toucan.query-type/select.*
                                         #_model          :metadata/native-query-snippet
                                         #_resolved-query clojure.lang.IPersistentMap]
  [query-type model parsed-args honeysql]
  (merge (next-method query-type model parsed-args honeysql)
         {:select [:id :name :description :content :archived :collection_id :template_tags]}))

(t2/define-after-select :metadata/native-query-snippet
  [snippet]
  (instance->metadata snippet :metadata/native-query-snippet))

;;;
;;; Transforms
;;;

(derive :metadata/transform :model/Transform)

(methodical/defmethod t2.model/resolve-model :metadata/transform
  [model]
  (t2/resolve-model :model/Transform) ; for side-effects
  model)

(methodical/defmethod t2.pipeline/build [#_query-type     :toucan.query-type/select.*
                                         #_model          :metadata/transform
                                         #_resolved-query clojure.lang.IPersistentMap]
  [query-type model parsed-args honeysql]
  (merge (next-method query-type model parsed-args honeysql)
         {:select [:id :name :source :target]}))

(t2/define-after-select :metadata/transform
  [snippet]
  (instance->metadata snippet :metadata/transform))

;;;
;;; MetadataProvider
;;;

(defn- database [database-id]
  (when-not database-id
    (throw (ex-info (format "Cannot use %s with %s with a nil Database ID"
                            `lib.metadata.protocols/database
                            `UncachedApplicationDatabaseMetadataProvider)
                    {})))
  (lib-be.db/database database-id))

(mu/defn- metadatas
  [database-id                                  :- ::lib.schema.id/database
   {metadata-type :lib/type, :as metadata-spec} :- ::lib.metadata.protocols/metadata-spec]
  (lib.util/recover
   (fn []
     (case metadata-type
       :metadata/table                (lib-be.db/tables database-id metadata-spec)
       :metadata/column               (lib-be.db/columns database-id metadata-spec)
       :metadata/card                 (lib-be.db/cards database-id metadata-spec)
       :metadata/metric               (lib-be.db/metrics database-id metadata-spec)
       :metadata/segment              (lib-be.db/segments database-id metadata-spec)
       :metadata/measure              (lib-be.db/measures database-id metadata-spec)
       :metadata/native-query-snippet (lib-be.db/native-query-snippets database-id metadata-spec)
       :metadata/transform            (lib-be.db/transforms database-id metadata-spec)))
   (fn [e]
     (throw (ex-info "Error fetching metadata with spec"
                     {:metadata-spec metadata-spec}
                     e)))))

(p/deftype+ UncachedApplicationDatabaseMetadataProvider [database-id]
  lib.metadata.protocols/MetadataProvider
  (database [_this]
    (database database-id))
  (metadatas [_this metadata-spec]
    (metadatas database-id metadata-spec))
  (setting [_this setting-name]
    (if (setting/database-local-values)
      (setting/get setting-name)
      (setting/with-database (database database-id)
        (setting/get setting-name))))

  pretty/PrettyPrintable
  (pretty [_this]
    (list `->UncachedApplicationDatabaseMetadataProvider database-id))

  Object
  (equals [_this another]
    (and (instance? UncachedApplicationDatabaseMetadataProvider another)
         (= database-id (.database-id ^UncachedApplicationDatabaseMetadataProvider another)))))

(defn- application-database-metadata-provider-factory
  "Inner function that constructs a new `MetadataProvider`.
  I couldn't resist the Java naming, `foo-provider-factory-strategy-bean`.

  Call [[application-database-metadata-provider]] instead, which wraps this inner function with optional, dynamically
  scoped caching, to allow reuse of `MetadataProvider`s across the life of an API request."
  [database-id]
  (-> (->UncachedApplicationDatabaseMetadataProvider database-id)
      lib.metadata.cached-provider/cached-metadata-provider
      lib.metadata.invocation-tracker/invocation-tracker-provider))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *metadata-provider-cache*
  "Bind this to a `(atom (clojure.core.cache/basic-cache-factory {}))` or similar cache-atom, and
  [[application-database-metadata-provider]] will use it for caching the `MetadataProvider` for each `database-id`
  over the lifespan of this binding.

  This is useful for an API request, or group for API requests like a dashboard load, to reduce appdb traffic."
  nil)

(defn metadata-provider-cache
  "The currently bound [[*metadata-provider-cache*]], for Potemkin-export friendliness."
  []
  *metadata-provider-cache*)

(defmacro with-metadata-provider-cache
  "Wrapper to create a [[*metadata-provider-cache*]] for the duration of the `body`.

  If there is already a [[*metadata-provider-cache*]], this leaves it in place.

  Note that the metadata provider cache is initialized automatically in a REST API request context by
  the [[metabase.server.middleware.metadata-provider-cache]] middleware; if writing a REST API endpoint you do not
  need to manually initialize one."
  [& body]
  `(binding [*metadata-provider-cache* (or *metadata-provider-cache*
                                           (atom (cache/basic-cache-factory {})))]
     ~@body))

(defmacro with-existing-metadata-provider-cache
  "Wrapper to bind [[*metadata-provider-cache*]] to an existing cache, if you are doing something weird."
  [metadata-provider-cache & body]
  `(binding [*metadata-provider-cache* ~metadata-provider-cache]
     ~@body))

(mu/defn application-database-metadata-provider :- ::lib.schema.metadata/metadata-provider
  "An implementation of [[metabase.lib.metadata.protocols/MetadataProvider]] for the application database.

  Supports caching over a dynamic scope (eg. an API request or group of API requests like a dashboard load) via
  [[*metadata-provider-cache*]]. Outside such a scope, this creates a new `MetadataProvider` for each call.

  On the returned `MetadataProvider`, all operations are cached. You can use the bulk operations to pre-warm the cache
  if you need to."
  [database-id :- ::lib.schema.id/database]
  (if-let [cache-atom *metadata-provider-cache*]
    (cache.wrapped/lookup-or-miss cache-atom database-id application-database-metadata-provider-factory)
    (application-database-metadata-provider-factory database-id)))

(defn- mark-cards-on-unreadable-cards
  "`cards` from a metadata provider, with `:lib/saved-columns-only?` for each one whose query uses a Card that the
  current user can't read."
  [cards]
  (let [id->source-ids (into {}
                             (map (juxt :id #(some-> (:dataset-query %) perf/not-empty lib/all-source-card-ids)))
                             cards)
        source-ids     (into #{} (mapcat val) id->source-ids)
        readable-ids   (when (seq source-ids)
                         (into #{}
                               (comp (filter mi/can-read?) (map :id))
                               (t2/hydrate (lib-be.db/cards-for-read-check source-ids) :can_read)))]
    (perf/mapv (fn [card]
                 (cond-> card
                   (not-every? readable-ids (id->source-ids (:id card))) (assoc :lib/saved-columns-only? true)))
               cards)))

(mu/defn user-metadata-provider :- ::lib.schema.metadata/metadata-provider
  "`metadata-provider` for the columns that the current user is shown.

  Lib calculates the columns of a question on another Card from that Card as it is now. For a user who can read the
  question and not the other Card, this provider makes Lib give the columns that were saved with the question.
  Permission to run a query is checked elsewhere."
  [metadata-provider :- ::lib.schema.metadata/metadata-provider]
  ;; a cache of its own, since Lib caches the Cards and the columns that it calculates in the provider
  (lib.metadata.cached-provider/cached-metadata-provider
   (lib.metadata/transforming-metadata-provider
    (fn [{metadata-type :lib/type} objects]
      (cond-> objects
        (and (= metadata-type :metadata/card) (seq objects)) mark-cards-on-unreadable-cards))
    metadata-provider)))

;;; do not encode MetadataProviders to JSON, just generate `nil` instead.
(json/add-encoder
 UncachedApplicationDatabaseMetadataProvider
 (fn [_mp json-generator]
   (json/generate-nil nil json-generator)))

(extend-protocol clj-yaml.core/YAMLCodec
  UncachedApplicationDatabaseMetadataProvider
  (encode [_this]
    nil))
