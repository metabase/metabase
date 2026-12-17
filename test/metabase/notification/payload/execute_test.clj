(ns metabase.notification.payload.execute-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.payload.execute-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.channel.render.core :as channel.render]
   [metabase.channel.render.js.svg :as js.svg]
   [metabase.channel.shared :as channel.shared]
   [metabase.dynamic-goals.core :as dynamic-goals]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.dashboard-test-util :refer [with-link-card-fixture-for-dashboard]]
   [metabase.notification.payload.execute :as notification.payload.execute]
   [metabase.notification.payload.temp-storage :as temp-storage]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor.dashboard :as qp.dashboard]
   [metabase.query-processor.test :as qp]
   [metabase.system.core :as system]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private expected-top-level-keys
  "The only top-level keys that should appear in a notification result."
  #{:status :row_count :database_id :error :data :notification/truncated? :data.rows-file-size})

(def ^:private expected-data-keys
  "The only keys that should appear in the :data sub-map of a notification result."
  #{:cols :rows :viz-settings :results_metadata :insights :results_timezone
    :format-rows? :pivot-export-options})

(defn- check-result-structure
  [result]
  (is (every? expected-top-level-keys (keys result))
      "Result should only contain expected top-level keys")
  (is (not (contains? result :json_query))
      ":json_query must not leak into notification results")
  (is (every? expected-data-keys (keys (:data result)))
      ":data should only contain expected keys")
  (is (not (contains? (:data result) :native_form))
      ":native_form must not leak into notification results")
  (is (= :completed (:status result)))
  (is (pos? (:row_count result))))

(deftest execute-card-result-structure-test
  (testing "execute-card returns only the expected keys"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (let [part   (notification.payload.execute/execute-card (mt/user->id :rasta) card-id)
            result (:result part)]
        (is (= :card (:type part)))
        (check-result-structure result)))))

(deftest execute-dashboard-subscription-card-result-structure-test
  (testing "execute-dashboard-subscription-card returns only the expected keys"
    (mt/with-temp [:model/Card      {card-id :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Dashboard {dash-id :id} {}
                   :model/DashboardCard {_dc-id :id
                                         :as dashcard} {:dashboard_id dash-id
                                                        :card_id      card-id}]
      (mt/with-current-user (mt/user->id :rasta)
        (let [part   (notification.payload.execute/execute-dashboard-subscription-card dashcard [])
              result (:result part)]
          (is (= :card (:type part)))
          (check-result-structure result))))))

(defn- gauge-with-referenced-goal
  "A gauge card whose upper bound is another card's `count`."
  [goal-id]
  {:display                :gauge
   :dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
   :visualization_settings {:gauge.segments [{:min   0
                                              :max   {:id goal-id :type "card" :column "count"}
                                              :color "#84BB4C"}]}})

(defn- referenced-goal-result [part goal-id]
  (get-in part [:goal-values "card" (str goal-id)]))

(deftest execute-card-adds-goal-values-test
  (testing "execute-card adds the dynamic goal values the static renderer and alerts resolve against, next to the result"
    (mt/with-temp [:model/Card {goal-id :id} {:dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                   :model/Card {card-id :id} (gauge-with-referenced-goal goal-id)]
      (let [part (notification.payload.execute/execute-card (mt/user->id :rasta) card-id)]
        (check-result-structure (:result part))
        (is (=? {:status "completed"
                 :data   {:cols [{:name "count"}]
                          :rows [[1000]]}}
                (referenced-goal-result part goal-id)))))))

(deftest execute-card-runs-goal-from-another-database-test
  (testing "execute-card runs a dynamic goal whose source reads a different database than the card"
    (let [places-count (mt/dataset places-cam-likes
                         (mt/mbql-query places {:aggregation [[:count]]}))]
      (mt/with-temp [:model/Card {goal-id :id} {:dataset_query places-count}
                     :model/Card {card-id :id} (gauge-with-referenced-goal goal-id)]
        (let [part (notification.payload.execute/execute-card (mt/user->id :rasta) card-id)]
          (is (= [[100]] (get-in part [:result :data :rows])))
          (is (=? {:status "completed"
                   :data   {:rows [[3]]}}
                  (referenced-goal-result part goal-id))))))))

(deftest execute-card-resolves-goals-as-the-creator-test
  (testing "a notification resolves its card's dynamic goals with the permissions of the user who created it"
    (mt/with-temp [:model/Collection {secret-id :id} {}
                   :model/Card       {goal-id :id}   {:collection_id secret-id
                                                      :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                   :model/Card       {card-id :id}   (gauge-with-referenced-goal goal-id)]
      (perms/revoke-collection-permissions! (perms/all-users-group) secret-id)
      (testing "a creator who can read the goal's source gets its value"
        (is (= "completed"
               (:status (referenced-goal-result
                         (notification.payload.execute/execute-card (mt/user->id :crowberto) card-id)
                         goal-id)))))
      (testing "a creator who can't read it gets a failed goal, even though the card itself runs"
        (let [part (notification.payload.execute/execute-card (mt/user->id :rasta) card-id)]
          (is (= :completed (get-in part [:result :status])))
          (is (= "failed" (:status (referenced-goal-result part goal-id)))))))))

(deftest execute-dashboard-subscription-card-adds-goal-values-test
  (testing "execute-dashboard-subscription-card adds the dynamic goal values the static renderer resolves against"
    (mt/with-temp [:model/Card          {goal-id :id} {:dataset_query (mt/mbql-query checkins
                                                                        {:aggregation [[:count]]})}
                   :model/Card          {card-id :id} (gauge-with-referenced-goal goal-id)
                   :model/Dashboard     {dash-id :id} {}
                   :model/DashboardCard dashcard      {:dashboard_id dash-id :card_id card-id}]
      (mt/with-current-user (mt/user->id :rasta)
        (let [part (notification.payload.execute/execute-dashboard-subscription-card dashcard [])]
          (check-result-structure (:result part))
          (is (=? {:status "completed"
                   :data   {:cols [{:name "count"}]
                            :rows [[1000]]}}
                  (referenced-goal-result part goal-id))))))))

(deftest execute-dashboard-subscription-card-runs-dashcard-goal-test
  (testing "execute-dashboard-subscription-card runs a dynamic goal set in the dashcard's own viz settings"
    (mt/with-temp [:model/Card          {goal-id :id} {:dataset_query (mt/mbql-query checkins
                                                                        {:aggregation [[:count]]})}
                   :model/Card          {card-id :id} {:display       :gauge
                                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                   :model/Dashboard     {dash-id :id} {}
                   :model/DashboardCard dashcard      {:dashboard_id           dash-id
                                                       :card_id                card-id
                                                       :visualization_settings
                                                       {:gauge.segments [{:min   0
                                                                          :max   {:id goal-id :type "card" :column "count"}
                                                                          :color "#84BB4C"}]}}]
      (mt/with-current-user (mt/user->id :rasta)
        (let [part (notification.payload.execute/execute-dashboard-subscription-card dashcard [])]
          (is (=? {:status "completed"
                   :data   {:rows [[1000]]}}
                  (referenced-goal-result part goal-id))))))))

(deftest execute-dashboard-subscription-visualizer-card-adds-goal-values-test
  (testing "a visualizer dashcard's goal, nested in its chart settings, is answered by its primary card's result"
    (mt/with-temp [:model/Card          {goal-id :id}   {:dataset_query (mt/mbql-query checkins
                                                                          {:aggregation [[:count]]})}
                   :model/Card          {card-id :id}   {:dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                   :model/Card          {series-id :id} {:dataset_query (mt/mbql-query users {:aggregation [[:count]]})}
                   :model/Dashboard     {dash-id :id}   {}
                   :model/DashboardCard dashcard
                   {:dashboard_id           dash-id
                    :card_id                card-id
                    :visualization_settings {:visualization
                                             {:display             "line"
                                              :columnValuesMapping {:COLUMN_1 [{:sourceId     (str "card:" card-id)
                                                                                :originalName "count"
                                                                                :name         "COLUMN_1"}]}
                                              :settings            {:graph.show_goal  true
                                                                    :graph.goal_value {:id     goal-id
                                                                                       :type   "card"
                                                                                       :column "count"}}}}}
                   :model/DashboardCardSeries _ {:dashboardcard_id (:id dashcard) :card_id series-id}]
      (mt/with-current-user (mt/user->id :rasta)
        (let [part (notification.payload.execute/execute-dashboard-subscription-card dashcard [])]
          (is (=? {:status "completed"
                   :data   {:rows [[1000]]}}
                  (referenced-goal-result part goal-id)))
          (testing "the other combined cards don't run it again"
            (is (= [series-id] (map (comp :id :card) (get-in part [:dashcard :series-results]))))
            (is (not (contains? (get-in part [:dashcard :series-results 0]) :goal-values)))))))))

(deftest execute-card-without-goals-runs-no-goal-values-test
  (testing "a card that draws no dynamic goal runs no goal source"
    (mt/with-temp [:model/Card {card-id :id} {:display                :gauge
                                              :dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                              :visualization_settings {:gauge.segments [{:min 0 :max 500 :color "#84BB4C"}]}}]
      (let [calls (atom 0)]
        (mt/with-dynamic-fn-redefs [dynamic-goals/run-source (fn [& _] (swap! calls inc) {:status "completed"})]
          (let [part (notification.payload.execute/execute-card (mt/user->id :rasta) card-id)]
            (check-result-structure (:result part))
            (is (not (contains? part :goal-values)))))
        (is (zero? @calls))))))

(deftest execute-card-failed-goal-source-test
  (testing "a goal source whose query fails gives a failed goal, and the card still runs"
    (mt/with-temp [:model/Card {goal-id :id} {:dataset_query (mt/native-query {:query "SELECT * FROM NONEXISTENT_TABLE"})}
                   :model/Card {card-id :id} (gauge-with-referenced-goal goal-id)]
      (let [part (notification.payload.execute/execute-card (mt/user->id :rasta) card-id)]
        (check-result-structure (:result part))
        (is (= [[100]] (get-in part [:result :data :rows])))
        (is (=? {:status "failed"} (referenced-goal-result part goal-id)))))))

(deftest goal-values-error-does-not-fail-notification-test
  (testing "an error getting goal values leaves the goals unresolved and doesn't fail the card"
    (mt/with-temp [:model/Card          {goal-id :id} {:dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                   :model/Card          {card-id :id} (gauge-with-referenced-goal goal-id)
                   :model/Dashboard     {dash-id :id} {}
                   :model/DashboardCard dashcard      {:dashboard_id dash-id :card_id card-id}]
      (mt/with-dynamic-fn-redefs [dynamic-goals/chart-goal-values (fn [& _] (throw (ex-info "boom" {})))]
        (testing "alert"
          (let [part (notification.payload.execute/execute-card (mt/user->id :rasta) card-id)]
            (check-result-structure (:result part))
            (is (not (contains? part :goal-values)))))
        (testing "dashboard subscription"
          (mt/with-current-user (mt/user->id :rasta)
            (let [part (notification.payload.execute/execute-dashboard-subscription-card dashcard [])]
              (check-result-structure (:result part))
              (is (not (contains? part :goal-values))))))))))

(defn- dashboard-card-part
  "The part of the only card on the dashboard with `dash-id`, executed as `user-id`."
  [dash-id user-id]
  (first (filter #(= :card (:type %))
                 (notification.payload.execute/execute-dashboard dash-id user-id nil))))

(deftest execute-dashboard-resolves-goals-as-the-creator-test
  (testing "a dashboard subscription resolves its dynamic goals with the permissions of the user who created it"
    (mt/with-temp [:model/Collection    {secret-id :id} {}
                   :model/Card          {goal-id :id}   {:collection_id secret-id
                                                         :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                   :model/Card          {card-id :id}   (gauge-with-referenced-goal goal-id)
                   :model/Dashboard     {dash-id :id}   {}
                   :model/DashboardCard _               {:dashboard_id dash-id :card_id card-id}]
      (perms/revoke-collection-permissions! (perms/all-users-group) secret-id)
      (testing "a creator who can read the goal's source gets its value"
        (is (=? {:status "completed" :data {:rows [[1000]]}}
                (referenced-goal-result (dashboard-card-part dash-id (mt/user->id :crowberto)) goal-id))))
      (testing "a creator who can't read it gets a failed goal, even though the card itself runs"
        (let [part (dashboard-card-part dash-id (mt/user->id :rasta))]
          (is (= :completed (get-in part [:result :status])))
          (is (=? {:status "failed"} (referenced-goal-result part goal-id))))))))

(deftest render-goal-value-test
  (testing "the goal value reaches the chart renderer"
    (mt/with-temp [:model/Card          {goal-id :id} {:dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}
                   :model/Card          card          {:display                :progress
                                                       :dataset_query          (mt/mbql-query venues {:aggregation [[:count]]})
                                                       :visualization_settings {:progress.goal {:id     goal-id
                                                                                                :type   "card"
                                                                                                :column "count"}}}
                   :model/Dashboard     {dash-id :id} {}
                   :model/DashboardCard _             {:dashboard_id dash-id :card_id (:id card)}]
      (letfn [(rendered-goal [{:keys [card dashcard result goal-values]}]
                (let [captured (atom nil)]
                  ;; the JS draws from the card's settings; a dashcard's empty settings shadow them in the second arg
                  (binding [js.svg/*javascript-visualization* (fn [cards-with-data _viz-settings]
                                                                (reset! captured (-> cards-with-data first :card :visualization_settings))
                                                                {:type :svg :content "<svg></svg>"})]
                    (channel.render/render-pulse-card :inline nil card dashcard result
                                                      {:channel.render/goal-values goal-values}))
                  (:progress.goal @captured)))]
        (testing "alert"
          (is (= 1000 (rendered-goal (notification.payload.execute/execute-card (mt/user->id :rasta) (:id card))))))
        (testing "dashboard subscription"
          (is (= 1000 (rendered-goal (dashboard-card-part dash-id (mt/user->id :rasta))))))))))

(defn- card-parts [parts]
  (filter #(= :card (:type %)) parts))

(defn- spilled-part? [part]
  (temp-storage/streaming-temp-file? (-> part :result :data :rows)))

(deftest body-only-cards-use-display-limit-test
  (testing "cards not selected for attachment get the interactive display limit; attached cards keep the attachment limit (GDGT-2773)"
    (mt/with-temp [:model/Card          {card-id :id} {:dataset_query (mt/mbql-query orders)}
                   :model/Dashboard     {dash-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dash-id :card_id card-id}]
      (let [row-count (fn [opts]
                        (let [part (first (card-parts (notification.payload.execute/execute-dashboard
                                                       dash-id (mt/user->id :rasta) [] opts)))]
                          (temp-storage/cleanup! (-> part :result :data :rows))
                          (-> part :result :row_count)))]
        (is (= 2000 (row-count nil)))
        (is (< 2000 (row-count {:attached-card-ids #{card-id}})))))))

(deftest attached-card-series-uses-display-limit-test
  (testing "additional series are display-only even when the primary card is attached"
    (mt/with-temp [:model/Card                {card-id :id}        {:dataset_query (mt/mbql-query orders)}
                   :model/Card                {series-card-id :id} {:dataset_query (mt/mbql-query orders)}
                   :model/Dashboard           {dash-id :id}        {}
                   :model/DashboardCard       {dashcard-id :id}    {:dashboard_id dash-id :card_id card-id}
                   :model/DashboardCardSeries _                    {:dashboardcard_id dashcard-id
                                                                    :card_id          series-card-id
                                                                    :position         0}]
      (let [part          (first (card-parts (notification.payload.execute/execute-dashboard
                                              dash-id (mt/user->id :rasta) []
                                              {:attached-card-ids #{card-id}})))
            series-result (-> part :dashcard :series-results first)]
        (is (< 2000 (-> part :result :row_count)) "attached primary card keeps the attachment limit")
        (is (= 2000 (-> series-result :result :row_count)) "display-only series gets the interactive limit")
        (temp-storage/cleanup! (-> part :result :data :rows))
        (temp-storage/cleanup! (-> series-result :result :data :rows))))))

(deftest tabbed-dashboard-shares-one-spill-budget-test
  (testing "the resident-memory budget is shared across a multi-tab dashboard, so cards in different tabs collectively
            count toward the spill cap (otherwise many small cards across tabs could exhaust memory)"
    ;; Each card selects exactly 3 fields with a :limit of 100 -> exactly 300 cells per card (deterministic, not
    ;; dependent on the seeded table's shape). Two cards per tab = 600 cells, under the 1000-cell cap WITHIN a tab,
    ;; so nothing would spill if each tab had its own budget. Across both tabs the shared running total reaches 1200,
    ;; crossing the cap, so a SHARED budget forces the later cards to spill.
    (mt/with-temp [:model/Card        {card-id :id} {:dataset_query (mt/mbql-query venues
                                                                      {:fields [$id $name $price]
                                                                       :limit  100})}
                   :model/Dashboard   {dash-id :id} {}
                   :model/DashboardTab {tab1 :id}   {:dashboard_id dash-id :name "Tab 1" :position 0}
                   :model/DashboardTab {tab2 :id}   {:dashboard_id dash-id :name "Tab 2" :position 1}
                   :model/DashboardCard _ {:dashboard_id dash-id :dashboard_tab_id tab1 :card_id card-id}
                   :model/DashboardCard _ {:dashboard_id dash-id :dashboard_tab_id tab1 :card_id card-id}
                   :model/DashboardCard _ {:dashboard_id dash-id :dashboard_tab_id tab2 :card_id card-id}
                   :model/DashboardCard _ {:dashboard_id dash-id :dashboard_tab_id tab2 :card_id card-id}]
      (let [budget (temp-storage/make-resident-budget {:per-card 100000 :resident-cap 1000 :floor 100})
            parts  (card-parts (notification.payload.execute/execute-dashboard
                                dash-id (mt/user->id :rasta) [] {:spill-budget budget}))]
        (is (= 4 (count parts)) "all four cards render")
        (is (some spilled-part? parts)
            "with a shared budget the cumulative cells across tabs cross the cap, so a later card spills to disk")
        ;; clean up any temp files we created
        (doseq [p parts] (temp-storage/cleanup! (-> p :result :data :rows)))))))

(deftest execute-dashboard-with-stored-parameter-declarations-test
  (testing "subscription cards run with the dashboard's full stored parameter declarations and save their last used values"
    (mt/test-helpers-set-global-values!
      (mt/with-temporary-setting-values [synchronous-batch-updates            true
                                         dashboards-save-last-used-parameters true]
        (let [mp        (mt/metadata-provider)
              price     (lib.metadata/field mp (mt/id :venues :price))
              query     (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                            (lib/aggregate (lib/count)))
              parameter {:id                "_PRICE_"
                         :name              "Price"
                         :slug              "price"
                         :type              :number/=
                         :sectionId         "number"
                         :required          false
                         :isMultiSelect     true
                         :values_query_type :list
                         :value             [4]}]
          (mt/with-temp [:model/Card          {card-id :id} {:dataset_query query}
                         :model/Dashboard     {dash-id :id} {:parameters [(dissoc parameter :value)]}
                         :model/DashboardCard _             {:dashboard_id       dash-id
                                                             :card_id            card-id
                                                             :parameter_mappings [{:parameter_id "_PRICE_"
                                                                                   :card_id      card-id
                                                                                   :target       [:dimension (lib/->legacy-MBQL-ref (lib/ref price))]}]}]
            (let [part (first (card-parts (notification.payload.execute/execute-dashboard
                                           dash-id (mt/user->id :rasta) [parameter])))]
              (is (= (mt/rows (qp/process-query (lib/filter query (lib/= price 4))))
                     (-> part :result :data :rows)))
              (is (= [4]
                     (t2/select-one-fn :value :model/UserParameterValue
                                       :user_id      (mt/user->id :rasta)
                                       :dashboard_id dash-id
                                       :parameter_id "_PRICE_"))))))))))

(defn- statements-of-execute-dashboard!
  "The number of app DB statements of [[notification.payload.execute/execute-dashboard]] for a Dashboard with
  `n-dashcards` DashboardCards and `n-series` series Cards on its first one, the query execution itself stubbed."
  [n-dashcards n-series]
  (mt/with-model-cleanup [:model/DashboardCardSeries :model/DashboardCard :model/Dashboard :model/Card]
    (let [mp         (mt/metadata-provider)
          query      (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          card-ids   (mapv :id (t2/insert-returning-instances!
                                :model/Card
                                (for [i (range (+ n-dashcards n-series))]
                                  {:name          (str "execute-dashboard count card " i)
                                   :dataset_query query
                                   :display       :table
                                   :visualization_settings {}
                                   :database_id   (mt/id)
                                   :creator_id    (mt/user->id :rasta)})))
          dash-id    (:id (first (t2/insert-returning-instances! :model/Dashboard
                                                                 [{:name       "execute-dashboard count"
                                                                   :creator_id (mt/user->id :rasta)}])))
          dashcards  (t2/insert-returning-instances! :model/DashboardCard
                                                     (for [i (range n-dashcards)]
                                                       {:dashboard_id dash-id :card_id (card-ids i) :row (* 4 i) :col 0 :size_x 4 :size_y 4 :visualization_settings {}}))]
      (t2/insert! :model/DashboardCardSeries
                  (for [i (range n-series)]
                    {:dashboardcard_id (:id (first dashcards)) :card_id (card-ids (+ n-dashcards i)) :position i}))
      (mt/with-dynamic-fn-redefs [qp.dashboard/process-query-for-dashcard
                                  (constantly {:status :completed :row_count 1 :data {:rows [[1]] :cols []}})]
        (let [run! #(notification.payload.execute/execute-dashboard dash-id (mt/user->id :rasta) [])]
          (run!)
          (t2/with-call-count [call-count]
            (run!)
            (call-count)))))))

(deftest execute-dashboard-statements-do-not-grow-test
  (testing "reads of execute-dashboard do not grow with the number of dashcards"
    (is (= (statements-of-execute-dashboard! 2 0) (statements-of-execute-dashboard! 6 0))))
  (testing "reads of execute-dashboard do not grow with the number of series of a dashcard"
    (is (= (statements-of-execute-dashboard! 2 2) (statements-of-execute-dashboard! 2 6)))))

;;; ------------------------- copied from metabase.pulse.dashboard-subscription-test (GDGT-3723) -------------------------

(defn execute-dashboard
  [& args]
  (let [dashboard-result (apply notification.payload.execute/execute-dashboard args)]
    (map channel.shared/maybe-realize-data-rows dashboard-result)))

(deftest ^:parallel execute-dashboard-test
  (testing "it runs for each non-virtual card"
    (mt/with-temp [:model/Card          {card-id-1 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Card          {card-id-2 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Dashboard     {dashboard-id :id, :as dashboard} {:name "Birdfeed Usage"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-1}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-2}]
      (let [result (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)]
        (is (malli= [:sequential
                     {:min 2, :max 2}
                     [:map
                      [:card     :map]
                      [:dashcard :map]
                      [:result   :map]
                      [:type     [:= :card]]]]
                    result))))))

(deftest ^:parallel execute-dashboard-test-2
  (testing "hides empty card when card.hide_empty is true and there are no results."
    (mt/with-temp [:model/Card          {card-id-1 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Card          {card-id-2 :id} {:dataset_query (assoc-in (mt/mbql-query venues) [:query :limit] 0)}
                   :model/Card          {card-id-3 :id} {:dataset_query (assoc-in (mt/mbql-query venues) [:query :limit] 0)}
                   :model/Card          {card-id-4 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Dashboard     {dashboard-id :id, :as dashboard} {:name "Birdfeed Usage"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-1}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-2 :visualization_settings {:card.hide_empty true}}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-3}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-4}]
      (let [result (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)]
        (is (= 3 (count result)))))))

(deftest ^:parallel execute-dashboard-test-3
  (testing "dashboard cards are ordered correctly -- by rows, and then by columns (#17419)"
    (mt/with-temp [:model/Card          {card-id-1 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Card          {card-id-2 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Card          {card-id-3 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Dashboard     {dashboard-id :id, :as dashboard} {:name "Birdfeed Usage"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-1 :row 1 :col 0}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-2 :row 0 :col 1}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-3 :row 0 :col 0}]
      (let [result (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)]
        (is (= [card-id-3 card-id-2 card-id-1]
               (map #(-> % :card :id) result)))))))

(deftest ^:parallel execute-dashboard-test-4
  (testing "virtual (text) cards are returned as a viz settings map"
    (mt/with-temp [:model/Card          _ {:dataset_query (mt/mbql-query venues)}
                   :model/Card          _ {:dataset_query (mt/mbql-query venues)}
                   :model/Dashboard     {dashboard-id :id, :as dashboard} {:name "Birdfeed Usage"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id
                                           :visualization_settings {:virtual_card {}, :text "test"}}]
      (is (= [{:virtual_card {} :text "test" :type :text}]
             (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil))))))

(deftest use-default-values-test
  (testing "Dashboard Subscriptions SHOULD use default values for Dashboard parameters when running (#20516)"
    (mt/dataset test-data
      (mt/with-temp [:model/Dashboard {dashboard-id :id, :as dashboard} {:name       "20516 Dashboard"
                                                                         :parameters [{:name    "Category"
                                                                                       :slug    "category"
                                                                                       :id      "_MBQL_CATEGORY_"
                                                                                       :type    "category"
                                                                                       :default ["Doohickey"]}
                                                                                      {:name    "SQL Category"
                                                                                       :slug    "sql_category"
                                                                                       :id      "_SQL_CATEGORY_"
                                                                                       :type    "category"
                                                                                       :default ["Gizmo"]}]}]
        (testing "MBQL query"
          (mt/with-temp [:model/Card {mbql-card-id :id} {:name          "Orders"
                                                         :dataset_query (mt/mbql-query products
                                                                          {:fields   [$id $title $category]
                                                                           :order-by [[:asc $id]]
                                                                           :limit    2})}
                         :model/DashboardCard _ {:parameter_mappings [{:parameter_id "_MBQL_CATEGORY_"
                                                                       :card_id      mbql-card-id
                                                                       :target       [:dimension [:field (mt/id :products :category) nil]]}]
                                                 :card_id            mbql-card-id
                                                 :dashboard_id       dashboard-id}]
            (let [[mbql-results] (map :result (execute-dashboard (:id dashboard) (mt/user->id :rasta) (:parameters dashboard)))]
              (is (= [[2 "Small Marble Shoes"        "Doohickey"]
                      [3 "Synergistic Granite Chair" "Doohickey"]]
                     (mt/rows mbql-results))))))
        (testing "SQL Query"
          (mt/with-temp [:model/Card {sql-card-id :id} {:name          "Products (SQL)"
                                                        :dataset_query (mt/native-query
                                                                        {:query
                                                                         (str "SELECT id, title, category\n"
                                                                              "FROM products\n"
                                                                              "WHERE {{category}}\n"
                                                                              "ORDER BY id ASC\n"
                                                                              "LIMIT 2")

                                                                         :template-tags
                                                                         {"category"
                                                                          {:id           "_SQL_CATEGORY_TEMPLATE_TAG_"
                                                                           :name         "category"
                                                                           :display-name "Category"
                                                                           :type         :dimension
                                                                           :field-id     (mt/id :products :category)
                                                                           :widget-type  :category}}})}
                         :model/DashboardCard _ {:parameter_mappings [{:parameter_id "_SQL_CATEGORY_"
                                                                       :card_id      sql-card-id
                                                                       :target       [:dimension [:template-tag "category"]]}]
                                                 :card_id            sql-card-id
                                                 :dashboard_id       dashboard-id}]
            (let [[results] (map :result (execute-dashboard (:id dashboard) (mt/user->id :rasta) (:parameters dashboard)))]
              (is (= [[1  "Rustic Paper Wallet"   "Gizmo"]
                      [10 "Mediocre Wooden Table" "Gizmo"]]
                     (mt/rows results))))))))))

(deftest substitute-parameters-in-virtual-cards
  (testing "Parameters in virtual (text) cards should have parameter values substituted appropriately"
    (mt/with-temp [:model/Dashboard {dashboard-id :id :as dashboard} {:name "Params in Text Card Test"
                                                                      :parameters [{:name    "Category"
                                                                                    :slug    "category"
                                                                                    :id      "TEST_ID"
                                                                                    :type    "category"
                                                                                    :default ["Doohickey" "Gizmo"]}]}
                   :model/DashboardCard _ {:parameter_mappings [{:parameter_id "TEST_ID"
                                                                 :target       [:text-tag "foo"]}]
                                           :dashboard_id       dashboard-id
                                           :visualization_settings {:text "{{foo}}"}}]
      (is (= [{:text "Doohickey and Gizmo" :type :text}]
             (execute-dashboard (:id dashboard) (mt/user->id :rasta) (:parameters dashboard)))))))

(deftest no-native-perms-test
  (testing "A native query on a dashboard executes succesfully even if the subscription creator does not have native
           query permissions (#28947)"
    (mt/with-full-data-perms-for-all-users!
      (mt/with-temp [:model/Dashboard {dashboard-id :id, :as dashboard} {:name "Dashboard"}
                     :model/Card      {card-id :id} {:name          "Products (SQL)"
                                                     :dataset_query (mt/native-query
                                                                     {:query "SELECT * FROM venues LIMIT 1"})}
                     :model/DashboardCard _ {:dashboard_id dashboard-id
                                             :card_id      card-id}]
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
        (is (= [[1 "Red Medicine" 4 10.0646 -165.374 3]]
               (-> (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)
                   first :result :data :rows)))))))

(deftest actions-are-skipped-test
  (testing "Actions should be filtered out"
    (mt/with-temp
      [:model/Dashboard     {dashboard-id :id
                             :as dashboard}   {:name "Dashboard"}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:text "Markdown"}
                                               :row                    1}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:virtual_card {:display "link"}
                                                                        :link         {:url "https://metabase.com"}}
                                               :row                    2}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:virtual_card {:display "action"}}
                                               :row                    3}]
      (is (=? [{:text "Markdown"}
               {:text "### [https://metabase.com](https://metabase.com)"}]
              (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)))))
  (testing "Link cards are returned and info should be newly fetched"
    (mt/with-temp [:model/Dashboard dashboard {:name "Test Dashboard"}]
      (with-link-card-fixture-for-dashboard dashboard [{:keys [collection-owner-id
                                                               collection-id
                                                               database-id
                                                               table-id
                                                               card-id
                                                               model-id
                                                               dashboard-id]}]
        (mt/with-temporary-setting-values [site-url "https://testmb.com"]
          (let [site-url (system/site-url)]
            (testing "should returns all link cards and name are newly fetched"
              (doseq [[model id] [[:model/Card card-id]
                                  [:model/Table table-id]
                                  [:model/Database database-id]
                                  [:model/Dashboard dashboard-id]
                                  [:model/Collection collection-id]
                                  [:model/Card model-id]]]
                (t2/update! model :id id {:name (format "New %s name" (name model))}))
              (is (=? [{:text (format "### [New Collection name](%s/collection/%d)\nLinked collection desc" site-url collection-id)}
                       {:text (format "### [New Database name](%s/browse/%d)\nLinked database desc" site-url database-id)}
                       {:text (format "### [Linked table dname](%s/question?db=%d&table=%d)\nLinked table desc" site-url database-id table-id)}
                       {:text (format "### [New Dashboard name](%s/dashboard/%d)\nLinked Dashboard desc" site-url dashboard-id)}
                       {:text (format "### [New Card name](%s/question/%d)\nLinked card desc" site-url card-id)}
                       {:text (format "### [New Card name](%s/question/%d)\nLinked model desc" site-url model-id)}
                       {:text "### [https://metabase.com](https://metabase.com)"}]
                      (execute-dashboard (:id dashboard) collection-owner-id nil))))
            (testing "it should filter out models that current users does not have permission to read"
              (is (=? [{:text (format "### [New Database name](%s/browse/%d)\nLinked database desc" site-url database-id)}
                       {:text (format "### [Linked table dname](%s/question?db=%d&table=%d)\nLinked table desc" site-url database-id table-id)}
                       {:text "### [https://metabase.com](https://metabase.com)"}]
                      (execute-dashboard (:id dashboard) (mt/user->id :lucky) nil))))))))))

(deftest iframe-cards-are-skipped-test
  (testing "iframe cards should be filtered out"
    (mt/with-temp
      [:model/Dashboard     {dashboard-id :id
                             :as dashboard}   {:name "Dashboard"}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:text "Markdown"}
                                               :row                    1}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:virtual_card {:display "link"}
                                                                        :link         {:url "https://metabase.com"}}
                                               :row                    2}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:virtual_card {:display "iframe"}}
                                               :row                    3}]
      (is (=? [{:text "Markdown"}
               {:text "### [https://metabase.com](https://metabase.com)"}]
              (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)))))
  (testing "Link cards are returned and info should be newly fetched"
    (mt/with-temp [:model/Dashboard dashboard {:name "Test Dashboard"}]
      (with-link-card-fixture-for-dashboard dashboard [{:keys [collection-owner-id
                                                               collection-id
                                                               database-id
                                                               table-id
                                                               card-id
                                                               model-id
                                                               dashboard-id]}]
        (mt/with-temporary-setting-values [site-url "https://testmb.com"]
          (let [site-url (system/site-url)]
            (testing "should returns all link cards and name are newly fetched"
              (doseq [[model id] [[:model/Card card-id]
                                  [:model/Table table-id]
                                  [:model/Database database-id]
                                  [:model/Dashboard dashboard-id]
                                  [:model/Collection collection-id]
                                  [:model/Card model-id]]]
                (t2/update! model :id id {:name (format "New %s name" (name model))}))
              (is (=? [{:text (format "### [New Collection name](%s/collection/%d)\nLinked collection desc" site-url collection-id)}
                       {:text (format "### [New Database name](%s/browse/%d)\nLinked database desc" site-url database-id)}
                       {:text (format "### [Linked table dname](%s/question?db=%d&table=%d)\nLinked table desc" site-url database-id table-id)}
                       {:text (format "### [New Dashboard name](%s/dashboard/%d)\nLinked Dashboard desc" site-url dashboard-id)}
                       {:text (format "### [New Card name](%s/question/%d)\nLinked card desc" site-url card-id)}
                       {:text (format "### [New Card name](%s/question/%d)\nLinked model desc" site-url model-id)}
                       {:text "### [https://metabase.com](https://metabase.com)"}]
                      (execute-dashboard (:id dashboard) collection-owner-id nil))))
            (testing "it should filter out models that current users does not have permission to read"
              (is (=? [{:text (format "### [New Database name](%s/browse/%d)\nLinked database desc" site-url database-id)}
                       {:text (format "### [Linked table dname](%s/question?db=%d&table=%d)\nLinked table desc" site-url database-id table-id)}
                       {:text "### [https://metabase.com](https://metabase.com)"}]
                      (execute-dashboard (:id dashboard) (mt/user->id :lucky) nil))))))))))

(deftest document-link-card-test
  (mt/with-temp [:model/Collection    {coll-id :id}      {}
                 :model/Document      {doc-id :id}       {:name          "Linked document"
                                                          :document      {:type "doc" :content []}
                                                          :content_type  "application/json+vnd.prose-mirror"
                                                          :collection_id coll-id}
                 :model/Dashboard     {dashboard-id :id} {}
                 :model/DashboardCard _                  {:dashboard_id           dashboard-id
                                                          :visualization_settings {:virtual_card {:display "link"}
                                                                                   :link         {:entity {:id    doc-id
                                                                                                           :model "document"}}}}]
    (mt/with-temporary-setting-values [site-url "https://testmb.com"]
      (is (=? [{:text (format "### [Linked document](https://testmb.com/document/%d)" doc-id)}]
              (execute-dashboard dashboard-id (mt/user->id :crowberto) nil))))))

(deftest execute-dashboard-with-tabs-test
  (mt/with-temp
    [:model/Dashboard           {dashboard-id :id
                                 :as dashboard}   {:name "Dashboard"}
     :model/DashboardTab {tab-id-2 :id}    {:name         "The second tab"
                                            :position     1
                                            :dashboard_id dashboard-id}
     :model/DashboardTab {tab-id-1 :id}    {:name         "The first tab"
                                            :position     0
                                            :dashboard_id dashboard-id}
     :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       tab-id-1
                                                   :row                    2
                                                   :visualization_settings {:text "Card 2 tab-1"}}
     :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       tab-id-1
                                                   :row                    1
                                                   :visualization_settings {:text "Card 1 tab-1"}}
     :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       tab-id-2
                                                   :row                    2
                                                   :visualization_settings {:text "Card 2 tab-2"}}
     :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       tab-id-2
                                                   :row                    1
                                                   :visualization_settings {:text "Card 1 tab-2"}}]
    (testing "tabs are correctly rendered"
      (is (= [{:text "The first tab", :type :tab-title}
              {:text "Card 1 tab-1", :type :text}
              {:text "Card 2 tab-1", :type :text}
              {:text "The second tab", :type :tab-title}
              {:text "Card 1 tab-2", :type :text}
              {:text "Card 2 tab-2", :type :text}]
             (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil))))))

(deftest execute-dashboard-with-empty-tabs-test
  (testing "Dashboard with one tab."
    (mt/with-temp
      [:model/Dashboard           {dashboard-id :id
                                   :as          dashboard}   {:name "Dashboard"}
       :model/DashboardTab {}                {:name         "The second tab"
                                              :position     1
                                              :dashboard_id dashboard-id}
       :model/DashboardTab {tab-id-1 :id}    {:name         "The first tab"
                                              :position     0
                                              :dashboard_id dashboard-id}
       :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                     :dashboard_tab_id       tab-id-1
                                                     :row                    2
                                                     :visualization_settings {:text "Card 2 tab-1"}}
       :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                     :dashboard_tab_id       tab-id-1
                                                     :row                    1
                                                     :visualization_settings {:text "Card 1 tab-1"}}]
      (testing "Tab title is omitted (#45123)"
        (is (= [{:text "Card 1 tab-1", :type :text}
                {:text "Card 2 tab-1", :type :text}]
               (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil))))))
  (testing "Dashboard with multiple tabs"
    (mt/with-temp
      [:model/Dashboard           {dashboard-id :id
                                   :as          dashboard}   {:name "Dashboard"}
       :model/DashboardTab {}                {:name         "The second tab"
                                              :position     1
                                              :dashboard_id dashboard-id}
       :model/DashboardTab {tab-id-1 :id}    {:name         "The first tab"
                                              :position     0
                                              :dashboard_id dashboard-id}
       :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                     :dashboard_tab_id       tab-id-1
                                                     :row                    2
                                                     :visualization_settings {:text "Card 2 tab-1"}}
       :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                     :dashboard_tab_id       tab-id-1
                                                     :row                    1
                                                     :visualization_settings {:text "Card 1 tab-1"}}]
      (testing "Tab title is omitted when only 1 tab contains cards."
        (is (= [{:text "Card 1 tab-1", :type :text}
                {:text "Card 2 tab-1", :type :text}]
               (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)))))))
