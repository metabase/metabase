(ns metabase-enterprise.dependencies.result-metadata-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.dependencies.calculation :as deps.calculation]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.result-metadata :as deps.result-metadata]
   [metabase-enterprise.dependencies.task.result-metadata :as task.result-metadata]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.test :as met]
   [metabase.app-db.core :as mdb]
   [metabase.batch-processing.core :as grouper]
   [metabase.config.core :as config]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as queries.card]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private table-query deps.test/table-query)

(def ^:private card-query deps.test/card-query)

(def ^:private pending? deps.test/result-metadata-pending?)

(defn- do-with-inference
  "Run `thunk` with the job's inference of a card done by `f`, called with the real inference, the query and the card."
  [f thunk]
  (let [infer (mt/original-fn #'queries/infer-metadata-with-model-overrides)]
    (mt/with-dynamic-fn-redefs [queries/infer-metadata-with-model-overrides (fn [query card & _] (f infer query card))]
      (thunk))))

(defn- measure-query [measure-id]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/aggregate (lib.metadata/measure mp measure-id)))))

(defn- native-card-query [card-id]
  (let [tag (str "#" card-id)]
    (-> (lib/native-query (mt/metadata-provider) (str "SELECT * FROM {{" tag "}}"))
        (lib/with-template-tags {tag {:type         :card
                                      :card-id      card-id
                                      :name         tag
                                      :display-name tag
                                      :id           (str (random-uuid))}}))))

(defn- run-jobs!
  "Run the dependency job, whose current dependencies the result metadata job waits for, then the result metadata job,
  as each triggers the other, until neither has anything left to do."
  []
  (mt/with-premium-features #{:dependencies}
    (loop [runs 1]
      (deps.test/synchronously-run-dependency-job!)
      (when (and (pos? (deps.result-metadata/update-result-metadata! 1000 {})) (< runs 20))
        (recur (inc runs))))))

(defn- column [card-id column-name]
  (some #(when (= column-name (:name %)) %)
        (t2/select-one-fn :result_metadata :model/Card :id card-id)))

(defn- rename-column [metadata column-name display-name]
  (mapv #(cond-> % (= column-name (:name %)) (assoc :display_name display-name)) metadata))

(defmacro ^:private with-dependencies-feature
  "Run `body` with the dependencies feature, each write committing on its own as it does between real requests."
  [& body]
  `(mt/test-helpers-set-global-values!
     (mt/with-premium-features #{:dependencies}
       ~@body)))

(defn- reprocess!
  "Have the result metadata job process the Cards with `card-ids` again, as if they changed."
  [& card-ids]
  (dependencies.db/delete-result-metadata-statuses! (vec card-ids)))

(defn- rederive!
  "Run one batch of the result metadata job."
  []
  (mt/with-premium-features #{:dependencies}
    (deps.result-metadata/update-result-metadata! 1000 {})))

(defn- do-with-field-display-name!
  "Run `thunk` with `display-name` set by a user as the display name of the Field with `field-id`."
  [field-id display-name thunk]
  (mt/with-temp-vals-in-db :model/Field field-id {:display_name (t2/select-one-fn :display_name :model/Field :id field-id)}
    (try
      (field-user-settings/upsert-field-user-settings! {:id field-id} {:display_name display-name})
      (thunk)
      (finally
        (field-user-settings/delete-field-user-settings! (field-user-settings/ids-of-fields [field-id]))))))

(defmacro ^:private with-field-display-name!
  "Run `body` with `display-name` set by a user as the display name of the Field with `field-id`."
  [field-id display-name & body]
  `(do-with-field-display-name! ~field-id ~display-name (fn [] ~@body)))

(defn- add-grand-total [query]
  (lib/expression query "Grand total" (lib/* (lib.metadata/field (mt/metadata-provider) (mt/id :orders :total)) 2)))

(deftest model-query-edit-test
  (testing "editing a model's query re-derives the MBQL cards depending on it transitively, but not past a native card"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {model-id :id}        {:type :model :dataset_query (table-query :orders)}
                     :model/Card {question-id :id}     {:dataset_query (card-query model-id)}
                     :model/Card {nested-id :id}       {:dataset_query (card-query question-id)}
                     :model/Card {native-id :id}       {:dataset_query (native-card-query model-id)}
                     :model/Card {after-native-id :id} {:dataset_query (card-query native-id)}]
        (run-jobs!)
        (is (nil? (column question-id "Grand total")))
        (queries.card/update-cards! [{:id model-id :dataset_query (add-grand-total (table-query :orders))}])
        (is (pending? question-id))
        (run-jobs!)
        (is (some? (column question-id "Grand total")))
        (is (some? (column nested-id "Grand total")))
        (testing "the card depending on the native card is left alone"
          (is (nil? (column after-native-id "Grand total"))))
        (is (not-any? pending? [model-id question-id nested-id]))
        (testing "a column no longer inferred is removed"
          (queries.card/update-cards! [{:id model-id :dataset_query (table-query :orders)}])
          (run-jobs!)
          (is (nil? (column question-id "Grand total")))
          (is (nil? (column nested-id "Grand total"))))))))

(deftest run-metadata-test
  (testing "re-deriving a card keeps the fingerprints and types its run stored for the columns it still has"
    (with-dependencies-feature
      (let [mp    (mt/metadata-provider)
            query (-> (table-query :orders)
                      (lib/aggregate (lib/count))
                      (lib/breakout (lib.metadata/field mp (mt/id :orders :product_id))))]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
          (mt/with-test-user :crowberto
            (qp/process-query (qp/userland-query query {:card-id card-id})))
          (let [run-count (column card-id "count")]
            (is (some? (:fingerprint run-count)))
            (run-jobs!)
            (with-field-display-name! (mt/id :orders :product_id) "Item"
              (run-jobs!)
              (is (= "Item" (:display_name (column card-id "PRODUCT_ID"))))
              (is (= (select-keys run-count [:base_type :fingerprint])
                     (select-keys (column card-id "count") [:base_type :fingerprint]))))))))))

(deftest fingerprints-come-only-from-stored-metadata-test
  (testing "re-deriving a card keeps the stored fingerprints and adds none for a column the stored metadata lacks"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} (mt/card-with-metadata {:dataset_query (table-query :venues)})]
        (let [marker {:global {:distinct-count 7}}
              stored (->> (t2/select-one-fn :result_metadata :model/Card :id card-id)
                          (remove #(= "PRICE" (:name %)))
                          (mapv #(cond-> % (= "ID" (:name %)) (assoc :fingerprint marker))))]
          (queries.card/update-cards! [{:id card-id :result_metadata stored}])
          (run-jobs!)
          (reprocess! card-id)
          (run-jobs!)
          (is (some? (column card-id "PRICE")))
          (is (nil? (:fingerprint (column card-id "PRICE"))))
          (is (= marker (:fingerprint (column card-id "ID")))))))))

(deftest native-parent-test
  (testing "a card depending on a changed model directly is re-derived even when it also depends on a native card"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {model-id :id}  (mt/card-with-metadata {:type          :model
                                                                         :dataset_query (table-query :orders)})
                     :model/Card {native-id :id} {:dataset_query   (native-card-query model-id)
                                                  :result_metadata (t2/select-one-fn :result_metadata :model/Card
                                                                                     :id model-id)}]
        (let [mp       (mt/metadata-provider)
              query    (card-query model-id)
              native   (lib.metadata/card mp native-id)
              joined   (lib/join query (lib/join-clause native [(lib/= (lib/ref (lib.metadata/field mp (mt/id :orders :id)))
                                                                       (lib/ref (lib.metadata/field mp (mt/id :orders :id))))]))]
          (mt/with-temp [:model/Card {joined-id :id} {:dataset_query joined}]
            (run-jobs!)
            (queries.card/update-cards! [{:id model-id :dataset_query (add-grand-total (table-query :orders))}])
            (run-jobs!)
            (is (some? (column joined-id "Grand total")))))))))

(deftest internal-card-test
  (testing "the job leaves the result metadata of cards Metabase created itself, such as Usage Analytics, alone"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {model-id :id}    {:type :model :dataset_query (table-query :orders)}
                     :model/Card {card-id :id}     {:dataset_query (card-query model-id)}
                     :model/Card {internal-id :id} {:dataset_query (card-query model-id)
                                                    :creator_id    config/internal-mb-user-id}]
        (run-jobs!)
        (queries.card/update-cards! [{:id model-id :dataset_query (add-grand-total (table-query :orders))}])
        (run-jobs!)
        (is (some? (column card-id "Grand total")))
        (is (nil? (column internal-id "Grand total")))))))

(deftest metadata-edit-test
  (testing "editing a model's column overrides re-derives the cards on the model, which take them"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {model-id :id} {:type :model :dataset_query (table-query :orders)}
                     :model/Card {card-id :id}  {:dataset_query (card-query model-id)}]
        (run-jobs!)
        (queries.card/update-cards! [{:id model-id :result_metadata (rename-column (t2/select-one-fn :result_metadata :model/Card
                                                                                                     :id model-id)
                                                                                   "TOTAL" "Grand total")}])
        (is (pending? card-id))
        (run-jobs!)
        (is (= "Grand total" (:display_name (column card-id "TOTAL"))))))))

(deftest model-overrides-test
  (testing "re-deriving a model after its table changed keeps the model's column overrides"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {model-id :id} {:type :model :dataset_query (table-query :orders)}]
        (run-jobs!)
        (queries.card/update-cards! [{:id model-id :result_metadata (rename-column (t2/select-one-fn :result_metadata :model/Card
                                                                                                     :id model-id)
                                                                                   "TOTAL" "Grand total")}])
        (with-field-display-name! (mt/id :orders :total) "Order total"
          (is (pending? model-id))
          (run-jobs!)
          (is (not (pending? model-id)))
          (is (= "Grand total" (:display_name (column model-id "TOTAL")))))))))

(defn- do-with-field-changes!
  "Run `thunk` with `changes` written to the Field with `field-id` as a sync or an admin writes them."
  [field-id changes thunk]
  (let [stored (select-keys (t2/select-one :model/Field :id field-id) (keys changes))]
    (field/update-fields! [(assoc changes :id field-id)])
    (try
      (thunk)
      (finally
        (field/update-fields! [(assoc stored :id field-id)])))))

(deftest changes-pass-models-test
  (testing "a change of a field reaches the cards behind a chain of models, except for what a model's column overrides"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {first-id :id}    {:type :model :dataset_query (table-query :orders)}
                     :model/Card {second-id :id}   {:type :model :dataset_query (card-query first-id)}
                     :model/Card {question-id :id} {:dataset_query (card-query second-id)}]
        (run-jobs!)
        (let [cards  [first-id second-id question-id]
              values (fn [column-name k] (mapv #(get (column % column-name) k) cards))]
          (testing "types"
            (do-with-field-changes! (mt/id :orders :total)
                                    {:base_type :type/Decimal :effective_type :type/Decimal :database_type "DECIMAL"}
                                    (fn []
                                      (run-jobs!)
                                      (is (= (repeat 3 :type/Decimal) (values "TOTAL" :base_type)))
                                      (is (= (repeat 3 :type/Decimal) (values "TOTAL" :effective_type))))))
          (testing "coercion"
            (doseq [coercion [:Coercion/UNIXSeconds->DateTime :Coercion/UNIXMilliSeconds->DateTime]]
              (do-with-field-changes! (mt/id :orders :quantity)
                                      {:coercion_strategy coercion :effective_type :type/Instant}
                                      (fn []
                                        (run-jobs!)
                                        (is (= (repeat 3 :type/Instant) (values "QUANTITY" :effective_type)))
                                        (is (= (repeat 3 coercion) (values "QUANTITY" :coercion_strategy)))))))
          (testing "the display name is an override of the model"
            (with-field-display-name! (mt/id :orders :total) "Amount"
              (run-jobs!)
              (is (= (repeat 3 "Total") (values "TOTAL" :display_name))))))))))

(deftest field-user-settings-test
  (testing "renaming a field re-derives the MBQL cards reading its table"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :orders)}]
        (run-jobs!)
        (with-field-display-name! (mt/id :orders :total) "Grand total"
          (is (pending? card-id))
          (run-jobs!)
          (is (= "Grand total" (:display_name (column card-id "TOTAL"))))
          (is (not (pending? card-id))))))))

(deftest measure-edit-test
  (testing "changing a measure's definition re-derives a card using it"
    (with-dependencies-feature
      (mt/with-temp [:model/Measure {measure-id :id} {:name       "Measure"
                                                      :creator_id (mt/user->id :rasta)
                                                      :definition (-> (table-query :orders) (lib/aggregate (lib/count)))}
                     :model/Card    {card-id :id}    {:dataset_query (measure-query measure-id)}]
        (run-jobs!)
        (let [column-name #(:name (first (t2/select-one-fn :result_metadata :model/Card :id card-id)))]
          (is (= "count" (column-name)))
          (measure/update-measures! [{:id measure-id :definition (-> (table-query :orders)
                                                                     (lib/aggregate (lib/avg (lib.metadata/field (mt/metadata-provider)
                                                                                                                 (mt/id :orders :total)))))}])
          (run-jobs!)
          (is (= "avg" (column-name))))))))

(deftest measure-chain-edit-test
  (testing "changing a measure's definition re-derives a card using a measure built on it"
    (with-dependencies-feature
      (mt/with-temp [:model/Measure {inner-id :id} {:name       "Inner"
                                                    :creator_id (mt/user->id :rasta)
                                                    :definition (-> (table-query :orders) (lib/aggregate (lib/count)))}]
        (mt/with-temp [:model/Measure {outer-id :id} {:name       "Outer"
                                                      :creator_id (mt/user->id :rasta)
                                                      :definition (measure-query inner-id)}
                       :model/Card    {card-id :id}  {:dataset_query (measure-query outer-id)}]
          (run-jobs!)
          (let [base-type #(:base_type (first (t2/select-one-fn :result_metadata :model/Card :id card-id)))]
            (is (isa? (base-type) :type/Integer))
            (measure/update-measures! [{:id inner-id :definition (-> (table-query :orders)
                                                                     (lib/aggregate (lib/avg (lib.metadata/field (mt/metadata-provider)
                                                                                                                 (mt/id :orders :total)))))}])
            (run-jobs!)
            (is (isa? (base-type) :type/Float))))))))

(defn- rederive-during-inference!
  "Re-derive the Card with `card-id` while `write!` runs in the middle of its inference, returning how many entities the
  job took."
  [card-id write!]
  (reprocess! card-id)
  (do-with-inference (fn [infer query card]
                       (write!)
                       (infer query card))
                     rederive!))

(defn- store-run-metadata!
  "Store `metadata` as the result metadata of the Card with `card-id`, as a run of the card does."
  [card-id metadata]
  (queries.card/update-cards! [{:id card-id :result_metadata metadata :updated_at :updated_at}]))

(defn- once!
  "A function running `f` the first time it is called and doing nothing after."
  [f]
  (let [called (atom false)]
    (fn [] (when (compare-and-set! called false true) (f)))))

(deftest user-save-during-rederive-test
  (testing "a user's save of a card's query during its re-derive is kept, and the card is re-derived again from it"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :orders)}]
        (run-jobs!)
        (with-field-display-name! (mt/id :orders :total) "Order total"
          (is (pos? (rederive-during-inference!
                     card-id
                     (once! #(queries.card/update-cards! [{:id card-id :dataset_query (add-grand-total (table-query :orders))}])))))
          (is (some? (column card-id "Grand total")))
          (is (pending? card-id))
          (run-jobs!)
          (is (= "Order total" (:display_name (column card-id "TOTAL"))))
          (is (some? (column card-id "Grand total")))
          (is (not (pending? card-id))))))))

(deftest run-write-during-rederive-test
  (testing "a run storing a card's metadata during its re-derive is kept, and the card is re-derived again from it"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :orders)}]
        (run-jobs!)
        (let [run-metadata (-> (t2/select-one-fn :result_metadata :model/Card :id card-id)
                               (rename-column "TOTAL" "Run total")
                               (->> (mapv #(cond-> % (= "ID" (:name %)) (assoc :fingerprint {:global {:distinct-count 7}})))))]
          (with-field-display-name! (mt/id :orders :total) "Order total"
            (is (pos? (rederive-during-inference! card-id (once! #(store-run-metadata! card-id run-metadata)))))
            (run-jobs!)
            (is (= "Order total" (:display_name (column card-id "TOTAL"))))
            (is (= {:global {:distinct-count 7}} (:fingerprint (column card-id "ID"))))))))))

(deftest card-on-card-temporal-unit-test
  (testing "a card on a card takes the new temporal unit with the new display name"
    (with-dependencies-feature
      (let [mp      (mt/metadata-provider)
            by-unit #(-> (table-query :orders)
                         (lib/aggregate (lib/count))
                         (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at)) %)))]
        (mt/with-temp [:model/Card {source-id :id} {:dataset_query (by-unit :month)}
                       :model/Card {card-id :id}   {:dataset_query (card-query source-id)}]
          (run-jobs!)
          (queries.card/update-cards! [{:id source-id :dataset_query (by-unit :year)}])
          (run-jobs!)
          (is (=? {:display_name "Created At: Year" :unit :year}
                  (column card-id "CREATED_AT"))))))))

(deftest card-on-card-type-test
  (testing "a card on a card takes the new type of a column whose type changed upstream"
    (with-dependencies-feature
      (let [total (lib.metadata/field (mt/metadata-provider) (mt/id :orders :total))
            with  #(lib/expression (table-query :orders) "X" %)]
        (mt/with-temp [:model/Card {source-id :id} {:dataset_query (with (lib/* total 2))}
                       :model/Card {card-id :id}   {:dataset_query (card-query source-id)}]
          (run-jobs!)
          (is (isa? (:base_type (column card-id "X")) :type/Number))
          (queries.card/update-cards! [{:id source-id :dataset_query (with (lib/concat total "!"))}])
          (run-jobs!)
          (is (= :type/Text (:base_type (column card-id "X"))))
          (testing "within one root type too, since no run measured the card's types"
            (queries.card/update-cards! [{:id source-id :dataset_query (with (lib/+ (lib.metadata/field (mt/metadata-provider)
                                                                                                        (mt/id :orders :quantity))
                                                                                    1))}])
            (run-jobs!)
            (is (= :type/Integer (:base_type (column card-id "X"))))
            (queries.card/update-cards! [{:id source-id :dataset_query (with (lib/* total 1.5))}])
            (run-jobs!)
            (is (= :type/Float (:base_type (column card-id "X"))))))))))

(deftest alias-less-stored-metadata-test
  (testing "stored columns without aliases are matched by name, so an alias equal to another column's name merges
           nothing"
    (let [stored   [{:name "CREATED_AT" :id 36 :base_type "type/DateTime" :database_type "TIMESTAMP"
                     :fingerprint {:global {:distinct-count 1}}}
                    {:name "CREATED_AT_2" :id 14 :base_type "type/DateTime" :database_type "TIMESTAMP"
                     :fingerprint {:global {:distinct-count 2}}}]
          inferred [{:name "CREATED_AT" :id 36 :base_type :type/DateTime
                     :lib/desired-column-alias "PRODUCTS__via__PRODUCT_ID__CREATED_AT"}
                    {:name "CREATED_AT_2" :id 14 :base_type :type/DateTime :lib/desired-column-alias "CREATED_AT"}]]
      (is (=? [{:id 36 :fingerprint {:global {:distinct-count 1}}}
               {:id 14 :fingerprint {:global {:distinct-count 2}}}]
              (#'deps.result-metadata/patch-result-metadata stored inferred))))))

(deftest kebab-case-stored-metadata-test
  (testing "stored columns with kebab-case keys compare like snake_case ones"
    (is (= [{:semantic_type "type/FK" :fk_target_field_id 29}]
           (#'deps.result-metadata/comparable-metadata
            (mapv #'deps.result-metadata/normalize-column [{:semantic-type :type/FK :fk-target-field-id 29}]))))))

(deftest failure-waits-for-change-test
  (testing "a card whose re-derive keeps failing is given up on, not re-derived again until it or an upstream changes
           again, and then is"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :orders)}
                     :model/Card {card-id :id}   {:dataset_query (card-query source-id)}]
        (run-jobs!)
        (queries.card/update-cards! [{:id source-id :dataset_query (add-grand-total (table-query :orders))}])
        (do-with-inference (fn [_infer _query _card] (throw (ex-info "Inference failed" {})))
                           run-jobs!)
        (is (nil? (column card-id "Grand total")))
        (is (not (pending? card-id)))
        (run-jobs!)
        (is (nil? (column card-id "Grand total")))
        (with-field-display-name! (mt/id :orders :total) "Order total"
          (run-jobs!)
          (is (some? (column card-id "Grand total"))))))))

(deftest result-metadata-job-before-dependency-job-test
  (testing "a card whose dependencies the dependency job computes after its upstream changed is re-derived once it does"
    (with-dependencies-feature
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :orders)}]
          (run-jobs!)
          (let [card-id (:id (first (queries.card/create-cards! [{:name                   "Dependent"
                                                                  :display                :table
                                                                  :visualization_settings {}
                                                                  :creator_id             (mt/user->id :rasta)
                                                                  :database_id            (mt/id)
                                                                  :dataset_query          (card-query source-id)}])))]
            (queries.card/update-cards! [{:id source-id :dataset_query (add-grand-total (table-query :orders))}])
            (mt/with-premium-features #{:dependencies}
              (deps.result-metadata/update-result-metadata! 1000 {}))
            (run-jobs!)
            (is (some? (column card-id "Grand total")))))))))

(deftest new-edge-to-upstream-processed-before-save-test
  (testing "a new dependency on a card processed before the dependent was saved has the card itself not processed again"
    (with-dependencies-feature
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :orders)}
                       :model/Card _               {:dataset_query (card-query source-id)}]
          (run-jobs!)
          (is (not (pending? source-id)))
          (Thread/sleep 5)
          (queries.card/create-cards! [{:name                   "Dependent"
                                        :display                :table
                                        :visualization_settings {}
                                        :creator_id             (mt/user->id :rasta)
                                        :database_id            (mt/id)
                                        :dataset_query          (card-query source-id)}])
          (deps.test/synchronously-run-dependency-job!)
          (is (not (pending? source-id))))))))

(deftest new-dependent-of-upstream-processed-before-its-edges-test
  (testing "a card whose upstream changed and was processed before the card's dependencies existed is re-derived when
           they are computed, even when the card was saved again meanwhile"
    (with-dependencies-feature
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :orders)}]
          (run-jobs!)
          (let [card-id (:id (first (queries.card/create-cards! [{:name                   "Dependent"
                                                                  :display                :table
                                                                  :visualization_settings {}
                                                                  :creator_id             (mt/user->id :rasta)
                                                                  :database_id            (mt/id)
                                                                  :dataset_query          (card-query source-id)}])))]
            (queries.card/update-cards! [{:id source-id :dataset_query (add-grand-total (table-query :orders))}])
            (deps.result-metadata/update-result-metadata! 1000 {})
            (queries.card/update-cards! [{:id card-id :name "Renamed"}])
            (run-jobs!)
            (is (some? (column card-id "Grand total")))))))))

(deftest job-reruns-while-it-takes-entities-test
  (testing "the job runs again right away while it took entities, since a card it stored changed in turn"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :orders)}
                     :model/Card _               {:dataset_query (card-query source-id)}]
        (deps.test/synchronously-run-dependency-job!)
        (is (= 1 (#'task.result-metadata/run-batch! {})))
        (run-jobs!)
        (is (nil? (#'task.result-metadata/run-batch! {})))))))

(deftest storing-card-triggers-jobs-test
  (testing "the job stores a re-derived card through the Card model, so its hooks trigger the jobs, and keeps its
           updated_at"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :orders)}
                     :model/Card {card-id :id}   {:dataset_query (card-query source-id)}]
        (deps.test/synchronously-run-dependency-job!)
        (let [submitted (atom [])
              before    (t2/select-one-fn :updated_at :model/Card :id card-id)]
          (queries.card/update-cards! [{:id source-id :dataset_query (add-grand-total (table-query :orders))}])
          (deps.test/synchronously-run-dependency-job!)
          (mt/with-dynamic-fn-redefs [grouper/submit! (fn [_queue write] (swap! submitted conj write))]
            (rederive!)
            (rederive!))
          (is (some? (column card-id "Grand total")))
          (is (= before (t2/select-one-fn :updated_at :model/Card :id card-id)))
          (is (seq @submitted)))))))

(deftest storing-card-leaves-dependencies-current-test
  (testing "storing a re-derived card leaves its dependencies current"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :orders)}]
        (run-jobs!)
        (t2/update! (t2/table-name :model/Card) :id card-id {:result_metadata (json/encode [])})
        (reprocess! card-id)
        (rederive!)
        (is (some? (column card-id "TOTAL")))
        (is (not (deps.test/dependency-pending? :card card-id)))))))

(deftest sandboxed-creator-test
  (testing "a card is re-derived as no user, so its creator's sandbox doesn't decide its columns, and the columns its
           stored metadata lacks get no fingerprint"
    (met/with-gtaps! {:gtaps {:venues {:query (let [mp (mt/metadata-provider)]
                                                (lib/with-fields (table-query :venues)
                                                  [(lib.metadata/field mp (mt/id :venues :id))
                                                   (lib.metadata/field mp (mt/id :venues :name))
                                                   (lib.metadata/field mp (mt/id :venues :category_id))]))}}}
      (with-dependencies-feature
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :venues)
                                                  :creator_id    (mt/user->id :rasta)
                                                  :result_metadata []}]
          (deps.test/synchronously-run-dependency-job!)
          (reprocess! card-id)
          (mt/with-premium-features #{:dependencies :sandboxes}
            (deps.result-metadata/update-result-metadata! 1000 {}))
          (let [columns (t2/select-one-fn :result_metadata :model/Card :id card-id)]
            (is (= ["ID" "NAME" "CATEGORY_ID" "LATITUDE" "LONGITUDE" "PRICE"] (mapv :name columns)))
            (is (every? (comp nil? :fingerprint) columns))))))))

(deftest legacy-stored-card-test
  (testing "a card whose stored query is legacy MBQL with a filter is stored once and the job stops, though each read
           gives the converted query new uuids"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :venues)}]
        (t2/update! (t2/table-name :model/Card) :id card-id
                    {:dataset_query (json/encode {:database (mt/id)
                                                  :type     :query
                                                  :query    {:source-table (mt/id :venues)
                                                             :filter       [:> [:field (mt/id :venues :price) nil] 1]}})
                     :result_metadata (json/encode [])})
        (run-jobs!)
        (is (seq (column card-id "PRICE")))
        (is (not (pending? card-id)))
        (is (nil? (#'task.result-metadata/run-batch! {})))))))

(deftest new-upstream-changed-before-its-edge-test
  (testing "a card changed to read a card that changes before the dependency job stores the new edge is re-derived
           from the changed one"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :orders)}
                     :model/Card {card-id :id}   {:dataset_query (table-query :venues)}]
        (run-jobs!)
        (queries.card/update-cards! [{:id card-id :dataset_query (card-query source-id)}])
        (queries.card/update-cards! [{:id source-id :dataset_query (add-grand-total (table-query :orders))}])
        (run-jobs!)
        (is (some? (column card-id "Grand total")))))))

(deftest failing-store-test
  (testing "a store that throws doesn't stop the other cards of the batch"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {failing-id :id} {:dataset_query (table-query :venues)}
                     :model/Card {other-id :id}   {:dataset_query (table-query :venues)}]
        (run-jobs!)
        (reprocess! failing-id other-id)
        (let [store (mt/original-fn #'queries.card/update-cards!)]
          (mt/with-dynamic-fn-redefs [queries.card/update-cards!
                                      (fn [ids & args]
                                        (if (some #{failing-id} ids)
                                          (throw (ex-info "Store failed" {}))
                                          (apply store ids args)))]
            (do-with-inference (fn [infer query card] (rename-column (infer query card) "NAME" "Changed"))
                               rederive!)))
        (is (= "Changed" (:display_name (column other-id "NAME"))))))))

(deftest own-edit-rederives-dependents-test
  (testing "editing a card's query re-derives the cards depending on it, not the card, whose save inferred it"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :orders)}
                     :model/Card {card-id :id}   {:dataset_query (card-query source-id)}]
        (run-jobs!)
        (queries.card/update-cards! [{:id source-id :dataset_query (add-grand-total (table-query :orders))}])
        (let [inferred (atom #{})]
          (do-with-inference (fn [infer query card]
                               (swap! inferred conj (:id card))
                               (infer query card))
                             run-jobs!)
          (is (= #{card-id} @inferred))
          (is (some? (column card-id "Grand total"))))))))

(defn- native-run-metadata [sql]
  (get-in (qp/process-query (lib/native-query (mt/metadata-provider) sql)) [:data :results_metadata :columns]))

(deftest native-card-result-metadata-test
  (testing "a write of a native card's run metadata re-derives its dependents"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {native-id :id} {:dataset_query   (lib/native-query (mt/metadata-provider)
                                                                                     "SELECT ID, NAME FROM VENUES")
                                                  :result_metadata (native-run-metadata "SELECT ID, NAME FROM VENUES")}
                     :model/Card {card-id :id}   {:dataset_query (card-query native-id)}]
        (run-jobs!)
        (t2/update! :model/Card :id native-id {:dataset_query (lib/native-query (mt/metadata-provider)
                                                                                "SELECT ID, NAME, PRICE FROM VENUES")})
        (run-jobs!)
        (is (nil? (column card-id "PRICE")))
        (store-run-metadata! native-id (native-run-metadata "SELECT ID, NAME, PRICE FROM VENUES"))
        (is (pending? native-id))
        (run-jobs!)
        (is (some? (column card-id "PRICE")))
        (is (not (pending? card-id)))))))

(deftest measured-keys-test
  (testing "a re-derived column keeps what a run measured only while its root type and source type are unchanged, and only the stored fingerprint"
    (let [stored {:name "X" :base_type "type/BigInteger" :database_type "BIGINT" :fingerprint {:type {:type/Number {}}}}
          patch  #(first (#'deps.result-metadata/patch-result-metadata [stored] [%]))]
      (testing "a run's refinement within the root type and source type is kept"
        (is (=? {:base_type "type/BigInteger" :fingerprint {:type {:type/Number {}}}}
                (patch {:name "X" :base_type :type/Integer :database_type "BIGINT"}))))
      (testing "a new root type takes the inferred type and keeps the stored fingerprint"
        (is (= {:name "X" :base_type :type/Text :database_type "VARCHAR" :fingerprint {:type {:type/Number {}}}}
               (patch {:name "X" :base_type :type/Text :database_type "VARCHAR" :fingerprint {:type {:type/Text {}}}}))))
      (testing "a new source type within the root type takes the inferred type and keeps the stored fingerprint"
        (is (= {:name "X" :base_type :type/Decimal :database_type "DECIMAL" :fingerprint {:type {:type/Number {}}}}
               (patch {:name "X" :base_type :type/Decimal :database_type "DECIMAL"}))))
      (testing "a stored effective type is kept only if it fits the current coercion"
        (let [coercion  :Coercion/UNIXSeconds->DateTime
              effective (fn [stored-type stored-coercion new-type new-coercion]
                          (:effective_type
                           (first (#'deps.result-metadata/patch-result-metadata
                                   [(assoc stored :effective_type stored-type :coercion_strategy stored-coercion)]
                                   [{:name "X" :base_type :type/Integer :database_type "BIGINT"
                                     :effective_type new-type :coercion_strategy new-coercion}]))))]
          (are [expected stored-type stored-coercion new-type new-coercion]
               (= expected (effective stored-type stored-coercion new-type new-coercion))
            "type/BigInteger" "type/BigInteger" nil                      :type/Integer nil
            "type/Instant"    "type/Instant"    (u/qualified-name coercion) :type/Instant coercion
            ;; stored next to the current coercion by a version of the job that didn't look at it
            :type/Instant     "type/Integer"    (u/qualified-name coercion) :type/Instant coercion
            :type/Integer     "type/Instant"    nil                      :type/Integer nil)))
      (testing "a column without a stored one gets no fingerprint"
        (is (= {:name "Y" :base_type :type/Text}
               (first (#'deps.result-metadata/patch-result-metadata
                       [stored] [{:name "Y" :base_type :type/Text :fingerprint {:type {:type/Text {}}}}]))))))))

(deftest remapped-column-test
  (testing "a card storing the metadata of a run with remapped columns is not rewritten, since inference adds them too"
    (mt/with-column-remappings [orders.product_id products.title]
      (let [query (table-query :orders)
            run   (get-in (qp/process-query query) [:data :results_metadata :columns])]
        (is (some :remapped_from run))
        (mt/with-temp [:model/Card card {:dataset_query query :result_metadata run}]
          (is (nil? (#'deps.result-metadata/rederived-result-metadata card))))))))

(deftest failed-dependencies-block-rederive-test
  (testing "a card whose dependency computation keeps failing is not re-derived from its old edges until it changes"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :orders)}
                     :model/Card {card-id :id}   {:dataset_query (card-query source-id)}]
        (run-jobs!)
        (let [calculate (mt/original-fn #'deps.calculation/calculate-deps)]
          (mt/with-dynamic-fn-redefs [deps.calculation/calculate-deps
                                      (fn [entity-type entity]
                                        (if (= card-id (:id entity))
                                          (throw (ex-info "Computation failed" {}))
                                          (calculate entity-type entity)))]
            (queries.card/update-cards! [{:id card-id :dataset_query (card-query source-id)
                                          :description   "edited"}])
            (dependencies.db/mark-dependency-statuses-stale! {:card #{card-id}})
            (queries.card/update-cards! [{:id source-id :dataset_query (add-grand-total (table-query :orders))}])
            (run-jobs!)))
        (is (nil? (column card-id "Grand total")))
        (is (pending? card-id))))))

(deftest crash-leaves-card-pending-test
  (testing "a job that dies between taking a card's status and clearing it leaves the card pending, and the next run
           re-derives it"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :venues)}]
        (run-jobs!)
        (reprocess! card-id)
        (is (thrown? Error (do-with-inference (fn [_infer _query _card] (throw (Error. "crash"))) rederive!)))
        (is (pending? card-id))
        (do-with-inference (fn [infer query card] (rename-column (infer query card) "NAME" "Changed")) rederive!)
        (is (= "Changed" (:display_name (column card-id "NAME"))))
        (is (not (pending? card-id)))))))

(deftest write-during-rederive-keeps-card-pending-test
  (testing "a write counted on a card while it is re-derived keeps it pending after the job clears what it read"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :venues)}]
        (run-jobs!)
        (reprocess! card-id)
        (do-with-inference (fn [infer query card]
                             (dependencies.db/mark-result-metadata-statuses-stale! {:card #{card-id}})
                             (infer query card))
                           rederive!)
        (is (pending? card-id))
        (rederive!)
        (is (not (pending? card-id)))))))

(deftest store-compares-same-read-test
  (testing "a card whose full read normalizes its stored metadata away is stored, since both compared reads are alike"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :venues)}]
        (run-jobs!)
        (reprocess! card-id)
        (let [cards (mt/original-fn #'dependencies.db/cards)]
          (mt/with-dynamic-fn-redefs [dependencies.db/cards (fn [ids] (update-vals (cards ids) #(assoc % :result_metadata nil)))]
            (do-with-inference (fn [infer query card] (rename-column (infer query card) "NAME" "Changed"))
                               rederive!)))
        (is (= "Changed" (:display_name (column card-id "NAME"))))
        (is (not (pending? card-id)))))))

(deftest conflict-fails-test
  (testing "a card that keeps changing during its re-derive is left as the other writer stored it, and other cards proceed"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {orders-card-id :id}   {:dataset_query (table-query :orders)}
                     :model/Card {other-card-id :id}  {:dataset_query (table-query :orders)}]
        (run-jobs!)
        (reprocess! orders-card-id other-card-id)
        (do-with-inference (fn [infer query card]
                             (u/prog1 (rename-column (infer query card) "TOTAL" "Changed")
                               (when (= orders-card-id (:id card))
                                 (store-run-metadata!
                                  orders-card-id
                                  (rename-column (:result_metadata card) "TOTAL" (str (random-uuid)))))))
                           rederive!)
        (is (not= "Changed" (:display_name (column orders-card-id "TOTAL"))))
        (is (= "Changed" (:display_name (column other-card-id "TOTAL"))))))))

(deftest store-locks-only-dependents-test
  (testing "storing a re-derived card locks only the statuses of its dependents, so a write of another status meanwhile
           doesn't wait for it"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id}  {:dataset_query (table-query :orders)}
                     :model/Card {other-id :id} {:dataset_query (table-query :venues)}]
        (run-jobs!)
        (reprocess! card-id)
        (let [store  (mt/original-fn #'queries.card/update-cards!)
              marked (atom nil)]
          (mt/with-dynamic-fn-redefs [queries.card/update-cards!
                                      (fn [& args]
                                        (reset! marked (deref (future (t2/update! :model/ResultMetadataStatus
                                                                                  :entity_type :card
                                                                                  :entity_id other-id
                                                                                  {:stale 0}))
                                                              5000 :timed-out))
                                        (apply store args))]
            (do-with-inference (fn [infer query card] (rename-column (infer query card) "TOTAL" "Changed"))
                               rederive!))
          (is (= 1 @marked))
          (is (= "Changed" (:display_name (column card-id "TOTAL")))))))))

(deftest store-waits-for-save-in-flight-test
  (testing "a save of the card holding its row lock while the job stores has the job re-derive it after the save"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :orders)}]
        (run-jobs!)
        (reprocess! card-id)
        (let [locked (promise)
              save   (future
                       (t2/with-transaction [_]
                         (queries.card/update-cards! [{:id card-id :name "Saved"}])
                         (deliver locked true)
                         (Thread/sleep 1000)))]
          @locked
          (do-with-inference (fn [infer query card] (rename-column (infer query card) "TOTAL" "Changed"))
                             #(mt/with-premium-features #{:dependencies}
                                (deps.result-metadata/update-result-metadata! 1000 {})
                                @save
                                (deps.test/synchronously-run-dependency-job!)
                                (deps.result-metadata/update-result-metadata! 1000 {})))
          (is (= "Saved" (t2/select-one-fn :name :model/Card :id card-id)))
          (is (= "Changed" (:display_name (column card-id "TOTAL")))))))))

(deftest failing-dependent-test
  (testing "a card whose re-derive fails doesn't stop its siblings, and stays pending for the next run"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {first-id :id}  {:dataset_query (table-query :venues)}
                     :model/Card {failing-id :id} {:dataset_query (table-query :venues)}
                     :model/Card {last-id :id}   {:dataset_query (table-query :venues)}]
        (run-jobs!)
        (reprocess! first-id failing-id last-id)
        (do-with-inference (fn [infer query card]
                             (if (= failing-id (:id card))
                               (throw (ex-info "Inference failed" {}))
                               (rename-column (infer query card) "NAME" "Changed")))
                           rederive!)
        (is (= ["Changed" "Changed"] (mapv #(:display_name (column % "NAME")) [first-id last-id])))
        (is (pending? failing-id))))))

(deftest failure-while-app-db-unreachable-test
  (testing "a re-derive failing while the app DB is unreachable fails the batch, counting against no card"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {failing-id :id} {:dataset_query (table-query :venues)}
                     :model/Card {other-id :id}   {:dataset_query (table-query :venues)}]
        (run-jobs!)
        (reprocess! failing-id other-id)
        (let [rederive-failing! #(do-with-inference (fn [infer query card]
                                                      (if (= failing-id (:id card))
                                                        (throw (ex-info "connection lost" {}))
                                                        (rename-column (infer query card) "NAME" "Changed")))
                                                    rederive!)
              status            #(t2/select-one :model/ResultMetadataStatus :entity_type :card :entity_id failing-id)]
          (mt/with-dynamic-fn-redefs [mdb/app-db-reachable? (constantly false)]
            (is (thrown-with-msg? Exception #"connection lost" (rederive-failing!))))
          (is (=? {:fail_count 0 :terminal false} (status)))
          (is (pending? failing-id))
          (testing "and counts against the card while the app DB answers, without blocking the rest"
            (rederive-failing!)
            (is (= "Changed" (:display_name (column other-id "NAME"))))
            (is (=? {:fail_count 1 :terminal false} (status)))))))))

(deftest store-updates-parameters-using-dropped-columns-test
  (testing "storing a re-derived card resets the parameters taking values from a column it no longer has"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {source-id :id} {:dataset_query (table-query :venues)}]
        (mt/with-model-cleanup [:model/Card]
          (let [{card-id :id} (first (queries.card/create-cards!
                                      [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :display :table :name (mt/random-name) :visualization_settings {}} {:dataset_query (table-query :venues)
                                                                                                                                                                         :parameters    [{:id                   "price"
                                                                                                                                                                                          :type                 :category
                                                                                                                                                                                          :name                 "Price"
                                                                                                                                                                                          :slug                 "price"
                                                                                                                                                                                          :values_source_type   :card
                                                                                                                                                                                          :values_source_config {:card_id     source-id
                                                                                                                                                                                                                 :value_field [:field (mt/id :venues :price) nil]}}]})]))]
            (run-jobs!)
            (reprocess! source-id)
            (do-with-inference (fn [infer query card]
                                 (cond->> (infer query card)
                                   (= source-id (:id card)) (into [] (remove #(= "PRICE" (:name %))))))
                               rederive!)
            (is (nil? (column source-id "PRICE")))
            (is (=? [{:id "price" :values_source_type nil}]
                    (t2/select-one-fn :parameters :model/Card :id card-id)))))))))

(defn- rederive-statement-count!
  "Re-derive `n` new cards on ORDERS with `infer`, returning the statements it runs, leaving out the write of the cards,
  and how many cards it would write."
  [n infer]
  (let [ids (t2/insert-returning-pks!
             :model/Card
             (for [_ (range n)]
               (merge (mt/with-temp-defaults :model/Card) {:dataset_query (table-query :orders)})))]
    (try
      (run-jobs!)
      (apply reprocess! ids)
      (let [updated       (atom 0)
            count-updates (fn [updates & _] (swap! updated + (count updates)) nil)
            counted       (do-with-inference infer
                                             #(mt/with-dynamic-fn-redefs [queries.card/update-cards! count-updates]
                                                (events.tu/real-statement-count! rederive!)))]
        {:count counted :updated @updated})
      (finally
        (t2/delete! :model/Card :id [:in ids])))))

(deftest rederive-statement-count-test
  (testing "re-deriving the result metadata of 10 cards runs as many statements as re-deriving that of 40, leaving out
            the write of the cards, which the Card model's own bulk update owns"
    (with-dependencies-feature
      (let [infer (fn [_ _ card] (rename-column (:result_metadata card) "TOTAL" "Changed"))]
        (rederive-statement-count! 2 infer)
        (let [small (rederive-statement-count! 10 infer)
              large (rederive-statement-count! 40 infer)]
          (is (= (:count small) (:count large)))
          (is (= [10 40] [(:updated small) (:updated large)])))))))

(deftest rederive-shares-metadata-reads-test
  (testing "re-deriving cards of one table through inference runs no more app DB statements per extra card"
    (with-dependencies-feature
      (let [infer (fn [infer query card] (rename-column (infer query card) "TOTAL" "Changed"))]
        (rederive-statement-count! 2 infer)
        ;; fewer than one per extra card rather than none, since a write from an earlier test can land during the
        ;; batch; one cache per card runs about 5
        (let [large (rederive-statement-count! 40 infer)
              small (rederive-statement-count! 10 infer)]
          (is (> 30 (- (:count large) (:count small))))
          (is (= [10 40] [(:updated small) (:updated large)])))))))

(deftest unreadable-card-fails-alone-in-batch-test
  (testing "a card the job can't read counts one failure, and the rest of its batch is re-derived"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {bad-id :id}  {:dataset_query (table-query :venues)}
                     :model/Card {good-id :id} {:dataset_query (table-query :venues)}]
        (run-jobs!)
        (reprocess! bad-id good-id)
        (let [cards (mt/original-fn #'dependencies.db/cards)]
          (mt/with-dynamic-fn-redefs [dependencies.db/cards (fn [ids]
                                                              (when (some #{bad-id} ids)
                                                                (throw (ex-info "Unreadable row" {})))
                                                              (cards ids))]
            (do-with-inference (fn [infer query card] (rename-column (infer query card) "NAME" "Changed")) rederive!)))
        (is (= "Changed" (:display_name (column good-id "NAME"))))
        (is (not (pending? good-id)))
        (is (not= "Changed" (:display_name (column bad-id "NAME"))))
        (is (=? {:fail_count 1}
                (t2/select-one :model/ResultMetadataStatus :entity_type :card :entity_id bad-id)))))))

(deftest store-locks-cards-before-marking-dependents-test
  (testing "storing re-derived cards locks their rows before it marks their dependents stale, as a save of a card does"
    (with-dependencies-feature
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :orders)}]
        (run-jobs!)
        (reprocess! card-id)
        (let [statements (deps.test/app-db-statements
                          #(do-with-inference (fn [infer query card] (rename-column (infer query card) "TOTAL" "Changed"))
                                              rederive!))
              position   (fn [re] (first (keep-indexed (fn [i sql] (when (re-find re sql) i)) statements)))
              lock       (position #"(?is)^SELECT .*\bFROM\s+[\"`]?report_card[\"`]?.*\bFOR UPDATE\b")
              mark       (position #"(?is)^UPDATE\s+[\"`]?result_metadata_status[\"`]?.*\bEXISTS\b")]
          (is (some? lock))
          (is (some? mark))
          (is (< lock mark))
          (is (= "Changed" (:display_name (column card-id "TOTAL")))))))))

(deftest rederive-in-parallel-test
  (testing "re-deriving a batch of cards on 4 threads stores what re-deriving them on one thread does"
    (with-dependencies-feature
      (let [ids  (t2/insert-returning-pks! :model/Card
                                           (for [table [:orders :products :people :venues]
                                                 _     (range 2)]
                                             (merge (mt/with-temp-defaults :model/Card)
                                                    {:dataset_query (table-query table)})))
            run! (fn [opts display-name]
                   (apply reprocess! ids)
                   (let [threads (atom #{})]
                     (do-with-inference (fn [infer query card]
                                          (swap! threads conj (Thread/currentThread))
                                          (rename-column (infer query card) "ID" display-name))
                                        #(deps.result-metadata/update-result-metadata! 1000 opts))
                     {:threads @threads
                      :columns (into {}
                                     (map (fn [id]
                                            [id (mapv (juxt :name #(get {display-name "Renamed"} (:display_name %)
                                                                        (:display_name %)))
                                                      (t2/select-one-fn :result_metadata :model/Card :id id))]))
                                     ids)}))]
        (try
          (run-jobs!)
          (let [serial   (run! {} "Serial")
                parallel (run! {:threads 4} "Parallel")]
            (is (= #{(Thread/currentThread)} (:threads serial)))
            (is (not (contains? (:threads parallel) (Thread/currentThread))))
            (is (every? #(some #{["ID" "Renamed"]} %) (vals (:columns serial))))
            (is (= (:columns serial) (:columns parallel))))
          (finally
            (t2/delete! :model/Card :id [:in ids])))))))
