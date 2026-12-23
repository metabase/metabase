(ns metabase-enterprise.data-testing.archive-content
  "What the queries of an ad hoc run may use from the archive: its cards (questions, models and metrics), measures,
  segments and snippets, and the target table of each archive transform. The queries are those of the subjects, from
  the archive or this instance, and of the cards, measures and segments that they read. Nothing is written.

  Content that this instance holds too, with the same entity id, gets this instance's id, since the queries saved here
  refer to content by id. Everything else gets an id that no row on this instance has: counting down from the largest
  int, per request. A query from the archive that names archive content is imported through a
  [[serialization.mp/import-store]], which resolves a reference against the archive first, then against this instance.
  One that names none is imported against this instance alone, which also finds a sensitive or a retired column. A card,
  measure or segment of another Database than the query that reads it is refused. Either way the query then carries a
  metadata provider that serves the archive's content before this instance's, so the QP compiles it as if the content
  were saved, whichever query reads it and at any depth.

  A target table is served only when this instance has no table with its schema and name, since the store finds
  tables in the app DB first. Its columns are the ones the tests of the run declare for it, with the base type their
  `cast_type` maps to on the engine."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.measures.schema :as measures.schema]
   [metabase.segments.schema :as segments.schema]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.protocol :as serialization.protocol]
   [metabase.serialization.protocol.mp :as serialization.mp]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(def ^:private content-models
  "The models of the archive's content that a transform's query may use."
  #{:model/Card :model/Measure :model/Segment :model/NativeQuerySnippet})

(defn content-model?
  "Whether `model` is a model of the archive's content that a transform's query may use."
  [model]
  (contains? content-models model))

(mr/def ::content
  "The archive's content of one request: each content entity, raw as its file holds it, by `[model entity-id]`, with
  its id; each archive transform's target table, with its columns; and the id of each Database the archive names by
  name, among those on this instance."
  [:map {:closed true}
   [:entities [:map-of ::data-testing.schema/adhoc-run.content-key
               [:map [:id ::data-testing.schema/adhoc-run.content-id] [:entity :map]]]]
   [:tables   [:sequential [:map
                            [:id       ::lib.schema.id/table]
                            [:database :string]
                            [:schema   [:maybe :string]]
                            [:name     :string]
                            [:columns  [:sequential [:map
                                                     [:id        ::lib.schema.id/field]
                                                     [:name      :string]
                                                     [:cast_type :string]]]]]]]
   [:db-ids   [:map-of :string ::lib.schema.id/database]]])

(mu/defn import-column :- [:sequential :any]
  "The values of the column `k` of the `entities` of `model`, imported with `store` as a serialization import imports
  them, without creating the Databases, Tables and Fields that this instance lacks."
  [store    :- ::serialization/store
   model    :- :keyword
   k        :- :keyword
   entities :- [:sequential :map]]
  (let [{import-values :import as :as} (get (serialization/transforms model) k)]
    (import-values store entities (mapv (or as k) entities) {:create-missing? false})))

(mu/defn build :- ::content
  "The `::content` of one request. `entities` are the archive's content entities, raw, by `[model entity-id]`;
  `instance-ids` the ids of those that this instance holds too, by the same key; `targets` the `:target` of each
  archive transform; `columns-by-table` the columns that the tests declare for each `[schema name]` table; `db-ids` the
  ids of the Databases the archive names, by name."
  [entities         :- [:map-of ::data-testing.schema/adhoc-run.content-key :map]
   instance-ids     :- [:map-of ::data-testing.schema/adhoc-run.content-key ::data-testing.schema/adhoc-run.content-id]
   targets          :- [:sequential :map]
   columns-by-table :- [:map-of [:tuple [:maybe :string] :string] [:sequential :map]]
   db-ids           :- [:map-of :string ::lib.schema.id/database]]
  (let [ids        (iterate dec (long Integer/MAX_VALUE))
        entity-ks  (sort (keys entities))
        ;; Two transforms can write one table with targets that differ otherwise, as one of them is incremental.
        targets    (into []
                         (comp (filter #(string? (:database %))) (m/distinct-by (juxt :database :schema :name)))
                         targets)
        table-ids  (drop (count entity-ks) ids)
        column-ids (drop (count targets) table-ids)
        columns    (mapv #(get columns-by-table [(:schema %) (:name %)] []) targets)]
    {:entities (zipmap entity-ks (map (fn [k id] {:id (instance-ids k id) :entity (entities k)}) entity-ks ids))
     :tables   (mapv (fn [{:keys [database schema] table-name :name} id cols col-ids]
                       {:id       id
                        :database database
                        :schema   schema
                        :name     table-name
                        :columns  (mapv (fn [col col-id] (assoc (select-keys col [:name :cast_type]) :id col-id))
                                        cols col-ids)})
                     targets
                     table-ids
                     columns
                     (reductions (fn [col-ids cols] (drop (count cols) col-ids)) column-ids columns))
     :db-ids   db-ids}))

;;; ------------------------------------------- target tables -------------------------------------------

(defn- base-type
  "The base type of a column cast to `cast-type` on `engine`, or `:type/*` when the engine maps it to none, as an
  engine that is not a JDBC one maps none."
  [engine cast-type]
  ;; A cast target can carry a length or precision, like `varchar(10)` or `timestamp(3) with time zone`, which the
  ;; mapping does not read, and engines spell type names in different cases.
  (let [type-name (str/trim (str/replace cast-type #"\s*\([^()]*\)" ""))]
    (or (some #(try
                 (sql-jdbc.sync/database-type->base-type engine (keyword %))
                 (catch Exception _
                   nil))
              [type-name (u/lower-case-en type-name) (u/upper-case-en type-name)])
        :type/*)))

(defn- targets-provider
  "A metadata provider of the target tables in `content` of the Database `database`, of `engine`, and their columns."
  [content {db-id :id db-name :name engine :engine}]
  (let [tables  (filterv #(= db-name (:database %)) (:tables content))
        objects {:metadata/table  (mapv (fn [{:keys [id schema] table-name :name}]
                                          {:lib/type     :metadata/table
                                           :id           id
                                           :db-id        db-id
                                           :schema       schema
                                           :name         table-name
                                           :display-name table-name
                                           :active       true})
                                        tables)
                 :metadata/column (into []
                                        (mapcat (fn [{table-id :id :keys [columns]}]
                                                  (map-indexed
                                                   (fn [i {:keys [id] cast-type :cast_type column-name :name}]
                                                     (let [t (base-type engine cast-type)]
                                                       {:lib/type        :metadata/column
                                                        :id              id
                                                        :table-id        table-id
                                                        :name            column-name
                                                        :display-name    column-name
                                                        :base-type       t
                                                        :effective-type  t
                                                        :database-type   cast-type
                                                        :position        i
                                                        :active          true
                                                        :visibility-type :normal}))
                                                   columns)))
                                        tables)}]
    (reify lib.metadata.protocols/MetadataProvider
      (database [_] nil)
      (metadatas [_ spec]
        (into [] (lib.metadata.protocols/default-spec-filter-xform spec) (get objects (:lib/type spec))))
      (setting [_ _] nil))))

;;; ------------------------------------------- content -------------------------------------------

(def ^:private card-types
  "The type of a card, by how its file spells it."
  {"question" :question, "model" :model, "metric" :metric})

(defn- card-type
  "The type of the archive card `entity`, whose file may hold it as a string or, checked, as a keyword."
  [entity]
  (card-types (some-> (:type entity) name)))

(defn- source-table-ref
  "The `[db schema table]` ref of the table that the exported `query` reads, MBQL 5 or the MBQL 4 of an older export,
  or nil."
  [query]
  (let [table (or (get-in query [:stages 0 :source-table]) (get-in query [:query :source-table]))]
    (when (vector? table) table)))

(defn- archived-content
  "The `{:id :entity}` of the archive's content of `model` with `entity-id`, or nil."
  [content model entity-id]
  (get-in content [:entities [model entity-id]]))

(defn- content-store
  "A content store of `content` before this instance's, both unchecked: an ad hoc run is a superuser's. `table-id`
  resolves a measure's or segment's table ref."
  [content table-id]
  (let [instance serialization.mp/unchecked-app-db-content-store
        db-ids   (:db-ids content)]
    (reify
      serialization.mp/ContentStore
      (card-by-entity-id [_ entity-id]
        (if-let [{:keys [id entity]} (archived-content content :model/Card entity-id)]
          {:id id :database_id (db-ids (get-in entity [:dataset_query :database]))}
          (serialization.mp/card-by-entity-id instance entity-id)))
      (measure-by-entity-id [_ entity-id]
        (if-let [{:keys [id entity]} (archived-content content :model/Measure entity-id)]
          {:id id :table_id (some-> (source-table-ref (:definition entity)) table-id)}
          (serialization.mp/measure-by-entity-id instance entity-id)))
      (segment-by-entity-id [_ entity-id]
        (if-let [{:keys [id entity]} (archived-content content :model/Segment entity-id)]
          {:id id :table_id (some-> (source-table-ref (:definition entity)) table-id)}
          (serialization.mp/segment-by-entity-id instance entity-id)))
      (card-by-id [_ id]
        (serialization.mp/card-by-id instance id))
      (measure-by-id [_ id]
        (serialization.mp/measure-by-id instance id))
      (segment-by-id [_ id]
        (serialization.mp/segment-by-id instance id))
      serialization.mp/SnippetStore
      (snippet-by-entity-id [_ entity-id]
        (if-let [{:keys [id]} (archived-content content :model/NativeQuerySnippet entity-id)]
          {:id id}
          (serialization.mp/snippet-by-entity-id instance entity-id))))))

(defn- checked
  "The raw archive `entity` of `model`, read and checked as an import reads it."
  [model entity]
  (serialization/check-entity model (serialization/external-entity model (first (serialization/loaded-entities
                                                                                 model [entity])))))

(defn- importable?
  "Whether an import takes `query`, its references resolved, as that of the archive's `entity`, of `model`: a segment's
  or measure's definition fits its schema, and a model written in SQL has no variable."
  [model entity query]
  (case model
    :model/Measure (mr/validate ::measures.schema/measure.definition (lib-be/normalize-query query))
    :model/Segment (mr/validate ::segments.schema/segment.definition (lib-be/normalize-query query))
    :model/Card    (let [tags (:template-tags (lib-be/query-first-stage query))]
                     (or (not= :model (card-type entity))
                         (every? #(#{:card :snippet} (keyword (:type %))) (if (map? tags) (vals tags) tags))))))

(defn- check-importable
  "Throw a typed refusal unless `query` is [[importable?]]: one that is not can still compile, and a test of it pass."
  [model entity query]
  (when-not (importable? model entity query)
    (throw (data-testing.errors/ex
            ::data-testing.errors/uncompilable-subject
            (case model
              :model/Measure
              (tru "The archive''s measure {0} cannot be imported. The definition of a measure has one stage, on a table, with exactly one aggregation, which uses no metric, and nothing else."
                   (pr-str (:name entity)))
              :model/Segment
              (tru "The archive''s segment {0} cannot be imported. The definition of a segment has one stage, on a table, with at least one filter, and no joins, expressions, breakouts, aggregations, sorting or limit."
                   (pr-str (:name entity)))
              :model/Card
              (tru "The archive''s model {0} cannot be imported. A model made from a SQL question cannot have a variable or field filter."
                   (pr-str (:name entity))))
            {}))))

(defn- imported
  "The lib metadata of the archive's `entity` of `model`, with `id`, its references imported with `store`, but for those
  of a card's `:result_metadata`, imported with `metadata-store`."
  [store metadata-store model id entity]
  (let [entity (checked model entity)
        column #(first (import-column store model % [entity]))]
    (case model
      :model/Card
      (let [query (column :dataset_query)]
        (check-importable model entity query)
        (cond-> {:lib/type      :metadata/card
                 :id            id
                 :entity-id     (:entity_id entity)
                 :name          (:name entity)
                 :type          (card-type entity)
                 :database-id   (:database query)
                 :dataset-query query
                 :archived      false}
          (seq (:result_metadata entity)) (assoc :result-metadata (first (import-column metadata-store model
                                                                                        :result_metadata [entity])))))

      (:model/Measure :model/Segment)
      (let [definition (column :definition)]
        (check-importable model entity definition)
        {:lib/type   (if (= model :model/Measure) :metadata/measure :metadata/segment)
         :id         id
         :name       (:name entity)
         :table-id   (lib/primary-source-table-id definition)
         :definition definition
         :archived   false})

      :model/NativeQuerySnippet
      {:lib/type      :metadata/native-query-snippet
       :id            id
       :name          (:name entity)
       ;; Imported, so that a card tag in its text is renamed as its template tags are.
       :content       (column :content)
       :template-tags (column :template_tags)})))

(def ^:private metadata-type-models
  "The model of the archive's content that each metadata type reads."
  {:metadata/card                 :model/Card
   :metadata/metric               :model/Card
   :metadata/measure              :model/Measure
   :metadata/segment              :model/Segment
   :metadata/native-query-snippet :model/NativeQuerySnippet})

(defn- check-one-database
  "Throw when the archive's `entity` names the Database `database` by a name that another one on this instance shares."
  [content {db-name :name} entity]
  (when (and (= db-name (or (get-in entity [:dataset_query :database]) (get-in entity [:definition :database])))
             (not (contains? (:db-ids content) db-name)))
    (throw (data-testing.errors/ex
            ::data-testing.errors/uncompilable-subject
            (tru "More than one database on this instance is named {0}, so the archive could mean any of them."
                 (pr-str db-name))
            {}))))

(mu/defn uses-content? :- :boolean
  "Whether the exported `query` itself names any of `content`: an archive card, metric, measure, segment or snippet, or
  a table that an archive transform writes, or a column of one."
  [content :- ::content
   query   :- [:maybe :map]]
  (let [targets (into #{} (map (juxt :database :schema :name)) (:tables content))]
    (boolean (some (fn [[model entity-ref]]
                     (case model
                       :model/Table (contains? targets entity-ref)
                       :model/Field (contains? targets (subvec (vec entity-ref) 0 3))
                       (contains? (:entities content) [model entity-ref])))
                   (when query (serialization/import-mbql-dependencies query))))))

(defn- metadata-names-target?
  "Whether the exported `result-metadata` of a card names a table that an archive transform writes, or a column of one,
  at any depth of the keys that an import resolves."
  [content result-metadata]
  (let [targets (into #{} (map (juxt :database :schema :name)) (:tables content))]
    (boolean (some #(and (vector? %) (contains? targets (vec (take 3 %))))
                   (tree-seq coll? seq (map #(select-keys % [:id :table_id :fk_target_field_id :field_ref])
                                            (filter map? result-metadata)))))))

(defn- instance-store
  "The app DB store for the imports of one request against this instance alone. Its first lookup of a model by reference
  is of all that the archive's `content` of the Database named `db-name` names, so statements do not grow with the
  content that is read. When that throws, as for a malformed file that no test uses, each import looks up its own."
  [content db-name]
  (let [app-db  serialization/app-db-store
        refs    (delay (u/group-by first second conj #{}
                                   (into [[:model/Database db-name]]
                                         (mapcat (fn [[[model] {:keys [entity]}]]
                                                   (when (= db-name (:database (or (:dataset_query entity)
                                                                                   (:definition entity))))
                                                     (first (serialization/import-dependencies model [entity])))))
                                         (:entities content))))
        ;; By reference, with nil for one that has no row.
        look-up (memoize (fn [model columns]
                           (try
                             (merge (zipmap (@refs model) (repeat nil))
                                    (serialization.protocol/select-by-refs app-db model (@refs model) columns))
                             (catch InterruptedException e
                               (throw e))
                             (catch Exception _
                               {}))))]
    (reify serialization.protocol/Store
      (select-by-refs [_ model wanted columns]
        (let [rows (look-up model columns)]
          (if (every? #(contains? rows %) wanted)
            (into {} (filter val) (select-keys rows wanted))
            (serialization.protocol/select-by-refs app-db model wanted columns))))
      (select-by-pks [_ model pks columns]
        (serialization.protocol/select-by-pks app-db model pks columns))
      (select-by-parent-pks [_ model parent-pks columns]
        (serialization.protocol/select-by-parent-pks app-db model parent-pks columns))
      (transact [_ opts f]
        (serialization.protocol/transact app-db opts f)))))

(defn- remembering
  "`store` for one request, which looks up the same references of a model once: many cards of an archive can name one
  table or segment, and each is imported by itself."
  [store]
  (let [look-up (memoize (partial serialization.protocol/select-by-refs store))]
    (reify serialization.protocol/Store
      (select-by-refs [_ model refs columns]
        (look-up model refs columns))
      (select-by-pks [_ model pks columns]
        (serialization.protocol/select-by-pks store model pks columns))
      (select-by-parent-pks [_ model parent-pks columns]
        (serialization.protocol/select-by-parent-pks store model parent-pks columns))
      (transact [_ opts f]
        (serialization.protocol/transact store opts f)))))

(defn- content-provider
  "A metadata provider of the archive's content in `content` for queries of the Database `database`, each imported when
  first read. Its query is imported with `store` when it names archive content, and so is its result metadata when that
  does; else each is imported with `on-instance`, against this instance alone, as a subject is, since `store` finds no
  sensitive, retired or inactive column. Content of another Database is imported with `store`, which refuses it: a card
  tag in SQL would run its query on `database`."
  [content database store on-instance]
  (let [stubs (u/group-by ffirst
                          (fn [[[model] {:keys [id entity]}]]
                            {:stub (cond-> {:id id :name (:name entity) :archived false}
                                     (= :model/Card model) (assoc :type (card-type entity)))
                             :full (delay
                                     (check-one-database content database entity)
                                     (let [query     (or (:dataset_query entity) (:definition entity))
                                           store-for (fn [names-content?]
                                                       (if (and (= (:name database) (:database query))
                                                                (not names-content?))
                                                         on-instance
                                                         store))]
                                       (imported (store-for (uses-content? content query))
                                                 (store-for (metadata-names-target? content (:result_metadata entity)))
                                                 model id entity)))})
                          (:entities content))]
    (reify lib.metadata.protocols/MetadataProvider
      (database [_] nil)
      (metadatas [_ spec]
        (let [metadata-type (:lib/type spec)]
          (into []
                (comp (filter #(seq (sequence (lib.metadata.protocols/default-spec-filter-xform spec) [(:stub %)])))
                      (map #(assoc @(:full %) :lib/type metadata-type)))
                (stubs (metadata-type-models metadata-type)))))
      (setting [_ _] nil))))

(defn- without-query-providers
  "`provider`, a metadata provider of this instance, with the queries of its cards, metrics, segments and measures
  without a metadata provider. They come with this instance's, which lib keeps, and a card tag in SQL compiles its
  card's query as it is: the query would then read this instance's version of what the archive holds. Without one, lib
  gives a card's query the provider that the card is read from.

  It has no cache, which hides that of `provider`: lib looks a card up there by id first, and other reads of the request
  can have left this instance's version of one."
  [provider]
  (reify lib.metadata.protocols/MetadataProvider
    (database [_]
      (lib.metadata.protocols/database provider))
    (metadatas [_ spec]
      (cond->> (lib.metadata.protocols/metadatas provider spec)
        (metadata-type-models (:lib/type spec))
        (mapv #(-> %
                   (m/update-existing :dataset-query dissoc :lib/metadata)
                   (m/update-existing :definition dissoc :lib/metadata)))))
    (setting [_ setting-key]
      (lib.metadata.protocols/setting provider setting-key))))

(mu/defn provider-and-store :- [:map
                                [:provider    ::lib.metadata.protocols/metadata-provider]
                                [:store       ::serialization/store]
                                [:on-instance ::serialization/store]]
  "The metadata provider and import stores of `content` over this instance's `database`: the provider serves the
  archive's target tables of `database` and its content before this instance's, `:store` resolves references against
  both, and `:on-instance` against this instance alone."
  [content  :- ::content
   database :- ::data-testing.schema/adhoc-run.database]
  (let [instance (lib-be/application-database-metadata-provider (:id database))
        tables   (lib/composed-metadata-provider (targets-provider content database) instance)
        table-id #(first (serialization/column-ids (serialization.mp/import-store tables) :model/Table [%] {}))
        store    (remembering (serialization.mp/import-store tables (content-store content table-id)))
        on-inst  (instance-store content (:name database))]
    {:provider    (lib/composed-metadata-provider (content-provider content database store on-inst)
                                                  (without-query-providers tables))
     :store       store
     :on-instance on-inst}))

;;; ------------------------------------------- subjects -------------------------------------------

(def ^:private query-keys
  "The column that holds the query of each model a test can run besides a transform."
  {:model/Card :dataset_query, :model/Segment :definition, :model/Measure :definition})

(mu/defn instance-subject :- :map
  "`subject`, this instance's row of `model`, with a query that reads the archive's version of the `content` that both
  hold. `provider-and-store-of` gives the provider and store of a Database, as [[provider-and-store]] does."
  [model                 :- [:enum :model/Transform :model/Card :model/Segment :model/Measure]
   content               :- ::content
   subject               :- :map
   provider-and-store-of :- ifn?]
  (let [path  (if (= :model/Transform model) [:source :query] [(query-keys model)])
        db-id (get-in subject (conj path :database))]
    (if (and db-id (seq (:entities content)))
      (let [database (lib.metadata.protocols/database (lib-be/application-database-metadata-provider db-id))]
        (assoc-in subject (conj path :lib/metadata)
                  (:provider (provider-and-store-of (select-keys database [:id :name :engine])))))
      subject)))

(mu/defn query-subject :- [:map [:subject :map] [:active-table? ifn?]]
  "The archive's card, segment or measure `entity`, of `model`, as a test runs it, with the id `content` gives it; and
  `:active-table?`, whether a table its query may read is active, as its `check-testable` takes it. Its query is
  imported against the archive, then this instance, when it names archive content (see [[uses-content?]]), else against
  this instance alone. Either way it carries the metadata provider of both, since what it names on this instance may
  read archive content. `database` is this instance's Database that the query names, or nil when there is none, which
  fails the import;
  `provider-and-store-of` gives the provider and store of a Database, as [[provider-and-store]] does."
  [model                 :- [:enum :model/Card :model/Segment :model/Measure]
   content               :- ::content
   entity                :- :map
   database              :- [:maybe ::data-testing.schema/adhoc-run.database]
   provider-and-store-of :- ifn?]
  (let [query-key   (query-keys model)
        read-entity (checked model entity)
        {:keys [provider store on-instance]
         :or   {on-instance serialization/app-db-store}} (some-> database provider-and-store-of)
        store       (if (and store (uses-content? content (get entity query-key))) store on-instance)
        query       (first (import-column store model query-key [read-entity]))
        _           (check-importable model read-entity query)
        query       (cond->> query provider (lib/query provider))]
    {:subject       (cond-> {:id        (get-in content [:entities [model (:entity_id entity)] :id])
                             :name      (:name read-entity)
                             :archived  (boolean (:archived read-entity))
                             query-key  query}
                      (= :model/Card model)    (assoc :database_id (:id database) :type (card-type read-entity))
                      (not= :model/Card model) (assoc :table_id (lib/primary-source-table-id query)))
     :active-table? (fn [table-id]
                      (if-let [table (some-> provider (lib.metadata.protocols/table table-id))]
                        (not (false? (:active table)))
                        false))}))
