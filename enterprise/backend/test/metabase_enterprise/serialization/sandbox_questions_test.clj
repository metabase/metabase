(ns metabase-enterprise.serialization.sandbox-questions-test
  "Exports leave out sandbox questions and their Collection, and imports refuse to create one."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.extract :as extract]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase.search.test-util :as search.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(use-fixtures :each (fn [f] (search.tu/with-index-disabled (f))))

(defn- ids-by-model [model-name extraction]
  (into #{}
        (comp (filter #(= model-name ((comp :model last :serdes/meta) %)))
              (map (comp second serialization/key-of)))
        extraction))

(deftest skip-sandbox-questions-test
  (testing "No export takes the Collection of sandbox questions or a Card in it"
    (mt/with-empty-h2-app-db!
      (let [sandbox-questions-id (t2/select-one-pk :model/Collection :namespace "sandbox-questions")]
        (mt/with-temp [:model/Card {card-id :id card-eid :entity_id} {:name "Sandbox question" :collection_id sandbox-questions-id}
                       :model/Card {control-eid :entity_id}          {:name "Ordinary question"}]
          (let [collection-eid (t2/select-one-fn :entity_id :model/Collection :id sandbox-questions-id)]
            (doseq [opts [{}
                          {:targets [[:model/Card card-id]]}
                          {:targets [[:model/Collection sandbox-questions-id]]}]]
              (testing (pr-str opts)
                (let [ser (into [] (extract/extract (merge {:no-settings true :no-data-model true} opts)))]
                  (when (empty? opts)
                    (is (contains? (ids-by-model "Card" ser) control-eid)))
                  (is (not (contains? (ids-by-model "Card" ser) card-eid)))
                  (is (not (contains? (ids-by-model "Collection" ser) collection-eid))))))))))))

(defn- load-failure-messages!
  "Loads `ingestion`, expecting it to throw, and returns the thrown exception's cause-chain messages."
  [ingestion]
  (try
    (serdes.load/load-metabase! ingestion)
    ["load-metabase! unexpectedly succeeded"]
    (catch Exception e
      (into [] (keep ex-message) (take-while some? (iterate ex-cause e))))))

(deftest import-cannot-create-a-sandbox-question-test
  (testing "an import refuses a Card in the Collection of sandbox questions, which every app DB has"
    (let [extracted (atom nil)]
      (mt/with-empty-h2-app-db!
        (let [db   (ts/create! :model/Database :name "my-db" :engine :postgres)
              card (ts/create! :model/Card
                               :name          "Native"
                               :dataset_query {:database (:id db) :type :native :native {:query "SELECT 1"}})]
          (reset! extracted {:db   (ts/extract-one "Database" (:id db))
                             :card (ts/extract-one "Card" (:id card))})))
      (let [{:keys [db card]} @extracted]
        (testing "control: the card loads outside it"
          (mt/with-empty-h2-app-db!
            (is (serdes.load/load-metabase! (ts/ingestion-in-memory [db card])))))
        (mt/with-empty-h2-app-db!
          (is (some (partial re-find #"An import cannot create a sandbox question")
                    (load-failure-messages! (ts/ingestion-in-memory
                                             [db (assoc card :collection_id "sandboxquestionscolln")]))))
          (is (not (t2/exists? :model/Card :name "Native"))))))))

(deftest second-import-keeps-one-collection-of-sandbox-questions-test
  (testing "importing twice leaves the one Collection of sandbox questions that every app DB has"
    (let [extracted (atom nil)]
      (mt/with-empty-h2-app-db!
        (ts/create! :model/Collection :name "Basic Collection")
        (reset! extracted (into [] (extract/extract {:include-h2? true}))))
      (mt/with-empty-h2-app-db!
        (dotimes [_ 2]
          (serdes.load/load-metabase! (ts/ingestion-in-memory @extracted)))
        (is (= 1 (t2/count :model/Collection :name "Basic Collection")))
        (is (= 1 (t2/count :model/Collection :namespace "sandbox-questions")))))))
