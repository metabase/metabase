(ns metabase-enterprise.database-routing.filter-bar-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.database-routing.test-util :as routing.tu]
   [metabase.filters.test-util :as filters.tu]
   [metabase.lib.core :as lib]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ask-ai-routed-values-test
  (testing "a routed user's prompt lists the values of their destination database, not the router's"
    (routing.tu/do-with-routed-warehouse!
     false
     (fn [{:keys [field-id str-query]}]
       (t2/update! :model/Field :id field-id {:semantic_type :type/Category, :has_field_values :list})
       (try
         (let [query  str-query
               column (some #(when (= field-id (:id %)) %) (lib/filterable-columns query 0))]
           (metabot.tu/with-fake-llm! [sent (filters.tu/model-answer {:status "rejected", :filters []})]
             (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai"
                                   {:prompt  "a request"
                                    :query   (dissoc query :lib/metadata)
                                    :stage   0
                                    :columns [{:column (lib/ref column), :operators [{:operator "=", :values "multi"}]}]})
             (is (=? [{:known_values ["destination-data"]}] (filters.tu/prompt-columns sent)))))
         (finally
           (t2/delete! :model/FieldValues :field_id field-id)))))))
