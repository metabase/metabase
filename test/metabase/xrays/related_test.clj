(ns metabase.xrays.related-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.xrays.related-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.one-off-dbs :as one-off-dbs]
   [metabase.test.fixtures :as fixtures]
   [metabase.xrays.related :as related]
   [toucan2.core :as t2]))

;; Initialize test users before these tests run in parallel. Each creates a `with-temp` Card whose creator defaults
;; to Rasta; creating that User within the transaction would roll it back and make every test race to reinsert it.
(use-fixtures :once (fixtures/initialize :test-users))

(deftest ^:parallel collect-context-bearing-forms-test
  (is (= #{[:field 1 nil] [:metric 1] [:field 2 nil] [:segment 1]}
         (#'related/collect-context-bearing-forms [[:> [:field 1 nil] 3]
                                                   ["and" [:= ["field" 2 nil] 2]
                                                    ["segment" 1]]
                                                   [:metric 1]]))))

(defn- mbql5-segment-definition
  "Create an MBQL5 segment definition"
  [table-id field-id value]
  (let [metadata-provider (lib-be/application-database-metadata-provider (t2/select-one-fn :db_id :model/Table :id table-id))
        table (lib.metadata/table metadata-provider table-id)
        query (lib/query metadata-provider table)
        field (lib.metadata/field metadata-provider field-id)]
    (dissoc (lib/filter query (lib/!= field value)) :lib/metadata)))

(deftest ^:parallel similiarity-test
  (mt/with-temp [:model/Card {card-id-1 :id} {:dataset_query (mt/mbql-query venues
                                                               {:aggregation  [[:sum $price]]
                                                                :breakout     [$category_id]})}
                 :model/Card {card-id-2 :id} {:dataset_query (mt/mbql-query venues
                                                               {:aggregation [[:sum $longitude]]
                                                                :breakout    [$category_id]})}
                 :model/Card {card-id-3 :id} {:dataset_query (mt/mbql-query venues
                                                               {:aggregation  [[:sum $longitude]]
                                                                :breakout     [$latitude]})}]
    (let [cards {1 card-id-1
                 2 card-id-2
                 3 card-id-3}]
      (doseq [[[card-x card-y] expected-similarity] {[1 2] 0.5
                                                     [1 3] 0.0
                                                     [1 1] 1.0}]
        (testing (format "Similarity between Card #%d and Card #%d" card-x card-y)
          (is (= expected-similarity
                 (double (#'related/similarity (t2/select-one :model/Card :id (get cards card-x)) (t2/select-one :model/Card :id (get cards card-y)))))))))))

(deftest ^:parallel similarity-tolerates-an-unparseable-query-test
  (testing "a Card whose stored query will not parse has no context-bearing forms, and does not stop the ranking"
    (mt/with-temp [:model/Card broken {:name "broken", :dataset_query {}}
                   :model/Card {:as reference} {:name          "reference"
                                                :dataset_query (mt/mbql-query venues
                                                                 {:aggregation [[:sum $price]]
                                                                  :breakout    [$category_id]})}
                   :model/Card {:as similar} {:name          "similar"
                                              :dataset_query (mt/mbql-query venues
                                                               {:aggregation [[:sum $longitude]]
                                                                :breakout    [$category_id]})}]
      (is (nil? (#'related/definition broken)))
      (is (zero? (double (#'related/similarity reference broken))))
      (testing "the similar Card still ranks above the broken one"
        (is (= ["similar" "broken"]
               (map :name (#'related/rank-by-similarity reference [broken similar]))))))))

(def ^:private ^:dynamic *world* {})

(defn- do-with-world [f]
  (mt/with-temp [:model/Collection {collection-id :id} {}
                 :model/Card       {metric-id-a :id} {:table_id      (mt/id :venues)
                                                      :collection_id collection-id
                                                      :type          :metric
                                                      :dataset_query (mt/mbql-query venues {:aggregation [[:sum $price]]})}
                 :model/Card       {metric-id-b :id} {:table_id      (mt/id :venues)
                                                      :collection_id collection-id
                                                      :type          :metric
                                                      :dataset_query (mt/mbql-query venues {:aggregation [[:count]]
                                                                                            :breakout    [$category_id]})}
                 :model/Segment {segment-id-a :id} {:definition (mbql5-segment-definition (mt/id :venues) (mt/id :venues :category_id) nil)}
                 :model/Segment {segment-id-b :id} {:definition (mbql5-segment-definition (mt/id :venues) (mt/id :venues :name) nil)}
                 :model/Card       {card-id-a :id} {:table_id      (mt/id :venues)
                                                    :dataset_query (mt/mbql-query venues
                                                                     {:aggregation [[:sum $price]]
                                                                      :breakout    [$category_id]})}
                 :model/Card       {card-id-b :id} {:table_id      (mt/id :venues)
                                                    :collection_id collection-id
                                                    :dataset_query (mt/mbql-query venues
                                                                     {:aggregation [[:sum $longitude]]
                                                                      :breakout    [$category_id]})}
                 :model/Card       {card-id-c :id} {:table_id      (mt/id :venues)
                                                    :dataset_query (mt/mbql-query venues
                                                                     {:aggregation [[:sum $longitude]]
                                                                      :breakout    [$name
                                                                                    $latitude]})}]
    (binding [*world* {:collection-id collection-id
                       :metric-id-a   metric-id-a
                       :metric-id-b   metric-id-b
                       :segment-id-a  segment-id-a
                       :segment-id-b  segment-id-b
                       :card-id-a     card-id-a
                       :card-id-b     card-id-b
                       :card-id-c     card-id-c}]
      (f *world*))))

(defmacro ^:private with-world [& body]
  `(do-with-world
    (fn [{:keys [~'collection-id
                 ~'metric-id-a ~'metric-id-b
                 ~'segment-id-a ~'segment-id-b
                 ~'card-id-a ~'card-id-b ~'card-id-c]}]
      ~@body)))

(defn- result-mask
  [x]
  (let [m (into {}
                (for [[k v] x]
                  [k (if (sequential? v)
                       (sort (map :id v))
                       (:id v))]))]
    (-> m
        ;; filter out Cards not created as part of `with-world` so these tests can be ran from the REPL.
        (m/update-existing :similar-questions (partial filter (set ((juxt :card-id-a :card-id-b :card-id-c) *world*))))
        ;; do the same for Collections.
        (m/update-existing :collections (partial filter (partial = (:collection-id *world*))))
        (m/update-existing :tables set))))

(deftest ^:parallel related-segments-test
  (with-world
    (is (= {:table       (mt/id :venues)
            :metrics     (sort [metric-id-a metric-id-b])
            :segments    [segment-id-b]
            :linked-from [(mt/id :checkins)]}
           (->> (mt/user-http-request :crowberto :get 200 (format "segment/%s/related" segment-id-a))
                result-mask)))))

(deftest ^:parallel related-tables-test
  (with-world
    (is (= {:metrics     (sort [metric-id-a metric-id-b])
            :segments    (sort [segment-id-a segment-id-b])
            :linking-to  [(mt/id :categories)]
            :linked-from [(mt/id :checkins)]
            :tables      #{(mt/id :products) (mt/id :orders) (mt/id :users) (mt/id :people) (mt/id :reviews)}}
           (->> (mt/user-http-request :crowberto :get 200 (format "table/%s/related" (mt/id :venues)))
                result-mask)))))

;; We should ignore non-active entities

(defn- exec! [& statements]
  (doseq [statement statements]
    (jdbc/execute! one-off-dbs/*conn* [statement])))

(deftest sync-related-fields-test
  (one-off-dbs/with-blank-db
    (exec! "CREATE TABLE blueberries_consumed (str TEXT NOT NULL, weight FLOAT)")
    (one-off-dbs/insert-rows-and-sync! (one-off-dbs/range-str 50))
    (let [count-related-fields (fn []
                                 (->> (mt/user-http-request :crowberto :get 200
                                                            (format "field/%s/related" (mt/id :blueberries_consumed :str)))
                                      :fields
                                      count))]
      (testing "before"
        (is (= 1
               (count-related-fields))))
      (exec! "ALTER TABLE blueberries_consumed DROP COLUMN weight")
      (sync/sync-database! (mt/id))
      (testing "after"
        (is (= 0
               (count-related-fields)))))))

(deftest ^:parallel recommended-dashboards-test
  (mt/with-temp [:model/Card          card-1        {}
                 :model/Card          card-2        {}
                 :model/Card          card-3        {}
                 :model/Dashboard     {dash-id :id} {}
                 :model/Revision      _             {:model    "Dashboard"
                                                     :model_id dash-id
                                                     :user_id  (mt/user->id :rasta)
                                                     :object   {}}
                 :model/DashboardCard _             {:card_id (:id card-1), :dashboard_id dash-id}
                 :model/DashboardCard _             {:card_id (:id card-2), :dashboard_id dash-id}]
    (mt/with-test-user :crowberto
      (is (=? [{:id dash-id}]
              ;; filter out dashboards unrelated to this test
              (filter #(= (:id %) dash-id)
                      (#'related/recommended-dashboards [card-1 card-2 card-3])))))))

(deftest cards-sharing-dashboard-statement-count-test
  (testing "cards-sharing-dashboard costs as many statements for 12 other Cards on the Dashboard as for 6"
    (mt/with-temp [:model/Card      {card-id :id}      {}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id}]
      (mt/with-model-cleanup [:model/Card]
        (let [add-cards! (fn [n]
                           (doseq [other-id (t2/insert-returning-pks! :model/Card
                                                                      (repeatedly n #(mt/with-temp-defaults :model/Card)))]
                             (t2/insert! :model/DashboardCard (merge (mt/with-temp-defaults :model/DashboardCard)
                                                                     {:dashboard_id dashboard-id :card_id other-id}))))
              counts     (fn []
                           (mt/with-test-user :rasta
                             (related/cards-sharing-dashboard {:id card-id})
                             (t2/with-call-count [call-count]
                               (is (= 5 (count (related/cards-sharing-dashboard {:id card-id}))))
                               (call-count))))]
          (add-cards! 6)
          (let [small (counts)]
            (add-cards! 6)
            (is (= small (counts)))))))))

(deftest recommended-collections-skips-root-collection-cards-test
  (testing "a card in the root collection has no collection to recommend, and is skipped rather than looked up"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Recommended"}]
      (mt/with-current-user (mt/user->id :crowberto)
        (is (= [coll-id]
               (map :id (related/recommended-collections [{:id 1 :collection_id nil}
                                                          {:id 2 :collection_id coll-id}]))))))))
