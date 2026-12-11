(ns metabase-enterprise.transforms-python.transforms-api-unit-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-python.init]
   [metabase.test :as mt]
   [metabase.transforms.test-util :as transforms.tu]))

(set! *warn-on-reflection* true)

(deftest ^:parallel get-python-transform-with-different-target-database-test
  (testing "GET /api/transform/:id correctly fetches target table from different database"
    (mt/with-premium-features #{:transforms-basic :transforms-python :hosting}
      (mt/with-temp [:model/Database target-db {:engine :h2
                                                :details {:db "mem:target-db"}}
                     :model/Table target-table {:db_id (:id target-db)
                                                :schema "PUBLIC"
                                                :name "python_target_table"
                                                :active true}
                     :model/Transform transform {:name "Python Transform Cross DB"
                                                 :source {:type :python
                                                          :source-database (mt/id)
                                                          :source-tables [(transforms.tu/default-source-table-entry)]
                                                          :body "def transform():\n    pass"}
                                                 :target {:type "table"
                                                          :schema "PUBLIC"
                                                          :name "python_target_table"
                                                          :database (:id target-db)}}]
        (let [response (mt/user-http-request :crowberto :get 200 (format "transform/%s" (:id transform)))]
          (is (=? {:id     (:id target-table)
                   :name   "python_target_table"
                   :schema "PUBLIC"
                   :db_id  (:id target-db)}
                  (:table response))))))))
