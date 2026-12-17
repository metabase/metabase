(ns metabase-enterprise.data-testing.adhoc
  "Ad hoc runs: the transform tests in a serialization archive, each run against the transform it names and with the
  fixtures its inputs name, taken from the archive first and from the instance second. Nothing is saved."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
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
  "Each entity of `model` in `ingestion` whose entity id `wanted?` holds, normalized by its model's schema, with the
  path of its file under `::file`."
  [ingestion model wanted?]
  (let [ks (filterv (fn [[k-model eid]] (and (= model k-model) (wanted? eid)))
                    (ee.serialization/ingest-list ingestion))]
    (mapv (fn [k entity]
            (assoc (serialization/check-entity model entity) ::file (ee.serialization/ingest-path ingestion k)))
          ks
          (ee.serialization/ingest-many ingestion ks))))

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

(defn- fixtures-by-entity-id
  "The fixtures that the inputs of `tests` name, by entity id: those in `ingestion`, and the others from this instance."
  [ingestion tests]
  (let [inputs   (mapv :inputs tests)
        named    (into #{} (mapcat data-testing.fixture/fixture-ids) inputs)
        archived (entities ingestion :model/TestFixture named)]
    (merge (data-testing.fixture/fixtures-by-entity-id inputs)
           (into {}
                 (map (fn [{:keys [entity_id columns rows]}] [entity_id {:columns columns :rows rows}]))
                 archived))))

(mu/defn run-archive! :- ::data-testing.schema/adhoc-run
  "Run every TransformTest in `ingestion`, the ingested serialization archive, and return each test's result, by file.
  Records nothing.

  Assumes a valid archive, as serialization lint reports one: an entity that a run reads and that does not match its
  model's schema throws."
  [ingestion :- [:fn {:error/message "an ingested serialization archive"}
                 #(satisfies? ee.serialization/Ingestable %)]]
  (let [tests    (sort-by ::file (entities ingestion :model/TransformTest (constantly true)))
        archived (into {}
                       (map (juxt :entity_id identity))
                       (entities ingestion :model/Transform (into #{} (map :transform_id) tests)))
        fixtures (fixtures-by-entity-id ingestion tests)
        verdicts (atom {})
        results  (mapv #(test-result % archived fixtures verdicts) tests)]
    {:status  (if (every? #(= :passed (:status %)) results) :passed :failed)
     :results results}))
