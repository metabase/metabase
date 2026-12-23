(ns metabase.revisions.events-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.dashboards.write :as dashboards.write]
   [metabase.events.test-util :as events.tu]
   [metabase.global-system.mutable-component :as mc]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card :as card]
   [metabase.revisions.db :as revisions.db]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.test-util :as search.tu]
   [metabase.segments.models.segment :as segment]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- revisions-of [model model-id]
  (t2/select :model/Revision :model model :model_id model-id {:order-by [[:id :asc]]}))

(deftest card-revisions-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (let [{card-id :id} (first (card/create-cards! [{:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}}]))]
        (testing "the insert records a creation"
          (is (=? [{:is_creation true :user_id (mt/user->id :crowberto)}] (revisions-of "Card" card-id))))
        (testing "an update records a revision"
          (card/update-cards! [{:id card-id :name "renamed"}])
          (is (=? [{:is_creation true} {:is_creation false :object {:name "renamed"}}] (revisions-of "Card" card-id))))
        (testing "an update of what revisions leave out records none"
          (card/update-cards! [{:id card-id :collection_position 3}])
          (is (= 2 (count (revisions-of "Card" card-id)))))))))

(deftest revisions-of-event-larger-than-one-batch-test
  (testing "the revisions of every row of an event are recorded when the event holds more rows than one batch"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-model-cleanup [:model/Card]
        (mt/with-partition-size 2
          (let [rows (mapv (fn [_] {:creator_id (mt/user->id :rasta) :database_id (mt/id)
                                    :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))
                                    :display :table :name (mt/random-name) :visualization_settings {}})
                           (range 5))
                inserts (atom [])
                ids     (mt/with-dynamic-fn-redefs [revisions.db/insert-revisions! (let [f (mt/original-fn #'revisions.db/insert-revisions!)]
                                                                                     (fn [rows] (swap! inserts conj (count rows)) (f rows)))]
                          (mapv :id (card/create-cards! rows)))]
            (is (= [2 2 1] @inserts) "the revisions are written in batches of the partition size")
            (is (= (repeat 5 1) (mapv #(count (revisions-of "Card" %)) ids)))))))))

(deftest no-user-records-nothing-test
  (mt/with-temp [:model/Card {card-id :id} {}]
    (card/update-cards! [{:id card-id :name "renamed"}])
    (is (empty? (revisions-of "Card" card-id)))))

(deftest dashboard-writes-are-one-revision-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                   :model/Card      {card-id :id}      {}]
      (let [before (count (revisions-of "Dashboard" dashboard-id))]
        (dashboard/update-dashboard! dashboard-id
                                     {:dashcards (for [i (range 2)]
                                                   {:id -1 :card_id card-id :row i :col 0 :size_x 4 :size_y 4})}
                                     {:context {:revision-message "add two"}})
        (testing "the writes of the dashcards of a Dashboard record one Revision"
          (is (= (inc before) (count (revisions-of "Dashboard" dashboard-id)))))
        (is (=? {:message "add two" :object {:cards [{} {}]}}
                (last (revisions-of "Dashboard" dashboard-id))))))))

(deftest segment-update-message-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Segment {segment-id :id} {}]
      (segment/update-segments! [{:id segment-id :name "renamed"}] {:context {:revision-message "why"}})
      (is (=? {:message "why"} (last (revisions-of "Segment" segment-id)))))))

(defn- last-object [model model-id]
  (:object (last (revisions-of model model-id))))

(deftest card-revision-object-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (let [{card-id :id} (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:name "Card"})]))
            object        (last-object "Card" card-id)]
        (testing "the stored object is the serialized card"
          (is (=? {:name "Card" :archived false :type :question :database_id (mt/id)} object)))
        (testing "it holds nothing of the public link"
          (is (empty? (set/intersection #{:public_uuid :made_public_by_id :enable_embedding :embedding_params}
                                        (set (keys object))))))))))

(deftest card-query-update-revision-has-derived-columns-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Card {card-id :id} {:name "Card"}]
      (let [mp (mt/metadata-provider)]
        (card/update-cards! [{:id card-id :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :users)))}]))
      (testing "the revision of a change of the query holds the columns the model derives from it"
        (is (=? {:table_id (mt/id :users) :database_id (mt/id) :query_type :query}
                (last-object "Card" card-id)))))))

(deftest dashboard-revision-object-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Dashboard]
      (let [{dashboard-id :id} (first (dashboard/create-dashboards! [{:name "Dashboard" :creator_id (mt/user->id :crowberto)}]))
            object             (last-object "Dashboard" dashboard-id)]
        (is (=? {:name "Dashboard" :archived false :tabs [] :cards []} object))
        (is (empty? (set/intersection #{:public_uuid :made_public_by_id :enable_embedding}
                                      (set (keys object)))))))))

(deftest dashboard-part-writes-record-one-revision-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                   :model/Card      {card-id :id}      {}
                   :model/Card      {series-id :id}    {}]
      (let [revisions #(count (revisions-of "Dashboard" dashboard-id))
            tab       #(select-keys (t2/select-one :model/DashboardTab :dashboard_id dashboard-id) [:id :name :position])
            dashcards #(mapv (fn [dashcard] (assoc (select-keys dashcard [:id :card_id :row :col :size_x :size_y])
                                                   :series (mapv :card_id (t2/select :model/DashboardCardSeries
                                                                                     :dashboardcard_id (:id dashcard)))))
                             (t2/select :model/DashboardCard :dashboard_id dashboard-id))
            records!  (fn [what parts]
                        (let [before (revisions)]
                          (dashboard/update-dashboard! dashboard-id parts)
                          (testing what
                            (is (= (inc before) (revisions))))))]
        (records! "adding a tab" {:tabs [{:id -1 :name "First" :position 0}]})
        (is (=? {:tabs [{:name "First"}]} (last-object "Dashboard" dashboard-id)))
        (records! "renaming a tab" {:tabs [(assoc (tab) :name "Renamed")]})
        (is (=? {:tabs [{:name "Renamed"}]} (last-object "Dashboard" dashboard-id)))
        (records! "adding a dashcard" {:dashcards [{:id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]})
        (records! "repositioning a dashcard" {:dashcards (mapv #(assoc % :size_x 3) (dashcards))})
        (is (=? {:cards [{:size_x 3}]} (last-object "Dashboard" dashboard-id)))
        (records! "adding a series to a dashcard" {:dashcards (mapv #(assoc % :series [series-id]) (dashcards))})
        (is (=? {:cards [{:series [series-id]}]} (last-object "Dashboard" dashboard-id)))
        (records! "removing the series" {:dashcards (mapv #(assoc % :series []) (dashcards))})
        (is (=? {:cards [{:series []}]} (last-object "Dashboard" dashboard-id)))
        (records! "removing a dashcard" {:dashcards []})
        (is (=? {:cards []} (last-object "Dashboard" dashboard-id)))
        (records! "removing a tab" {:tabs []})
        (is (=? {:tabs []} (last-object "Dashboard" dashboard-id)))
        (testing "a write that changes nothing records none"
          (let [before (revisions)]
            (dashboard/update-dashboard! dashboard-id {:tabs [] :dashcards []})
            (is (= before (revisions)))))))))

(defn- with-expired-search-tracking [thunk]
  (let [indexes    (search.index/indexes-handle)
        now        (mt/original-fn #'search.index/now)
        advance-ns (inc @#'search.index/sync-tracking-period)]
    (mc/with-bindings {indexes @indexes}
      (mt/with-dynamic-fn-redefs [search.index/now #(+ (now) advance-ns)]
        (thunk)))))

(defn- revision-statement-count!
  "The statements that the revisions consumer runs for the update of the description of each of `n` new Dashboards,
  which records a Revision of each Dashboard."
  [n]
  (let [dashboard-ids (atom nil)]
    (events.tu/consumer-statement-count! :model/Dashboard
                                         (repeatedly n #(mt/with-temp-defaults :model/Dashboard))
                                         (fn [ids]
                                           (reset! dashboard-ids ids)
                                           (dashboard/update-dashboards! (mapv (fn [id] {:id id :description "Changed"}) ids)))
                                         #(mt/with-current-user (mt/user->id :crowberto)
                                            (u/prog1 (%)
                                              (is (= (zipmap @dashboard-ids (repeat 1))
                                                     (frequencies (t2/select-fn-vec :model_id :model/Revision
                                                                                    :model "Dashboard"
                                                                                    :model_id [:in @dashboard-ids]))))))
                                         (fn [measure]
                                           (mt/with-current-user nil
                                             ;; Make a refresh due on one side to verify it stays out of the statement count.
                                             (if (= n 2)
                                               (with-expired-search-tracking measure)
                                               (measure)))))))

(deftest batch-of-part-writes-records-with-fixed-statements-test
  (testing "the update of 2 or 6 Dashboards records a Revision each with the same number of statements"
    (mt/initialize-if-needed! :db)
    (mt/with-premium-features #{}
      ;; Keep indexing active without refreshing shared index metadata during the count.
      (search.tu/with-temp-index-table-if-supported
        (revision-statement-count! 1)
        (is (= (revision-statement-count! 2) (revision-statement-count! 6)))))))

(deftest dashboard-save-is-one-revision-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Before"}
                   :model/Card      {card-id :id}      {}
                   :model/Card      {series-id :id}    {}]
      (let [before (count (revisions-of "Dashboard" dashboard-id))
            save   (fn [updates]
                     (dashboards.write/update-dashboard! dashboard-id updates)
                     (count (revisions-of "Dashboard" dashboard-id)))]
        (testing "a save that changes the Dashboard, its tabs, its dashcards and their series is one Revision"
          (is (= (inc before)
                 (save {:name      "After"
                        :tabs      [{:id -1 :name "Tab"}]
                        :dashcards [{:id -1 :card_id card-id :dashboard_tab_id -1 :row 0 :col 0 :size_x 4 :size_y 4
                                     :series [{:id series-id}]}]})))
          (is (=? {:name "After" :tabs [{:name "Tab"}] :cards [{:card_id card-id :series [series-id]}]}
                  (last-object "Dashboard" dashboard-id))))
        (testing "a save that changes only dashcards is one Revision"
          (let [dashcard-id (t2/select-one-pk :model/DashboardCard :dashboard_id dashboard-id)
                tab-id      (t2/select-one-pk :model/DashboardTab :dashboard_id dashboard-id)]
            (is (= (+ before 2)
                   (save {:tabs      [{:id tab-id :name "Tab"}]
                          :dashcards [{:id dashcard-id :card_id card-id :dashboard_tab_id tab-id :row 1 :col 0
                                       :size_x 4 :size_y 4 :series []}]})))))))))
