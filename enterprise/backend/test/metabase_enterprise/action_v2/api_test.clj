(ns metabase-enterprise.action-v2.api-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.action-v2.api]
   [metabase-enterprise.action-v2.test-util :as action-v2.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def execute-url "/ee/action-v2/execute")
(def execute-bulk-url "/ee/action-v2/execute-bulk")
(def execute-form-url "/ee/action-v2/execute-form")

(deftest feature-flag-required-test
  (mt/with-premium-features #{}
    (mt/assert-has-premium-feature-error "Table Data Editing" (mt/user-http-request :crowberto :post 402 execute-url))
    (mt/assert-has-premium-feature-error "Table Data Editing" (mt/user-http-request :crowberto :post 402 execute-bulk-url))
    (mt/assert-has-premium-feature-error "Table Data Editing" (mt/user-http-request :crowberto :post 402 execute-form-url))))

(mt/defdataset self-referential-categories
  [["category"
    [{:field-name "name" :base-type :type/Text :not-null? true}
     {:field-name "parent_id" :base-type :type/Integer :fk :category}]
    [["Electronics" nil]
     ["Phones" 1]
     ["Laptops" 1]
     ["Smartphones" 2]
     ["Gaming Laptops" 3]]]])

(mt/defdataset mutual-recursion-users-teams
  [["user"
    [{:field-name "id" :base-type :type/Integer :pk? true}
     {:field-name "name" :base-type :type/Text :not-null? true}
     {:field-name "team_id" :base-type :type/Integer #_:fk #_:team}]
    [[1 "Alice" 1]
     [2 "Bob" 2]]]
   ["team"
    [{:field-name "id" :base-type :type/Integer :pk? true}
     {:field-name "name" :base-type :type/Text :not-null? true}
     {:field-name "manager_id" :base-type :type/Integer :fk :user}]
    [[1 "Alpha" nil]
     [2 "Beta" 1]]]])

(deftest required-filter-table-returns-written-rows-test
  (testing "adding or editing a row of a Table with a required filter returns the row"
    (mt/with-premium-features #{:table-data-editing}
      (action-v2.tu/with-test-tables! [table-id [{:id 'auto-inc-type, :name [:text], :made [:timestamp]}
                                                 {:primary-key [:id]}]]
        (mt/with-temp-vals-in-db :model/Table table-id
                                 {:required_filter_field_id (t2/select-one-pk :model/Field
                                                                              :table_id table-id
                                                                              :name "made")
                                  :required_filter_set_at   (t/offset-date-time)}
          (is (=? {:outputs [{:op "created", :row {:id 1, :name "a"}}]}
                  (action-v2.tu/create-rows! table-id [{:name "a", :made "2020-01-01T00:00:00"}])))
          (is (=? {:outputs [{:op "updated", :row {:id 1, :name "b"}}]}
                  (action-v2.tu/update-grouped! table-id [{:id 1, :name "b"}]))))))))
