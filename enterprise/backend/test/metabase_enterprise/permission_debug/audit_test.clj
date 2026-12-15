(ns metabase-enterprise.permission-debug.audit-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.api.common :as api]
   [metabase.cache.models.cache-config :as cache-config]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.middleware.cache-test :as cache-test]
   [metabase.session.test-util :as session.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection DatabaseMetaData ResultSet)))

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
        (session.tu/as-preview token :get 200 "user/current")
        (is (= rows-before (count (start-rows))))))
    (testing "a start that is refused records nothing"
      (let [rows-before (count (start-rows))]
        (start-preview! session-key {:user_id (mt/user->id :crowberto)} 400)
        (is (= rows-before (count (start-rows))))))))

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
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate (lib/count))
        (lib/filter (lib/!= (lib.metadata/field mp (mt/id :venues :name)) (str (random-uuid)))))))

(defn- venues-count-request
  "[[venues-count-query]] as a request body."
  []
  (dissoc (venues-count-query) :lib/metadata))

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
            (session.tu/as-preview token :get 403 (str "card/" card-id))
            (is (= admin-row
                   (select-keys (t2/select-one :model/ViewLog :model "card" :model_id card-id) [:user_id :tenant_id]))))
          (testing "the query log row of a refused run"
            (session.tu/as-preview token :post 403 "dataset" (venues-count-request))
            (is (= {:executor_id (mt/user->id :crowberto), :tenant_id nil}
                   (select-keys (last-query-execution) [:executor_id :tenant_id])))))))))

(defn- native-venues-query []
  (lib/native-query (mt/metadata-provider) "SELECT 1"))

(deftest a-preview-runs-saved-sql-but-no-typed-sql-test
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query (native-venues-query)}]
    (let [{:keys [token]} (start-preview! (admin-session-key!) {:user_id (mt/user->id :rasta)})
          typed           (dissoc (native-venues-query) :lib/metadata)
          over-the-card   {:database (mt/id), :type :query, :query {:source-table (str "card__" card-id)}}]
      (testing "guard: signed in, the person may run the typed SQL"
        (mt/user-http-request :rasta :post 202 "dataset" typed))
      (testing "typed SQL is refused in a preview, with the code the preview frame reads as read-only"
        (is (= "preview-read-only"
               (-> (session.tu/as-preview token :post 403 "dataset" typed) :ex-data :error-code))))
      (testing "guard: the saved SQL question runs, as does a query built on it"
        (session.tu/as-preview token :post 202 (str "card/" card-id "/query"))
        (session.tu/as-preview token :post 202 "dataset" over-the-card)))))

(deftest a-sandboxed-preview-keeps-how-its-query-ran-test
  (met/with-gtaps! {:gtaps      {:venues {:remappings {:category [:dimension
                                                                  [:field (mt/id :venues :category_id) nil]]}}}
                    :attributes {"category" "50"}}
    (mt/with-temporary-setting-values [synchronous-batch-updates true]
      (let [{:keys [token]} (start-preview! (admin-session-key!) {:user_id (mt/user->id :rasta)})]
        (session.tu/as-preview token :post 202 "dataset" (venues-count-request))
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
          query           (venues-count-request)
          all-venues      (count-of (mt/user-http-request :crowberto :post 202 "dataset" query))
          person-venues   (count-of (session.tu/as-preview token :post 202 "dataset" query))]
      (is (< 0 person-venues all-venues))
      (is (= person-venues
             (count-of (mt/user-http-request :rasta :post 202 "dataset" query)))))))

(deftest a-preview-runs-a-query-builder-question-over-a-sql-sandbox-test
  (let [preview-count  (fn []
                         (let [{:keys [token]} (start-preview! (admin-session-key!) {:user_id (mt/user->id :rasta)})]
                           (session.tu/as-preview token :post 202 "dataset" (venues-count-request))))
        ;; called inside `with-gtaps!`, which runs on a copy of the test database with its own ids
        category-field (fn [] [:field (mt/id :venues :category_id) nil])
        sql-sandbox    (fn []
                         (-> (lib/native-query (mt/metadata-provider)
                                               "SELECT * FROM venues WHERE category_id = {{cat}}")
                             (lib/with-template-tags {"cat" {:id           (str (random-uuid))
                                                             :name         "cat"
                                                             :display-name "cat"
                                                             :type         :number
                                                             :required     true}})))
        mbql-sandboxed (met/with-gtaps! {:gtaps      {:venues {:remappings {:category [:dimension (category-field)]}}}
                                         :attributes {"category" "50"}}
                         (preview-count))
        sql-sandboxed  (met/with-gtaps! {:gtaps      {:venues {:query      (sql-sandbox)
                                                               :remappings {:cat [:variable [:template-tag "cat"]]}}}
                                         :attributes {"cat" "50"}}
                         (preview-count))]
    (testing "guard: over a query-builder sandbox, the question completes with the person's rows"
      (is (=? {:status "completed" :data {:rows [[pos-int?]]}} mbql-sandboxed)))
    (testing "over a SQL sandbox of the same rows, the question completes with the same rows"
      (is (=? {:status "completed" :data {:rows (-> mbql-sandboxed :data :rows)}} sql-sandboxed)))))

(deftest a-previews-query-never-reads-the-admins-cached-result-test
  (met/with-gtaps! {:gtaps      {:venues {:remappings {:category [:dimension
                                                                  [:field (mt/id :venues :category_id) nil]]}}}
                    :attributes {"category" "50"}}
    (mt/with-model-cleanup [:model/CacheConfig]
      (cache-config/save-cache-config! {:model    "root"
                                        :model_id 0
                                        :strategy {:type :ttl, :multiplier 60, :min_duration_ms 0}})
      (cache-test/with-mock-cache! [save-chan]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (venues-count-query)}]
          (let [{:keys [token]} (start-preview! (admin-session-key!) {:user_id (mt/user->id :rasta)})
                run-as-admin    #(mt/user-http-request :crowberto :post 202 (str "card/" card-id "/query"))
                admin-first     (run-as-admin)
                _               (mt/wait-for-result save-chan)
                admin-second    (run-as-admin)
                preview         (session.tu/as-preview token :post 202 (str "card/" card-id "/query"))]
            (testing "guard: the admin's own second run is served from the cache"
              (is (nil? (:cached admin-first)))
              (is (some? (:cached admin-second))))
            (testing "the preview is not served from the cache, and returns only the person's rows"
              (is (nil? (:cached preview)))
              (is (< 0 (-> preview :data :rows ffirst) (-> admin-second :data :rows ffirst))))))))))

(defn- do-with-readable-items!
  "Call `f` with the ids of a collection that all users can read, a question and a dashboard with a filter in that
  collection, a query, and a question in a collection nobody but admins can read."
  [f]
  (mt/with-temporary-setting-values [synchronous-batch-updates true]
    (mt/with-temp [:model/Collection {collection-id :id :as collection} {}
                   :model/Collection {hidden-collection-id :id} {}
                   :model/Card {card-id :id} {:collection_id collection-id
                                              :dataset_query (venues-count-query)}
                   :model/Card {hidden-card-id :id} {:collection_id hidden-collection-id
                                                     :dataset_query (venues-count-query)}
                   :model/Dashboard {dashboard-id :id} {:collection_id collection-id
                                                        :parameters    [{:name "Name" :slug "name" :id "a"
                                                                         :type :string/contains}]}
                   :model/DashboardCard {dashcard-id :id} {:dashboard_id       dashboard-id
                                                           :card_id            card-id
                                                           :parameter_mappings
                                                           [{:parameter_id "a"
                                                             :card_id      card-id
                                                             :target       [:dimension
                                                                            [:field (mt/id :venues :name) nil]]}]}]
      (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
      (f {:collection-id collection-id, :card-id card-id, :dashboard-id dashboard-id, :dashcard-id dashcard-id
          :hidden-card-id hidden-card-id, :ad-hoc-query (venues-count-request)}))))

(defn- read-everything!
  "Do the main reads with `request-fn`, which takes the method, the status, the endpoint and a body: open a question
  and a dashboard, open a collection, change a dashboard filter, run a saved question and an ad hoc query, download a
  question's results, and open a question the person may not read."
  [request-fn {:keys [collection-id card-id dashboard-id dashcard-id hidden-card-id ad-hoc-query]}]
  (request-fn :get 200 (str "card/" card-id))
  (request-fn :get 200 (str "dashboard/" dashboard-id))
  (request-fn :get 200 (str "collection/" collection-id))
  (request-fn :get 200 (format "collection/%d/items" collection-id))
  (request-fn :post 202 (format "dashboard/%d/dashcard/%d/card/%d/query" dashboard-id dashcard-id card-id)
              {:parameters [{:id "a" :value ["Marcus"]}]})
  (request-fn :post 202 (format "card/%d/query" card-id) {})
  (request-fn :post 202 "dataset" ad-hoc-query)
  (request-fn :post 200 (format "card/%d/query/csv" card-id) {})
  (request-fn :get 403 (str "card/" hidden-card-id)))

(defn- last-id [model]
  (or (t2/select-one-fn :id model {:order-by [[:id :desc]]}) 0))

(defn- columns-pointing-at-users
  "Every `[table column]` of the app DB with a foreign key to `core_user`, read from the database's own metadata so that
  a table added later is counted too."
  []
  (t2/with-connection [^Connection conn]
    (let [^DatabaseMetaData md (.getMetaData conn)
          user-table           (if (.storesUpperCaseIdentifiers md) "CORE_USER" "core_user")]
      (with-open [^ResultSet rs (.getExportedKeys md (.getCatalog conn) (.getSchema conn) user-table)]
        (loop [columns #{}]
          (if (.next rs)
            (recur (conj columns [(.getString rs "FKTABLE_NAME") (.getString rs "FKCOLUMN_NAME")]))
            columns))))))

(defn- rows-of-the-person
  "How many rows name `person-id` through each foreign key to `core_user`, and in the query log, keyed by
  `table.column`."
  [person-id]
  (into (sorted-map)
        (for [[table column] (conj (columns-pointing-at-users)
                                   ;; the query log names its user with no foreign key
                                   ["query_execution" "executor_id"])]
          [(u/lower-case-en (str table "." column))
           (t2/count (keyword table) (keyword column) person-id)])))

(defn- changed-counts
  "The entries of `after` whose count differs from `before`'s."
  [before after]
  (into (sorted-map) (remove (fn [[column row-count]] (= row-count (get before column)))) after))

(deftest a-previews-reads-are-logged-under-the-admin-and-leave-nothing-for-the-person-test
  (do-with-readable-items!
   (fn [{:keys [card-id dashboard-id collection-id hidden-card-id] :as items}]
     (mt/with-user-in-groups [{person-id :id} []]
       (let [admin-id      (mt/user->id :crowberto)
             admin-tenant  (t2/select-one-fn :tenant_id :model/User :id admin-id)
             {:keys [token]} (start-preview! (admin-session-key!) {:user_id person-id})
             view-log-from (last-id :model/ViewLog)
             query-from    (last-id :model/QueryExecution)
             person-rows   (rows-of-the-person person-id)]
         (read-everything! (fn [method status endpoint & args]
                             (apply client/client method status endpoint
                                    {:request-options {:headers {"x-metabase-preview-token" token
                                                                 "x-metabase-client"        "embedding-sdk-react"
                                                                 "x-metabase-client-version" "1.2.3"}}}
                                    args))
                           items)
         (testing "neither log names the preview frame's embedding client"
           (is (= #{[nil nil]}
                  (into #{}
                        (map (juxt :embedding_client :embedding_sdk_version))
                        (concat (t2/select :model/ViewLog :id [:> view-log-from])
                                (t2/select :model/QueryExecution :id [:> query-from]))))))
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
         (testing "no row is added or removed in the person's name, in any table with a foreign key to the user"
           (is (= {} (changed-counts person-rows (rows-of-the-person person-id))))))))))

(deftest guard-the-same-reads-by-the-person-write-in-their-name-test
  (do-with-readable-items!
   (fn [items]
     (mt/with-user-in-groups [{person-id :id} []]
       (let [session-key (session.tu/insert-session! person-id)
             person-rows (rows-of-the-person person-id)]
         (read-everything! (partial client/client session-key) items)
         (is (set/subset? #{"query_execution.executor_id" "recent_views.user_id" "user_parameter_value.user_id"
                            "view_log.user_id"}
                          (set (keys (changed-counts person-rows (rows-of-the-person person-id)))))))))))

(deftest a-preview-request-is-not-counted-as-react-sdk-traffic-test
  (mt/with-prometheus-system! [_ system]
    (let [{:keys [token]} (start-preview! (admin-session-key!) {:user_id (mt/user->id :rasta)})
          sdk-responses   #(mt/metric-value system :metabase-sdk/response {:status "200"})]
      (testing "guard: the admin's own request with the React SDK header counts"
        (client/client (admin-session-key!) :get 200 "user/current"
                       {:request-options {:headers {"x-metabase-client" "embedding-sdk-react"}}})
        (is (= 1.0 (sdk-responses))))
      (testing "the same request in a preview doesn't count"
        (client/client :get 200 "user/current"
                       {:request-options {:headers {"x-metabase-preview-token" token
                                                    "x-metabase-client"        "embedding-sdk-react"}}})
        (is (= 1.0 (sdk-responses)))))))
