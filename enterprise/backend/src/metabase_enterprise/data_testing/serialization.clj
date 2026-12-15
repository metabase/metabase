(ns metabase-enterprise.data-testing.serialization
  "The SerDes of test suites and of saved tests. A saved test is stored in the directory of the file of the subject it
  tests."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase.lib.core :as lib]
   [metabase.serialization.core :as serialization]))

(set! *warn-on-reflection* true)

(defn- subject-storage-paths
  "The storage path of each of `tests`, saved tests whose `subject-key` holds the entity id of a row of
  `subject-model`: the path of the subject's file, as a directory, then the test's name. The subject's path is computed
  from a stub of the subject, read with `columns` besides its entity id and name. `fk-models` maps each key the path
  reads to the model whose row the key names and a fn of the subject's row returning that row's id. `with-refs`
  returns the stub, given the stub's name and entity id and a map from each key of `fk-models` to the reference of its
  row."
  [tests {:keys [store]} subject-model subject-key columns fk-models with-refs]
  (let [rows     (vals (serialization/select-by-refs store
                                                     subject-model
                                                     (into #{} (keep subject-key) tests)
                                                     (into [:entity_id :name] columns)))
        fk-refs  (into {}
                       (map (fn [[k [model row-id]]]
                              [k (zipmap (map :entity_id rows)
                                         (serialization/column-refs store
                                                                    model
                                                                    (map row-id rows)))]))
                       fk-models)
        subjects (into {}
                       (map (fn [{eid :entity_id subject-name :name}]
                              [eid (with-refs {:serdes/meta [{:model (name subject-model)}]
                                               :name        subject-name
                                               :entity_id   eid}
                                     (into {} (map (fn [[k refs]] [k (get refs eid)])) fk-refs))]))
                       rows)
        paths    (serialization/batch-storage-paths store (mapv #(get subjects (subject-key %)) tests))]
    (mapv (fn [saved-test path]
            (conj path {:label (:name saved-test) :key (:entity_id saved-test)}))
          tests paths)))

(defn- subject-import-dependencies
  "The row of `subject-model` that each of the saved tests `entities` names in `subject-key`."
  [subject-model subject-key entities]
  (mapv (fn [saved-test]
          #{[subject-model (subject-key saved-test)]})
        entities))

(defn transform-test-storage-paths
  "The storage path of each of the TransformTest `entities`, in the directory of the file of its Transform."
  [entities ctx]
  (subject-storage-paths entities ctx :model/Transform :transform_id
                         [:collection_id]
                         {:collection_id [:model/Collection :collection_id]}
                         merge))

(defn transform-test-import-dependencies
  "The Transform each of the TransformTest `entities` tests."
  [entities]
  (subject-import-dependencies :model/Transform :transform_id entities))

(defn card-test-storage-paths
  "The storage path of each of the CardTest `entities`, in the directory of the file of its Card, which a collection,
  a dashboard or a document holds."
  [entities ctx]
  (subject-storage-paths entities ctx :model/Card :card_id
                         [:collection_id :dashboard_id :document_id]
                         {:collection_id [:model/Collection :collection_id]
                          :dashboard_id  [:model/Dashboard :dashboard_id]
                          :document_id   [:model/Document :document_id]}
                         merge))

(defn card-test-import-dependencies
  "The Card each of the CardTest `entities` tests."
  [entities]
  (subject-import-dependencies :model/Card :card_id entities))

(defn action-test-storage-paths
  "The storage path of each of the ActionTest `entities`, in the directory of the file of its Action, which its
  collection holds."
  [entities ctx]
  (subject-storage-paths entities ctx :model/Action :action_id
                         [:collection_id :model_id]
                         {:collection_id [:model/Collection :collection_id]
                          :model_id      [:model/Card :model_id]}
                         merge))

(defn action-test-import-dependencies
  "The Action each of the ActionTest `entities` tests."
  [entities]
  (subject-import-dependencies :model/Action :action_id entities))

(defn- table-subject-test-storage-paths
  "The storage path of each of the saved tests `entities`, in the directory of the file of the row of `subject-model`
  that its `subject-key` names: a Segment or a Measure, whose table places its file."
  [subject-model subject-key entities ctx]
  ;; The table that the subject's definition reads places the subject's file. The stub's definition names only that
  ;; table, so the path does not depend on exporting the subject's own definition, which can fail.
  (subject-storage-paths entities ctx subject-model subject-key
                         [:definition :table_id]
                         {:table [:model/Table (fn [{:keys [definition] table-id :table_id}]
                                                 ;; The model sets `table_id` from the definition; a row written to
                                                 ;; the table directly can disagree.
                                                 (or (some-> (not-empty definition) lib/primary-source-table-id)
                                                     table-id))]}
                         (fn [stub {:keys [table]}]
                           (assoc stub :definition {:lib/type :mbql/query
                                                    :stages   [{:lib/type     :mbql.stage/mbql
                                                                :source-table table}]}))))

(defn segment-test-storage-paths
  "The storage path of each of the SegmentTest `entities`, in the directory of the file of its Segment."
  [entities ctx]
  (table-subject-test-storage-paths :model/Segment :segment_id entities ctx))

(defn segment-test-import-dependencies
  "The Segment each of the SegmentTest `entities` tests."
  [entities]
  (subject-import-dependencies :model/Segment :segment_id entities))

(defn measure-test-storage-paths
  "The storage path of each of the MeasureTest `entities`, in the directory of the file of its Measure."
  [entities ctx]
  (table-subject-test-storage-paths :model/Measure :measure_id entities ctx))

(defn measure-test-import-dependencies
  "The Measure each of the MeasureTest `entities` tests."
  [entities]
  (subject-import-dependencies :model/Measure :measure_id entities))

(defn saved-test-export-dependencies
  "The TestFixtures that each of the saved tests `rows` names in its inputs, by primary key. A fixture that this
  instance lacks is left out, so it is no dependency."
  [rows]
  (let [eid->id (into {}
                      (map (juxt :entity_id :id))
                      (data-testing.db/test-fixtures-by-entity-ids
                       (into [] (comp (mapcat (comp data-testing.fixture/fixture-ids :inputs)) (distinct)) rows)
                       [:id :entity_id]))]
    (mapv (fn [{:keys [inputs]}]
            (into #{}
                  (keep #(some->> (get eid->id %) (vector :model/TestFixture)))
                  (data-testing.fixture/fixture-ids inputs)))
          rows)))

(defn test-fixture-storage-paths
  "The storage path of each of the TestFixture `entities`: a file in `data_test_fixtures` named after the fixture's
  name."
  [entities _ctx]
  (mapv (fn [fixture]
          [{:label "data_test_fixtures"} {:label (:name fixture) :key (:entity_id fixture)}])
        entities))

(defn test-suite-storage-paths
  "The storage path of each of the TestSuite `entities`: a file named after the suite, in `test_suites`."
  [entities _ctx]
  (mapv (fn [suite]
          [{:label "test_suites"} {:label (:name suite) :key (:entity_id suite)}])
        entities))
