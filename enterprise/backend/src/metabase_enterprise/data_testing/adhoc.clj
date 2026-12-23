(ns metabase-enterprise.data-testing.adhoc
  "Ad hoc runs: the transform, card, segment and measure tests in a serialization archive, each run against the entity
  it names and with the fixtures its inputs name. Each of those entities and each fixture is the archive's, or else
  this instance's. So is each card, metric, measure, segment and snippet that their queries use, at any depth, also
  when the query that names it is saved on this instance. A table that an archive transform writes is the archive's
  only when this instance has no table, active or not, with its schema and name (see [[data-testing.archive-content]]).
  A test in the archive of another type is refused. Nothing is saved."
  (:require
   [java-time.api :as t]
   [malli.error :as me]
   [metabase-enterprise.data-testing.archive-content :as data-testing.archive-content]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.health :as data-testing.health]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.subject.card :as data-testing.subject.card]
   [metabase-enterprise.data-testing.subject.measure :as data-testing.subject.measure]
   [metabase-enterprise.data-testing.subject.segment :as data-testing.subject.segment]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::ingestion
  "An ingested serialization archive."
  [:fn {:error/message "an ingested serialization archive"} #(satisfies? ee.serialization/Ingestable %)])

(mr/def ::entity
  "An entity of the archive, with its model under `::model` and the path of its file under `::file`."
  [:map
   [::model :keyword]
   [::file  :string]])

(mr/def ::subject
  "The transform that the tests naming one entity id run against: from the archive or this instance, or why there is
  none."
  [:map {:closed true}
   [:from      [:maybe [:enum :archive :instance]]]
   [:transform {:optional true} ::data-testing.subject/transform]
   [:error     {:optional true} :string]])

(def ^:private query-test-models
  "For each model of a test whose subject is a card, segment or measure: the subject's model, and the subject's
  `check-testable`, which takes the subject and whether a table is active."
  {:model/CardTest    {:subject-model :model/Card    :check-testable data-testing.subject.card/check-testable}
   :model/SegmentTest {:subject-model :model/Segment :check-testable data-testing.subject.segment/check-testable}
   :model/MeasureTest {:subject-model :model/Measure :check-testable data-testing.subject.measure/check-testable}})

(mr/def ::query-subject
  "The card, segment or measure that the tests naming one entity id run against: from the archive or this instance;
  or, under `:refusal`, why a test of it is refused, as a saved test of it would be; or why there is none."
  [:map {:closed true}
   [:from    [:maybe [:enum :archive :instance]]]
   [:subject {:optional true} ::data-testing.subject/subject]
   [:refusal {:optional true} [:map [:message :string]]]
   [:error   {:optional true} :string]])

(mu/defn- import-column :- [:sequential :any]
  "The values of the column `k` of the `raw-entities` of `model`, imported against this instance alone, without creating
  the Databases, Tables and Fields that it lacks."
  [model        :- :keyword
   k            :- :keyword
   raw-entities :- [:sequential :map]]
  (data-testing.archive-content/import-column serialization/app-db-store model k raw-entities))

(mu/defn- entities :- [:sequential ::entity]
  "Each entity in `ingestion` for whose `[model entity-id]` key `wanted?` is true and that an import loads, read and
  checked as lint reads it: without the keys its model's spec does not read, and normalized by its model's schema."
  [ingestion :- ::ingestion
   wanted?   :- ifn?]
  (into []
        (mapcat (fn [[[model :as k] entity]]
                  (for [entity (serialization/loaded-entities model [entity])]
                    (assoc (serialization/check-entity model (serialization/external-entity model entity))
                           ::model model
                           ::file  (ee.serialization/ingest-path ingestion k)))))
        (ee.serialization/ingested ingestion (filterv wanted? (ee.serialization/ingest-list ingestion)))))

(mu/defn- unchecked-entities :- [:sequential ::entity]
  "Each entity in `ingestion` for whose `[model entity-id]` key `wanted?` is true, as its file holds it, unchecked."
  [ingestion :- ::ingestion
   wanted?   :- ifn?]
  (into []
        (map (fn [[[model :as k] entity]]
               (assoc entity ::model model ::file (ee.serialization/ingest-path ingestion k))))
        (ee.serialization/ingested ingestion (filterv wanted? (ee.serialization/ingest-list ingestion)))))

(mu/defn- of-model :- ifn?
  "A `wanted?` for [[entities]]: true of the keys of `model` whose entity id is in `wanted-eids`."
  [model       :- :keyword
   wanted-eids :- [:set :string]]
  (fn [[k-model eid]]
    (and (= model k-model) (contains? wanted-eids eid))))

(mu/defn- database-names :- [:set :string]
  "The names of the Databases that the archive Transform `entity` names in its source and target."
  [entity :- :map]
  (into #{}
        (filter string?)
        [(get-in entity [:source :query :database])
         (get-in entity [:source :source-database])
         (get-in entity [:target :database])]))

(mu/defn- transform-definition :- ::data-testing.subject/transform
  "The archive Transform `entity` as the runner takes an unsaved transform. When its source names the archive
  `content` and its source Database, of `databases` by name, is on this instance, the source is imported against the
  archive, then this instance; else against this instance alone. Its query carries the metadata provider of both,
  since what it names on this instance may read archive content."
  [{transform-name :name :keys [description] :as entity} :- :map
   content            :- ::data-testing.archive-content/content
   databases          :- [:map-of :string :map]
   provider-and-store :- ifn?]
  (let [database (databases (get-in entity [:source :query :database]))
        {:keys [provider store on-instance]
         :or   {on-instance serialization/app-db-store}} (some-> database provider-and-store)
        ;; The archive's store only when it has to be: it finds no sensitive, retired or inactive column, which an
        ;; import against this instance alone does.
        store    (if (and store (data-testing.archive-content/uses-content? content (get-in entity [:source :query])))
                   store
                   on-instance)
        source   (first (data-testing.archive-content/import-column store :model/Transform :source [entity]))]
    {:name        transform-name
     :description description
     :source      (cond-> source
                    (and provider (map? (:query source))) (assoc-in [:query :lib/metadata] provider))
     :target      (first (data-testing.archive-content/import-column on-instance :model/Transform :target
                                                                     [entity]))}))

(mu/defn- archive-subject :- ::subject
  "The subject of the archive Transform `entity`, or why it has none: it names a Database by a name that two or more
  Databases on this instance share, of the names in `shared-names`, or it does not import. Its source resolves against
  the archive `content` first (see [[transform-definition]])."
  [entity             :- :map
   shared-names       :- [:set :string]
   content            :- ::data-testing.archive-content/content
   databases          :- [:map-of :string :map]
   provider-and-store :- ifn?]
  (if-let [shared (not-empty (filterv shared-names (sort (database-names entity))))]
    {:from  :archive
     :error (tru (str "More than one database on this instance is named {0}, so the archive''s transform could "
                      "name any of them.")
                 (pr-str (first shared)))}
    (try
      {:from :archive :transform (transform-definition entity content databases provider-and-store)}
      (catch InterruptedException e
        (throw e))
      (catch Exception e
        {:from :archive :error (or (ex-message e) (str e))}))))

(mu/defn- databases-by-name :- [:map [:shared [:set :string]] [:databases [:map-of :string :map]]]
  "Of `db-rows`, this instance's Databases with the names the archive names: the names two or more of them share, and
  the others by name."
  [db-rows :- [:sequential :map]]
  (let [shared (into #{}
                     (keep (fn [[db-name n]] (when (< 1 n) db-name)))
                     (frequencies (map :name db-rows)))]
    {:shared    shared
     :databases (into {} (comp (remove (comp shared :name)) (map (juxt :name identity))) db-rows)}))

(mu/defn- subjects :- [:map-of :string ::subject]
  "The subject of each of the entity ids `eids`: the archive's Transform in `archived`, by entity id, its query
  resolved against the archive's `content` first, or else this instance's, read in one batch. A Transform in `skipped`,
  by entity id, which the archive holds and an import does not load, has none, whatever this instance has. `db-rows`
  are this instance's Databases with the names the archive's transforms and content name; `provider-and-store` gives
  the provider and store of one of them."
  [eids               :- [:sequential :string]
   archived           :- [:map-of :string :map]
   skipped            :- [:map-of :string :map]
   content            :- ::data-testing.archive-content/content
   db-rows            :- [:sequential :map]
   provider-and-store :- ifn?]
  (let [{:keys [shared databases]} (databases-by-name db-rows)
        on-inst  (into [] (remove (some-fn archived skipped)) eids)
        instance (u/index-by :entity_id (when (seq on-inst) (data-testing.db/transforms-by-entity-ids on-inst)))]
    (into {}
          (map (fn [eid]
                 [eid (cond
                        (archived eid) (archive-subject (archived eid) shared content databases provider-and-store)
                        (skipped eid)  {:from  :archive
                                        :error (tru (str "The archive''s transform has no source database, "
                                                         "because that database was deleted before the "
                                                         "transform was exported. An import skips such a "
                                                         "transform, so its tests do not run."))}
                        (instance eid) {:from      :instance
                                        :transform (data-testing.archive-content/instance-subject
                                                    :model/Transform content (instance eid) provider-and-store)}
                        :else          {:from nil})]))
          eids)))

(defn- subject-refusal
  "The refusal that `e` is for a test of `test-model`, or nil when it is no typed refusal."
  [test-model e]
  (data-testing.errors/refusal-error (:test-type (data-testing.models/saved-test-spec test-model)) e))

(mu/defn- checked-query-subject :- ::query-subject
  "`subject`, from `from`, of a test of `test-model`; or why its test is refused, when its `check-testable` refuses it
  as it refuses a saved test of it. `active-table?` says whether a table its query may read is active."
  [test-model    :- :keyword
   from          :- [:enum :archive :instance]
   subject       :- :map
   active-table? :- ifn?]
  (let [{:keys [check-testable]} (query-test-models test-model)]
    (try
      (check-testable subject active-table?)
      {:from from :subject subject}
      (catch InterruptedException e
        (throw e))
      (catch Exception e
        (if-let [refusal (subject-refusal test-model e)]
          {:from from :refusal refusal}
          (throw e))))))

(mu/defn- archive-query-subject :- ::query-subject
  "The subject of a test of `test-model` that names the archive's card, segment or measure `entity`, or why it has
  none: it names a Database by a name that two or more Databases on this instance share, of the names in `shared`, or
  it does not import, which refuses its test when its definition is why. Its query resolves against the archive `content` first (see
  [[data-testing.archive-content/query-subject]])."
  [test-model         :- :keyword
   entity             :- :map
   shared             :- [:set :string]
   content            :- ::data-testing.archive-content/content
   databases          :- [:map-of :string :map]
   provider-and-store :- ifn?]
  (let [db-name (or (get-in entity [:dataset_query :database]) (get-in entity [:definition :database]))]
    (if (contains? shared db-name)
      {:from  :archive
       :error (tru "More than one database on this instance is named {0}, so the archive could mean any of them."
                   (pr-str db-name))}
      (try
        (let [{:keys [subject active-table?]}
              (data-testing.archive-content/query-subject (:subject-model (query-test-models test-model))
                                                          content entity (databases db-name) provider-and-store)]
          (checked-query-subject test-model :archive subject active-table?))
        (catch InterruptedException e
          (throw e))
        (catch Exception e
          (if-let [refusal (subject-refusal test-model e)]
            {:from :archive :refusal refusal}
            {:from :archive :error (or (ex-message e) (str e))}))))))

(mu/defn- query-subjects :- [:map-of :string ::query-subject]
  "The subject of each of the entity ids `eids` that tests of `test-model` name: the archive's card, segment or measure
  in `content`, or else this instance's, read in one batch, checked as a saved test's subject is."
  [test-model         :- :keyword
   eids               :- [:sequential :string]
   content            :- ::data-testing.archive-content/content
   db-rows            :- [:sequential :map]
   provider-and-store :- ifn?]
  (let [{:keys [subject-model]}    (query-test-models test-model)
        {:keys [shared databases]} (databases-by-name db-rows)
        archived                   (fn [eid] (get-in content [:entities [subject-model eid] :entity]))
        on-inst                    (into [] (remove archived) eids)
        instance                   (u/index-by :entity_id
                                               (when (seq on-inst)
                                                 (data-testing.db/subjects-by-entity-ids subject-model on-inst)))]
    (into {}
          (map (fn [eid]
                 [eid (if-let [entity (archived eid)]
                        (archive-query-subject test-model entity shared content databases provider-and-store)
                        (if-let [subject (instance eid)]
                          (checked-query-subject test-model :instance
                                                 (data-testing.archive-content/instance-subject
                                                  subject-model content subject provider-and-store)
                                                 data-testing.db/active-table-exists?)
                          {:from nil}))]))
          eids)))

(mu/defn- test-definition :- ::data-testing.runner/definition
  "The definition of the archive test `entity`, with each input that names a fixture replaced by the rows of
  that fixture in `fixtures`, by entity id. Throws `::data-testing.errors/unreadable-fixture` when an input names a
  fixture and the current user may not read fixtures, and `::data-testing.errors/missing-fixture` for a fixture that
  `fixtures` lacks."
  [entity   :- :map
   fixtures :- [:map-of :string :map]]
  ;; The runner checks the inputs it is given, which no longer name a fixture once its rows replace it.
  (data-testing.fixture/check-readable (:inputs entity))
  (-> (data-testing.runner/test-definition entity)
      (assoc :now (some-> (first (import-column (::model entity) :now [entity])) t/offset-date-time))
      (update :inputs data-testing.fixture/resolve-inputs fixtures)))

(mu/defn- run-result! :- [:map [:status ::data-testing.schema/adhoc-run.status]]
  "The status of a run of the test `entity`, of `test-type`, against `subject`, and its result or why it has none."
  [entity             :- :map
   test-type          :- ::data-testing.schema/test-type
   subject            :- ::data-testing.subject/subject
   fixtures           :- [:map-of :string :map]
   privilege-verdicts :- (ms/InstanceOfClass clojure.lang.Atom)]
  (try
    (let [result (data-testing.runner/run-adhoc-test! test-type subject (test-definition entity fixtures)
                                                      privilege-verdicts {})]
      {:status (:status result) :result result})
    (catch InterruptedException e
      (throw e))
    (catch Exception e
      (if-let [error (or (data-testing.errors/refusal-error test-type e)
                         (when (= 403 (:status-code (ex-data e)))
                           {:message (ex-message e)}))]
        {:status :refused :error error}
        (do
          (log/warnf e "Ad hoc run of %s test %s threw an unexpected error" (name test-type) (:entity_id entity))
          {:status :error :error {:message (or (ex-message e) (str e))}})))))

(mu/defn- outcome :- :map
  "The keys of a result that name the archive test `entity` of `test-type` and its subject, with entity id
  `subject-eid`, from `from`. The entity id and name are read as strings: a test of a type that ad hoc runs refuse
  is not checked against its schema, and may lack either."
  [entity      :- ::entity
   test-type   :- ::data-testing.schema/test-type
   subject-eid :- :string
   from        :- [:maybe [:enum :archive :instance]]]
  {:test_type test-type
   :entity_id (str (:entity_id entity))
   :name      (str (:name entity))
   :file      (::file entity)
   :subject   {:entity_id subject-eid :from from}})

(mu/defn- missing-message :- :string
  "Why a test of `test-type` whose subject has entity id `eid` has none."
  [test-type :- ::data-testing.schema/test-type
   eid       :- :string]
  (case test-type
    :transform (tru "Neither the archive nor this instance has a transform with entity id {0}." eid)
    :card      (tru "Neither the archive nor this instance has a card with entity id {0}." eid)
    :segment   (tru "Neither the archive nor this instance has a segment with entity id {0}." eid)
    :measure   (tru "Neither the archive nor this instance has a measure with entity id {0}." eid)))

(mu/defn- test-result! :- ::data-testing.schema/adhoc-run.test-result
  "The result of the archive test `entity`, of `test-type`, run against its subject, with entity id `subject-eid`: a
  transform's `::subject`, or a card's, segment's or measure's `::query-subject`."
  [entity                                        :- ::entity
   test-type                                     :- ::data-testing.schema/test-type
   subject-eid                                   :- :string
   {:keys [from transform subject refusal error]} :- [:or ::subject ::query-subject]
   fixtures                                      :- [:map-of :string :map]
   privilege-verdicts                            :- (ms/InstanceOfClass clojure.lang.Atom)]
  (let [base    (outcome entity test-type subject-eid from)
        subject (or transform subject)]
    (cond
      subject (merge base (run-result! entity test-type subject fixtures privilege-verdicts))
      refusal (assoc base :status :refused :error refusal)
      error   (assoc base :status :error :error {:message error})
      :else   (assoc base :status :missing :error {:message (missing-message test-type subject-eid)}))))

(mu/defn- unsupported-result :- ::data-testing.schema/adhoc-run.test-result
  "The result of `entity`, an archive test of a type that ad hoc runs do not run: refused."
  [entity :- ::entity]
  (let [{:keys [test-type subject-key]} (data-testing.models/saved-test-spec (::model entity))]
    (assoc (outcome entity test-type (str (subject-key entity)) nil)
           :status :refused
           :error  {:error_code (data-testing.errors/code (str (name test-type) "-test")
                                                          ::data-testing.errors/unsupported-test-type)
                    :message    (tru "Ad hoc runs run transform, card, segment and measure tests, not {0} tests."
                                     (name test-type))})))

(mu/defn- fixture-rows :- ::data-testing.schema/fixture-rows
  "The columns and rows of the archive fixture `entity`. Throws a read error naming its file when a row does not carry
  exactly the declared columns, as an import's write refuses it: the fixture's external schema, which [[entities]]
  checks, does not check that."
  [{:keys [columns rows] ::keys [file]} :- ::entity]
  (let [fixture {:columns columns :rows rows}]
    (if-let [explanation (mr/explain ::data-testing.schema/fixture-rows fixture)]
      (throw (serialization/read-error (tru "The fixture in {0} does not match its declared columns: {1}"
                                            file (pr-str (me/humanize explanation)))
                                       file))
      fixture)))

(mu/defn- fixtures-by-entity-id :- [:map-of :string :map]
  "The fixtures that the inputs of `tests` name, by entity id: those in `ingestion`, each checked by [[fixture-rows]],
  and the others from this instance."
  [ingestion :- ::ingestion
   tests     :- [:sequential :map]]
  (let [inputs   (mapv :inputs tests)
        named    (into #{} (mapcat data-testing.fixture/fixture-ids) inputs)
        archived (entities ingestion (of-model :model/TestFixture named))]
    (merge (data-testing.fixture/fixtures-by-entity-id inputs)
           (into {} (map (fn [entity] [(:entity_id entity) (fixture-rows entity)])) archived))))

(mu/defn- declared-columns :- [:map-of [:tuple [:maybe :string] :string] [:sequential :map]]
  "The columns that the inputs of `tests` declare for each `[schema name]` table, the columns of a fixture input from
  `fixtures`, by entity id. Of the declarations of one column name, the first, in the order of `tests`, is kept."
  [tests    :- [:sequential :map]
   fixtures :- [:map-of :string :map]]
  (reduce (fn [by-table {:keys [table columns] table-format :format fixture-id :fixture_id}]
            (let [declared (case (keyword table-format)
                             :rows    columns
                             :fixture (:columns (fixtures fixture-id))
                             nil)]
              (update by-table [(:schema table) (:name table)]
                      (fn [kept]
                        (let [kept-names (into #{} (map :name) kept)]
                          (into (vec kept) (remove (comp kept-names :name)) declared))))))
          {}
          (mapcat :inputs tests)))

(mu/defn- archive-content :- [:map
                              [:content ::data-testing.archive-content/content]
                              [:db-rows [:sequential :map]]]
  "The content of `ingestion`, whose keys are `all-keys`, that its transforms may use (see
  [[data-testing.archive-content/build]]), with `columns-by-table` the columns the tests declare; and this
  instance's Databases with the names that the `archived` transforms and that content name."
  [ingestion        :- ::ingestion
   all-keys         :- [:sequential vector?]
   archived         :- [:map-of :string :map]
   columns-by-table :- [:map-of [:tuple [:maybe :string] :string] [:sequential :map]]]
  (let [;; Raw: a file that does not match its model's schema fails only a query that uses it, when it is imported.
        raw      (into {} (ee.serialization/ingested
                           ingestion
                           (filterv (fn [[model]]
                                      (or (= :model/Transform model)
                                          (data-testing.archive-content/content-model? model)))
                                    all-keys)))
        in-archive (into {} (filter (fn [[[model]]] (data-testing.archive-content/content-model? model))) raw)
        ;; Without the transforms that an import skips, which write no table. A target's database defaults to its
        ;; query's, as an import derives it.
        targets  (into []
                       (keep (fn [entity]
                               (when (map? (:target entity))
                                 (assoc (:target entity)
                                        :database (or (get-in entity [:source :query :database])
                                                      (get-in entity [:target :database]))))))
                       (serialization/loaded-entities :model/Transform
                                                      (into []
                                                            (keep (fn [[[model] entity]]
                                                                    (when (= :model/Transform model) entity)))
                                                            raw)))
        names    (let [names (into [] (comp (mapcat database-names) (distinct)) (vals archived))]
                   (into names
                         (comp (keep (fn [[_ entity]] (or (get-in entity [:dataset_query :database])
                                                          (get-in entity [:definition :database]))))
                               (filter string?)
                               (remove (set names))
                               (distinct))
                         in-archive))
        db-rows  (if (seq names) (data-testing.db/databases-named names) [])
        db-ids   (into {}
                       (keep (fn [[db-name rows]] (when (= 1 (count rows)) [db-name (:id (first rows))])))
                       (group-by :name db-rows))
        ;; A target this instance has, active or not, is this instance's table, as the store finds it first.
        target-ref (fn [{:keys [database schema] table-name :name}]
                     (when-let [db-id (db-ids database)] [db-id schema table-name]))
        present  (data-testing.db/existing-tables (into [] (keep target-ref) targets))
        targets  (into [] (remove (comp present target-ref)) targets)]
    {:content (data-testing.archive-content/build in-archive (data-testing.db/content-ids (keys in-archive)) targets
                                                  columns-by-table db-ids)
     :db-rows db-rows}))

(mu/defn- saved-test-model? :- :boolean
  "Whether `model` is a test model, of a type that ad hoc runs run or not."
  [model :- :keyword]
  (isa? model ::data-testing.models/saved-test))

(mu/defn- unknown-test-result :- ::data-testing.schema/adhoc-run.unknown-test
  "The result of `eid`, which the run was asked for and the archive has no test with."
  [eid :- :string]
  {:entity_id eid
   :status    :missing
   :error     {:message (tru "The archive has no test with entity id {0}." eid)}})

(mu/defn- health! :- [:sequential ::data-testing.schema/adhoc-run.health]
  "The health of each transform that the TransformTests among `tests` ran against, in the order of the tests' files.
  `tests` are archive tests, sorted by file, and `results` are the results of their runs, in the same order.
  `subject-by-eid` holds the subject of each transform entity id. `archived` holds the archive's transforms by entity
  id, for the name and `file` of an archive transform's entry. `fixtures` holds the fixtures that the tests' inputs
  name, by entity id. `privilege-verdicts` is the atom of the request's runs, which only the run of an action test would
  read. No run starts after `deadline`. An archive transform that has no subject to run gets the `:error` of its subject
  as its reason. Card, segment and measure tests get no health."
  [tests              :- [:sequential ::entity]
   results            :- [:sequential :map]
   subject-by-eid     :- [:map-of :string ::subject]
   archived           :- [:map-of :string ::entity]
   fixtures           :- [:map-of :string :map]
   privilege-verdicts :- (ms/InstanceOfClass clojure.lang.Atom)
   deadline           :- (ms/InstanceOfClass java.time.Instant)]
  (let [pairs (map vector tests results)]
    (into []
          (keep (fn [eid]
                  (let [{:keys [from transform error]} (subject-by-eid eid)
                        subject (cond-> {:entity_id eid :name (str (:name (or transform (archived eid)))) :from from}
                                  (= :archive from) (assoc :file (::file (archived eid))))
                        own     (filter #(= eid (:transform_id (first %))) pairs)]
                    (cond
                      transform
                      (data-testing.health/measure!
                       subject
                       transform
                       (for [[entity result] own
                             :let [passed? (= :passed (:status result))]]
                         {:entity_id  (:entity_id entity)
                          :name       (:name entity)
                          :passed?    passed?
                          :definition (when passed? (test-definition entity fixtures))})
                       privilege-verdicts
                       deadline)

                      error
                      (data-testing.health/unimported subject (map first own) error)))))
          (distinct (keep :transform_id tests)))))

(def ^:private run-test-models
  "The models of the tests an ad hoc run runs."
  (conj (set (keys query-test-models)) :model/TransformTest))

(mu/defn- subject-eid :- :string
  "The entity id of the subject that the archive test `entity` names."
  [entity :- ::entity]
  ((:subject-key (data-testing.models/saved-test-spec (::model entity))) entity))

(mu/defn- query-subjects-by-model :- [:map-of :keyword [:map-of :string ::query-subject]]
  "The [[query-subjects]] of the card, segment and measure tests among `tests`, by the model of the test."
  [tests              :- [:sequential ::entity]
   content            :- ::data-testing.archive-content/content
   db-rows            :- [:sequential :map]
   provider-and-store :- ifn?]
  (into {}
        (map (fn [test-model]
               [test-model (query-subjects test-model
                                           (into [] (comp (filter #(= test-model (::model %)))
                                                          (map subject-eid)
                                                          (distinct))
                                                 tests)
                                           content db-rows provider-and-store)]))
        (keys query-test-models)))

(mu/defn- run-tests! :- [:sequential ::data-testing.schema/adhoc-run.test-result]
  "The result of each of the archive `tests`, in order, each run against its subject in `subjects-by-model`, by the
  model of the test, then by the subject's entity id."
  [tests              :- [:sequential ::entity]
   subjects-by-model  :- [:map-of :keyword [:map-of :string :map]]
   fixtures           :- [:map-of :string :map]
   privilege-verdicts :- (ms/InstanceOfClass clojure.lang.Atom)]
  (mapv (fn [{::keys [model] :as entity}]
          (let [eid (subject-eid entity)]
            (test-result! entity
                          (:test-type (data-testing.models/saved-test-spec model))
                          eid
                          (get-in subjects-by-model [model eid])
                          fixtures
                          privilege-verdicts)))
        tests))

(mu/defn run-archive! :- ::data-testing.schema/adhoc-run
  "Run the transform, card, segment and measure tests in `ingestion`, the ingested serialization archive, that
  `:selection` names: `:all`, or a list of entity ids. Return the response that `POST /api/ee/data-test-run/adhoc`
  documents, with `:health?` also the [[data-testing.health/measure!]] of each transform the transform tests ran
  against, planting no bug after `:health-deadline`. Records nothing.

  Reads this instance's content without permission checks: the caller must have checked that the user is a superuser,
  and, before it passes a true `:health?`, that the instance has the `data-test-quality` feature.

  Assumes an archive for which serialization lint reports no error, other than a `missing-entity` error for an entity
  that this instance has. Throws the first error that ingestion reports, for a file that does not read or that holds the
  same entity as another file.
  Throws, too, when a test it runs, or a transform or fixture that one names, does not match its model's schema."
  [ingestion   :- ::ingestion
   {:keys [selection health? health-deadline]}
   :- [:map {:closed true}
       [:selection       ::data-testing.schema/adhoc-run.selection]
       [:health?         :boolean]
       [:health-deadline (ms/InstanceOfClass java.time.Instant)]]]
  (let [all-keys (ee.serialization/ingest-list ingestion)
        ;; Ingestion leaves these files out of the keys: one that it cannot read, and each that holds the same entity as
        ;; another.
        _        (some-> (first (ee.serialization/ingest-errors ingestion)) throw)
        selected (if (= :all selection) (constantly true) (set selection))
        wanted?  (fn [[model eid]] (and (saved-test-model? model) (selected eid)))
        tests    (sort-by ::file (entities ingestion (fn [[model :as k]] (and (run-test-models model) (wanted? k)))))
        ;; Every test model derives from `::saved-test`, so a test type added later is refused until ad hoc runs run
        ;; it, rather than left out of the results. Not checked against their schemas, since no run reads them.
        others   (unchecked-entities ingestion (fn [[model :as k]] (and (not (run-test-models model)) (wanted? k))))
        ;; By model first: the ref of a key can be of any shape, such as a path, as a Table's or Field's is.
        held     (into #{} (comp (filter (comp saved-test-model? first)) (map second)) all-keys)
        unknown  (if (= :all selection) [] (into [] (comp (remove held) (distinct)) selection))
        eids     (into [] (comp (keep :transform_id) (distinct)) tests)
        archived (u/index-by :entity_id (entities ingestion (of-model :model/Transform (set eids))))
        ;; Indexed by the entity id in the ingestion key, which is trimmed. The raw `:entity_id` may have spaces around
        ;; it, and would then not match.
        skipped  (u/index-by (comp second serialization/key-of)
                             (unchecked-entities ingestion
                                                 (of-model :model/Transform (into #{} (remove archived) eids))))
        fixtures (fixtures-by-entity-id ingestion tests)
        ;; No test of a transform that an import skips runs, so the columns that such a test declares do not count.
        columns  (declared-columns (into [] (remove (comp skipped :transform_id)) tests) fixtures)
        {:keys [content db-rows]} (archive-content ingestion all-keys archived columns)
        ;; One provider and store per Database for the request, so that its subjects share what they import.
        provider-and-store (memoize (partial data-testing.archive-content/provider-and-store content))
        by-eid   (subjects eids archived skipped content db-rows provider-and-store)
        verdicts (atom {})
        ran      (run-tests! tests
                             (assoc (query-subjects-by-model tests content db-rows provider-and-store)
                                    :model/TransformTest by-eid)
                             fixtures verdicts)
        results  (-> (->> (concat ran (map unsupported-result others))
                          (sort-by :file)
                          vec)
                     (into (map unknown-test-result) unknown))]
    (cond-> {:status  (if (every? #(= :passed (:status %)) results) :passed :failed)
             :results results}
      health? (assoc :health (health! tests ran by-eid (merge skipped archived) fixtures verdicts health-deadline)))))
