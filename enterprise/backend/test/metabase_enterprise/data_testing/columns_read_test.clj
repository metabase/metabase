(ns metabase-enterprise.data-testing.columns-read-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase.lib.test-util.metadata-providers.mock :as providers.mock]))

(def ^:private columns-read #'data-testing.runner/columns-read)

(deftest ^:parallel columns-read-with-mixed-case-names-test
  (let [mp   (providers.mock/mock-metadata-provider
              {:database {:id 1 :engine :postgres :name "pg" :features #{}}
               :tables   [{:id 10 :db-id 1 :schema "public" :name "events" :active true}]
               :fields   (for [[id field-name] [[100 "id"] [101 "CreatedAt"] [102 "Name"] [103 "name"]]]
                           {:id id :table-id 10 :name field-name :base-type :type/Text :active true})})
        read (fn [sql] (columns-read :postgres mp sql))]
    (testing "a quoted mixed-case column, which the Postgres parser reports lower-cased, is spelled as the table spells it"
      (is (= #{{:schema "public" :name "events" :column "id"} {:schema "public" :name "events" :column "CreatedAt"}}
             (read "SELECT \"t\".\"id\", \"t\".\"CreatedAt\" FROM \"public\".\"events\" \"t\""))))
    (testing "a column that could be either of two whose names differ only in case is left out"
      (is (= #{} (read "SELECT \"Name\" FROM \"public\".\"events\""))))))

(deftest ^:parallel columns-read-leaves-out-columns-a-table-function-could-give-test
  (let [mp   (providers.mock/mock-metadata-provider
              {:database {:id 1 :engine :postgres :name "pg" :features #{}}
               :tables   [{:id 10 :db-id 1 :schema "public" :name "events" :active true}]
               :fields   [{:id 100 :table-id 10 :name "id" :base-type :type/Integer :active true}]})
        read (fn [sql] (columns-read :postgres mp sql))]
    (testing "control: a column of a table alone is read"
      (is (= #{{:schema "public" :name "events" :column "id"}}
             (read "SELECT id FROM \"public\".\"events\""))))
    (testing "a column that a table function in the same FROM could also give is left out"
      (is (= #{} (read "SELECT id FROM \"public\".\"events\", generate_series(1, 2) AS g"))))
    (testing "a column that only a table function gives is left out"
      (is (= #{} (read "SELECT id FROM generate_series(1, 2) AS g"))))))
