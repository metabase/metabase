(ns metabase-enterprise.sandbox.api.filter-bar-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.filters.test-util :as filters.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- products-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :products)))))

(defn- widgets-only-query []
  (let [query (products-query)]
    (lib/filter query (lib/= (lib.metadata/field (mt/metadata-provider) (mt/id :products :category)) "Widget"))))

(defn- request-body [prompt]
  (let [query    (products-query)
        category (lib/find-matching-column query 0
                                           (lib/ref (lib.metadata/field (mt/metadata-provider)
                                                                        (mt/id :products :category)))
                                           (lib/filterable-columns query 0))]
    {:prompt  prompt
     :query   (dissoc query :lib/metadata)
     :stage   0
     :columns [{:column (lib/ref category), :operators [{:operator "=", :values "multi"}]}]}))

(deftest ask-ai-sandboxed-values-test
  (met/with-gtaps! {:gtaps {:products {:query (widgets-only-query)}}}
    (try
      (testing "the prompt lists only the values that the user's sandbox shows"
        (metabot.tu/with-fake-llm! [sent (filters.tu/model-answer {:status "rejected", :filters []})]
          (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai" (request-body "gadgets"))
          (is (=? [{:name "Category", :known_values ["Widget"]}] (filters.tu/prompt-columns sent)))))
      (testing "a value that the sandboxed list lacks is dropped, so the filter fails instead of matching no row"
        (metabot.tu/with-fake-llm! [_sent (filters.tu/model-answer
                                           {:filters [{:column "c0" :operator "=" :values ["Gadget"]}]})]
          (is (=? {:error-code "invalid_filters"}
                  (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai" (request-body "gadgets"))))))
      (finally
        (t2/delete! :model/FieldValues :field_id (mt/id :products :category) :type :advanced)))))
