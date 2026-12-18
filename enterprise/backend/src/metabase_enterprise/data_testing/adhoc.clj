(ns metabase-enterprise.data-testing.adhoc
  "Ad hoc runs: the transform tests in a serialization archive, each run against the transform it names and with the
  fixtures its inputs name, taken from the archive first and from the instance second. A saved test of another type is
  refused, since ad hoc runs do not run it yet. Nothing is saved."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase.serialization.core :as serialization]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(defn- import-column
  "The values of the column `k` of the `entities` of `model`, imported as a serialization import imports them, without
  creating the Databases, Tables and Fields that this instance lacks."
  [model k entities]
  (let [{import-values :import as :as} (get (serialization/transforms model) k)]
    (import-values serialization/app-db-store entities (mapv (or as k) entities) {:create-missing? false})))

(defn- entities
  "Each entity in `ingestion` whose `[model entity-id]` key `wanted?` holds, normalized by its model's schema, with its
  model under `::model` and the path of its file under `::file`."
  [ingestion wanted?]
  (let [ks (filterv wanted? (ee.serialization/ingest-list ingestion))]
    (mapv (fn [[model :as k] entity]
            (assoc (serialization/check-entity model entity)
                   ::model model
                   ::file  (ee.serialization/ingest-path ingestion k)))
          ks
          (ee.serialization/ingest-many ingestion ks))))

(defn- of-model
  "A `wanted?` of [[entities]]: the entities of `model` whose entity id `wanted-eids` holds."
  [model wanted-eids]
  (fn [[k-model eid]]
    (and (= model k-model) (contains? wanted-eids eid))))

(defn- transform-definition
  "The archive Transform `entity` as the runner takes an unsaved transform."
  [{:keys [name description] :as entity}]
  {:name        name
   :description description
   :source      (first (import-column :model/Transform :source [entity]))
   :target      (first (import-column :model/Transform :target [entity]))})

(defn- test-definition
  "The definition of the archive TransformTest `entity`, with each input that names a fixture replaced by the rows of
  that fixture in `fixtures`, by entity id. Throws `::data-testing.errors/missing-fixture` for a fixture that
  `fixtures` lacks."
  [entity fixtures]
  (-> (data-testing.runner/test-definition entity)
      (assoc :now (first (import-column :model/TransformTest :now [entity])))
      (update :inputs data-testing.fixture/resolve-inputs fixtures)))

(defn- run-result
  "The status of a run of the test `entity` against `transform`, and its result or why it has none."
  [entity transform fixtures privilege-verdicts]
  (try
    (let [result (data-testing.runner/run-adhoc-test! :transform transform (test-definition entity fixtures)
                                                      privilege-verdicts)]
      {:status (:status result) :result result})
    (catch Exception e
      (if-let [error-type (:error-type (ex-data e))]
        {:status :refused
         :error  {:error_code (data-testing.errors/code "transform-test" error-type)
                  :message    (ex-message e)}}
        (do
          (log/warnf e "Ad hoc run of transform test %s threw an unexpected error" (:entity_id entity))
          {:status :error
           :error  {:message (ex-message e)}})))))

(defn- test-result
  "The [[::data-testing.schema/adhoc-run.result]] of the archive TransformTest `entity`. Its transform is the one in
  `archived`, by entity id, or else the one on this instance."
  [entity archived fixtures privilege-verdicts]
  (let [subject-eid (:transform_id entity)
        archive     (get archived subject-eid)
        instance    (when-not archive
                      (data-testing.db/transform-by-entity-id subject-eid))
        outcome     {:test_type :transform
                     :entity_id (:entity_id entity)
                     :name      (:name entity)
                     :file      (::file entity)
                     :subject   {:entity_id subject-eid
                                 :from      (cond archive :archive instance :instance)}}]
    (cond
      archive
      (merge outcome
             (try
               (run-result entity (transform-definition archive) fixtures privilege-verdicts)
               (catch Exception e
                 {:status :error
                  :error  {:message (ex-message e)}})))

      instance
      (merge outcome (run-result entity instance fixtures privilege-verdicts))

      :else
      (assoc outcome
             :status :missing
             :error  {:message (tru "Neither the archive nor this instance has a transform with entity id {0}."
                                    subject-eid)}))))

(defn- unsupported-result
  "The [[::data-testing.schema/adhoc-run.result]] of the archive saved test `entity`, of a type that ad hoc runs do not
  run yet: refused."
  [entity]
  (let [{:keys [test-type subject-key]} (data-testing.models/saved-test-spec (::model entity))]
    {:test_type test-type
     :entity_id (:entity_id entity)
     :name      (:name entity)
     :file      (::file entity)
     :subject   {:entity_id (subject-key entity)
                 :from      nil}
     :status    :refused
     :error     {:error_code (data-testing.errors/code (str (name test-type) "-test")
                                                       ::data-testing.errors/unsupported-test-type)
                 :message    (tru "Ad hoc runs do not run {0} tests yet, only transform tests." (name test-type))}}))

(defn- fixtures-by-entity-id
  "The fixtures that the inputs of `tests` name, by entity id: those in `ingestion`, and the others from this instance."
  [ingestion tests]
  (let [inputs   (mapv :inputs tests)
        named    (into #{} (mapcat data-testing.fixture/fixture-ids) inputs)
        archived (entities ingestion (of-model :model/TestFixture named))]
    (merge (data-testing.fixture/fixtures-by-entity-id inputs)
           (into {}
                 (map (fn [{:keys [entity_id columns rows]}] [entity_id {:columns columns :rows rows}]))
                 archived))))

(defn- saved-test-key?
  "Whether `[model entity-id]` names a saved test. Every saved-test model derives from `::saved-test`, so a test type
  added later is refused until ad hoc runs run it, rather than left out of the results."
  [[model]]
  (isa? model ::data-testing.models/saved-test))

(defn- unknown-test-result
  "The [[::data-testing.schema/adhoc-run.unknown-test]] of `eid`, which the run was asked for and the archive lacks."
  [eid]
  {:entity_id eid
   :status    :missing
   :error     {:message (tru "The archive has no test with entity id {0}." eid)}})

(mu/defn run-archive! :- ::data-testing.schema/adhoc-run
  "Run the TransformTests in `ingestion`, the ingested serialization archive, that `selection` names: `:all`, or a list
  of entity ids. Return each test's result, by file, then a `missing` result for each entity id of `selection` that no
  test of the archive has. Each saved test of another type is refused. Records nothing. The subjects and fixtures of
  the tests resolve against the whole archive.

  Assumes a valid archive, as serialization lint reports one: an entity that a run reads and that does not match its
  model's schema throws."
  [ingestion :- [:fn {:error/message "an ingested serialization archive"}
                 #(satisfies? ee.serialization/Ingestable %)]
   selection :- ::data-testing.schema/adhoc-run.selection]
  (let [selected (if (= :all selection) (constantly true) (set selection))
        wanted?  (fn [[_model eid :as k]] (and (saved-test-key? k) (selected eid)))
        tests    (entities ingestion (fn [[model :as k]] (and (= :model/TransformTest model) (wanted? k))))
        others   (entities ingestion (fn [[model :as k]] (and (not= :model/TransformTest model) (wanted? k))))
        held     (into #{} (comp (filter saved-test-key?) (map second)) (ee.serialization/ingest-list ingestion))
        unknown  (if (= :all selection) [] (into [] (comp (remove held) (distinct)) selection))
        archived (into {}
                       (map (juxt :entity_id identity))
                       (entities ingestion (of-model :model/Transform (into #{} (map :transform_id) tests))))
        fixtures (fixtures-by-entity-id ingestion tests)
        verdicts (atom {})
        results  (-> (->> (concat (mapv #(test-result % archived fixtures verdicts) tests)
                                  (map unsupported-result others))
                          (sort-by :file)
                          vec)
                     (into (map unknown-test-result) unknown))]
    {:status  (if (every? #(= :passed (:status %)) results) :passed :failed)
     :results results}))
