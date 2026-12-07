(ns ^:mb/driver-tests metabase.query-processor.middleware.permissions-drivers-test
  "The tests from [[metabase.query-processor.middleware.permissions-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:discouraged-var {metabase.test/with-temp {:level :off}}
                                 :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.permissions-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.middleware.permissions-test :as permissions-test]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.pivot.test-util :as qp.pivot.tu]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt])
  (:import
   (clojure.lang ExceptionInfo)))

(deftest ^:mb/driver-tests pivot-query-does-not-bind-card-id-test
  (testing "run-pivot-query should not bind *card-id* from :info, so permission checks use the
            full ad-hoc path even when :card-id is present in the query's :info map"
    (mt/test-drivers (conj (mt/normal-drivers-with-feature :native-pivot-tables) :h2)
      (mt/with-non-admin-groups-no-root-collection-perms
        (permissions-test/with-venues-only-access
          (mt/with-temp [:model/Collection collection {}
                         :model/Card {card-id :id} {:collection_id (:id collection)
                                                    :dataset_query (mt/mbql-query venues)}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
            ;; User cannot query people directly
            (is (thrown-with-msg? ExceptionInfo permissions-test/perms-error-msg
                                  (qp/process-query
                                   {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :people)
                                               :limit        1}})))
            ;; Pivot path with :card-id in :info still routes through the ad-hoc permission path.
            ;; The pivot path wraps queries as userland, so permission errors are returned as
            ;; {:status :failed} results rather than thrown exceptions.
            (testing "Pivot query uses the ad-hoc permission path when :card-id is in :info (source-table)"
              (let [result (qp.pivot/run-pivot-query
                            {:database    (mt/id)
                             :type        :query
                             :info        {:executed-by (mt/user->id :rasta)
                                           :context     :ad-hoc
                                           :card-id     card-id}
                             :constraints {:max-results 10000 :max-results-bare-rows 2000}
                             :query       {:source-table (mt/id :people)
                                           :limit        1}})]
                (is (= :failed (:status result)))
                (is (re-find permissions-test/perms-error-msg (str (:error result))))))))))))

(deftest ^:mb/driver-tests pivot-query-does-not-bind-card-id-with-join-test
  (testing "run-pivot-query should not bind *card-id* from :info even when the query has a join,
            so permission checks use the full ad-hoc path"
    (mt/test-drivers (conj (mt/normal-drivers-with-feature :native-pivot-tables :left-join) :h2)
      (mt/with-non-admin-groups-no-root-collection-perms
        (permissions-test/with-venues-only-access
          (mt/with-temp [:model/Collection collection {}
                         :model/Card {card-id :id} {:collection_id (:id collection)
                                                    :dataset_query (mt/mbql-query venues)}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
            (let [result (qp.pivot/run-pivot-query
                          {:database    (mt/id)
                           :type        :query
                           :info        {:executed-by (mt/user->id :rasta)
                                         :context     :ad-hoc
                                         :card-id     card-id}
                           :constraints {:max-results 10000 :max-results-bare-rows 2000}
                           :query       {:source-table (format "card__%d" card-id)
                                         :joins        [{:source-table (mt/id :people)
                                                         :alias        "p"
                                                         :condition    [:=
                                                                        [:field (mt/id :venues :id)]
                                                                        [:field (mt/id :people :id) {:join-alias "p"}]]
                                                         :fields       :all}]
                                         :limit        5}})]
              (is (= :failed (:status result)))
              (is (re-find permissions-test/perms-error-msg (str (:error result)))))))))))

(deftest ^:mb/driver-tests pivot-query-with-card-id-bound-externally-test
  (testing "When *card-id* is bound by the caller (e.g. card.clj), pivot queries should
            still work correctly with card-level permission checks"
    (mt/test-drivers (conj (mt/normal-drivers-with-feature :native-pivot-tables) :h2)
      (mt/with-non-admin-groups-no-root-collection-perms
        (permissions-test/with-venues-only-access
          (mt/with-temp [:model/Collection collection {}
                         :model/Card {card-id :id} {:collection_id (:id collection)
                                                    :dataset_query (mt/mbql-query venues
                                                                     {:breakout    [$price]
                                                                      :aggregation [[:count]]})}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
            ;; Simulates what card.clj does — binding *card-id* itself
            (binding [qp.perms/*card-id* card-id]
              ;; This test only asserts the permission gate passes.
              (qp.pivot.tu/without-pivot-parity-check
               (let [result (qp.pivot/run-pivot-query
                             {:database    (mt/id)
                              :type        :query
                              :info        {:executed-by (mt/user->id :rasta)
                                            :context     :ad-hoc
                                            :card-id     card-id}
                              :constraints {:max-results 10000 :max-results-bare-rows 2000}
                              :query       {:source-table (format "card__%d" card-id)
                                            :breakout     [[:field (mt/id :venues :price)]]
                                            :aggregation  [[:count]]}})]
                 (is (=? {:status :completed} result)
                     "Pivot query for an authorized card should succeed when *card-id* is bound by the caller"))))))))))
