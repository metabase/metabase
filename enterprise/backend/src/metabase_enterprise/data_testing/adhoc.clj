(ns metabase-enterprise.data-testing.adhoc
  "Ad hoc runs: the transform tests in a serialization archive, each run against the transform it names and with the
  fixtures its inputs name. Each transform and fixture is the archive's, or else this instance's. A test in the archive
  of another type is refused. Nothing is saved."
  (:require
   [java-time.api :as t]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.health :as data-testing.health]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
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

(mr/def ::key
  "The `[model ref]` key of an entity of an ingestion: its entity id, or a Database's or Setting's name, or the path
  of a Table or Field, `[db-name schema table-name & field-names]`, whose schema may be nil."
  [:tuple :keyword [:or :string [:sequential [:maybe :string]]]])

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

(mu/defn- import-column :- [:sequential :any]
  "The values of the column `k` of the `entities` of `model`, imported as a serialization import imports them, without
  creating the Databases, Tables and Fields that this instance lacks."
  [model    :- :keyword
   k        :- :keyword
   entities :- [:sequential :map]]
  (let [{import-values :import as :as} (get (serialization/transforms model) k)]
    (import-values serialization/app-db-store entities (mapv (or as k) entities) {:create-missing? false})))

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
  "The archive Transform `entity` as the runner takes an unsaved transform."
  [{transform-name :name :keys [description] :as entity} :- :map]
  {:name        transform-name
   :description description
   :source      (first (import-column :model/Transform :source [entity]))
   :target      (first (import-column :model/Transform :target [entity]))})

(mu/defn- archive-subject :- ::subject
  "The subject of the archive Transform `entity`, or why it has none: it names a Database by a name that two or more
  Databases on this instance share, of the names in `shared-names`, or it does not import."
  [entity       :- :map
   shared-names :- [:set :string]]
  (if-let [shared (not-empty (filterv shared-names (sort (database-names entity))))]
    {:from  :archive
     :error (tru "More than one database on this instance is named {0}, so the archive''s transform could name any of them."
                 (pr-str (first shared)))}
    (try
      {:from :archive :transform (transform-definition entity)}
      (catch InterruptedException e
        (throw e))
      (catch Exception e
        {:from :archive :error (ex-message e)}))))

(mu/defn- subjects :- [:map-of :string ::subject]
  "The subject of each of the entity ids `eids`: the archive's Transform in `archived`, by entity id, or else this
  instance's, read in one batch."
  [eids     :- [:sequential :string]
   archived :- [:map-of :string :map]]
  (let [shared   (into #{}
                       (keep (fn [[db-name n]] (when (< 1 n) db-name)))
                       (frequencies (map :name (data-testing.db/databases-named
                                                (into [] (comp (mapcat database-names) (distinct)) (vals archived))))))
        on-inst  (into [] (remove archived) eids)
        instance (u/index-by :entity_id (when (seq on-inst) (data-testing.db/transforms-by-entity-ids on-inst)))]
    (into {}
          (map (fn [eid]
                 [eid (if-let [entity (archived eid)]
                        (archive-subject entity shared)
                        (if-let [transform (instance eid)]
                          {:from :instance :transform transform}
                          {:from nil}))]))
          eids)))

(mu/defn- test-definition :- ::data-testing.runner/definition
  "The definition of the archive TransformTest `entity`, with each input that names a fixture replaced by the rows of
  that fixture in `fixtures`, by entity id. Throws `::data-testing.errors/unreadable-fixture` when an input names a
  fixture and the current user may not read fixtures, and `::data-testing.errors/missing-fixture` for a fixture that
  `fixtures` lacks."
  [entity   :- :map
   fixtures :- [:map-of :string :map]]
  ;; The runner checks the inputs it is given, which no longer name a fixture once its rows replace it.
  (data-testing.fixture/check-readable (:inputs entity))
  (-> (data-testing.runner/test-definition entity)
      (assoc :now (some-> (first (import-column :model/TransformTest :now [entity])) t/offset-date-time))
      (update :inputs data-testing.fixture/resolve-inputs fixtures)))

(mu/defn- run-result! :- [:map [:status ::data-testing.schema/adhoc-run.status]]
  "The status of a run of the test `entity` against `transform`, and its result or why it has none."
  [entity             :- :map
   transform          :- ::data-testing.subject/transform
   fixtures           :- [:map-of :string :map]
   privilege-verdicts :- (ms/InstanceOfClass clojure.lang.Atom)]
  (try
    (let [result (data-testing.runner/run-adhoc-test! :transform transform (test-definition entity fixtures)
                                                      privilege-verdicts)]
      {:status (:status result) :result result})
    (catch InterruptedException e
      (throw e))
    (catch Exception e
      (if-let [error (or (data-testing.errors/refusal-error :transform e)
                         (when (= 403 (:status-code (ex-data e)))
                           {:message (ex-message e)}))]
        {:status :refused :error error}
        (do
          (log/warnf e "Ad hoc run of transform test %s threw an unexpected error" (:entity_id entity))
          {:status :error :error {:message (ex-message e)}})))))

(mu/defn- outcome :- :map
  "The keys of a result that name the archive test `entity` of `test-type` and its subject, with entity id
  `subject-eid`, from `from`."
  [entity      :- ::entity
   test-type   :- ::data-testing.schema/test-type
   subject-eid :- :string
   from        :- [:maybe [:enum :archive :instance]]]
  {:test_type test-type
   :entity_id (:entity_id entity)
   :name      (:name entity)
   :file      (::file entity)
   :subject   {:entity_id subject-eid :from from}})

(mu/defn- test-result! :- ::data-testing.schema/adhoc-run.test-result
  "The result of the archive TransformTest `entity`, run against its `subject`."
  [entity                          :- ::entity
   {:keys [from transform error]}  :- ::subject
   fixtures                        :- [:map-of :string :map]
   privilege-verdicts              :- (ms/InstanceOfClass clojure.lang.Atom)]
  (let [base (outcome entity :transform (:transform_id entity) from)]
    (cond
      transform (merge base (run-result! entity transform fixtures privilege-verdicts))
      error     (assoc base :status :error :error {:message error})
      :else     (assoc base
                       :status :missing
                       :error  {:message (tru "Neither the archive nor this instance has a transform with entity id {0}."
                                              (:transform_id entity))}))))

(mu/defn- unsupported-result :- ::data-testing.schema/adhoc-run.test-result
  "The result of `entity`, an archive test of a type that ad hoc runs do not run: refused."
  [entity :- ::entity]
  (let [{:keys [test-type subject-key]} (data-testing.models/saved-test-spec (::model entity))]
    (assoc (outcome entity test-type (str (subject-key entity)) nil)
           :status :refused
           :error  {:error_code (data-testing.errors/code (str (name test-type) "-test")
                                                          ::data-testing.errors/unsupported-test-type)
                    :message    (tru "Ad hoc runs do not run {0} tests, only transform tests." (name test-type))})))

(mu/defn- fixtures-by-entity-id :- [:map-of :string :map]
  "The fixtures that the inputs of `tests` name, by entity id: those in `ingestion`, and the others from this instance."
  [ingestion :- ::ingestion
   tests     :- [:sequential :map]]
  (let [inputs   (mapv :inputs tests)
        named    (into #{} (mapcat data-testing.fixture/fixture-ids) inputs)
        archived (entities ingestion (of-model :model/TestFixture named))]
    (merge (data-testing.fixture/fixtures-by-entity-id inputs)
           (into {}
                 (map (fn [{entity-id :entity_id :keys [columns rows]}] [entity-id {:columns columns :rows rows}]))
                 archived))))

(mu/defn- saved-test-key? :- :boolean
  "Whether `[model entity-id]` is the key of a test. Every test model derives from `::saved-test`, so a test type added
  later is refused until ad hoc runs run it, rather than left out of the results."
  [[model] :- ::key]
  (isa? model ::data-testing.models/saved-test))

(mu/defn- unknown-test-result :- ::data-testing.schema/adhoc-run.unknown-test
  "The result of `eid`, which the run was asked for and the archive has no test with."
  [eid :- :string]
  {:entity_id eid
   :status    :missing
   :error     {:message (tru "The archive has no test with entity id {0}." eid)}})

(mu/defn- health! :- [:sequential ::data-testing.schema/adhoc-run.health]
  "The health of each transform that `tests`, archive TransformTests sorted by file, ran against, in the order of their
  files, given each test's run `results` in the same order, `subject-by-eid`, their subjects by entity id, `archived`,
  the archive's transforms by entity id, whose files name an archive subject, and the `fixtures` their inputs name."
  [tests              :- [:sequential ::entity]
   results            :- [:sequential :map]
   subject-by-eid     :- [:map-of :string ::subject]
   archived           :- [:map-of :string ::entity]
   fixtures           :- [:map-of :string :map]
   privilege-verdicts :- (ms/InstanceOfClass clojure.lang.Atom)]
  (let [pairs (map vector tests results)]
    (into []
          (keep (fn [eid]
                  (let [{:keys [from transform]} (subject-by-eid eid)]
                    (when transform
                      (data-testing.health/subject-health!
                       (cond-> {:entity_id eid :name (:name transform) :from from}
                         (= :archive from) (assoc :file (::file (archived eid))))
                       transform
                       (for [[entity result] pairs
                             :when (= eid (:transform_id entity))
                             :let  [passed? (= :passed (:status result))]]
                         {:entity_id  (:entity_id entity)
                          :name       (:name entity)
                          :passed?    passed?
                          :definition (when passed? (test-definition entity fixtures))})
                       privilege-verdicts)))))
          (distinct (map :transform_id tests)))))

(mu/defn run-archive! :- ::data-testing.schema/adhoc-run
  "Run the TransformTests in `ingestion`, the ingested serialization archive, that `:selection` names: `:all`, or a
  list of entity ids. Return each test's result, sorted by file, then a `missing` result for each entity id of
  `:selection` that no test of the archive has. Each test of another type is refused. With `:health?`, also return the
  [[data-testing.health/subject-health!]] of each transform the tests ran against. Records nothing. The subjects and
  fixtures of the tests resolve against the whole archive.

  Assumes an archive that serialization lint reports no errors for. Throws the first file that ingestion could not
  read, and when a TransformTest, or a transform or fixture that one names, does not match its model's schema."
  [ingestion   :- ::ingestion
   {:keys [selection health?]} :- [:map {:closed true}
                                   [:selection ::data-testing.schema/adhoc-run.selection]
                                   [:health?   :boolean]]]
  (let [all-keys (ee.serialization/ingest-list ingestion)
        ;; Ingestion records a file it cannot read here, once it has listed the keys, and leaves it out of them.
        _        (some-> (first (ee.serialization/ingest-errors ingestion)) throw)
        selected (if (= :all selection) (constantly true) (set selection))
        wanted?  (fn [[_model eid :as k]] (and (saved-test-key? k) (selected eid)))
        tests    (sort-by ::file (entities ingestion (fn [[model :as k]] (and (= :model/TransformTest model) (wanted? k)))))
        ;; Not checked against their schemas: they are refused, and no run reads them.
        others   (unchecked-entities ingestion (fn [[model :as k]] (and (not= :model/TransformTest model) (wanted? k))))
        held     (into #{} (comp (filter saved-test-key?) (map second)) all-keys)
        unknown  (if (= :all selection) [] (into [] (comp (remove held) (distinct)) selection))
        eids     (into [] (comp (map :transform_id) (distinct)) tests)
        archived (u/index-by :entity_id (entities ingestion (of-model :model/Transform (set eids))))
        by-eid   (subjects eids archived)
        fixtures (fixtures-by-entity-id ingestion tests)
        verdicts (atom {})
        ran      (mapv #(test-result! % (by-eid (:transform_id %)) fixtures verdicts) tests)
        results  (-> (->> (concat ran (map unsupported-result others))
                          (sort-by :file)
                          vec)
                     (into (map unknown-test-result) unknown))]
    (cond-> {:status  (if (every? #(= :passed (:status %)) results) :passed :failed)
             :results results}
      health? (assoc :health (health! tests ran by-eid archived fixtures verdicts)))))
