(ns metabase-enterprise.permission-debug.audit-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.api.common :as api]
   [metabase.events.core :as events]
   [metabase.permissions.core :as perms]
   [metabase.session.test-util :as session.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:advanced-permissions :audit-app}
                        (thunk))))

(defn- admin-session-key!
  "Insert a login session of the admin and return its key."
  []
  (session.tu/insert-session! (mt/user->id :crowberto)))

(defn- start-preview!
  "Start a preview with `body` from the admin session `session-key`, expecting `status`, and return the response."
  ([session-key body]
   (start-preview! session-key body 200))
  ([session-key body status]
   (client/client session-key :post status "ee/permission_debug/preview/session" body)))

(defn- as-preview
  "Call `endpoint` with the preview `token` and no other credential, expecting `status`."
  [token method status endpoint & args]
  (apply client/client method status endpoint {:request-options {:headers {"x-metabase-preview-token" token}}} args))

(defn- start-rows []
  (t2/select :model/AuditLog :topic "permission-preview-start" {:order-by [[:id :asc]]}))

(deftest start-records-one-activity-log-row-test
  (let [session-key (admin-session-key!)
        rows-before (count (start-rows))]
    (start-preview! session-key {:user_id (mt/user->id :rasta)})
    (testing "a preview records one row: the admin is the user, and the person is the entity"
      (is (= (inc rows-before) (count (start-rows))))
      (is (= {:topic    :permission-preview-start
              :user_id  (mt/user->id :crowberto)
              :model    "User"
              :model_id (mt/user->id :rasta)}
             (select-keys (last (start-rows)) [:topic :user_id :model :model_id]))))
    (testing "a request made as the person records nothing more"
      (let [{:keys [token]} (start-preview! session-key {:user_id (mt/user->id :lucky)})
            rows-before     (count (start-rows))]
        (as-preview token :get 200 "user/current")
        (is (= rows-before (count (start-rows))))))
    (testing "a start that is refused records nothing"
      (let [rows-before (count (start-rows))]
        (start-preview! session-key {:user_id (mt/user->id :crowberto)} 400)
        (is (= rows-before (count (start-rows))))))))

(deftest tenant-user-start-records-the-tenant-user-test
  (mt/with-additional-premium-features #{:tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Audit tenant" :slug "audit-tenant"}
                     :model/User {user-id :id} {:tenant_id tenant-id}]
        (start-preview! (admin-session-key!) {:user_id user-id})
        (is (= {:user_id  (mt/user->id :crowberto)
                :model    "User"
                :model_id user-id}
               (select-keys (last (start-rows)) [:user_id :model :model_id])))))))

(deftest audit-log-names-the-previewing-admin-test
  (mt/with-temp [:model/User {user-id :id} {}]
    (let [rows        #(t2/select :model/AuditLog :topic "user-joined" {:order-by [[:id :asc]]})
          rows-before (count (rows))
          join!       #(events/publish-event! :event/user-joined {:user-id user-id})]
      (testing "guard: outside a preview, the row names the user of the event"
        (join!)
        (is (= (inc rows-before) (count (rows))))
        (is (= user-id (:user_id (last (rows))))))
      (testing "during a preview, the same event is recorded under the admin"
        (binding [api/*previewing-admin-id* (mt/user->id :crowberto)]
          (join!))
        (is (= (+ rows-before 2) (count (rows))))
        (is (= (mt/user->id :crowberto) (:user_id (last (rows)))))))))

(defn- venues-count-query
  "A query counting the venues, with a filter no other query has, so it is saved as a new query."
  []
  {:database (mt/id)
   :type     :query
   :query    {:source-table (mt/id :venues)
              :aggregation  [[:count]]
              :filter       [:!= [:field (mt/id :venues :name) nil] (str (random-uuid))]}})

(defn- last-query-execution []
  (t2/select-one :model/QueryExecution {:order-by [[:id :desc]]}))

(deftest a-tenant-users-preview-logs-the-admins-tenant-test
  (mt/with-additional-premium-features #{:tenants}
    (mt/with-temporary-setting-values [synchronous-batch-updates true
                                       use-tenants               true]
      (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Log tenant" :slug "log-tenant"}
                     :model/User {user-id :id} {:tenant_id tenant-id}
                     :model/Collection {collection-id :id} {}
                     :model/Card {card-id :id} {:collection_id collection-id
                                                :dataset_query (venues-count-query)}]
        (let [{:keys [token]} (start-preview! (admin-session-key!) {:user_id user-id})
              admin-row       {:user_id (mt/user->id :crowberto), :tenant_id nil}]
          (testing "the view log row of a refused open"
            (as-preview token :get 403 (str "card/" card-id))
            (is (= admin-row
                   (select-keys (t2/select-one :model/ViewLog :model "card" :model_id card-id) [:user_id :tenant_id]))))
          (testing "the query log row of a refused run"
            (as-preview token :post 403 "dataset" (venues-count-query))
            (is (= {:executor_id (mt/user->id :crowberto), :tenant_id nil}
                   (select-keys (last-query-execution) [:executor_id :tenant_id])))))))))

(deftest a-sandboxed-preview-keeps-how-its-query-ran-test
  (met/with-gtaps! {:gtaps      {:venues {:remappings {:category [:dimension
                                                                  [:field (mt/id :venues :category_id) nil]]}}}
                    :attributes {"category" "50"}}
    (mt/with-temporary-setting-values [synchronous-batch-updates true]
      (let [{:keys [token]} (start-preview! (admin-session-key!) {:user_id (mt/user->id :rasta)})]
        (as-preview token :post 202 "dataset" (venues-count-query))
        (is (=? {:executor_id     (mt/user->id :crowberto)
                 :is_sandboxed    true
                 :sandbox_details seq}
                (last-query-execution)))))))

(deftest a-sandboxed-preview-returns-only-the-persons-rows-test
  (met/with-gtaps! {:gtaps      {:venues {:remappings {:category [:dimension
                                                                  [:field (mt/id :venues :category_id) nil]]}}}
                    :attributes {"category" "50"}}
    (let [{:keys [token]} (start-preview! (admin-session-key!) {:user_id (mt/user->id :rasta)})
          count-of        (fn [response] (-> response :data :rows ffirst))
          all-venues      (count-of (mt/user-http-request :crowberto :post 202 "dataset" (venues-count-query)))
          person-venues   (count-of (as-preview token :post 202 "dataset" (venues-count-query)))]
      (is (< 0 person-venues all-venues))
      (is (= person-venues
             (count-of (mt/user-http-request :rasta :post 202 "dataset" (venues-count-query))))))))

(defn- do-with-readable-items!
  "Call `f` with the ids of a collection that all users can read, a native question with a filter, a dashboard, a metric
  whose dimensions were never synced and a query, all in that collection, and of a question in a collection nobody but
  admins can read."
  [f]
  (mt/with-temporary-setting-values [synchronous-batch-updates true]
    (mt/with-temp [:model/Collection {collection-id :id :as collection} {}
                   :model/Collection {hidden-collection-id :id} {}
                   :model/Card {card-id :id} {:collection_id   collection-id
                                              :database_id     (mt/id)
                                              :query_type      :native
                                              :dataset_query   {:type     :native
                                                                :database (mt/id)
                                                                :native   {:query "SELECT COUNT(*) FROM people WHERE {{name}}"
                                                                           :template-tags
                                                                           {"name" {:name         "name"
                                                                                    :display-name "Name"
                                                                                    :id           "_name_"
                                                                                    :type         :dimension
                                                                                    :dimension    [:field (mt/id :people :name) nil]
                                                                                    :widget-type  :string/contains}}}}}
                   :model/Card {hidden-card-id :id} {:collection_id hidden-collection-id
                                                     :dataset_query {:database (mt/id)
                                                                     :type     :query
                                                                     :query    {:source-table (mt/id :venues)}}}
                   :model/Card {metric-id :id} {:collection_id collection-id
                                                :type          :metric
                                                :dataset_query (venues-count-query)}
                   :model/Dashboard {dashboard-id :id} {:collection_id collection-id
                                                        :parameters    [{:name "Name" :slug "name" :id "a" :type :string/contains}]}
                   :model/DashboardCard {dashcard-id :id} {:dashboard_id       dashboard-id
                                                           :card_id            card-id
                                                           :parameter_mappings [{:parameter_id "a"
                                                                                 :card_id      card-id
                                                                                 :target       [:dimension [:template-tag "name"]]}]}]
      (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
      (f {:collection-id collection-id, :card-id card-id, :dashboard-id dashboard-id, :dashcard-id dashcard-id
          :metric-id metric-id, :hidden-card-id hidden-card-id, :ad-hoc-query (venues-count-query)}))))

(defn- read-everything!
  "Do the main reads with `request-fn`, which takes the method, the status, the endpoint and a body: open a question
  and a dashboard, open a collection, change a dashboard filter, run a saved question and an ad hoc query, download a
  question's results, open a metric whose dimensions were never synced, which records a card update in the audit log,
  and open a question the person may not read."
  [request-fn {:keys [collection-id card-id dashboard-id dashcard-id metric-id hidden-card-id ad-hoc-query]}]
  (request-fn :get 200 (str "card/" card-id))
  (request-fn :get 200 (str "dashboard/" dashboard-id))
  (request-fn :get 200 (str "collection/" collection-id))
  (request-fn :get 200 (format "collection/%d/items" collection-id))
  (request-fn :post 202 (format "dashboard/%d/dashcard/%d/card/%d/query" dashboard-id dashcard-id card-id)
              {:parameters [{:id "a" :value ["Marcus"]}]})
  (request-fn :post 202 (format "card/%d/query" card-id) {})
  (request-fn :post 202 "dataset" ad-hoc-query)
  (request-fn :post 200 (format "card/%d/query/csv" card-id) {})
  (request-fn :get 200 (str "metric/" metric-id))
  (request-fn :get 403 (str "card/" hidden-card-id)))

(defn- last-id [model]
  (or (t2/select-one-fn :id model {:order-by [[:id :desc]]}) 0))

(defn- rows-of-the-person
  "How many rows of each table of the person's activity name `person-id`, one table per kind of write a read makes."
  [person-id]
  {:view-log     (t2/count :model/ViewLog :user_id person-id)
   :query-log    (t2/count :model/QueryExecution :executor_id person-id)
   :audit-log    (t2/count :model/AuditLog :user_id person-id)
   :recent-views (t2/count :model/RecentViews :user_id person-id)
   :filter-value (t2/count :model/UserParameterValue :user_id person-id)})

(deftest a-previews-reads-are-logged-under-the-admin-and-leave-nothing-for-the-person-test
  (do-with-readable-items!
   (fn [{:keys [card-id dashboard-id collection-id hidden-card-id metric-id] :as items}]
     (mt/with-user-in-groups [{person-id :id} []]
       (let [admin-id      (mt/user->id :crowberto)
             admin-tenant  (t2/select-one-fn :tenant_id :model/User :id admin-id)
             {:keys [token]} (start-preview! (admin-session-key!) {:user_id person-id})
             view-log-from (last-id :model/ViewLog)
             query-from    (last-id :model/QueryExecution)
             audit-from    (last-id :model/AuditLog)]
         (read-everything! (partial as-preview token) items)
         (testing "the view log has each view and the refused open, all under the admin with Auth Method preview"
           (let [rows (t2/select :model/ViewLog :id [:> view-log-from])]
             (is (set/subset? #{["card" card-id true]
                                ["dashboard" dashboard-id true]
                                ["collection" collection-id true]
                                ["card" hidden-card-id false]}
                              (into #{} (map (juxt :model :model_id :has_access)) rows)))
             (is (= #{[admin-id admin-tenant "preview"]}
                    (into #{} (map (juxt :user_id :tenant_id :auth_method)) rows)))))
         (testing "the query log has each run and the download, all under the admin with Auth Method preview"
           (let [rows (t2/select :model/QueryExecution :id [:> query-from])]
             (is (= [:ad-hoc :csv-download :dashboard :question]
                    (sort (map :context rows))))
             (is (= #{[admin-id admin-tenant "preview"]}
                    (into #{} (map (juxt :executor_id :tenant_id :auth_method)) rows)))))
         (testing "the audit log has the metric's first dimension sync, under the admin"
           (is (= [[:card-update metric-id admin-id]]
                  (map (juxt :topic :model_id :user_id) (t2/select :model/AuditLog :id [:> audit-from])))))
         (testing "nothing is left in the person's name"
           (is (= {:view-log 0, :query-log 0, :audit-log 0, :recent-views 0, :filter-value 0}
                  (rows-of-the-person person-id)))))))))

(deftest guard-the-same-reads-by-the-person-write-in-their-name-test
  (do-with-readable-items!
   (fn [items]
     (mt/with-user-in-groups [{person-id :id} []]
       (read-everything! (partial client/client (session.tu/insert-session! person-id)) items)
       (doseq [[table row-count] (rows-of-the-person person-id)]
         (is (pos? row-count) (name table)))))))
