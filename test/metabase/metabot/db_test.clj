(ns metabase.metabot.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.tools.util :as metabot.tools.u]
   [metabase.models.interface :as mi]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(deftest table-schema-rows-are-permission-checkable-test
  (testing "Narrowed table rows preserve query and read permission checks"
    (let [table-id (mt/id :orders)
          row      (first (metabot.db/table-schema-rows [table-id]))]
      (is (some? row))
      (testing "and the narrowed row agrees with the full row, for both predicates and both users"
        (doseq [user [:crowberto :rasta]]
          (mt/with-test-user user
            (is (= (mi/can-query? (t2/hydrate (t2/select-one :model/Table :id table-id) :can_query)) (mi/can-query? (t2/hydrate row :can_query)))
                (str "can-query? disagrees for " user))
            (is (= (mi/can-read? (t2/hydrate (t2/select-one :model/Table :id table-id) :can_read)) (mi/can-read? (t2/hydrate row :can_read)))
                (str "can-read? disagrees for " user))))))))

(deftest legacy-metric-lookups-test
  (testing "Metric sources keep their query stages"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {source-id :id} {:name          "Orders source"
                                                  :database_id   (mt/id)
                                                  :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}]
        (let [mp       (mt/metadata-provider)
              on-card  (lib/query mp (lib.metadata/card mp source-id))
              metric   (fn [query] {:type :metric, :database_id (mt/id), :dataset_query query})]
          (mt/with-temp [:model/Card {table-metric :id, table-eid :entity_id}
                         (metric (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :orders))) (lib/count)))
                         :model/Card {card-metric :id}
                         (metric (lib/aggregate on-card (lib/count)))
                         :model/Card {two-stage-card-metric :id}
                         (metric (-> on-card lib/append-stage (lib/aggregate (lib/count))))]
            (let [metric-ids [table-metric card-metric two-stage-card-metric]]
              (is (= {table-metric table-eid} (metabot.db/card-entity-ids [table-metric])))
              (is (= {table-metric          {:kind :table, :table-id (mt/id :orders), :bare-table-only? false}
                      card-metric           {:kind :card, :card-id source-id}
                      ;; the QP reads the last stage, which carries no `:source-card`: only the base table works
                      two-stage-card-metric {:kind :table, :table-id (mt/id :orders), :bare-table-only? true}}
                     (update-vals (metabot.db/card-source-info metric-ids)
                                  metabot.tools.u/metric-required-source))))))))))

(deftest card-source-rows-are-permission-checkable-test
  (testing "Narrowed card rows preserve collection and document permission checks"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Private"}
                   :model/Card {card-id :id}
                   {:name          "A card"
                    :collection_id coll-id
                    :dataset_query (let [mp (mt/metadata-provider)]
                                     (lib/query mp (lib.metadata/table mp (mt/id :orders))))}]
      (let [row (first (metabot.db/card-source-rows #{card-id}))]
        (is (some? row))
        (testing "the columns the permission path reads are present"
          (is (contains? row :collection_id))
          (is (contains? row :document_id)))
        (testing "and the narrowed row agrees with the full row, for a reader and a non-reader"
          (mt/with-test-user :crowberto
            (is (= (mi/can-read? (t2/hydrate (t2/select-one :model/Card :id card-id) :can_read)) (mi/can-read? (t2/hydrate row :can_read)))))
          (perms/revoke-collection-permissions! (perms-group/all-users) coll-id)
          (mt/with-test-user :rasta
            (is (= (mi/can-read? (t2/hydrate (t2/select-one :model/Card :id card-id) :can_read)) (mi/can-read? (t2/hydrate row :can_read))))
            (is (false? (boolean (mi/can-read? (t2/hydrate row :can_read))))
                "and the narrowed row does not make a restricted card look readable")))))))

(deftest ^:parallel document-search-permission-rows-test
  (mt/with-temp [:model/Collection  {collection-id :id}  {}
                 :model/Exploration {exploration-id :id} {}
                 :model/Document    {document-id :id}    {:collection_id  collection-id
                                                          :exploration_id exploration-id}]
    (let [[row] (metabot.db/documents-in-archived-state #{document-id} false)]
      (is (= {:id             document-id
              :collection_id  collection-id
              :exploration_id exploration-id}
             (into {} row))))))

(deftest partitioned-reads-match-single-statement-reads-test
  (let [table-ids (t2/select-pks-vec :model/Table :db_id (mt/id) {:order-by [[:id :asc]]})
        read-all  (fn []
                    (mt/with-test-user :crowberto
                      {:tables    (metabot.db/tables-by-id (set table-ids))
                       :like      (frequencies (map (juxt :schema :name)
                                                    (metabot.db/database-table-names-like (mt/id) ["v" "ve" "o"])))
                       :excluding (into #{} (map :id) (metabot.db/visible-tables-excluding (mt/id) (take 4 table-ids)))}))
        single    (read-all)
        partition-reads (fn [] (mt/with-partition-size 2
                                 (read-all)))]
    (is (= (count table-ids) (count (:tables single))))
    (is (= #{1} (set (vals (:like single)))))
    (is (= (- (count table-ids) 4) (count (:excluding single))))
    (is (= single (partition-reads)))
    (is (< (t2/with-call-count [calls] (read-all) (calls))
           (t2/with-call-count [calls] (partition-reads) (calls))))))

(deftest native-model-ids-without-result-metadata-test
  (testing "returns the native models whose stored result metadata is NULL, the text [] or the text null"
    ;; Reached through `requiring-resolve`, so this namespace also compiles where the function does not exist.
    (let [ids-without-metadata (requiring-resolve 'metabase.metabot.db/native-model-ids-without-result-metadata)
          native               (lib/native-query (mt/metadata-provider) "SELECT 42 AS QUOKKA")
          card                 (fn [card-type query result-metadata]
                                 {:type            card-type
                                  :database_id     (mt/id)
                                  :dataset_query   query
                                  :result_metadata result-metadata})
          metadata             [{:name "QUOKKA" :display_name "QUOKKA" :base_type :type/Integer}]
          mp                   (mt/metadata-provider)]
      (is (some? ids-without-metadata) "the function exists")
      (mt/with-temp [:model/Card {nil-model :id} (card :model native nil)
                     :model/Card {empty-model :id} (card :model native [])
                     :model/Card {null-model :id} (card :model native nil)
                     :model/Card {live-model :id} (card :model native metadata)
                     :model/Card {mbql-model :id} (card :model (lib/query mp (lib.metadata/table mp (mt/id :venues))) nil)
                     :model/Card {nil-question :id} (card :question native nil)
                     :model/Card {no-query-model :id} {:type :model :database_id (mt/id) :dataset_query {}}]
        (t2/query {:update (t2/table-name :model/Card) :set {:result_metadata "null"} :where [:= :id null-model]})
        (let [ids [nil-model empty-model null-model live-model mbql-model nil-question no-query-model]]
          (testing "the fixture holds the forms under test"
            (is (= [nil "[]" "null"]
                   (map #(t2/select-one-fn :result_metadata (t2/table-name :model/Card) :id %)
                        [nil-model empty-model null-model])))
            (is (nil? (t2/select-one-fn :query_type (t2/table-name :model/Card) :id no-query-model))))
          (when ids-without-metadata
            (is (= #{nil-model empty-model null-model} (ids-without-metadata ids)))
            (testing "in partitions"
              (is (= #{nil-model empty-model null-model}
                     (mt/with-partition-size 2 (ids-without-metadata ids)))))
            (testing "as a set"
              (is (= #{nil-model empty-model null-model} (ids-without-metadata (set ids)))))))))))

(deftest visible-columns-by-table-test
  (testing "returns the active, non-sensitive, non-retired columns of each table, in field position order"
    ;; Reached through `requiring-resolve`, so this namespace also compiles where the function does not exist.
    (let [columns-by-table (requiring-resolve 'metabase.metabot.db/visible-columns-by-table)
          table-ids        [(mt/id :orders) (mt/id :venues) (mt/id :people)]
          expected         (fn [table-id]
                             (mapv #(select-keys % [:id :name])
                                   (t2/select [:model/Field :id :name :position]
                                              :table_id table-id
                                              :active true
                                              :visibility_type [:not-in [:sensitive :retired]]
                                              {:order-by [[:position :asc] [:id :asc]]})))]
      (is (some? columns-by-table) "the function exists")
      (when columns-by-table
        (mt/with-temp-vals-in-db :model/Field (mt/id :orders :tax) {:visibility_type :sensitive}
          (mt/with-temp-vals-in-db :model/Field (mt/id :venues :price) {:visibility_type :retired}
            (mt/with-temp-vals-in-db :model/Field (mt/id :people :city) {:active false}
              (let [single (columns-by-table table-ids)]
                (testing "the fixture hides one column of each table"
                  (is (= #{"TAX" "PRICE" "CITY"}
                         (into #{}
                               (comp (mapcat #(t2/select-fn-vec :name :model/Field :table_id %))
                                     (remove (set (map :name (mapcat single table-ids)))))
                               table-ids))))
                (doseq [table-id table-ids]
                  (is (= (expected table-id) (mapv #(select-keys % [:id :name]) (get single table-id)))))
                (testing "a missing table has no entry"
                  (is (not (contains? (columns-by-table [Integer/MAX_VALUE]) Integer/MAX_VALUE))))
                (testing "in partitions of 2 tables, the result is the same"
                  (is (= single (mt/with-partition-size 2 (columns-by-table table-ids))))
                  (is (< (t2/with-call-count [calls] (columns-by-table table-ids) (calls))
                         (t2/with-call-count [calls] (mt/with-partition-size 2 (columns-by-table table-ids)) (calls)))))))))))))
