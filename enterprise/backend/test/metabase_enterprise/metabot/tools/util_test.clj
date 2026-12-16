(ns metabase-enterprise.metabot.tools.util-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as sandbox.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.tools.util :as metabot.tools.util]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]))

(defn- offered-venues-model-id
  "Return the ID of the model that [[metabot.tools.util/metric-models]] offers for the metric with `metric-id` on
  VENUES, or nil."
  [metric-id]
  (get-in (metabot.tools.util/metric-models {metric-id (mt/id :venues)}) [metric-id :id]))

(defn- do-with-sandboxed-venues-metric!
  "Call `f` with the ID of a metric that sums VENUES.PRICE, as rasta, who can view VENUES through the sandbox that
  `gtaps-fn` returns and cannot query it. A bare model on VENUES exists.

  `gtaps-fn` is called in the copy of the test database that the sandbox uses, so that its `mt/id` calls resolve
  there."
  [gtaps-fn f]
  (sandbox.tu/do-with-gtaps-for-user!
   gtaps-fn :rasta
   (fn [group]
     (perms/set-table-permission! group (mt/id :venues) :perms/create-queries :no)
     (let [mp       (mt/metadata-provider)
           venues-q (lib/query mp (lib.metadata/table mp (mt/id :venues)))
           price    (lib.metadata/field mp (mt/id :venues :price))]
       (mt/with-temp [:model/Card _                {:name "Venues" :type :model :database_id (mt/id)
                                                    :table_id (mt/id :venues) :dataset_query venues-q}
                      :model/Card {metric-id :id} {:name "Venues price sum" :type :metric :database_id (mt/id)
                                                   :table_id (mt/id :venues)
                                                   :dataset_query (lib/aggregate venues-q (lib/sum price))}]
         (f metric-id))))))

(deftest metric-models-offers-no-model-to-a-sandboxed-user-test
  (testing "A user with a sandbox on the table gets no model for a metric on that table"
    (testing "when the sandbox hides a column that the metric reads"
      (do-with-sandboxed-venues-metric!
       (fn [] {:gtaps {:venues {:query (sandbox.tu/restricted-column-query (mt/id))}}})
       (fn [metric-id]
         (is (nil? (offered-venues-model-id metric-id))))))
    (testing "when the sandbox only filters the rows"
      (do-with-sandboxed-venues-metric!
       (fn [] {:gtaps      {:venues {:remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}}
               :attributes {"cat" 50}})
       (fn [metric-id]
         (is (nil? (offered-venues-model-id metric-id))))))))
