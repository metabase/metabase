(ns ^:mb/driver-tests metabase.queries-rest.api.card-drivers-test
  "The tests from [[metabase.queries-rest.api.card-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.queries-rest.api.card-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.queries-rest.api.card-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.collections.models.collection :as collection]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries-rest.api.card-test :as card-test]
   [metabase.query-processor.pivot.test-util :as api.pivots]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:parallel pivot-card-test
  (mt/test-drivers (api.pivots/applicable-drivers)
    (mt/dataset test-data
      (testing "POST /api/card/pivot/:card-id/query"
        (doseq [card-attributes [(api.pivots/pivot-card) (api.pivots/legacy-pivot-card)]]
          (mt/with-temp [:model/Card card card-attributes]
            (let [result (mt/user-http-request :rasta :post 202 (format "card/pivot/%d/query" (u/the-id card)))
                  rows   (mt/rows result)]
              (is (= 1144 (:row_count result)))
              (is (= "completed" (:status result)))
              (is (= 6 (count (get-in result [:data :cols]))))
              (is (= 1144 (count rows)))
              (is (= ["AK" "Affiliate" "Doohickey" 0 18 81] (first rows)))
              (is (= ["MS" "Organic" "Gizmo" 0 16 42] (nth rows 445)))
              (is (= [nil nil nil 7 18760 69540] (last rows))))))))))

(deftest ^:mb/driver-tests pivot-from-model-test
  (testing "Pivot options should match fields through models (#35319)"
    (mt/test-drivers #{:h2 :postgres}
      (let [user-id (mt/format-name "user_id")
            total   (mt/format-name "total")]
        (mt/dataset test-data
          (testing "visualization_settings references field by id"
            (mt/with-temp [:model/Card model {:dataset_query (mt/mbql-query orders)
                                              :type :model}
                           :model/Card card {:dataset_query
                                             (mt/mbql-query nil
                                               {:source-table (str "card__" (u/the-id model))
                                                :breakout [[:field user-id {:base-type :type/Integer}]]
                                                :aggregation [[:sum [:field total {:base-type :type/Float}]]]})
                                             ;; The FE sometimes used a field id instead of field by name - we need
                                             ;; to handle this
                                             :visualization_settings {:pivot_table.column_split {:rows    [user-id],
                                                                                                 :columns [],
                                                                                                 :values  ["sum"]},
                                                                      :table.cell_column "sum"}}]
              (card-test/with-cards-in-readable-collection! [model card]
                (is (=?
                     {:data {:cols [{:name user-id} {:name "pivot-grouping"} {:name "sum"}]}}
                     (mt/user-http-request :rasta :post 202 (format "card/pivot/%d/query" (u/the-id card)))))))))))))

(deftest ^:mb/driver-tests pivot-from-model-test-2
  (testing "Pivot options should match fields through models (#35319)"
    (mt/test-drivers #{:h2 :postgres}
      (let [user-id (mt/format-name "user_id")
            total   (mt/format-name "total")]
        (mt/dataset test-data
          (testing "visualization_settings references field by name"
            (mt/with-temp [:model/Card model {:dataset_query (mt/mbql-query orders)
                                              :type :model}
                           :model/Card card {:dataset_query
                                             (mt/mbql-query nil
                                               {:source-table (str "card__" (u/the-id model))
                                                :breakout [[:field user-id {:base-type :type/Integer}]]
                                                :aggregation [[:sum [:field total {:base-type :type/Float}]]]})
                                             :visualization_settings {:pivot_table.column_split {:rows    [user-id],
                                                                                                 :columns [],
                                                                                                 :values  ["sum"]},
                                                                      :table.cell_column "sum"}}]
              (card-test/with-cards-in-readable-collection! [model card]
                (is (=?
                     {:data {:cols [{:name user-id} {:name "pivot-grouping"} {:name "sum"}]}}
                     (mt/user-http-request :rasta :post 202 (format "card/pivot/%d/query" (u/the-id card)))))))))))))

(defn run-based-on-upload-test!
  "Runs tests for based-on-upload `request` is a function that takes a card and returns a map which may have {:based_on_upload <table-id>}]
  This function exists to deduplicate test logic for all API endpoints that must return `based_on_upload`,
  including GET /api/collection/:id/items and GET /api/card/:id"
  [request]
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads)
    (mt/with-discard-model-updates! [:model/Database] ; to restore any existing metabase_database.uploads_enabled=true
      (mt/with-model-cleanup [:model/Collection]
        (let [{collection-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
          (mt/with-temp [:model/Database {db-id :id} {:engine driver/*driver* :dbms_version (:dbms_version (mt/db))}
                         :model/Database {other-db-id :id} {:engine driver/*driver* :dbms_version (:dbms_version (mt/db))}
                         :model/Table {table-id :id} {:db_id db-id, :is_upload true}]
            (database/update-databases! [{:id other-db-id :uploads_enabled true}])
            (let [card-defaults {:collection_id collection-id
                                 :type          :model
                                 :dataset_query {:type     :query
                                                 :database db-id
                                                 :query    {:source-table table-id}}}]
              (mt/with-temp [:model/Card {card-id :id :as card} card-defaults]
                (testing "\nCards based on uploads have based_on_upload=<table-id> if they meet all the criteria"
                  (is (= table-id (:based_on_upload (request card)))))
                (testing "If one of the criteria for appends is not met, based_on_upload should be nil."
                  (testing "\nIf the card is based on another card, which is based on the table, based_on_upload should be nil"
                    (mt/with-temp [:model/Card card' (assoc card-defaults
                                                            :dataset_query
                                                            {:type     :query
                                                             :database db-id
                                                             :query    {:source-table (str "card__" card-id)}})]
                      (is (nil? (:based_on_upload (request card'))))))
                  (testing "\nIf the card has a join in the query (even to itself), based_on_upload should be nil"
                    (mt/with-temp [:model/Card card' (assoc card-defaults
                                                            :dataset_query
                                                            {:type     :query
                                                             :database db-id
                                                             :query    {:source-table table-id
                                                                        :joins [{:fields       :all
                                                                                 :source-table table-id
                                                                                 :condition    [:= 1 2] ; field-ids don't matter
                                                                                 :alias        "SomeAlias"}]}})]
                      (is (nil? (:based_on_upload (request card'))))))
                  (testing "\nIf the table is not based on uploads, based_on_upload should be nil"
                    (t2/update! :model/Table :id table-id {:is_upload false})
                    (is (nil? (:based_on_upload (request card))))
                    (t2/update! :model/Table :id table-id {:is_upload true}))
                  (testing "\nIf the user doesn't have data perms for the database, based_on_upload should be nil"
                    (mt/with-temp-copy-of-db
                      (mt/with-no-data-perms-for-all-users!
                        (is (nil? (:based_on_upload (mt/user-http-request :rasta :get 200 (str "card/" card-id))))))))
                  (testing "\nIf the card is not a model, based_on_upload should be nil"
                    (mt/with-temp [:model/Card card' (assoc card-defaults :type :question)]
                      (is (nil? (:based_on_upload (request card'))))))
                  (testing "\nIf the card is a native query, based_on_upload should be nil"
                    (mt/with-temp [:model/Card card' (assoc card-defaults
                                                            :dataset_query (mt/native-query {:query "select 1"}))]
                      (is (nil? (:based_on_upload (request card'))))))
                  (testing "\nIf uploads are disabled on all databases, based_on_upload should be nil"
                    (t2/update! :model/Database :id other-db-id {:uploads_enabled false})
                    (is (nil? (:based_on_upload (request card))))))))))))))

(deftest based-on-upload-test
  (run-based-on-upload-test!
   (fn [card]
     (mt/user-http-request :crowberto :get 200 (str "card/" (:id card))))))

(deftest ^:mb/driver-tests pivot-tables-with-model-sources-show-row-totals
  (testing "Pivot Tables with a model source will return row totals (#46575)"
    (mt/test-drivers #{:h2 :postgres}
      (let [name-col       (mt/format-name "name")
            created-at-col (mt/format-name "created_at")
            category-col   (mt/format-name "category")
            total-col      (mt/format-name "total")]
        (mt/with-temp [:model/Card {model-id :id} {:type :model
                                                   :dataset_query
                                                   (mt/mbql-query orders
                                                     {:joins
                                                      [{:fields       :all
                                                        :strategy     :left-join
                                                        :alias        "People - User"
                                                        :condition
                                                        [:=
                                                         [:field (mt/id :orders :user_id) {:base-type :type/Integer}]
                                                         [:field (mt/id :people :id) {:base-type :type/BigInteger :join-alias "People - User"}]]
                                                        :source-table (mt/id :people)}]})}
                       :model/Card {pivot-id :id} {:display :pivot
                                                   :dataset_query
                                                   (mt/mbql-query nil
                                                     {:aggregation  [[:sum [:field total-col {:base-type :type/Float}]]]
                                                      :breakout
                                                      [[:field created-at-col {:base-type :type/DateTime, :temporal-unit :month}]
                                                       [:field name-col {:base-type :type/Text}]
                                                       [:field (mt/id :products :category) {:base-type    :type/Text
                                                                                            :source-field (mt/id :orders :product_id)}]]
                                                      :source-table (format "card__%s" model-id)})
                                                   :visualization_settings
                                                   {:pivot_table.column_split
                                                    {:rows    [name-col created-at-col]
                                                     :columns [category-col]
                                                     :values  ["sum"]}}}]
          ;; pivot row totals have a pivot-grouping of 1 (the second-last column in these results)
          ;; before fixing issue #46575, these rows would not be returned given the model + card setup.
          ;;
          ;; This particular query's primary sub-query aggregates to >10k rows on the joined model. The
          ;; multi-query path bumps `:max-results` to `pivot-limit` per sub-query and clears the cap; the
          ;; native `GROUPING SETS` path doesn't bump, so it hits the default aggregated cap and drops rows.
          ;; Raise the setting so both paths have room, keeping the parity check meaningful.
          (mt/with-temporary-setting-values [aggregated-query-row-limit 200000]
            (let [result (mt/user-http-request :rasta :post 202 (format "card/pivot/%d/query" pivot-id))
                  totals (filter (fn [row]
                                   (< 0 (second (reverse row))))
                                 (get-in result [:data :rows]))
                  ;; Postgres SUM(float) returns a slightly noisy double; round the aggregated value so the
                  ;; assertion is driver-agnostic.
                  row    (update (vec (first totals)) 4
                                 #(when % (double (/ (Math/round (* 100.0 (double %))) 100.0))))]
              (is (= [nil "Abbey Satterfield" "Doohickey" 1 347.91]
                     row)))))))))

(deftest offset-card-save-and-query-test
  (testing "POST /api/card + POST /api/card/:id/query with a saved :offset aggregation (#42323)"
    (mt/test-drivers (mt/normal-drivers-with-feature :window-functions/offset)
      (let [mp      (mt/metadata-provider)
            orders  (lib.metadata/table mp (mt/id :orders))
            created (lib.metadata/field mp (mt/id :orders :created_at))
            total   (lib.metadata/field mp (mt/id :orders :total))
            query   (-> (lib/query mp orders)
                        (lib/breakout (lib/with-temporal-bucket created :month))
                        (lib/aggregate (lib/offset (lib/sum total) -1))
                        (lib/limit 3))]
        (mt/with-model-cleanup [:model/Card]
          (let [card (mt/user-http-request :rasta :post 200 "card"
                                           (assoc (card-test/card-with-name-and-query "Offset card" query)
                                                  :display "line" :visualization_settings {}))
                resp (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id card)))]
            (is (= 3 (count (get-in resp [:data :rows]))))))))))
