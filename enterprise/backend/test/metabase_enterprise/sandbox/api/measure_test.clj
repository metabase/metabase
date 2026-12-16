(ns metabase-enterprise.sandbox.api.measure-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(defn- venues-count-definition
  "The definition of a Measure that counts VENUES."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate (lib/count)))))

(defn- dimension-ids-by-field
  "The ids of the dimensions that `user-kw` gets for the Measure with `measure-id`, by the id of their Field."
  [user-kw measure-id]
  (into {}
        (map (juxt (comp :field-id first :sources) :id))
        (:dimensions (mt/user-http-request user-kw :get 200 (str "measure/" measure-id)))))

(defn- dataset-request
  "The request body for the Measure with `measure-id` broken out by the dimension with `dimension-id`."
  [measure-id dimension-id]
  {:definition {:expression  [:measure {:lib/uuid "a"} measure-id]
                :projections [{:type       :measure
                               :id         measure-id
                               :lib/uuid   "a"
                               :projection [[:dimension {} dimension-id]]}]}})

(deftest sandbox-filters-measure-dimension-columns-test
  (testing "A sandboxed user gets only the dimensions of a Measure on columns that the sandboxes of their tables keep"
    (met/with-gtaps!
      {:gtaps {:venues     {:query (data/$ids venues
                                     {:database (data/id)
                                      :type     :query
                                      :query    {:source-table $$venues
                                                 :fields       [$id $name $category_id]
                                                 :filter       [:< $id 20]}})}
               :categories {:query (data/$ids categories
                                     {:database (data/id)
                                      :type     :query
                                      :query    {:source-table $$categories
                                                 :fields       [$id]}})}}}
      (mt/with-temp [:model/Measure {measure-id :id} {:creator_id (mt/user->id :crowberto)
                                                      :definition (venues-count-definition)}]
        (let [admin-ids (dimension-ids-by-field :crowberto measure-id)
              price-id  (get admin-ids (mt/id :venues :price))
              name-id   (get admin-ids (mt/id :venues :name))
              url       #(format "measure/%d/dimension/%s/%s" measure-id %1 %2)]
          (testing "on its own table and on a table behind a foreign key"
            (is (= #{(mt/id :venues :id) (mt/id :venues :name) (mt/id :venues :category_id) (mt/id :categories :id)}
                   (set (keys (dimension-ids-by-field :rasta measure-id))))))
          (testing "the values of a left out column cannot be read through the id of the dimension"
            (mt/user-http-request :rasta :get 400 (url price-id "values"))
            (mt/user-http-request :rasta :get 400 (url price-id "search") :query "1")
            (mt/user-http-request :rasta :get 400 (url price-id "remapping") :value "1")
            (is (=? {:status "failed", :data {:rows []}}
                    (mt/user-http-request :rasta :post 400 "metric/dataset" (dataset-request measure-id price-id)))))
          (testing "a kept column gives the values of the rows in the sandbox"
            (is (= 19 (count (mt/rows (mt/user-http-request :rasta :post 202 "metric/dataset"
                                                            (dataset-request measure-id name-id)))))))
          (testing "an admin gets every column"
            (is (contains? admin-ids (mt/id :venues :price)))
            (is (contains? admin-ids (mt/id :categories :name)))))))))
