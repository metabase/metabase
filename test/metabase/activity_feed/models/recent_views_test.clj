(ns ^:synchronized metabase.activity-feed.models.recent-views-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.activity-feed.db :as activity-feed.db]
   [metabase.activity-feed.models.recent-views :as recent-views]
   [metabase.collections.models.collection :as collection]
   [metabase.events.test-util :as events.tu]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.warehouse-schema.models.table :as table]
   [toucan2.core :as t2]))

(defn- clear-test-user-recent-views
  []
  (log/infof "Clearing %s's recent views" (pr-str :rasta))
  (t2/delete! :model/RecentViews :user_id (mt/user->id :rasta)))

(use-fixtures
  :each (fn [f]
          (clear-test-user-recent-views)
          (mt/with-temporary-setting-values [synchronous-batch-updates true]
            (f))))

(defn fixup [list-item]
  (-> list-item
      (dissoc :entity_id)
      (update :parent_collection #(into {} %))
      (update :timestamp type)))

(defn recent-views
  ([user-id] (recent-views user-id [:views]))
  ([user-id context] (recent-views user-id context {}))
  ([user-id context options] (:recents (recent-views/get-recents user-id context options))))

(deftest metric-views-are-pruned-to-the-bucket-cap-test
  (testing "metric recents are pruned past the per-model cap without affecting other card buckets (#79571)"
    (binding [recent-views/*recent-views-stored-per-user-per-model* 2]
      (mt/with-model-cleanup [:model/RecentViews]
        (mt/with-temp
          [:model/Database {db-id :id} {}
           :model/Card {question-id :id} {:type "question" :name "q" :database_id db-id}
           :model/Card {metric-1-id :id} {:type "metric" :name "m1" :database_id db-id}
           :model/Card {metric-2-id :id} {:type "metric" :name "m2" :database_id db-id}
           :model/Card {metric-3-id :id} {:type "metric" :name "m3" :database_id db-id}]
          (doseq [id [question-id metric-1-id metric-2-id metric-3-id]]
            (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card id :view))
          (let [by-model (mt/with-test-user :rasta
                           (group-by :model (recent-views (mt/user->id :rasta))))]
            (is (= #{metric-2-id metric-3-id}
                   (into #{} (map :id) (:metric by-model))))
            (is (= [question-id]
                   (map :id (:card by-model))))))))))

(deftest simple-get-list-card-test
  (mt/with-model-cleanup [:model/Collection]
    (let [[{coll-id :id}] (collection/create-collections! [{:name "my coll"}])]
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Card {card-id :id} {:type "question" :name "name" :display "display" :collection_id coll-id :database_id db-id}]
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
        (is (= [{:description nil,
                 :dashboard nil
                 :can_write true,
                 :name "name",
                 :parent_collection {:id coll-id, :name "my coll", :authority_level nil}
                 :moderated_status nil,
                 :id card-id,
                 :display "display",
                 :timestamp String
                 :model :card
                 :database_id db-id
                 :dataset_query {}
                 :visualization_settings {}}]
               (mt/with-test-user :rasta
                 (mapv fixup
                       (recent-views (mt/user->id :rasta))))))))))

(deftest simple-get-list-dataset-test
  (mt/with-model-cleanup [:model/Collection]
    (let [[{coll-id :id}] (collection/create-collections! [{:name "my coll"}])]
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Card {card-id         :id} {:type "model" :name "name" :display "display" :collection_id coll-id :database_id db-id}]
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
        (is (= [{:can_write         true
                 :curated           false
                 :database_id       db-id
                 :description       nil
                 :id                card-id
                 :model             :dataset
                 :moderated_status  nil
                 :name              "name"
                 :parent_collection {:id coll-id, :name "my coll", :authority_level nil}
                 :timestamp         String}]
               (mt/with-test-user :rasta
                 (mapv fixup
                       (recent-views (mt/user->id :rasta))))))))))

(deftest simple-get-list-metric-test
  (mt/with-model-cleanup [:model/Collection]
    (let [[{coll-id :id}] (collection/create-collections! [{:name "my coll"}])]
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Card {card-id         :id} {:type "metric" :name "name" :display "display" :collection_id coll-id :database_id db-id}]
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
        (is (= [{:description nil,
                 :can_write true,
                 :name "name",
                 :parent_collection {:id coll-id, :name "my coll", :authority_level nil},
                 :moderated_status nil,
                 :id card-id,
                 :display "display",
                 :timestamp java.lang.String,
                 :model :metric}]
               (mt/with-test-user :rasta
                 (mapv fixup
                       (recent-views (mt/user->id :rasta))))))))))

(deftest simple-get-list-dashboard-test
  (mt/with-model-cleanup [:model/Collection]
    (let [[{coll-id :id}] (collection/create-collections! [{:name "my coll"}])]
      (mt/with-temp [:model/Dashboard {dash-id         :id} {:name "name" :collection_id coll-id}]
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id :view)
        (is (= [{:description nil,
                 :can_write true,
                 :name "name",
                 :parent_collection {:id coll-id, :name "my coll", :authority_level nil}
                 :id dash-id,
                 :moderated_status nil
                 :timestamp String
                 :model :dashboard}]
               (mt/with-test-user :rasta
                 (mapv fixup
                       (recent-views (mt/user->id :rasta))))))))))

(defn- ->location
  "Helper to turn some strings into a collection location path:"
  [& parents]
  (str/join "/" (concat [""] parents [""])))

(deftest simple-get-list-collection-test
  (mt/with-model-cleanup [:model/Collection]
    (let [[{coll-id :id}] (collection/create-collections! [{:name "parent coll"}])
          [{my-coll-id :id}] (collection/create-collections! [{:name "name" :location (->location coll-id)}])]
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Collection my-coll-id :view)
      (is (= [{:description nil
               :can_write true
               :name "name"
               :effective_location (->location coll-id)
               :parent_collection {:id coll-id, :name "parent coll", :authority_level nil}
               :id my-coll-id
               :timestamp String
               :authority_level nil
               :collection_type nil
               :model :collection}]
             (mt/with-test-user :rasta
               (mapv fixup
                     (recent-views (mt/user->id :rasta)))))))))

(deftest nested-collections-get-list-collection-test
  (mt/with-model-cleanup [:model/Collection]
    (let [[{coll-id-a :id}] (collection/create-collections! [{:name "great grandparent coll"}])
          [{coll-id-b :id}] (collection/create-collections! [{:name "grandparent coll" :location (->location coll-id-a)}])
          [{coll-id-c :id}] (collection/create-collections! [{:name "parent coll" :location (->location coll-id-a coll-id-b) :authority_level :official}])
          [{coll-id-d :id}] (collection/create-collections! [{:name "record scratch, yep that's me coll" :location (->location coll-id-a coll-id-b coll-id-c)}])]
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Collection coll-id-d :view)
      (is (= [{:id coll-id-d
               :description nil
               :can_write true
               :name "record scratch, yep that's me coll"
               :effective_location (->location coll-id-a coll-id-b coll-id-c)
               :parent_collection {:id coll-id-c, :name "parent coll", :authority_level :official}
               :timestamp String
               :authority_level nil
               :collection_type nil
               :model :collection}]
             (mt/with-test-user :rasta
               (mapv fixup
                     (recent-views (mt/user->id :rasta)))))))))

(deftest simple-get-list-table-test
  (mt/with-temp [:model/Database {db-id :id} {:name "test-data"}]
    (mt/with-model-cleanup [:model/Table]
      (let [[{table-id :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:name "name" :db_id db-id})])]
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Table table-id :view)
        (doseq [[read? write? expected] [[false true []]
                                         [false false []]
                                         [true false [{:description nil,
                                                       :can_write false,
                                                       :name "name",
                                                       :parent_collection {},
                                                       :id table-id,
                                                       :database {:id db-id, :name "test-data", :initial_sync_status "incomplete"},
                                                       :timestamp String,
                                                       :display_name "Name",
                                                       :table_schema nil
                                                       :model :table}]]
                                         [true true [{:description nil,
                                                      :can_write true,
                                                      :name "name",
                                                      :parent_collection {},
                                                      :id table-id,
                                                      :database {:id db-id, :name "test-data", :initial_sync_status "incomplete"},
                                                      :timestamp String,
                                                      :table_schema nil
                                                      :display_name "Name",
                                                      :model :table}]]]]
          (mt/with-dynamic-fn-redefs [mi/can-read? (constantly read?)
                                      mi/can-write? (constantly write?)]
            (is (= expected
                   (mapv fixup
                         (mt/with-test-user :rasta
                           (recent-views (mt/user->id :rasta)))))))))))
  (testing "non admins can see tables in recents (#47420)"
    (mt/dataset test-data
      (let [products-id (mt/id :products)]
        (assert (-> (mt/fetch-user :rasta) :is_superuser not) "User is a super user")
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Table products-id :view)
        (let [views (mt/with-test-user :rasta
                      (recent-views (mt/user->id :rasta)))]
          (is (contains? (into #{} (map (juxt :id :display_name :model)) views)
                         [products-id "Products" :table])))))))

(deftest update-users-recent-views!-duplicates-test
  (testing "`update-users-recent-views!` prunes duplicates of a certain model.`"
    (mt/with-temp [:model/Card {card-id :id} {:type "question"}]
      ;; twenty five views
      (dotimes [_ 25] (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view))
      (is (= 0 (count (filter (comp #{:dataset} :model) (mt/with-test-user :rasta
                                                          (recent-views (mt/user->id :rasta)))))))
      (is (= 1 (count (filter (comp #{:card} :model)    (mt/with-test-user :rasta
                                                          (recent-views (mt/user->id :rasta))))))))))

(deftest recent-views-content-test
  (binding [recent-views/*recent-views-stored-per-user-per-model* 2]
    (testing "`update-users-recent-views!` prunes duplicates of all models.`"
      (mt/with-full-data-perms-for-all-users!
        (mt/with-model-cleanup [:model/Collection]
          (let [[{parent-coll-id :id}] (collection/create-collections! [{:name "parent"}])
                [{collection-id :id}] (collection/create-collections! [{:name "my collection" :description "this is my collection" :location (->location parent-coll-id)}])]
            (mt/with-temp [:model/Database {db-id :id} {:name "My DB"}
                           :model/Card {card-id :id} {:type "question" :name "my card" :description "this is my card" :collection_id parent-coll-id :database_id db-id}
                           :model/Card {model-id :id} {:type "model" :name "my model" :description "this is my model" :collection_id parent-coll-id :database_id db-id}
                           :model/Card {metric-id :id} {:type "metric" :name "my metric" :display "Metric" :collection_id parent-coll-id :database_id db-id}
                           :model/Dashboard {dashboard-id :id} {:name "my dash" :description "this is my dash" :collection_id parent-coll-id}
                           :model/Table {table-id :id} {:name "tablet" :display_name "I am the table" :db_id db-id, :is_upload true}]
              (doseq [[model model-id] [[:model/Card card-id]
                                        [:model/Card model-id]
                                        [:model/Card metric-id]
                                        [:model/Dashboard dashboard-id]
                                        [:model/Collection collection-id]
                                        [:model/Table table-id]]]
                (recent-views/update-users-recent-views! (mt/user->id :rasta) model model-id :view))
              (is (= [{:id "ID",
                       :name "tablet",
                       :description nil,
                       :model :table,
                       :table_schema nil
                       :display_name "I am the table",
                       :can_write true,
                       :database {:id db-id, :name "My DB", :initial_sync_status "incomplete"}}
                      {:id "ID",
                       :name "my collection",
                       :description "this is my collection",
                       :effective_location (->location parent-coll-id)
                       :model :collection,
                       :can_write true,
                       :authority_level nil,
                       :collection_type nil,
                       :parent_collection {:id "ID", :name "parent", :authority_level nil}}
                      {:id "ID",
                       :name "my dash",
                       :description "this is my dash",
                       :model :dashboard,
                       :moderated_status nil
                       :can_write true,
                       :parent_collection {:id "ID", :name "parent", :authority_level nil}}
                      {:description nil,
                       :can_write true,
                       :name "my metric",
                       :parent_collection {:id "ID", :name "parent", :authority_level nil},
                       :moderated_status nil,
                       :id "ID",
                       :display "Metric",
                       :model :metric}
                      {:id "ID",
                       :name "my model",
                       :description "this is my model",
                       :model :dataset,
                       :curated false
                       :can_write true,
                       :moderated_status nil,
                       :parent_collection {:id "ID", :name "parent", :authority_level nil}
                       :database_id db-id}
                      {:description "this is my card",
                       :dashboard nil
                       :can_write true,
                       :name "my card",
                       :parent_collection {:id "ID", :name "parent", :authority_level nil},
                       :moderated_status nil,
                       :id "ID",
                       :display "table",
                       :model :card
                       :database_id db-id
                       :dataset_query {}
                       :visualization_settings {}}]
                     (mt/with-test-user :rasta
                       (mt/with-dynamic-fn-redefs [mi/can-read? (constantly true)
                                                   mi/can-write? (fn ([id] (not= id table-id))
                                                                   ([_ _] true))]
                         (->> (recent-views (mt/user->id :rasta))
                              (mapv (fn [rv] (cond-> rv
                                               true                                       (assoc :id "ID")
                                               true                                       (dissoc :timestamp)
                                               true                                       (dissoc :entity_id)
                                               (-> rv :database :id)                      (assoc-in [:database :id] db-id)
                                               (some-> rv :parent_collection)             (update :parent_collection #(into {} %))
                                               (some-> rv :parent_collection :id number?) (assoc-in [:parent_collection :id] "ID")))))))))
              "After inserting 2 views of each model, we should have 2 views PER each model.")))))))

(deftest most-recent-dashboard-view-test
  (testing "The most recent dashboard view is never pruned"
    (binding [recent-views/*recent-views-stored-per-user-per-model* 1]
      (mt/with-temp
        [:model/Dashboard  {dashboard-id    :id} {}

         :model/Card       {card-id         :id} {:type "question"}
         :model/Card       {card-id-2       :id} {:type "question"}
         :model/Card       {card-id-3       :id} {:type "question"}
         :model/Card       {model-id        :id} {:type "model"}
         :model/Card       {model-id-2      :id} {:type "model"}
         :model/Card       {model-id-3      :id} {:type "model"}
         :model/Collection {collection-id   :id} {}
         :model/Collection {collection-id-2 :id} {}
         :model/Collection {collection-id-3 :id} {}
         :model/Database   {db-id           :id} {} ;; just needed for these temp tables
         :model/Table      {table-id        :id} {:db_id db-id, :is_upload true}
         :model/Table      {table-id-2      :id} {:db_id db-id, :is_upload true}
         :model/Table      {table-id-3      :id} {:db_id db-id, :is_upload true}]
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dashboard-id :view)
        (doseq [[model model-ids] [[:model/Card       [card-id card-id-2 card-id-3]]
                                   [:model/Card       [model-id model-id-2 model-id-3]]
                                   [:model/Collection [collection-id collection-id-2 collection-id-3]]
                                   [:model/Table      [table-id table-id-2 table-id-3]]]]
          (doseq [model-id model-ids]
            (recent-views/update-users-recent-views! (mt/user->id :rasta) model model-id :view)
            (is (= [dashboard-id]
                   (keep #(when ((comp #{:dashboard} :model) %) (:id %))
                         (mt/with-test-user :rasta
                           (recent-views (mt/user->id :rasta))))))))))))

(deftest user-recent-views-dedupe-test
  (testing "The `user-recent-views` table should dedupe views of the same model"
    (mt/with-temp [:model/Card      {model-id     :id} {:type "model"}
                   :model/Card      {model-id-2   :id} {:type "model"}
                   :model/Dashboard {dashboard-id :id} {}]
      ;; insert 6
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card model-id :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card model-id :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card model-id-2 :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card model-id-2 :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dashboard-id :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dashboard-id :view)
      ;; can't read? can't see:
      (is (= 0 (count (recent-views (mt/user->id :rasta)))))
      (is (= 3 (count
                (mt/with-test-user :rasta
                  (recent-views (mt/user->id :rasta)))))))))

(deftest most-recently-viewed-dashboard-id-test
  (testing "`most-recently-viewed-dashboard-id` returns the ID of the most recently viewed dashboard in the last 24 hours"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Dashboard {dash-id-2 :id} {}
                   :model/Dashboard {dash-id-3 :id} {}]
      (is (nil? (recent-views/most-recently-viewed-dashboard-id (mt/user->id :rasta))))
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id :view)
      (is (= dash-id (recent-views/most-recently-viewed-dashboard-id (mt/user->id :rasta))))
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id-2 :view)
      (is (= dash-id-2 (recent-views/most-recently-viewed-dashboard-id (mt/user->id :rasta))))
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id-3 :view)
      (is (= dash-id-3 (recent-views/most-recently-viewed-dashboard-id (mt/user->id :rasta))))
      (testing "archived dashboards are not returned (#45223)"
        (t2/update! :model/Dashboard :id dash-id-3 {:archived true})
        (is (= dash-id (recent-views/most-recently-viewed-dashboard-id (mt/user->id :rasta))))))))

(defn- rasta-view-rows
  "The recent views of rasta in the view context, as the pruning reads them."
  []
  (activity-feed.db/recent-views-for-users-contexts [(mt/user->id :rasta)] ["view"]))

(deftest id-pruning-test
  (mt/with-temp [:model/Database a-db     {}
                 :model/Table a-table     {:db_id (:id a-db)}
                 :model/Collection a-coll {}
                 :model/Card a-card       {:type "question" :table_id (mt/id :reviews)}
                 :model/Card a-model      {:type "model"    :table_id (mt/id :reviews)}
                 :model/Dashboard a-dash  {}

                 :model/RecentViews rv15  {:id 1336998, :user_id (mt/user->id :rasta), :model "card",       :model_id (:id a-model), :timestamp #t "1971-01-01T08:00+08:00"}
                 :model/RecentViews rv14  {:id 1336999, :user_id (mt/user->id :rasta), :model "card",       :model_id (:id a-model), :timestamp #t "1971-01-01T08:01+08:00"}
                 :model/RecentViews _rv13 {:id 1337000, :user_id (mt/user->id :rasta), :model "card",       :model_id (:id a-model), :timestamp #t "1971-01-01T08:02+08:00"}
                 :model/RecentViews rv12  {:id 1337001, :user_id (mt/user->id :rasta), :model "dashboard",  :model_id (:id a-dash),  :timestamp #t "1971-01-01T08:03+08:00"}
                 :model/RecentViews rv11  {:id 1337002, :user_id (mt/user->id :rasta), :model "dashboard",  :model_id (:id a-dash),  :timestamp #t "1972-11-31T18:02:00.001-06:00"}
                 :model/RecentViews _rv10 {:id 1337003, :user_id (mt/user->id :rasta), :model "dashboard",  :model_id (:id a-dash),  :timestamp #t "1973-01-01T01:01:00.003+01:00"}
                 :model/RecentViews rv9   {:id 1337004, :user_id (mt/user->id :rasta), :model "collection", :model_id (:id a-coll),  :timestamp #t "1974-01-01T06:22:59.999+06:30"}
                 :model/RecentViews _rv8  {:id 1337005, :user_id (mt/user->id :rasta), :model "collection", :model_id (:id a-coll),  :timestamp #t "1975-01-01T06:22:59.999+06:30"}
                 :model/RecentViews rv7   {:id 1337006, :user_id (mt/user->id :rasta), :model "table",      :model_id (:id a-table), :timestamp #t "1976-01-01T06:29:59.999+06:30"}
                 :model/RecentViews rv6   {:id 1337007, :user_id (mt/user->id :rasta), :model "table",      :model_id (:id a-table), :timestamp #t "1977-01-01T09:00+09:00"}
                 :model/RecentViews rv5   {:id 1337008, :user_id (mt/user->id :rasta), :model "table",      :model_id (:id a-table), :timestamp #t "1978-01-01T01:00:00.001+01:00"}
                 :model/RecentViews rv4   {:id 1337009, :user_id (mt/user->id :rasta), :model "table",      :model_id (:id a-table), :timestamp #t "1979-01-01T04:59:59.998+05:00"}
                 :model/RecentViews rv3   {:id 1337010, :user_id (mt/user->id :rasta), :model "table",      :model_id (:id a-table), :timestamp #t "1980-01-01T00:00Z"}
                 :model/RecentViews _rv2  {:id 1337011, :user_id (mt/user->id :rasta), :model "table",      :model_id (:id a-table), :timestamp #t "1981-01-01T05:59:59.999+06:00"}
                 :model/RecentViews rv1   {:id 1337012, :user_id (mt/user->id :rasta), :model "card",       :model_id (:id a-card),  :timestamp #t "1982-01-01T00:00Z"}
                 :model/RecentViews _rv0  {:id 1337013, :user_id (mt/user->id :rasta), :model "card",       :model_id (:id a-card),  :timestamp #t "1983-10-01T00:00Z"}]
    (let [query-result (mt/with-test-user :rasta (recent-views (mt/user->id :rasta)))]
      (is (apply t/after? (map (comp t/zoned-date-time :timestamp) query-result))
          "recent-views/get-list should be in chronological order, newest first:"))
    (let [ids-to-prune (#'recent-views/duplicate-model-ids (rasta-view-rows))]
      (is (= #{(:id rv1)                                         ;; dupe cards
               (:id rv3) (:id rv4) (:id rv5) (:id rv6) (:id rv7) ;; dupe tables
               (:id rv9)                                         ;; dupe collections
               (:id rv11) (:id rv12)                             ;; dupe dashboards
               (:id rv14) (:id rv15)}                            ;; dupe models
             ids-to-prune)))))

(deftest test-recent-views-garbage-collection
  (mt/with-temp [:model/Card a-card {:type "question" :table_id (mt/id :reviews)}
                 :model/Card b-card {:type "question" :table_id (mt/id :reviews)}
                 :model/Card c-card {:type "question" :table_id (mt/id :reviews)}
                 :model/Card d-card {:type "question" :table_id (mt/id :reviews)}
                 :model/Card e-card {:type "question" :table_id (mt/id :reviews)}
                 :model/Card f-card {:type "question" :table_id (mt/id :reviews)}
                 :model/RecentViews _ {:id 1337000 :user_id (mt/user->id :rasta), :model "card", :model_id (:id a-card), :context "view", :timestamp #t "2000-10-01T00:00Z"}
                 :model/RecentViews _ {:id 1337001 :user_id (mt/user->id :rasta), :model "card", :model_id (:id b-card), :context "view", :timestamp #t "2001-10-01T00:00Z"}
                 :model/RecentViews _ {:id 1337002 :user_id (mt/user->id :rasta), :model "card", :model_id (:id c-card), :context "view", :timestamp #t "2002-10-01T00:00Z"}
                 :model/RecentViews _ {:id 1337003 :user_id (mt/user->id :rasta), :model "card", :model_id (:id d-card), :context "view", :timestamp #t "2003-10-01T00:00Z"}
                 :model/RecentViews _ {:id 1337004 :user_id (mt/user->id :rasta), :model "card", :model_id (:id e-card), :context "view", :timestamp #t "2004-10-01T00:00Z"}
                 :model/RecentViews _ {:id 1337005 :user_id (mt/user->id :rasta), :model "card", :model_id (:id f-card), :context "view", :timestamp #t "2005-10-01T00:00Z"}]
    (doseq [{:keys [ids-to-prune bucket-size]} [{:ids-to-prune [0 1 2 3 4 5] :bucket-size 0} ;; delete them all!
                                                {:ids-to-prune [0 1 2 3 4]   :bucket-size 1}
                                                {:ids-to-prune [0 1 2 3]     :bucket-size 2}
                                                {:ids-to-prune [0 1 2]       :bucket-size 3}
                                                {:ids-to-prune [0 1]         :bucket-size 4}
                                                {:ids-to-prune [0]           :bucket-size 5}
                                                {:ids-to-prune []            :bucket-size 6}
                                                {:ids-to-prune []            :bucket-size 7}]]
      (binding [recent-views/*recent-views-stored-per-user-per-model* bucket-size]
        (testing (str "Bucket size: " bucket-size)
          (is (= ids-to-prune
                 (vec (sort (map #(- % 1337000)
                                 (#'recent-views/overflowing-model-buckets (rasta-view-rows))))))))))))

(deftest recent-views-for-non-existent-entity-test
  (testing "If a user views a model that doesn't exist, it should not be added to recent views"
    (mt/with-temp [:model/Database   a-db          {}
                   :model/Table      _             {:db_id (:id a-db)}
                   :model/Collection _             {}
                   :model/Dashboard  _             {}
                   :model/Card       {card-id :id} {:type "question"}]
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
      (let [before-ghosts (recent-views (mt/user->id :rasta))
            missing-card-id (inc (apply max (t2/select-pks-vec :model/Card)))
            missing-dashboard-id (inc (apply max (t2/select-pks-vec :model/Dashboard)))
            missing-collection-id (inc (apply max (t2/select-pks-vec :model/Collection)))
            missing-table-id (inc (apply max (t2/select-pks-vec :model/Table)))]
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card missing-card-id :view)
        (is (= before-ghosts (recent-views (mt/user->id :rasta)))
            "If a user views a model that doesn't exist, it should not be added to recent views")
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard missing-dashboard-id :view)
        (is (= before-ghosts (recent-views (mt/user->id :rasta)))
            "If a user views a model that doesn't exist, it should not be added to recent views")
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Collection missing-collection-id :view)
        (is (= before-ghosts (recent-views (mt/user->id :rasta)))
            "If a user views a model that doesn't exist, it should not be added to recent views")
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Table missing-table-id :view)
        (is (= before-ghosts (recent-views (mt/user->id :rasta)))
            "If a user views a model that doesn't exist, it should not be added to recent views")))))

(deftest update-users-recent-views!-bucket-filling-test
  (binding [recent-views/*recent-views-stored-per-user-per-model* 2]
    (testing "`update-users-recent-views!` prunes duplicates of all models.`"
      (mt/with-model-cleanup [:model/Collection]
        (let [[{collection-id   :id}] (collection/create-collections! [{:name (mt/random-name)}])
              [{collection-id-2 :id}] (collection/create-collections! [{:name (mt/random-name)}])
              [{collection-id-3 :id}] (collection/create-collections! [{:name (mt/random-name)}])]
          (mt/with-temp [:model/Database {db-id           :id} {}]
            (mt/with-model-cleanup [:model/Table]
              (let [[{table-id        :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db-id, :is_upload true})])
                    [{table-id-2      :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db-id, :is_upload true})])
                    [{table-id-3      :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db-id, :is_upload true})])]
                (mt/with-temp [:model/Card {card-id         :id} {:type "question"}
                               :model/Card {card-id-2       :id} {:type "question"}
                               :model/Card {card-id-3       :id} {:type "question"}
                               :model/Card {model-id        :id} {:type "model"}
                               :model/Card {model-id-2      :id} {:type "model"}
                               :model/Card {model-id-3      :id} {:type "model"}
                               :model/Dashboard {dashboard-id    :id} {}
                               :model/Dashboard {dashboard-id-2  :id} {}
                               :model/Dashboard {dashboard-id-3  :id} {}]
                  (doseq [[model out-model model-ids] [[:model/Card :card [card-id card-id-2 card-id-3]]
                                                       [:model/Card :dataset [model-id model-id-2 model-id-3]]
                                                       [:model/Dashboard :dashboard [dashboard-id dashboard-id-2 dashboard-id-3]]
                                                       [:model/Collection :collection [collection-id collection-id-2 collection-id-3]]
                                                       [:model/Table :table [table-id table-id-2 table-id-3]]]]
                    (doseq [model-id model-ids]
                      (recent-views/update-users-recent-views! (mt/user->id :rasta) model model-id :view))
                    (testing (format "When user views %s %ss, the latest %s per model are kept. "
                                     (count model-ids) model recent-views/*recent-views-stored-per-user-per-model*)
                      (is (= 2 (count (filter (comp #{out-model} :model)
                                              (mt/with-test-user :rasta
                                                (mt/with-full-data-perms-for-all-users!
                                                  (recent-views (mt/user->id :rasta))))))))))
                  (is
                   (= {:card recent-views/*recent-views-stored-per-user-per-model*,
                       :dataset recent-views/*recent-views-stored-per-user-per-model*,
                       :dashboard recent-views/*recent-views-stored-per-user-per-model*,
                       :collection recent-views/*recent-views-stored-per-user-per-model*,
                       :table recent-views/*recent-views-stored-per-user-per-model*}
                      (frequencies (map :model
                                        (mt/with-test-user :rasta
                                          (mt/with-full-data-perms-for-all-users!
                                            (recent-views (mt/user->id :rasta)))))))
                   "After inserting 3 views of each model, we should have 2 views PER each model."))))))))))

(deftest table-per-user-size-shrinks-or-grows-test
  (binding [recent-views/*recent-views-stored-per-user-per-model* 30]
    (testing "`update-users-recent-views!` prunes duplicates of all models.`"
      (mt/with-temp [:model/Database {db-id           :id} {}]
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id        :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db-id, :active true})])
                [{table-id-2      :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db-id, :active true})])
                [{table-id-3      :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db-id, :active false})])]
            (mt/with-temp [:model/Card {card-id         :id} {:type "question"}
                           :model/Card {card-id-2       :id} {:type "question"}
                           :model/Card {card-id-3       :id} {:type "question"}
                           :model/Card {card-id-4       :id} {:type "question"}
                           :model/Card {model-id        :id} {:type "model"}
                           :model/Card {model-id-2      :id} {:type "model"}
                           :model/Card {model-id-3      :id} {:type "model"}
                           :model/Dashboard {dashboard-id    :id} {}
                           :model/Dashboard {dashboard-id-2  :id} {}
                           :model/Dashboard {dashboard-id-3  :id} {}
                           :model/Collection {collection-id   :id} {}
                           :model/Collection {collection-id-2 :id} {}
                           :model/Collection {collection-id-3 :id} {}]
              (doseq [[model model-ids] [[:model/Card       [card-id card-id-2 card-id-3]]
                                         [:model/Card       [model-id model-id-2 model-id-3]]
                                         [:model/Dashboard  [dashboard-id dashboard-id-2 dashboard-id-3]]
                                         [:model/Collection [collection-id collection-id-2 collection-id-3]]
                                         [:model/Table      [table-id table-id-2 table-id-3]]]]
                (doseq [model-id model-ids]
                  (recent-views/update-users-recent-views! (mt/user->id :rasta) model model-id :view)))
              (mt/with-dynamic-fn-redefs [mi/can-read? (constantly true)]
                (let [freqs (frequencies (map :model
                                              (mt/with-full-data-perms-for-all-users!
                                                (mt/with-test-user :rasta (recent-views (mt/user->id :rasta))))))]
                  (is (= 3 (:card freqs)))
                  (is (= 3 (:dataset freqs)))
                  (is (= 3 (:dashboard freqs)))
                  (is (= 3 (:collection freqs)))
                  (is (= 2 (:table freqs))))
                (binding [recent-views/*recent-views-stored-per-user-per-model* 2]
                  (is (= 5
                         (count (set (recent-views/ids-to-prune [[(mt/user->id :rasta) :view]])))))
                  (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id-4 :view)
                  (is (= {:card 2, :dataset 2, :dashboard 2, :collection 2, :table 1}
                         ;; The table with :active false should be pruned, but also won't be returned, hence 1 for table.
                         (frequencies (map :model
                                           (mt/with-test-user :rasta
                                             (recent-views (mt/user->id :rasta))))))))))))))))

(deftest dedupe-context-test
  (mt/with-temp
    [:model/Card       {card-id         :id} {:type "question"}
     :model/Card       {card-id-2         :id} {:type "question"}]
    (doseq [ctx [:view :selection]]
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id ctx))
    (is (= 1 (count
              (mt/with-test-user :rasta
                (:recents (recent-views/get-recents (mt/user->id :rasta) [:selections :views]))))))
    (doseq [ctx [:view :selection]]
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id-2 ctx))
    (is (= 2 (count
              (mt/with-test-user :rasta
                (:recents (recent-views/get-recents (mt/user->id :rasta) [:selections :views]))))))))

(deftest context-exclusion-test
  (mt/with-model-cleanup [:model/RecentViews]
    (mt/with-temp
      [:model/Card {card-id :id} {:type "question"}]
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
      (is (= 0 (count (mt/with-test-user :rasta (recent-views (mt/user->id :rasta) [:selections])))))
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :selection)
      (is (= 1 (count (mt/with-test-user :rasta (recent-views (mt/user->id :rasta) [:selections]))))))))

(deftest dashboard-can-write-reflects-real-permission-graph-test
  (mt/with-model-cleanup [:model/RecentViews]
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {coll-id :id} {}
                     :model/Dashboard  {dash-id :id} {:collection_id coll-id}]
        (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
        (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id :view)
        (is (= false
               (:can_write (first (mt/with-test-user :rasta (recent-views (mt/user->id :rasta)))))))))))

(deftest selected-dashboard-can-write-reflects-real-permission-graph-test
  (testing "a dashboard in recent selections reports `can_write` false to a user who can only read it"
    (mt/with-model-cleanup [:model/RecentViews]
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Dashboard  {dash-id :id} {:collection_id coll-id}]
          (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
          (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id :selection)
          (is (= [{:id dash-id :can_write false}]
                 (->> (mt/with-test-user :rasta (recent-views (mt/user->id :rasta) [:selections]))
                      (map #(select-keys % [:id :can_write]))))))))))

(deftest special-collections-are-treated-specially
  (mt/with-model-cleanup [:model/Collection]
    (let [[{instance-analytics-id :id}] (collection/create-collections! [{:name (mt/random-name) :type collection/instance-analytics-collection-type}])
          [{with-ns-id :id}] (collection/create-collections! [{:name (mt/random-name) :namespace "fluffy"}])
          [{normal-id :id}] (collection/create-collections! [{:name (mt/random-name)}])]
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Collection normal-id :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Collection with-ns-id :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Collection (collection/trash-collection-id) :view)
      (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Collection instance-analytics-id :view)
      (testing "sanity check: all models are in the recent views table"
        (is (= #{instance-analytics-id
                 (collection/trash-collection-id)
                 with-ns-id
                 normal-id}
               (t2/select-fn-set :model_id :model/RecentViews :model "collection" :user_id (mt/user->id :rasta) :context "view"))))
      (testing "only the instance analytics gets included"
        (is (= [{:id instance-analytics-id}
                {:id normal-id}]
               (map #(select-keys % [:id])
                    (mt/with-test-user :rasta
                      (recent-views (mt/user->id :rasta)))))))
      (testing "for selections, instance analytics is excluded"
        (is (= [{:id normal-id}]
               (map #(select-keys % [:id])
                    (mt/with-test-user :rasta
                      (recent-views (mt/user->id :rasta) [:selections :views])))))))))

(deftest models-filtering-test
  (mt/with-test-user :rasta
    (mt/with-model-cleanup [:model/Collection]
      (let [[{coll-id :id}] (collection/create-collections! [{:name "my coll"}])]
        (mt/with-temp [:model/Database {db-id :id} {}]
          (mt/with-model-cleanup [:model/Table]
            (let [[{table-id :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:name "table" :db_id db-id})])]
              (mt/with-temp [:model/Card {card-id :id} {:type "question" :name "card" :collection_id coll-id :database_id db-id}
                             :model/Card {model-id :id} {:type "model" :name "model" :collection_id coll-id :database_id db-id}
                             :model/Dashboard {dash-id :id} {:name "dash" :collection_id coll-id}]
                (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
                (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card model-id :view)
                (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id :view)
                (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Table table-id :view)
                (testing "no filter returns all model types"
                  (is (= #{:card :dataset :dashboard :table}
                         (->> (recent-views (mt/user->id :rasta))
                              (map :model)
                              set))))
                (testing "filter to only cards"
                  (is (= #{:card}
                         (->> (recent-views (mt/user->id :rasta) [:views] {:models [:card]})
                              (map :model)
                              set))))
                (testing "filter to only models (aka datasets)"
                  (is (= #{:dataset}
                         (->> (recent-views (mt/user->id :rasta) [:views] {:models [:dataset]})
                              (map :model)
                              set))))
                (testing "filter to cards and dashboards"
                  (is (= #{:card :dashboard}
                         (->> (recent-views (mt/user->id :rasta) [:views] {:models [:card :dashboard]})
                              (map :model)
                              set))))
                (testing "filter to only tables"
                  (is (= #{:table}
                         (->> (recent-views (mt/user->id :rasta) [:views] {:models [:table]})
                              (map :model)
                              set))))))))))))

(deftest include-metadata-test
  (mt/with-test-user :rasta
    (mt/with-model-cleanup [:model/Collection]
      (let [[{coll-id :id}] (collection/create-collections! [{:name "my coll"}])]
        (mt/with-temp [:model/Database {db-id :id} {}
                       :model/Card {card-id :id} {:type "question" :name "card" :collection_id coll-id :database_id db-id}]
          (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
          (testing "by default, result_metadata is not included"
            (is (not (contains? (first (recent-views (mt/user->id :rasta)))
                                :result_metadata))))
          (testing "with include-metadata? true, result_metadata is included"
            (is (contains? (first (recent-views (mt/user->id :rasta) [:views] {:include-metadata? true}))
                           :result_metadata))))))))

(deftest ids-to-prune-for-several-users-test
  (testing "ids-to-prune answers for each user and context on its own"
    (mt/with-temp [:model/Card a-card {:type "question"}
                   :model/Card b-card {:type "question"}
                   :model/Card c-card {:type "question"}
                   :model/RecentViews {rasta-oldest :id} {:user_id (mt/user->id :rasta), :context "view", :model "card", :model_id (:id a-card), :timestamp #t "2000-01-01T00:00Z"}
                   :model/RecentViews _ {:user_id (mt/user->id :rasta), :context "view", :model "card", :model_id (:id b-card), :timestamp #t "2001-01-01T00:00Z"}
                   :model/RecentViews _ {:user_id (mt/user->id :rasta), :context "view", :model "card", :model_id (:id c-card), :timestamp #t "2002-01-01T00:00Z"}
                   :model/RecentViews {crowberto-oldest :id} {:user_id (mt/user->id :crowberto), :context "view", :model "card", :model_id (:id a-card), :timestamp #t "2000-01-01T00:00Z"}
                   :model/RecentViews _ {:user_id (mt/user->id :crowberto), :context "view", :model "card", :model_id (:id b-card), :timestamp #t "2001-01-01T00:00Z"}
                   :model/RecentViews _ {:user_id (mt/user->id :crowberto), :context "view", :model "card", :model_id (:id c-card), :timestamp #t "2002-01-01T00:00Z"}
                   :model/RecentViews {lucky-duplicate :id} {:user_id (mt/user->id :lucky), :context "view", :model "card", :model_id (:id a-card), :timestamp #t "2000-01-01T00:00Z"}
                   :model/RecentViews _ {:user_id (mt/user->id :lucky), :context "view", :model "card", :model_id (:id a-card), :timestamp #t "2001-01-01T00:00Z"}
                   :model/RecentViews _ {:user_id (mt/user->id :lucky), :context "view", :model "card", :model_id (:id b-card), :timestamp #t "2002-01-01T00:00Z"}
                   :model/RecentViews _ {:user_id (mt/user->id :trashbird), :context "selection", :model "card", :model_id (:id a-card), :timestamp #t "2000-01-01T00:00Z"}
                   :model/RecentViews _ {:user_id (mt/user->id :trashbird), :context "selection", :model "card", :model_id (:id b-card), :timestamp #t "2001-01-01T00:00Z"}
                   :model/RecentViews _ {:user_id (mt/user->id :trashbird), :context "selection", :model "card", :model_id (:id c-card), :timestamp #t "2002-01-01T00:00Z"}]
      (binding [recent-views/*recent-views-stored-per-user-per-model* 2]
        (is (= #{rasta-oldest crowberto-oldest lucky-duplicate}
               (recent-views/ids-to-prune [[(mt/user->id :rasta) :view]
                                           [(mt/user->id :crowberto) :view]
                                           [(mt/user->id :lucky) :view]])))
        (testing "a pair that is not asked for is left alone"
          (is (= #{lucky-duplicate}
                 (recent-views/ids-to-prune [[(mt/user->id :lucky) :view]
                                             [(mt/user->id :trashbird) :view]]))))))))

(deftest flush-statement-count-test
  (testing "flushing the views of 10 users runs as many statements as flushing the views of 40"
    (mt/with-temp [:model/Card {card-id :id} {:type "question"}]
      (let [flush! (fn [n]
                     (let [user-ids (t2/insert-returning-pks! :model/User
                                                              (for [i (range n)]
                                                                (merge (mt/with-temp-defaults :model/User)
                                                                       {:email (str "recent-views-" n "-" i "@example.com")})))]
                       (try
                         (t2/insert! :model/RecentViews
                                     (for [user-id user-ids]
                                       {:user_id user-id, :context "view", :model "card", :model_id card-id
                                        :timestamp #t "2000-01-01T00:00Z"}))
                         (events.tu/real-statement-count!
                          (fn []
                            (#'recent-views/update-users-recent-views!*
                             (for [user-id user-ids]
                               {:user-id user-id, :model :model/Card, :model-id card-id, :context :view
                                :timestamp (t/offset-date-time)}))))
                         (finally
                           (t2/delete! :model/RecentViews :user_id [:in user-ids])
                           (t2/delete! :model/User :id [:in user-ids])))))]
        (flush! 2)
        (is (= (flush! 10) (flush! 40)))))))

(deftest collection-moves-recent-views-statement-count-test
  (testing "moving 10 collections in one update runs as many statements as moving 40, recording views of them"
    (mt/with-model-cleanup [:model/Collection]
      (let [move! (fn [n]
                    (let [parent-id (t2/insert-returning-pk! :model/Collection {:name (str "Parent " n) :location "/"})
                          ids       (t2/insert-returning-pks! :model/Collection (for [i (range n)]
                                                                                  {:name (str "Moved " n " " i) :location "/"}))]
                      (mt/with-current-user (mt/user->id :rasta)
                        (u/prog1 (events.tu/real-statement-count!
                                  #(collection/update-collections! (for [id ids] {:id id :location (str "/" parent-id "/")})))
                          (is (= (min n recent-views/*recent-views-stored-per-user-per-model*)
                                 (t2/count :model/RecentViews :user_id (mt/user->id :rasta)
                                           :model "collection" :model_id [:in ids])))))))]
        (move! recent-views/*recent-views-stored-per-user-per-model*)
        (is (= (move! 10) (move! 40)))))))
