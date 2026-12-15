(ns metabase-enterprise.metabot.tools.dashboard-card-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.test :as met]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.common :as api]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tools :as tools]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- run-card!
  "Call `run_dashboard_card` as the current user with `args`, in a conversation of their own, while viewing the
   dashboard with `dashboard-id` with the Price filter at `price`."
  [dashboard-id price args]
  (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id api/*current-user-id*}]
    (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
      (let [memory  {:conversation-id conversation-id
                     :context         {:user_is_viewing [{:type       "dashboard"
                                                          :id         dashboard-id
                                                          :parameters [{:id "price", :value price}]}]}}
            entries (binding [scope/*current-user-scope* api-scope/unrestricted]
                      (tools/->entries [#'tools/run-dashboard-card-tool] (atom memory) nil :internal))]
        ((:fn (get entries "run_dashboard_card")) args)))))

(defn- count-shown
  "The count in the one-cell table of a run's `output`."
  [output]
  (some->> output (re-find #"\| (\d+) \|") second parse-long))

(defn- do-with-venues-rows-dashboard
  "Call `f` with `{:dashboard-id :dashcard-id}` for a dashboard whose Price filter is connected to a card of venue
   rows, saved with the columns an unrestricted run gives."
  [f]
  (let [mp    (mt/metadata-provider)
        query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
    (mt/with-temp [:model/Card          {card-id :id}      {:dataset_query   query
                                                            :result_metadata (mt/with-test-user :crowberto
                                                                               (-> (qp/process-query query)
                                                                                   :data :results_metadata :columns))}
                   :model/Dashboard     {dashboard-id :id} {:parameters [{:id "price", :name "Price", :slug "price"
                                                                          :type "category"}]}
                   :model/DashboardCard {dashcard-id :id}  {:dashboard_id       dashboard-id
                                                            :card_id            card-id
                                                            :parameter_mappings [{:parameter_id "price"
                                                                                  :card_id      card-id
                                                                                  :target       (mt/$ids venues
                                                                                                  [:dimension $price])}]}]
      (f {:dashboard-id dashboard-id, :dashcard-id dashcard-id}))))

(deftest stages-read-only-sandboxed-rows-test
  (testing "stages over a card on a row-sandboxed table count only the rows the sandbox lets the user see"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {"price" [:dimension [:field (mt/id :venues :price) nil]]}}}
                      :attributes {"price" 1}}
      (do-with-venues-rows-dashboard
       (fn [{:keys [dashboard-id dashcard-id]}]
         (let [count-at (fn [price]
                          (count-shown (:output (run-card! dashboard-id price
                                                           {:dashcard_id dashcard-id
                                                            :stages      [{"aggregation" [["count" {}]]}]}))))]
           (testing "an admin, who has no sandbox, counts 81 rows at prices 1 and 2"
             (is (= 81 (mt/with-test-user :crowberto (count-at [1 2])))))
           (testing "with prices 1 and 2 on screen: only the 22 at price 1"
             (is (= 22 (count-at [1 2]))))
           (testing "with no filter value, 100 rows unsandboxed: still only the 22 at price 1"
             (is (= 22 (count-at nil))))
           (testing "with price 2 on screen, 59 rows unsandboxed: none"
             (is (= 0 (count-at [2]))))
           (testing "a later stage reads the sandboxed rows too: the largest category at price 1 has 6 venues"
             (is (= 6 (count-shown
                       (:output (run-card! dashboard-id nil
                                           {:dashcard_id dashcard-id
                                            :stages      [{"aggregation" [["count" {}]]
                                                           "breakout"    [["field" {} "CATEGORY_ID"]]}
                                                          {"order-by" [["desc" {} ["field" {} "count"]]]
                                                           "limit"    1
                                                           "fields"   [["field" {} "count"]]}]}))))))))))))

(deftest stages-cannot-read-sandbox-hidden-columns-test
  (testing "stages naming a column that a column sandbox hides get no value from it"
    (met/with-gtaps! {:gtaps {:venues {:query (let [mp (mt/metadata-provider)]
                                                (lib/with-fields
                                                  (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                  [(lib.metadata/field mp (mt/id :venues :id))
                                                   (lib.metadata/field mp (mt/id :venues :name))]))}}}
      (do-with-venues-rows-dashboard
       (fn [{:keys [dashboard-id dashcard-id]}]
         (let [sum-price #(run-card! dashboard-id nil {:dashcard_id dashcard-id
                                                       :stages      [{"aggregation" [["sum" {} ["field" {} "PRICE"]]]}]})]
           (testing "an admin, who has no sandbox, gets the sum of PRICE"
             (is (= 203 (count-shown (:output (mt/with-test-user :crowberto (sum-price)))))))
           (testing "the card's saved columns name PRICE, but its sandboxed rows don't have it"
             (is (=? {:error {:code :metabase.metabot.tools.sql.common/query-failed}}
                     (sum-price)))))
         (testing "a column the sandbox shows can still be summed"
           (is (= 5050 (count-shown
                        (:output (run-card! dashboard-id nil
                                            {:dashcard_id dashcard-id
                                             :stages      [{"aggregation" [["sum" {} ["field" {} "ID"]]]}]})))))))))))
