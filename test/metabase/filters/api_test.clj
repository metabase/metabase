(ns metabase.filters.api-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.test :as mt]))

(defn- request-body
  "A valid request: the Venues table as the query, and its Name column with one operator."
  []
  (let [mp    (mt/metadata-provider)
        query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
    {:prompt  "venues named Red Medicine"
     :query   (dissoc query :lib/metadata)
     :stage   0
     :columns [{:column    (lib/ref (lib.metadata/field mp (mt/id :venues :name)))
                :operators [{:operator "=" :values "multi"}]}]}))

(deftest ask-ai-requires-authentication-test
  (is (= "Unauthenticated"
         (mt/client :post 401 "filter-bar/ask-ai" (request-body)))))

(deftest ask-ai-rejects-invalid-body-test
  (metabot.tu/with-fake-llm! [sent {}]
    (testing "a blank prompt"
      (is (=? {:errors {:prompt some?}}
              (mt/user-http-request :rasta :post 400 "filter-bar/ask-ai" (assoc (request-body) :prompt "")))))
    (testing "a stage that is not an index"
      (is (=? {:errors {:stage some?}}
              (mt/user-http-request :rasta :post 400 "filter-bar/ask-ai" (assoc (request-body) :stage "last")))))
    (testing "a query that is not valid MBQL"
      (is (string? (mt/user-http-request :rasta :post 400 "filter-bar/ask-ai"
                                         (assoc (request-body) :query {:database (mt/id)})))))
    (is (empty? @sent))))

(deftest ask-ai-ai-disabled-test
  (metabot.tu/with-fake-llm! [sent {}]
    (mt/with-temporary-setting-values [ai-features-enabled? false]
      (is (=? {:error-code "ai_disabled"}
              (mt/user-http-request :rasta :post 403 "filter-bar/ask-ai" (request-body)))))
    (is (empty? @sent))))

(deftest ask-ai-query-permissions-test
  (testing "a user who may not run the query gets a 403, and the provider gets no request"
    (metabot.tu/with-fake-llm! [sent {}]
      (mt/with-no-data-perms-for-all-users!
        (is (string? (mt/user-http-request :rasta :post 403 "filter-bar/ask-ai" (request-body)))))
      (is (empty? @sent)))))

(deftest ask-ai-test
  (metabot.tu/with-fake-llm! [_sent {}]
    (is (= {:filters []}
           (mt/user-http-request :rasta :post 200 "filter-bar/ask-ai" (request-body))))))
