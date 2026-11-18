(ns metabase-enterprise.sandbox.query-processor.middleware.update-used-cards-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.query-processor.middleware.update-used-cards-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.query-processor.middleware.update-used-cards-test :as qp.updated-used-cards-test]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest sandboxing-test
  (testing "A query under a sandbox does not use the sandbox query's source question"
    (qp.updated-used-cards-test/with-used-cards-setup!
      (met/with-gtaps! {:gtaps {:categories {}}}
        (mt/with-model-cleanup [:model/Card]
          (let [card-id (t2/insert-returning-pk! :model/Card (assoc (mt/with-temp-defaults :model/Card)
                                                                    :dataset_query (mt/mbql-query categories
                                                                                     {:filter [:< $id 3]})))]
            (let [sandbox-id (t2/select-one-pk :model/Sandbox :group_id (:id &group))]
              (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id) {:source_question_id card-id}))
            (t2/update! (t2/table-name :model/Card) :id card-id {:last_used_at #t "2025-05-16T12:40:00-07:00"})
            (let [last-used-at (t2/select-one-fn :last_used_at :model/Card :id card-id)]
              (mt/with-temporary-setting-values [synchronous-batch-updates true]
                (qp/process-query (mt/mbql-query categories)))
              (is (= last-used-at (t2/select-one-fn :last_used_at :model/Card :id card-id))))))))))
