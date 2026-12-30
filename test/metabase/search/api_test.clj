(ns metabase.search.api-test
  "There are more tests around search in [[metabase.search.impl-test]]. TODO: we should move more of the tests
  below into that namespace."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.search.api-test]}
                                                            metabase.test.data/query          {:namespaces [metabase.search.api-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.search.api-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.actions.models :as action]
   [metabase.analytics-interface.core :as analytics]
   [metabase.api.open-api :as open-api]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.content-verification.models.moderation-review :as moderation-review]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.indexed-entities.models.model-index :as model-index]
   [metabase.legacy-mbql.normalize :as mbql.normalize]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.util :as perms-util]
   [metabase.queries.models.card :as card]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.search.api :as search.api]
   [metabase.search.appdb.core :as search.engines.appdb]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.config :as search.config]
   [metabase.search.core :as search]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.segments.models.segment :as segment]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :test-users-personal-collections))

(comment
  ;; We need this to ensure the engine hierarchy is registered
  search.engines.appdb/keep-me)

(set! *warn-on-reflection* true)

(def ^:private default-collection {:id false :name nil :authority_level nil :type nil})

(use-fixtures :each (fn [thunk] (binding [search.ingestion/*force-sync* true]
                                  (search.tu/with-appdb-search-if-available-otherwise-legacy (thunk)))))

(def ^:private default-search-row
  {:archived                   false
   :dashboard                  nil
   :effective_location         nil
   :location                   nil
   :bookmark                   false
   :collection                 default-collection
   :collection_authority_level nil
   :collection_position        nil
   :context                    nil
   :created_at                 true
   :creator_common_name        nil
   :creator_id                 false
   :dashboardcard_count        nil
   :database_name              nil
   :description                nil
   :display                    nil
   :id                         true
   :initial_sync_status        nil
   :model_name                 nil
   :moderated_status           nil
   :last_editor_common_name    nil
   :last_editor_id             false
   :last_edited_at             false
   :pk_ref                     nil
   :table_description          nil
   :table_display_name         nil
   :table_id                   false
   :table_name                 nil
   :table_schema               nil
   :updated_at                 true})

(defn- table-count-definition
  "A full query on `table-id` in database `db-id` with a count aggregation."
  [db-id table-id]
  (let [mp (lib-be/application-database-metadata-provider db-id)]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/aggregate (lib/count)))))

(defn- table-search-results
  "Segments come back with information about their Tables as of 0.33.0. The `model-defaults` for Segment
  put them in the `:checkins` Table."
  []
  (merge
   {:table_id true, :database_id true}
   (t2/select-one [:model/Table [:name :table_name] [:schema :table_schema]
                   [:display_name :table_display_name] [:description :table_description]]
                  :id (mt/id :checkins))))

(defn- clean-result [result]
  (cond-> (dissoc (u/remove-nils result) :database_id :table_id :last_editor_id :last_edited_at
                  :creator_common_name :creator_id
                  ;; Metabot curation signals now ride in search results: curated on every model, and
                  ;; table data_layer (a DB-specific default: nil on H2 vs "internal" on MySQL/MariaDB) —
                  ;; both incidental to these assertions.
                  :curated
                  :data_layer
                  ;; false for new search segments... not sure why
                  :created_at)
    (false? (:model_id result))
    (dissoc :model_id)
    (false? (:model_index_id result))
    (dissoc :model_index_id)))

(defn- cleaned-results [results]
  ;; WIP need to get these fields matching
  (sort-by (juxt :model :name)
           (map clean-result
                results)))

(defn- make-result
  [name & kvs]
  (apply assoc default-search-row :name name kvs))

(def ^:private test-collection (make-result "collection test collection"
                                            :bookmark false
                                            :model "collection"
                                            ;; TODO the default-collection data for this doesn't make sense:
                                            :collection (assoc default-collection :id true :name true)
                                            :effective_location "/"
                                            :location "/"
                                            :updated_at false
                                            :type nil
                                            :can_write true))

(def ^:private action-model-params {:name "ActionModel", :type :model})

(defn- default-search-results []
  (cleaned-results
   [(make-result "dashboard test dashboard"
                 :model "dashboard"
                 :bookmark false
                 :creator_id true
                 :creator_common_name
                 "Rasta Toucan"
                 :can_write true)
    test-collection
    (make-result "card test card"
                 :model               "card"
                 :bookmark            false
                 :dashboardcard_count 0
                 :creator_id          true
                 :creator_common_name "Rasta Toucan"
                 :display             "table"
                 :can_write           true
                 :display_type        "table"
                 :query_type          "native")
    (make-result "dataset test dataset"
                 :model               "dataset"
                 :bookmark            false
                 :dashboardcard_count 0
                 :creator_id          true
                 :creator_common_name "Rasta Toucan"
                 :display             "table"
                 :can_write           true
                 :display_type        "table"
                 :query_type          "native")
    (make-result "action test action"
                 :model               "action"
                 :model_name          (:name action-model-params)
                 :model_id            true
                 :database_id         true
                 :creator_id          true
                 :creator_common_name "Rasta Toucan")
    (make-result "metric test metric"
                 :model               "metric"
                 :bookmark            false
                 :dashboardcard_count 0
                 :creator_id          true
                 :creator_common_name "Rasta Toucan"
                 :display             "table"
                 :can_write           true
                 :display_type        "table"
                 :query_type          "native")
    (merge
     (make-result "segment test segment"
                  :model "segment"
                  :description "Lookin' for a blueberry"
                  :creator_id true
                  :creator_common_name "Rasta Toucan")
     (table-search-results))
    (merge
     (make-result "measure test measure"
                  :model "measure"
                  :creator_id true
                  :creator_common_name "Rasta Toucan")
     (table-search-results))]))

(defn- default-table-scoped-results
  "Return search results for models that are scoped to tables (not collections) - segments and measures."
  []
  (filter (comp #{"segment" "measure"} :model) (default-search-results)))

(defn- default-archived-results []
  (for [result (default-search-results)
        :when (false? (:archived result))]
    (cond-> result
      true (assoc :archived true)
      (= (:model result) "collection") (assoc :effective_location (collection/trash-path)
                                              :collection (assoc default-collection :id true :name true :type "trash")))))

(defn- on-search-types [model-set f coll]
  (for [search-item coll]
    (if (contains? model-set (:model search-item))
      (f search-item)
      search-item)))

(defn- default-results-with-collection []
  (on-search-types #{"dashboard" "pulse" "card" "dataset" "metric" "action"}
                   #(assoc % :collection {:id true,
                                          :name (if (= (:model %) "action") nil true)
                                          :authority_level nil
                                          :type nil})
                   (default-search-results)))

(defn- do-with-search-items! [search-string in-root-collection? f]
  (let [;; Create the shared test database before the cleanup scope for temporary databases.
        database-id   (mt/id)
        data-map      (fn [instance-name]
                        {:name (format instance-name search-string)})
        coll-data-map (fn [instance-name collection]
                        (merge (data-map instance-name)
                               (when-not in-root-collection?
                                 {:collection_id (u/the-id collection)})))]
    (search.tu/with-temp-index-table
      (mt/with-model-cleanup [:model/Action :model/Dashboard :model/Segment :model/Measure :model/Table :model/Database
                              :model/Card :model/Collection]
        (let [[coll]                         (collection/create-collections! [(data-map "collection %s collection")])
              query                          (lib/native-query (mt/metadata-provider) "SELECT 1")
              card-row                       {:creator_id             (mt/user->id :rasta)
                                              :database_id            database-id
                                              :dataset_query          query
                                              :display                :table
                                              :visualization_settings {}}
              [action-model card dataset metric]
              (card/create-cards!
               [(merge card-row
                       action-model-params
                       (when-not in-root-collection?
                         {:collection_id (u/the-id coll)}))
                (merge card-row (coll-data-map "card %s card" coll))
                (merge card-row (coll-data-map "dataset %s dataset" coll) {:type :model})
                (merge card-row (coll-data-map "metric %s metric" coll) {:type :metric})])
              [action]                       (action/create-actions!
                                              [(merge (dissoc (mt/with-temp-defaults :model/Action) :entity_id)
                                                      (data-map "action %s action")
                                                      {:type          :query
                                                       :model_id      (u/the-id action-model)
                                                       :database_id   database-id
                                                       :dataset_query (lib/native-query (mt/metadata-provider)
                                                                                        "SELECT * FROM venues")})])
              [{db-id :id :as db}]           (database/create-databases!
                                              [(merge (mt/with-temp-defaults :model/Database)
                                                      (data-map "database %s database"))])
              [table]                        (table/create-tables!
                                              [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at)
                                                      (data-map "database %s database")
                                                      {:db_id db-id})])
              [dashboard]                    (dashboard/create-dashboards!
                                              [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at :entity_id)
                                                      (coll-data-map "dashboard %s dashboard" coll))])
              [segment]                      (segment/create-segments!
                                              [(merge (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id)
                                                      (data-map "segment %s segment"))])
              [measure]                      (measure/create-measures!
                                              [(merge (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id)
                                                      (data-map "measure %s measure"))])]
          (f {:action     action
              :collection coll
              :card       card
              :database   db
              :dataset    dataset
              :dashboard  dashboard
              :metric     metric
              :table      table
              :segment    segment
              :measure    measure}))))))

(defmacro ^:private with-search-items-in-root-collection [search-string & body]
  `(do-with-search-items! ~search-string true (fn [~'_] ~@body)))

(defmacro ^:private with-search-items-in-collection [created-items-sym search-string & body]
  `(do-with-search-items! ~search-string false (fn [~created-items-sym] ~@body)))

(def ^:private ^:dynamic *search-request-results-database-id*
  "Filter out all results from `search-request` that don't have this Database ID. Default: the default H2 `test-data`
  Database. Other results are filtered out so these tests can be ran from the REPL without the presence of other
  Databases causing the tests to fail."
  mt/id)

(def ^:private remove-databases
  "Remove DBs from the results, which is useful since test databases unrelated to this suite can pollute the results"
  (partial remove #(= (:model %) "database")))

(defn- process-raw-data [raw-data keep-database-id]
  (for [result raw-data
        ;; filter out any results not from the usual test data DB (e.g. results from other drivers)
        :when  (contains? #{keep-database-id nil} (:database_id result))]
    (-> result
        mt/boolean-ids-and-timestamps
        (update-in [:collection :name] #(some-> % string?))
        ;; `:scores` is just used for debugging and would be a pain to match against.
        (dissoc :scores))))

(defn- push-revision-and-reindex!
  "Record a Revision of an entity as a write of it by a user does, with the reindex of its document the write makes."
  [{:keys [entity id] :as info}]
  (revisions.tu/push-revision! info)
  (search/update! (t2/instance entity {:id id}) true))

(defn- make-search-request [user-kwd params]
  (apply mt/user-http-request user-kwd :get 200 "search" params))

(defn- search-request-data-with [xf user-kwd & params]
  (let [raw-results-data (:data (make-search-request user-kwd params))
        keep-database-id (if (fn? *search-request-results-database-id*)
                           (*search-request-results-database-id*)
                           *search-request-results-database-id*)]
    (if (:error raw-results-data)
      raw-results-data
      (vec (xf (process-raw-data raw-results-data keep-database-id))))))

(defn- search-request-with [xf user-kwd & params]
  (let [raw-results      (make-search-request user-kwd params)
        keep-database-id (if (fn? *search-request-results-database-id*)
                           (*search-request-results-database-id*)
                           *search-request-results-database-id*)]
    (if (:error (:data raw-results))
      raw-results
      (update raw-results :data
              (fn [raw-data]
                (vec (xf (process-raw-data raw-data keep-database-id))))))))

(defn- search-request
  [& args]
  (apply search-request-with (comp cleaned-results remove-databases) args))

(defn- search-request-data
  "Gets just the data elements of the search"
  [& args]
  (apply search-request-data-with (comp cleaned-results remove-databases) args))

(defn- unsorted-search-request-data
  [& args]
  (map clean-result (apply search-request-data-with identity args)))

(deftest search-policy-lookups-test
  (mt/with-test-user :rasta
    (let [calls (atom #{})
          check (fn [policy] #(do (swap! calls conj policy) false))]
      (mt/with-dynamic-fn-redefs [perms-util/impersonated-user? (check :impersonation)
                                  perms-util/sandboxed-user?    (check :sandbox)
                                  perms-util/routed-user?       (check :routing)]
        (#'search.api/params->search-context {:models ["card" "dashboard"]})
        (is (empty? @calls))
        (doseq [params [{}
                        {:models []}
                        {:models ["card" "indexed-entity"]}
                        {:models ["card"], :calculate_available_models true}
                        {:models ["card"], :expected_result_type       "dashboard"}]]
          (reset! calls #{})
          (#'search.api/params->search-context params)
          (is (= #{:impersonation :routing :sandbox} @calls) (str params)))))))

(deftest context-param-test
  (testing "context is an enum parameter that defaults to :api"
    (testing "a missing context is accepted and resolves to :api"
      (let [captured (atom nil)]
        (mt/with-dynamic-fn-redefs [search/search (fn [search-ctx]
                                                    (reset! captured search-ctx)
                                                    {:data [] :total 0 :engine "test"})]
          (is (=? {:engine string?}
                  (mt/user-http-request :crowberto :get 200 "search" :q "x"))))
        (is (= :api (:context @captured)))))
    (testing "an unknown context value is rejected"
      (is (=? {:errors {:context #"enum of.*"}}
              (mt/user-http-request :crowberto :get 400 "search" :q "x" :context "bogus"))))
    (testing "a known context value is accepted"
      (is (=? {:engine string?}
              (mt/user-http-request :crowberto :get 200 "search" :q "x" :context "search-app"))))))

(deftest removed-temporal-params-ignored-test
  (testing "the removed has_temporal_dim / non_temporal_dim_ids params are silently ignored"
    ;; Stale FE bundles may still send these during rolling deploys; the request schema is an open map,
    ;; so they pass validation and never reach the search context.
    (let [captured (atom nil)]
      (mt/with-dynamic-fn-redefs [search/search (fn [search-ctx]
                                                  (reset! captured search-ctx)
                                                  {:data [] :total 0 :engine "test"})]
        (is (=? {:engine string?}
                (mt/user-http-request :crowberto :get 200 "search"
                                      :q "x"
                                      :has_temporal_dim "true"
                                      :non_temporal_dim_ids "[1,2]"))))
      (is (not (contains? @captured :has-temporal-dim)))
      (is (not (contains? @captured :non-temporal-dim-ids))))))

(deftest search-operation-metrics-test
  (mt/with-prometheus-system! [_ system]
    (mt/with-dynamic-fn-redefs [search/search (fn [{:keys [search-string telemetry-caller]}]
                                                (is (= :api telemetry-caller))
                                                (case search-string
                                                  "invalid" (throw (ex-info "Invalid search" {:status-code 400}))
                                                  "broken"  (throw (ex-info "Broken search" {}))
                                                  {:data [], :total 0, :engine "test"}))]
      (mt/user-http-request :crowberto :get 200 "search" :q "orders")
      (mt/user-http-request :crowberto :get 400 "search" :q "invalid")
      (mt/user-http-request :crowberto :get 500 "search" :q "broken")
      (is (= 3.0 (:count (mt/metric-value system :metabase-search/operation-duration-ms {:caller "api"}))))
      (doseq [outcome ["success" "rejected" "error"]]
        (is (= 1.0 (mt/metric-value system :metabase-search/operations {:caller "api", :outcome outcome})))))))

(deftest explicit-engine-validation-test
  (testing "an explicit search_engine that cannot serve returns a 400 naming the reason"
    (testing "unknown engine"
      (is (= "Unknown search engine: elastic"
             (mt/user-http-request :crowberto :get 400 "search" :q "x" :search_engine "elastic"))))
    (testing "known engine that this instance does not support"
      (is (= "Search engine semantic is not supported on this instance"
             (mt/user-http-request :crowberto :get 400 "search" :q "x" :search_engine "semantic"))))
    (testing "a malformed engine value is rejected, not treated as absent"
      (is (= "Unknown search engine: search.engine/"
             (mt/user-http-request :crowberto :get 400 "search" :q "x" :search_engine "search.engine/"))))
    (when (search.engine/supported-engine? :search.engine/appdb)
      (testing "supported engine that is neither the default nor an additional engine"
        ;; Checked below the HTTP layer: this namespace's :each fixture pins the default engine to appdb,
        ;; so no engine can be made inactive in a real request here.
        (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [])]
          (is (thrown-with-msg? Exception
                                #"not enabled"
                                (#'search.api/check-engine-serves! :search.engine/appdb)))))))
  (testing "a servable explicit engine is accepted"
    (is (=? {:engine "search.engine/in-place"}
            (mt/user-http-request :crowberto :get 200 "search" :q "x" :search_engine "in-place"))))
  (testing "a blank engine is treated as absent"
    (is (=? {:engine string?}
            (mt/user-http-request :crowberto :get 200 "search" :q "x" :search_engine ""))))
  (testing "the fully qualified form the API returns in :engine is accepted"
    (is (=? {:engine "search.engine/in-place"}
            (mt/user-http-request :crowberto :get 200 "search" :q "x" :search_engine "search.engine/in-place"))))
  (testing "a repeated search_engine param fails validation rather than erroring"
    (is (=? {:errors {:search_engine some?}}
            (mt/user-http-request :crowberto :get 400 "search" :q "x" :search_engine ["appdb" "in-place"])))))

(def ^:private engine-cookie-name @#'search.api/engine-cookie-name)

(deftest engine-cookie-staleness-test
  (testing "a cookie engine that can still serve is honored"
    ;; in-place serves on every app db
    (is (= "in-place" (#'search.api/cookie-engine {:cookies {engine-cookie-name {:value "in-place"}}}))))
  (testing "a cookie engine that cannot serve degrades to the default"
    ;; appdb is either unsupported on this app db, or supported with no maintained index
    (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [])]
      (is (nil? (#'search.api/cookie-engine {:cookies {engine-cookie-name {:value "appdb"}}})))))
  (testing "an unknown cookie engine degrades to the default"
    (is (nil? (#'search.api/cookie-engine {:cookies {engine-cookie-name {:value "wut"}}})))))

(deftest engine-cookie-request-test
  (let [pinned {:request-options {:cookies {engine-cookie-name {:value "in-place"}}}}]
    (testing "a pinned engine cookie selects the engine"
      (is (=? {:engine "search.engine/in-place"}
              (mt/user-http-request :crowberto :get 200 "search" pinned :q "x"))))
    (testing "an explicit blank search_engine unpins: the cookie is ignored and the default serves"
      (is (=? {:engine (u/qualified-name (search.engine/default-engine))}
              (mt/user-http-request :crowberto :get 200 "search" pinned :q "x" :search_engine ""))))))

(deftest engine-cookie-round-trip-test
  ;; The in-process client is required here: it runs the handler on the test thread, inside the fixture's
  ;; engine and index bindings.
  (let [cookie-pattern (re-pattern (str (java.util.regex.Pattern/quote engine-cookie-name) "=([^;]*)"))
        engine-cookie  (fn [response]
                         (some #(second (re-find cookie-pattern %))
                               (u/one-or-many (get-in response [:headers "Set-Cookie"]))))]
    (testing "an explicit engine pins: the response sets the engine cookie"
      (let [response (mt/user-http-request-full-response :crowberto :get 200 "search" :q "x" :search_engine "in-place")]
        (is (= "in-place" (engine-cookie response)))
        (is (=? {:engine "search.engine/in-place"} (:body response)))))
    (testing "a request carrying the cookie serves the pinned engine"
      (is (=? {:engine "search.engine/in-place"}
              (mt/user-http-request :crowberto :get 200 "search"
                                    {:request-options {:cookies {engine-cookie-name {:value "in-place"}}}}
                                    :q "x"))))
    (testing "a blank explicit engine unpins: the response deletes the cookie and the default serves"
      (let [response (mt/user-http-request-full-response :crowberto :get 200 "search"
                                                         {:request-options {:cookies {engine-cookie-name {:value "in-place"}}}}
                                                         :q "x" :search_engine "")]
        (is (= "" (engine-cookie response)))
        (is (str/includes? (str/join " " (u/one-or-many (get-in response [:headers "Set-Cookie"])))
                           "Max-Age=0"))
        (is (=? {:engine (u/qualified-name (search.engine/default-engine))} (:body response)))))))

(deftest vector-search-knobs-test
  (testing "the vector-search tuning/diagnostic knobs are admin-only"
    (doseq [[param value] {:vector_search_strategy        "brute-force"
                           :vector_search_ef_search       100
                           :vector_search_max_scan_tuples 50000
                           :vector_search_explain         false}]
      (testing param
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403 "search" :q "x" param value))))))
  (testing "an admin's knobs thread through into the search context"
    (let [captured (atom nil)]
      (mt/with-dynamic-fn-redefs [search/search (fn [search-ctx]
                                                  (reset! captured search-ctx)
                                                  {:data [] :total 0 :engine "test"})]
        (mt/user-http-request :crowberto :get 200 "search" :q "x"
                              :vector_search_strategy "hnsw-iterative-strict"
                              :vector_search_ef_search 100
                              :vector_search_max_scan_tuples 50000
                              :vector_search_explain true)
        (is (=? {:vector-search {:strategy        :hnsw-iterative-strict
                                 :ef-search       100
                                 :max-scan-tuples 50000
                                 :explain?        true}}
                @captured))
        (testing "absent knobs stay absent, so the semantic engine falls back to its setting defaults"
          (mt/user-http-request :crowberto :get 200 "search" :q "x")
          (is (not (contains? @captured :vector-search)))))))
  (testing "values outside pgvector's GUC ranges are rejected up front"
    (is (=? {:errors {:vector_search_ef_search some?}}
            (mt/user-http-request :crowberto :get 400 "search" :q "x" :vector_search_ef_search 2000)))))

(deftest basic-test
  (testing "Basic search, should find 1 of each entity type, all items in the root collection"
    (with-search-items-in-root-collection "test"
      (is (= (default-search-results)
             (search-request-data :crowberto :q "test"))))))

(deftest basic-test-2
  (testing "Basic search should only return substring matches"
    (with-search-items-in-root-collection "test"
      (with-search-items-in-root-collection "something different"
        (is (= (default-search-results)
               (search-request-data :crowberto :q "test")))))))

(deftest basic-test-3
  (testing "It prioritizes exact matches"
    (with-search-items-in-root-collection "test"
      (with-redefs [search.config/*db-max-results* 1]
        (is (= (cleaned-results [test-collection])
               (search-request-data :crowberto :q "test collection")))))))

(deftest basic-test-4
  (testing "It limits matches properly"
    (with-search-items-in-root-collection "test"
      (is (>= 2 (count (search-request-data :crowberto :q "test" :limit "2" :offset "0")))))))

(deftest basic-test-5
  (testing "It offsets matches properly"
    (with-search-items-in-root-collection "test"
      (is (<= 4 (count (search-request-data :crowberto :q "test" :limit "100" :offset "2")))))))

(deftest basic-test-6
  (testing "It offsets without limit properly"
    (with-search-items-in-root-collection "test"
      (is (<= 5 (count (search-request-data :crowberto :q "test" :offset "2")))))))

(deftest basic-test-7
  (testing "It limits without offset properly"
    (with-search-items-in-root-collection "test"
      (is (>= 2 (count (search-request-data :crowberto :q "test" :limit "2")))))))

(deftest basic-test-8
  (testing "It subsets matches for model"
    (with-search-items-in-root-collection "test"
      (is (= 0 (count (search-request-data :crowberto :q "test" :models "database"))))
      (is (= 1 (count (search-request-data :crowberto :q "test" :models "database" :models "card")))))))

(deftest basic-test-9
  (testing "It distinguishes datasets from cards"
    (with-search-items-in-root-collection "test"
      (let [results (search-request-data :crowberto :q "test" :models "dataset")]
        (is (= 1 (count results)))
        (is (= "dataset" (-> results first :model))))
      (let [results (search-request-data :crowberto :q "test" :models "card")]
        (is (= 1 (count results)))
        (is (= "card" (-> results first :model)))))))

(deftest basic-test-10
  (testing "It returns limit and offset params in return result"
    (with-search-items-in-root-collection "test"
      (is (= 2 (:limit (search-request :crowberto :q "test" :limit "2" :offset "3"))))
      (is (= 3 (:offset (search-request :crowberto :q "test" :limit "2" :offset "3")))))))

(deftest custom-engine-test
  (when (search/supports-index?)
    (testing "It can use an alternate search engine"
      (search/init-index! {:force-reset? false :re-populate? false})
      (with-search-items-in-root-collection "test"
        (let [resp (search-request :crowberto :q "test" :search_engine "appdb" :limit 1)]
          ;; The index is not populated here, so there's not much interesting to assert.
          (is (= "search.engine/appdb" (:engine resp))))))
    (testing "It normalizes the old search engine name, e.g. for old cookies"
      (search/init-index! {:force-reset? false :re-populate? false})
      (with-search-items-in-root-collection "test"
        (let [resp (search-request :crowberto :q "test" :search_engine "fulltext" :limit 1)]
          (is (= "search.engine/appdb" (:engine resp))))))
    (testing "It rejects an unknown search engine"
      (is (= "Unknown search engine: wut"
             (mt/user-http-request :crowberto :get 400 "search" :q "test" :search_engine "wut" :limit 1))))))

(defn- get-available-models [& args]
  (disj
   (set
    (:available_models
     (apply mt/user-http-request :crowberto :get 200 "search" :calculate_available_models true args)))
   ;; due to test contamination sometimes documents appear here, so just remove them.
   "document"))

(deftest archived-models-test
  (testing "It returns some stuff when you get results"
    (with-search-items-in-root-collection "test"
      ;; sometimes there is a "table" in these responses. might be do to garbage in CI
      (is (set/subset? #{"dashboard" "dataset" "segment" "collection" "database" "metric" "card"}
                       (get-available-models :q "test")))))
  (testing "It returns nothing if there are no results"
    (with-search-items-in-root-collection "test"
      (is (= #{} (get-available-models :q "noresults"))))))

(deftest ^:synchronized available-models-test
  ;; Porting these tests over earlier
  (let [search-term "query-model-set"]
    (with-search-items-in-root-collection search-term
      (testing "should returns a list of models that search result will return"
        (is (= #{"dashboard" "table" "dataset" "segment" "measure" "collection" "database" "action" "metric" "card"}
               (get-available-models)))
        (is (= #{"dashboard" "table" "dataset" "segment" "measure" "collection" "database" "action" "metric" "card"}
               (get-available-models :q search-term))))
      (testing "return a subset of model for created-by filter"
        (is (= #{"dashboard" "dataset" "card" "metric" "action" "measure" "segment"}
               (get-available-models :q search-term :created_by (mt/user->id :rasta)))))
      (testing "return a subset of model for verified filter"
        (mt/with-model-cleanup [:model/Card]
          (let [[{v-card-id :id} {v-model-id :id} {v-metric-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                                           :database_id (mt/id)
                                                                                           :display :table
                                                                                           :visualization_settings {}
                                                                                           :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                           :name (format "%s Verified Card" search-term)} {:creator_id (mt/user->id :rasta)
                                                                                                                                           :database_id (mt/id)
                                                                                                                                           :display :table
                                                                                                                                           :visualization_settings {}
                                                                                                                                           :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                           :name (format "%s Verified Model" search-term) :type :model} {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                         :database_id (mt/id)
                                                                                                                                                                                                         :display :table
                                                                                                                                                                                                         :visualization_settings {}
                                                                                                                                                                                                         :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                         :name (format "%s Verified Metric" search-term) :type :metric}])]
            (mt/with-temp [:model/Collection {_v-coll-id :id} {:name (format "%s Verified Collection" search-term) :authority_level "official"}]
              (testing "when has both :content-verification features"
                (mt/with-premium-features #{:content-verification}
                  (mt/with-verified! {:card [v-card-id v-model-id v-metric-id]}
                    (is (= #{"card" "dataset" "metric"}
                           (get-available-models :q search-term :verified true))))))
              (testing "when has :content-verification feature only"
                (mt/with-premium-features #{:content-verification}
                  (mt/with-verified! {:card [v-card-id]}
                    (is (= #{"card"}
                           (get-available-models :q search-term :verified true))))))))))
      (testing "return a subset of model for created_at filter"
        (is (= #{"dashboard" "table" "dataset" "collection" "database" "action" "card" "metric" "measure"}
               (get-available-models :q search-term :created_at "today"))))
      (testing "return a subset of model for search_native_query filter"
        (is (= #{"dataset" "action" "card" "metric"}
               (get-available-models :q search-term :search_native_query true)))))))

(def ^:private dashboard-count-results
  (letfn [(make-card [dashboard-count]
            (make-result (str "dashboard-count " dashboard-count) :dashboardcard_count dashboard-count,
                         :model "card", :bookmark false :creator_id true :creator_common_name "Rasta Toucan"
                         :display "table" :display_type "table" :can_write true
                         :query_type "native"))]
    (set [(make-card 5)
          (make-card 3)
          (make-card 0)])))

(deftest dashboard-count-test
  (testing "It sorts by dashboard count"
    (mt/with-model-cleanup [:model/Card]
      (let [[{card-id-3 :id} {card-id-5 :id} _] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                      :database_id (mt/id)
                                                                      :display :table
                                                                      :visualization_settings {}
                                                                      :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                      :name "dashboard-count 3"} {:creator_id (mt/user->id :rasta)
                                                                                                  :database_id (mt/id)
                                                                                                  :display :table
                                                                                                  :visualization_settings {}
                                                                                                  :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                  :name "dashboard-count 5"} {:creator_id (mt/user->id :rasta)
                                                                                                                              :database_id (mt/id)
                                                                                                                              :display :table
                                                                                                                              :visualization_settings {}
                                                                                                                              :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                              :name "dashboard-count 0"}])]
        (mt/with-temp [:model/Dashboard {dash-id :id} {} :model/DashboardCard _ {:card_id card-id-3 :dashboard_id dash-id} :model/DashboardCard _ {:card_id card-id-3 :dashboard_id dash-id} :model/DashboardCard _ {:card_id card-id-3 :dashboard_id dash-id} :model/DashboardCard _ {:card_id card-id-5 :dashboard_id dash-id} :model/DashboardCard _ {:card_id card-id-5 :dashboard_id dash-id} :model/DashboardCard _ {:card_id card-id-5 :dashboard_id dash-id} :model/DashboardCard _ {:card_id card-id-5 :dashboard_id dash-id} :model/DashboardCard _ {:card_id card-id-5 :dashboard_id dash-id}]
          ;; We do not synchronously update dashboard count
          (search.tu/sync-reindex!)
          (testing "and the in-place engine, which serves when appdb is not supported, returns no query type"
            (is (= (sort-by :dashboardcard_count
                            (cond->> (cleaned-results dashboard-count-results)
                              (not (search.engine/supported-engine? :search.engine/appdb))
                              (map #(dissoc % :query_type))))
                   (sort-by :dashboardcard_count (unsorted-search-request-data :rasta :q "dashboard-count"))))))))))

(deftest moderated-status-test
  (let [search-term "moderated-status-test"]
    (mt/with-model-cleanup [:model/Card]
      (let [[{card-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                  :database_id (mt/id)
                                                  :display :table
                                                  :visualization_settings {}
                                                  :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                  :name "moderated-status-test"}])]
        ;; an item could have multiple moderation-review, and it's current status is defined as
        ;; moderation-review.most_recent, so we creates multiple moderation review here to make sure
        ;; test result return the most recent status and don't duplicate the result
        (doseq [status ["verified" nil "verified"]]
          (moderation-review/create-moderation-reviews! [{:moderated_item_id   card-id
                                                          :moderated_item_type "card"
                                                          :moderator_id        (mt/user->id :crowberto)
                                                          :status              status}]))
        (is (=? [{:id               card-id
                  :model            "card"
                  :moderated_status "verified"}]
                (:data (mt/user-http-request :crowberto :get 200 "search" :q search-term))))))))

(deftest archived-permissions-test
  (testing "Users without perms for a collection can't see search results that were trashed from that collection"
    (let [search-name (random-uuid)
          named       #(str search-name "-" %)
          results     (fn [user] (:data (mt/user-http-request user :get 200 "/search" :archived true :q search-name)))]
      (mt/with-temp [:model/Collection {parent-id :id} {}
                     :model/Dashboard  {dash :id}      {:collection_id parent-id, :name (named "dashboard")}]
        (mt/with-model-cleanup [:model/Card]
          (let [card-row                 {:creator_id             (mt/user->id :rasta)
                                          :database_id            (mt/id)
                                          :display                :table
                                          :visualization_settings {}
                                          :collection_id          parent-id
                                          :dataset_query          (lib/native-query (mt/metadata-provider) "select 1")}
                [{card :id} {model :id}] (card/create-cards! [(assoc card-row :name (named "card"))
                                                              (assoc card-row :type :model :name (named "model"))])
                expected                 #{["dashboard" dash] ["card" card] ["dataset" model]}]
            (mt/with-full-data-perms-for-all-users!
              (perms/revoke-collection-permissions! (perms/all-users-group) parent-id)
              (testing "sanity check: before archiving, we can't see these items"
                (is (= [] (results :rasta))))
              (mt/user-http-request :crowberto :put 200 (str "dashboard/" (u/the-id dash)) {:archived true})
              (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id card)) {:archived true})
              (mt/user-http-request :crowberto :put 200 (str "card/" (u/the-id model)) {:archived true})
              (testing "after archiving, we still can't see these items"
                (is (= [] (results :rasta))))
              (testing "An admin sees all three items in the Trash"
                (let [items (results :crowberto)]
                  (is (= expected (into #{} (map (juxt :model :id)) items)))
                  (is (= #{(collection/trash-collection-id)} (set (map (comp :id :collection) items))))))
              (testing "if we are granted permissions on the original collection, we can see the trashed items"
                (perms/grant-collection-readwrite-permissions! (perms/all-users-group) parent-id)
                (is (= expected (into #{} (map (juxt :model :id)) (results :rasta))))))))))))

(deftest permissions-test
  (testing (str "Ensure that users without perms for the root collection don't get results NOTE: Segments and "
                "Measures don't have collections, so they'll be returned")
    (mt/with-non-admin-groups-no-root-collection-perms
      (with-search-items-in-root-collection "test"
        (mt/with-full-data-perms-for-all-users!
          (is (= (default-table-scoped-results)
                 (search-request-data :rasta :q "test"))))))))

(deftest permissions-test-2
  (testing "Users that have root collection permissions should get root collection search results"
    (mt/with-non-admin-groups-no-root-collection-perms
      (with-search-items-in-root-collection "test"
        (mt/with-full-data-perms-for-all-users!
          (mt/with-temp [:model/PermissionsGroup           group {}
                         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta), :group_id (u/the-id group)}]
            (perms/grant-permissions! group (perms/collection-read-path {:metabase.collections.models.collection.root/is-root? true}))
            (is (mt/ordered-subset? (->> (default-search-results)
                                         (remove (comp #{"collection"} :model))
                                         (map #(cond-> %
                                                 (contains? #{"dashboard" "card" "dataset" "metric"} (:model %))
                                                 (assoc :can_write false))))
                                    (search-request-data :rasta :q "test")))))))))

(deftest permissions-test-3
  (testing "Users without root collection permissions should still see other collections they have access to"
    (mt/with-non-admin-groups-no-root-collection-perms
      (with-search-items-in-collection {:keys [collection]} "test"
        (with-search-items-in-root-collection "test2"
          (mt/with-temp [:model/PermissionsGroup           group {}
                         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta), :group_id (u/the-id group)}]
            (mt/with-full-data-perms-for-all-users!
              (perms/grant-collection-read-permissions! group (u/the-id collection))
              (is (=? (->> (default-results-with-collection)
                           (map #(cond-> %
                                   (contains? #{"collection" "dashboard" "card" "dataset" "metric"} (:model %))
                                   (assoc :can_write false)))
                           (concat (map #(merge default-search-row % (table-search-results))
                                        [{:name "segment test2 segment", :description "Lookin' for a blueberry",
                                          :model "segment" :creator_id true :creator_common_name "Rasta Toucan"}
                                         {:name "measure test2 measure", :model "measure"}]))
                           ;; This reverse is hokey; it's because the test2 results happen to come first in the API response
                           reverse
                           cleaned-results)
                      (search-request-data :rasta :q "test"))))))))))

(deftest permissions-test-4
  (testing (str "Users with root collection permissions should be able to search root collection data long with "
                "collections they have access to")
    (mt/with-non-admin-groups-no-root-collection-perms
      (with-search-items-in-collection {:keys [collection]} "test"
        (with-search-items-in-root-collection "test2"
          (mt/with-temp [:model/PermissionsGroup           group {}
                         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id (u/the-id group)}]
            (mt/with-full-data-perms-for-all-users!
              (perms/grant-permissions! group (perms/collection-read-path {:metabase.collections.models.collection.root/is-root? true}))
              (perms/grant-collection-read-permissions! group collection)
              (is (mt/ordered-subset? (->> (default-results-with-collection)
                                           (concat (->> (default-search-results)
                                                        (remove #(= "collection" (:model %)))
                                                        (map #(update % :name str/replace "test" "test2"))))
                                           (map #(cond-> %
                                                   (contains? #{"collection" "dashboard" "card" "dataset" "metric"} (:model %))
                                                   (assoc :can_write false)))
                                           reverse
                                           cleaned-results)
                                      (search-request-data :rasta :q "test"))))))))))

(deftest permissions-test-5
  (testing "Users with access to multiple collections should see results from all collections they have access to"
    (with-search-items-in-collection {coll-1 :collection} "test"
      (with-search-items-in-collection {coll-2 :collection} "test2"
        (mt/with-temp [:model/PermissionsGroup           group {}
                       :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id (u/the-id group)}]
          (mt/with-full-data-perms-for-all-users!
            (perms/grant-collection-read-permissions! group (u/the-id coll-1))
            (perms/grant-collection-read-permissions! group (u/the-id coll-2))
            (is (mt/ordered-subset? (cleaned-results
                                     (reverse
                                      (into
                                       (default-results-with-collection)
                                       (map (fn [row] (update row :name #(str/replace % "test" "test2")))
                                            (default-results-with-collection)))))
                                    (search-request-data :rasta :q "test")))))))))

(deftest permissions-test-6
  (testing "User should only see results in the collection they have access to"
    (mt/with-non-admin-groups-no-root-collection-perms
      (with-search-items-in-collection {coll-1 :collection} "test"
        (with-search-items-in-collection _ "test2"
          (mt/with-full-data-perms-for-all-users!
            (mt/with-temp [:model/PermissionsGroup           group {}
                           :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id (u/the-id group)}]
              (perms/grant-collection-read-permissions! group (u/the-id coll-1))
              (is (= (->> (default-results-with-collection)
                          (concat (map #(merge default-search-row % (table-search-results))
                                       [{:name "segment test2 segment" :description "Lookin' for a blueberry" :model "segment"
                                         :creator_id true :creator_common_name "Rasta Toucan"}
                                        {:name "measure test2 measure" :model "measure"}]))
                          (map #(cond-> %
                                  (contains? #{"collection" "dashboard" "card" "dataset" "metric"} (:model %))
                                  (assoc :can_write false)))
                          reverse
                          cleaned-results)
                     (search-request-data :rasta :q "test"))))))))))

(deftest permissions-test-7
  (testing "Segments on tables for which the user does not have access to should not show up in results"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    {table-id :id} {:db_id  db-id
                                                   :schema nil}]
      (mt/with-model-cleanup [:model/Segment]
        (segment/create-segments! [(assoc (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id)
                                          :name       "test segment"
                                          :definition (let [mp (lib-be/application-database-metadata-provider db-id)]
                                                        (-> (lib/query mp (lib.metadata/table mp table-id))
                                                            (lib/filter (lib/= 1 1)))))])
        (mt/with-no-data-perms-for-all-users!
          (is (= []
                 (search-request-data :rasta :q "test"))))))))

(deftest measure-permissions-test
  (testing "Measures on tables for which the user does not have access to should not show up in results"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    {table-id :id} {:db_id  db-id
                                                   :schema nil}]
      (mt/with-model-cleanup [:model/Measure]
        (measure/create-measures! [(assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id)
                                          :name       "test measure"
                                          :definition (table-count-definition db-id table-id))])
        (mt/with-no-data-perms-for-all-users!
          (is (= []
                 (search-request-data :rasta :q "test"))))))))

(deftest permissions-test-8
  (testing "Databases for which the user does not have access to should not show up in results"
    (mt/with-model-cleanup [:model/Database]
      (database/create-databases! [(assoc (mt/with-temp-defaults :model/Database) :name "db-1")
                                   (assoc (mt/with-temp-defaults :model/Database) :name "db-2")])
      (is (set/subset? #{"db-2" "db-1"}
                       (->> (search-request-data-with cleaned-results :rasta :q "db")
                            (map :name)
                            set)))
      (mt/with-no-data-perms-for-all-users!
        (is (nil? ((->> (search-request-data-with cleaned-results :rasta :q "db")
                        (map :name)
                        set)
                   "db-1")))))))

(deftest bookmarks-test
  (testing "Bookmarks are per user, so other user's bookmarks don't cause search results to be altered"
    (with-search-items-in-collection {:keys [card dashboard]} "test"
      (mt/with-temp [:model/CardBookmark      _ {:card_id (u/the-id card)
                                                 :user_id (mt/user->id :rasta)}
                     :model/DashboardBookmark _ {:dashboard_id (u/the-id dashboard)
                                                 :user_id      (mt/user->id :rasta)}]
        (is (= (default-results-with-collection)
               (search-request-data :crowberto :q "test"))))))
  ;; TODO need to isolate these two tests properly, they're sharing  temp index
  (search.tu/sync-reindex!)
  (testing "Basic search, should find 1 of each entity type and include bookmarks when available"
    (with-search-items-in-collection {:keys [card dashboard]} "test"
      (mt/with-temp [:model/CardBookmark      _ {:card_id (u/the-id card)
                                                 :user_id (mt/user->id :crowberto)}
                     :model/DashboardBookmark _ {:dashboard_id (u/the-id dashboard)
                                                 :user_id      (mt/user->id :crowberto)}]
        (is (= (on-search-types #{"dashboard" "card"}
                                #(assoc % :bookmark true)
                                (default-results-with-collection))
               (search-request-data :crowberto :q "test")))))))

(deftest in-place-document-and-exploration-bookmarks-test
  (testing "The in-place engine flags and ranks bookmarked documents and explorations, as appdb does"
    (doseq [[search-model  model             bookmark-model             fk]
            [["document"    :model/Document    :model/DocumentBookmark    :document_id]
             ["exploration" :model/Exploration :model/ExplorationBookmark :exploration_id]]]
      (testing search-model
        (let [search-name (str "in-place bookmarked " search-model)]
          ;; Same name, so the text scores tie, and a tie keeps the older one first. Crowberto bookmarks the newer one.
          (mt/with-temp [model          {older :id} {:name search-name}
                         model          {newer :id} {:name search-name}
                         bookmark-model _           {fk newer, :user_id (mt/user->id :crowberto)}
                         bookmark-model _           {fk older, :user_id (mt/user->id :rasta)}]
            (is (= [[newer true] [older false]]
                   (->> (mt/user-http-request :crowberto :get 200 "search"
                                              :q search-name :models search-model :search_engine "in-place")
                        :data
                        (filter (comp #{older newer} :id))
                        (map (juxt :id :bookmark)))))))))))

(defn- archived [m]
  (assoc m :archived true))

(deftest database-test
  (testing "Should search database names and descriptions"
    (mt/with-model-cleanup [:model/Database]
      (database/create-databases! [(assoc (mt/with-temp-defaults :model/Database) :name "aviaries")
                                   (assoc (mt/with-temp-defaults :model/Database)
                                          :name "user_favorite_places"
                                          :description "Join table between users and their favorite places, which could include aviaries")
                                   (assoc (mt/with-temp-defaults :model/Database)
                                          :name "users"
                                          :description "As it sounds")])
      (letfn [(result [db]
                (merge {:name nil
                        :model "database"
                        :description nil}
                       db))]
        (is (= (cleaned-results
                (map result [{:name "aviaries"}
                             {:name "user_favorite_places"
                              :description "Join table between users and their favorite places, which could include aviaries"}]))
               (map #(select-keys % [:name :model :description])
                    (search-request-data-with cleaned-results :crowberto :q "aviaries"))))))))

(deftest indexed-entity-test
  (testing "Should search indexed entities"
    (mt/dataset airports
      (let [query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :municipality)))]
        (mt/with-model-cleanup [:model/Card]
          (let [[model] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                              :database_id (mt/id)
                                              :display :table
                                              :visualization_settings {}
                                              :name (mt/random-name)
                                              :type          :model
                                              :dataset_query query}])
                model-index (first (model-index/create-model-indexes! [(mt/$ids {:model-id   (:id model)
                                                                                 :pk-ref     $municipality.id
                                                                                 :value-ref  $municipality.name
                                                                                 :creator-id (mt/user->id :rasta)})]))
                relevant    (comp (filter (comp #{(:id model)} :model_id))
                                  (filter (comp #{"indexed-entity"} :model)))
                search!     (fn [search-term]
                              (:data (make-search-request :crowberto [:q search-term])))]
            (model-index/add-values! model-index)
            (is (= #{"Dallas-Fort Worth" "Fort Lauderdale" "Fort Myers"
                     "Fort Worth" "Fort Smith" "Fort Wayne"}
                   (into #{} (comp relevant (map :name)) (search! "fort"))))
            (let [normalize (fn [x] (-> x (update :pk_ref mbql.normalize/normalize) clean-result))]
              (is (=? {"Rome"   {:pk_ref         (mt/$ids $municipality.id)
                                 :name           "Rome"
                                 :model_id       (:id model)
                                 :model_name     (:name model)
                                 :model_index_id (mt/malli=? :int)}}
                      (into {} (comp relevant (map (juxt :name normalize)))
                            (search! "rome")))))))))))

(deftest indexed-entity-perms-test
  (mt/dataset airports
    (let [query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :municipality)))]
      (mt/with-temp [:model/Collection collection {:name     "test"
                                                   :location "/"}]
        (mt/with-model-cleanup [:model/Card]
          (let [[root-model sub-collection-model] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                        :database_id (mt/id)
                                                                        :display :table
                                                                        :visualization_settings {}
                                                                        :name (mt/random-name)
                                                                        :type         :model
                                                                        :dataset_query query
                                                                        :collection_id nil} {:creator_id (mt/user->id :rasta)
                                                                                             :database_id (mt/id)
                                                                                             :display :table
                                                                                             :visualization_settings {}
                                                                                             :name (mt/random-name)
                                                                                             :type          :model
                                                                                             :dataset_query query
                                                                                             :collection_id (u/id collection)}])
                model-index-1 (first (model-index/create-model-indexes! [(mt/$ids {:model-id   (:id root-model)
                                                                                   :pk-ref     $municipality.id
                                                                                   :value-ref  $municipality.name
                                                                                   :creator-id (mt/user->id :rasta)})]))
                model-index-2 (first (model-index/create-model-indexes! [(mt/$ids {:model-id   (:id sub-collection-model)
                                                                                   :pk-ref     $municipality.id
                                                                                   :value-ref  $municipality.name
                                                                                   :creator-id (mt/user->id :rasta)})]))
                relevant-1    (comp (filter (comp #{(:id root-model)} :model_id))
                                    (filter (comp #{"indexed-entity"} :model)))
                relevant-2    (comp (filter (comp #{(:id sub-collection-model)} :model_id))
                                    (filter (comp #{"indexed-entity"} :model)))
                search!       (fn search!
                                ([search-term] (search! search-term :crowberto))
                                ([search-term user] (:data (make-search-request user [:q search-term]))))
                normalize     (fn [x] (-> x (update :pk_ref mbql.normalize/normalize)))]
            (model-index/add-values! model-index-1)
            (model-index/add-values! model-index-2)
            (testing "Indexed entities returned if a non-admin user has full data perms and collection access"
              (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data :unrestricted
                                                             :create-queries :query-builder-and-native}}
                (is (=? {"Rome" {:pk_ref         (mt/$ids $municipality.id)
                                 :name           "Rome"
                                 :model_id       (:id root-model)
                                 :model_name     (:name root-model)
                                 :model_index_id (mt/malli=? :int)}}
                        (into {} (comp relevant-1 (map (juxt :name normalize)))
                              (search! "rome" :rasta))))))
            (testing "Indexed entities are not returned if a user doesn't have full data perms for the DB"
              (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data :unrestricted
                                                             :create-queries :no}}
                (is (= #{}
                       (into #{} (comp relevant-1 (map (juxt :name normalize)))
                             (search! "rom" :rasta)))))
              (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data :unrestricted
                                                             :create-queries :query-builder}}
                (is (= #{}
                       (into #{} (comp relevant-1 (map (juxt :name normalize)))
                             (search! "rom" :rasta)))))
              (let [[id-1 id-2 id-3 id-4] (map u/the-id (database/tables (mt/db)))]
                (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data :unrestricted
                                                               :create-queries {"PUBLIC" {id-1 :query-builder
                                                                                          id-2 :query-builder
                                                                                          id-3 :query-builder
                                                                                          id-4 :no}}}}
                  (is (= #{}
                         (into #{} (comp relevant-1 (map (juxt :name normalize)))
                               (search! "rom" :rasta))))))
              (mt/with-additional-premium-features #{:advanced-permissions}
                (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data :blocked
                                                               :create-queries :no}}
                  (is (= #{}
                         (into #{} (comp relevant-1 (map (juxt :name normalize)))
                               (search! "rom" :rasta)))))))
            (testing "Indexed entities are not returned if a user doesn't have root collection access"
              (mt/with-non-admin-groups-no-root-collection-perms
                (is (= #{}
                       (into #{} (comp relevant-1 (map (juxt :name normalize)))
                             (search! "rom" :rasta)))))
              (mt/with-non-admin-groups-no-collection-perms collection
                (is (= #{}
                       (into #{} (comp relevant-2 (map (juxt :name normalize)))
                             (search! "rom" :rasta))))))
            (testing "Available models ignore the card filter but respect indexed entity visibility"
              (let [params    [:q "fort" :models "card" :calculate_available_models true]
                    available #(set (:available_models (make-search-request :crowberto params)))]
                (is (contains? (available) "indexed-entity"))
                (mt/with-dynamic-fn-redefs [perms-util/sandboxed-user? (constantly true)]
                  (is (not (contains? (available) "indexed-entity"))))))
            (testing "Sandboxed, impersonated and routed users do not see indexed entities in search"
              (mt/with-dynamic-fn-redefs [perms-util/impersonated-user? (constantly true)]
                (is (empty? (into #{} (comp relevant-1 (map :name)) (search! "fort")))))
              (mt/with-dynamic-fn-redefs [perms-util/sandboxed-user? (constantly true)]
                (is (empty? (into #{} (comp relevant-1 (map :name)) (search! "fort")))))
              (mt/with-dynamic-fn-redefs [perms-util/routed-user? (constantly true)]
                (is (empty? (into #{} (comp relevant-1 (map :name)) (search! "fort"))))))))))))

(defn- archived-collection [m]
  (assoc m
         :archived true
         :archived_directly true
         :archive_operation_id (str (random-uuid))))

(defn- archived-with-trashed-from-id [m]
  (assoc m
         :archived true
         :archived_directly true
         :collection_id (:collection_id m)))

(deftest archived-results-test
  (testing "Should return unarchived results by default"
    (with-search-items-in-root-collection "test"
      (mt/with-model-cleanup [:model/Card]
        (let [card-row     {:creator_id             (mt/user->id :rasta)
                            :database_id            (mt/id)
                            :display                :table
                            :visualization_settings {}
                            :dataset_query          (lib/native-query (mt/metadata-provider) "SELECT 1")}
              action-row   (merge (dissoc (mt/with-temp-defaults :model/Action) :entity_id)
                                  {:type          :query
                                   :database_id   (mt/id)
                                   :dataset_query (lib/native-query (mt/metadata-provider) "SELECT * FROM venues")})
              dashboard-row (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at :entity_id)
              segment-row  (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id)
              [action-model] (card/create-cards! [(assoc card-row :name (mt/random-name) :type :model)])]
          (action/create-actions! [(archived (assoc action-row :name "action test action 2" :model_id (u/the-id action-model)))])
          (card/create-cards! [(archived (assoc card-row :name "card test card 2"))
                               (archived (assoc card-row :name "dataset test dataset" :type :model))
                               (archived (assoc card-row :name "metric test metric 2" :type :metric))])
          (dashboard/create-dashboards! [(archived (assoc dashboard-row :name "dashboard test dashboard 2"))])
          (collection/create-collections! [(archived-collection {:name "collection test collection 2"})])
          (segment/create-segments! [(archived (assoc segment-row :name "segment test segment 2"))])
          (is (= (default-search-results)
                 (search-request-data :crowberto :q "test"))))))))

(deftest archived-results-test-2
  (testing "Should return archived results when specified"
    (with-search-items-in-root-collection "test2"
      (mt/with-model-cleanup [:model/Card]
        (let [card-row     {:creator_id             (mt/user->id :rasta)
                            :database_id            (mt/id)
                            :display                :table
                            :visualization_settings {}
                            :dataset_query          (lib/native-query (mt/metadata-provider) "SELECT 1")}
              action-row   (merge (dissoc (mt/with-temp-defaults :model/Action) :entity_id)
                                  {:type          :query
                                   :database_id   (mt/id)
                                   :dataset_query (lib/native-query (mt/metadata-provider) "SELECT * FROM venues")})
              dashboard-row (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at :entity_id)
              segment-row  (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id)
              measure-row  (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id)
              [action-model] (card/create-cards! [(merge (assoc card-row :name (mt/random-name)) action-model-params)])]
          (action/create-actions! [(archived (assoc action-row :name "action test action" :model_id (u/the-id action-model)))
                                   (archived (assoc action-row :name "action that will not appear in results" :model_id (u/the-id action-model)))])
          (card/create-cards! [(archived (assoc card-row :name "card test card"))
                               (archived (assoc card-row :name "card that will not appear in results"))
                               (archived (assoc card-row :name "dataset test dataset" :type :model))
                               (archived (assoc card-row :name "metric test metric" :type :metric))])
          (dashboard/create-dashboards! [(archived (assoc dashboard-row :name "dashboard test dashboard"))])
          (collection/create-collections! [(archived-collection {:name "collection test collection"})])
          (segment/create-segments! [(archived (assoc segment-row :name "segment test segment"))])
          (measure/create-measures! [(archived (assoc measure-row :name "measure test measure"))])
          (is (= (default-archived-results)
                 (search-request-data :crowberto :q "test", :archived "true"))))))))

(deftest archived-results-test-3
  (testing "Should return archived results when specified without a search query"
    (with-search-items-in-root-collection "test2"
      (mt/with-model-cleanup [:model/Card]
        (let [card-row     {:creator_id             (mt/user->id :rasta)
                            :database_id            (mt/id)
                            :display                :table
                            :visualization_settings {}
                            :dataset_query          (lib/native-query (mt/metadata-provider) "SELECT 1")}
              action-row   (merge (dissoc (mt/with-temp-defaults :model/Action) :entity_id)
                                  {:type          :query
                                   :database_id   (mt/id)
                                   :dataset_query (lib/native-query (mt/metadata-provider) "SELECT * FROM venues")})
              dashboard-row (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at :entity_id)
              segment-row  (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id)
              measure-row  (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id)
              [action-model] (card/create-cards! [(merge (assoc card-row :name (mt/random-name)) action-model-params)])]
          (action/create-actions! [(archived (assoc action-row :name "action test action" :model_id (u/the-id action-model)))])
          (card/create-cards! [(archived (assoc card-row :name "card test card"))
                               (archived (assoc card-row :name "dataset test dataset" :type :model))
                               (archived (assoc card-row :name "metric test metric" :type :metric))])
          (dashboard/create-dashboards! [(archived (assoc dashboard-row :name "dashboard test dashboard"))])
          (collection/create-collections! [(archived-collection {:name "collection test collection"})])
          (segment/create-segments! [(archived (assoc segment-row :name "segment test segment"))])
          (measure/create-measures! [(archived (assoc measure-row :name "measure test measure"))])
          (is (mt/ordered-subset? (default-archived-results)
                                  (search-request-data :crowberto :archived "true"))))))))

(deftest alerts-test
  (testing "Search should not return alerts"
    (with-search-items-in-root-collection "test"
      (mt/with-temp [:model/Pulse pulse {:alert_condition  "rows"
                                         :alert_first_only false
                                         :alert_above_goal nil
                                         :name             nil}]
        (is (= []
               (filter (fn [{:keys [model id]}]
                         (and (= id (u/the-id pulse))
                              (= "pulse" model)))
                       (:data (mt/user-http-request :crowberto :get 200 "search")))))))))

(defn- default-table-search-row [table-name]
  (clean-result
   (merge
    default-search-row
    {:name                table-name
     :table_name          table-name
     :table_id            true
     :archived            nil
     :model               "table"
     :database_id         true
     :database_name       "test-data (h2)"
     :pk_ref              nil
     :initial_sync_status "complete"})))

(defmacro ^:private do-test-users {:style/indent 1} [[user-binding users] & body]
  `(doseq [user# ~users
           :let [~user-binding user#]]
     (testing (format "\nuser = %s" user#)
       ~@body)))

(deftest table-test
  (testing "You should see Tables in the search results!\n"
    (mt/with-model-cleanup [:model/Table]
      (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "RoundTable")])
      (do-test-users [user [:crowberto :rasta]]
        (is (= [(assoc (default-table-search-row "RoundTable") :can_write (= user :crowberto))]
               (search-request-data user :q "RoundTable" :models "table")))))))

(deftest table-test-2
  (testing "You should not see hidden tables"
    (mt/with-model-cleanup [:model/Table]
      (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "Foo Visible")
                             (assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "Foo Hidden", :data_layer :hidden)])
      (do-test-users [user [:crowberto :rasta]]
        (is (= [(assoc (default-table-search-row "Foo Visible") :can_write (= user :crowberto))]
               (search-request-data user :q "Foo")))))))

(deftest table-test-3
  (testing "You should be able to search by their display name"
    (let [lancelot "Lancelot's Favorite Furniture"]
      (mt/with-model-cleanup [:model/Table]
        (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "RoundTable" :display_name lancelot)])
        (do-test-users [user [:crowberto :rasta]]
          (is (= [(assoc (default-table-search-row "RoundTable") :name lancelot :can_write (= user :crowberto))]
                 (search-request-data user :q "Lancelot"))))))))

(deftest table-test-4
  (testing "You should be able to search by their description"
    (let [lancelot "Lancelot's Favorite Furniture"]
      (mt/with-model-cleanup [:model/Table]
        (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "RoundTable" :description lancelot)])
        (do-test-users [user [:crowberto :rasta]]
          (is (= [(assoc (default-table-search-row "RoundTable")
                         :description lancelot :table_description lancelot :can_write (= user :crowberto))]
                 (search-request-data user :q "Lancelot"))))))))

(deftest table-test-5
  (testing "When searching with ?archived=true, normal Tables should not show up in the results"
    (let [table-name (mt/random-name)]
      (mt/with-model-cleanup [:model/Table]
        (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name table-name)])
        (do-test-users [user [:crowberto :rasta]]
          (is (= []
                 (search-request-data user :q table-name :archived true))))))))

(deftest table-test-6
  (testing "*archived* tables should not appear in search results"
    (let [table-name (mt/random-name)]
      (mt/with-model-cleanup [:model/Table]
        (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name table-name, :active false)])
        (do-test-users [user [:crowberto :rasta]]
          (is (= []
                 (search-request-data user :q table-name))))))))

(deftest table-test-7
  (testing "you should not be able to see a Table if the current user doesn't have permissions for that Table"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mt/with-model-cleanup [:model/Table]
        (let [[table] (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :db_id db-id)])]
          (mt/with-no-data-perms-for-all-users!
            (is (= []
                   (binding [*search-request-results-database-id* db-id]
                     (search-request-data :rasta :q (:name table)))))))))))

(deftest table-test-8
  (testing "you should be able to see a Table when the current user is a superuser"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mt/with-model-cleanup [:model/Table]
        (let [[table] (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :db_id db-id)])]
          (mt/with-no-data-perms-for-all-users!
            (is (= 1
                   (binding [*search-request-results-database-id* db-id]
                     (count (search-request-data :crowberto :q (:name table))))))))))))

(deftest all-users-no-perms-table-test
  (testing (str "If the All Users group doesn't have perms to view a Table, but the current User is in a group that "
                "does have perms, they should still be able to see it (#12332)")
    (mt/with-temp [:model/Database                   {db-id :id} {:name "test-data (h2)"}
                   :model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _ {:group_id group-id :user_id (mt/user->id :rasta)}]
      (mt/with-model-cleanup [:model/Table]
        (let [[table] (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "RoundTable" :db_id db-id)])]
          (mt/with-no-data-perms-for-all-users!
            (perms/set-database-permission! group-id db-id :perms/view-data :unrestricted)
            (perms/set-table-permission! group-id table :perms/create-queries :query-builder)
            (do-test-users [user [:crowberto :rasta]]
              (is (= [(assoc (default-table-search-row "RoundTable") :can_write (= user :crowberto))]
                     (binding [*search-request-results-database-id* db-id]
                       (search-request-data user :q "RoundTable")))))))))))

(deftest all-users-no-data-perms-table-test
  (testing "If the All Users group doesn't have perms to view a Table they sholdn't see it (#16855)"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mt/with-model-cleanup [:model/Table]
        (let [[table] (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "RoundTable", :db_id db-id)])]
          (mt/with-restored-data-perms-for-group! (:id (perms/all-users-group))
            (perms/set-table-permission! (perms/all-users-group) table :perms/create-queries :no)
            (is (= []
                   (filter #(= (:name %) "RoundTable")
                           (binding [*search-request-results-database-id* db-id]
                             (search-request-data :rasta :q "RoundTable")))))))))))

(deftest queryable-table-found-past-db-max-results-test
  (testing "A table the user can query is found when tables the user cannot query fill the row limit (#59086)"
    (let [search-term (mt/random-name)
          table-row   (fn [db-id schema table-name]
                        (assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at)
                               :db_id db-id :schema schema :name table-name :display_name table-name))]
      (mt/with-temp [:model/Database {denied-db-id :id} {}
                     :model/Database {allowed-db-id :id} {}]
        (mt/with-model-cleanup [:model/Table]
          (table/create-tables! [(table-row denied-db-id "s1" search-term)
                                 (table-row denied-db-id "s2" search-term)])
          (let [[{allowed-id :id}] (table/create-tables! [(table-row allowed-db-id "s1" (str search-term " allowed"))])]
            (mt/with-no-data-perms-for-all-users!
              (perms/set-database-permission! (perms/all-users-group) allowed-db-id :perms/view-data :unrestricted)
              (perms/set-database-permission! (perms/all-users-group) allowed-db-id :perms/create-queries :query-builder)
              (search.tu/with-appdb-search-and-legacy-search
                (with-redefs [search.config/*db-max-results* 2]
                  (let [response (mt/user-http-request :rasta :get 200 "search" :q search-term :models "table")]
                    (testing (:engine response)
                      (is (contains? (into #{} (map :id) (:data response)) allowed-id)))))))))))))

(deftest collection-namespaces-test
  (testing "Search should only return Collections in the 'default' namespace"
    (mt/with-model-cleanup [:model/Collection]
      (collection/create-collections! [{:name "Normal Collection"}
                                       {:name "Coin Collection" :namespace "currency"}])
      (assert (not (t2/exists? :model/Collection :name "Coin Collection", :namespace nil)))
      (is (=? [{:name "Normal Collection"}]
              (->> (search-request-data :crowberto :q "Collection")
                   (filter #(and (= (:model %) "collection")
                                 (#{"Normal Collection" "Coin Collection"} (:name %))))))))))

(deftest shared-tenant-collection-search-test
  (testing "Search returns collections with namespace: shared-tenant-collection"
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants true]
        (mt/with-model-cleanup [:model/Collection]
          (let [[{shared-name :name} {normal-name :name}]
                (collection/create-collections! [{:name "Shared Tenant Test Collection"
                                                  :namespace collection/shared-tenant-ns}
                                                 {:name "Normal Test Collection"}])
                results (->> (search-request-data :crowberto :q "Test Collection")
                             (filter #(= (:model %) "collection"))
                             (map :name)
                             set)]
            (testing "shared-tenant-collection namespace collections are returned in search"
              (is (contains? results shared-name))
              (is (contains? results normal-name)))))))))

(deftest shared-tenant-collection-dataset-search-test
  (testing "Search returns datasets (models) from collections in the shared-tenant-collection namespace"
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants true]
        (mt/with-temp [:model/Collection {shared-coll-id :id} {:name "Shared Tenant Collection"
                                                               :namespace collection/shared-tenant-ns}]
          (mt/with-model-cleanup [:model/Card]
            (let [[{model-name :name}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                             :database_id (mt/id)
                                                             :display :table
                                                             :visualization_settings {}
                                                             :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                             :name "Shared Tenant Model"
                                                             :type :model
                                                             :collection_id shared-coll-id}])
                  results (->> (search-request-data :crowberto :q "Shared Tenant Model")
                               (filter #(= (:model %) "dataset"))
                               first)]
              (testing "datasets in shared-tenant-collection namespace are returned"
                (is (=? {:name model-name} results))))))))))

;; OSS builds ignore premium features, so search keeps the audit app's analytics content hidden there.
(mt/when-ee-evailable
 (deftest analytics-collection-card-search-test
   (mt/with-temp [:model/Collection {id :id} {:name "Analytics Tree", :namespace "analytics"}]
     (mt/with-model-cleanup [:model/Card]
       (card/create-cards! (for [card-type [:question :model :metric]]
                             {:creator_id             (mt/user->id :rasta)
                              :database_id            (mt/id)
                              :display                :table
                              :visualization_settings {}
                              :dataset_query          (lib/native-query (mt/metadata-provider) "SELECT 1")
                              :name                   "Abandoned alerts"
                              :type                   card-type
                              :collection_id          id}))
       (let [found       (fn [& params]
                           (into #{}
                                 (map (juxt :model :name))
                                 (apply search-request-data :crowberto :q "Abandoned alerts" params)))
             all-cards   #{["card"    "Abandoned alerts"]
                           ["dataset" "Abandoned alerts"]
                           ["metric"  "Abandoned alerts"]}
             model-count (fn [context]
                           (:total (make-search-request :crowberto [:q       "Abandoned alerts"
                                                                    :models  "dataset"
                                                                    :limit   0
                                                                    :context context])))]
         (mt/with-premium-features #{:audit-app}
           (testing "Broad search returns questions, models and metrics in the analytics namespace (#79819)"
             (doseq [context ["command-palette" "search-app" "search-bar"]]
               (testing context
                 (is (= all-cards (found :context context))))))
           (testing "Pickers, other contexts and requests without one leave them out"
             (doseq [context ["data-picker" "entity-picker" "embedding-setup"]]
               (testing context
                 (is (= #{} (found :context context)))))
             (is (= #{} (found))))
           (testing "Counts leave them out too, as the embedding setup's model count relies on them"
             (is (= {:command-palette 1, :embedding-setup 0}
                    {:command-palette (model-count "command-palette")
                     :embedding-setup (model-count "embedding-setup")}))))
         (mt/with-premium-features #{}
           (testing "Without the audit app, broad search leaves them out as well"
             (is (= #{} (found :context "command-palette"))))))))))

(deftest no-dashboard-subscription-pulses-test
  (testing "Pulses used for Dashboard subscriptions should not be returned by search results (#14190)"
    (letfn [(search-for-pulses [{pulse-id :id}]
              (->> (:data (mt/user-http-request :crowberto :get "search?q=electro"))
                   (filter #(and (= (:model %) "pulse")
                                 (= (:id %) pulse-id)))
                   first))]
      (mt/with-temp [:model/Pulse pulse {:name "Electro-Magnetic Pulse"}]
        (testing "Pulses are not searchable"
          (is (= nil (search-for-pulses pulse))))
        (mt/with-model-cleanup [:model/Card]
          (let [[card-1] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                               :database_id (mt/id)
                                               :display :table
                                               :visualization_settings {}
                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                               :name (mt/random-name)}])]
            (mt/with-temp [:model/PulseCard _ {:pulse_id (:id pulse), :card_id (:id card-1)}]
              (let [[card-2] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                   :database_id (mt/id)
                                                   :display :table
                                                   :visualization_settings {}
                                                   :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                   :name (mt/random-name)}])]
                (mt/with-temp [:model/PulseCard _ {:pulse_id (:id pulse), :card_id (:id card-2)}]
                  (testing "Create some Pulse Cards: we should not find them."
                    (is (= nil (search-for-pulses pulse))))
                  (testing "Even as a dashboard subscription, the pulse is not found."
                    (mt/with-temp [:model/Dashboard dashboard {}]
                      (t2/update! :model/Pulse :id (:id pulse) {:dashboard_id (:id dashboard)})
                      (is (= nil (search-for-pulses pulse))))))))))))))

(deftest filter-by-creator-test
  (let [search-term "Created by Filter"]
    (with-search-items-in-root-collection search-term
      (mt/with-temp [:model/User {user-id :id} {:first_name "Explorer" :last_name "Curious"} :model/User {user-id-2 :id} {:first_name "Explorer" :last_name "Hubble"}]
        (mt/with-model-cleanup [:model/Card]
          (let [[{card-id :id} {card-id-2 :id} {card-id-3 :id} {card-id-4 :id} {model-id :id}] (card/create-cards! [{:database_id (mt/id)
                                                                                                                     :display :table
                                                                                                                     :visualization_settings {}
                                                                                                                     :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                     :name (format "%s Card 1" search-term) :creator_id user-id} {:database_id (mt/id)
                                                                                                                                                                                  :display :table
                                                                                                                                                                                  :visualization_settings {}
                                                                                                                                                                                  :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                  :name (format "%s Card 2" search-term) :creator_id user-id
                                                                                                                                                                                  :collection_id (:id (collection/user->personal-collection user-id))} {:database_id (mt/id)
                                                                                                                                                                                                                                                        :display :table
                                                                                                                                                                                                                                                        :visualization_settings {}
                                                                                                                                                                                                                                                        :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                                                                        :name (format "%s Card 3" search-term) :creator_id user-id :archived true} {:database_id (mt/id)
                                                                                                                                                                                                                                                                                                                                    :display :table
                                                                                                                                                                                                                                                                                                                                    :visualization_settings {}
                                                                                                                                                                                                                                                                                                                                    :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                                                                                                                                                    :name (format "%s Card 4" search-term) :creator_id user-id-2} {:database_id (mt/id)
                                                                                                                                                                                                                                                                                                                                                                                                   :display :table
                                                                                                                                                                                                                                                                                                                                                                                                   :visualization_settings {}
                                                                                                                                                                                                                                                                                                                                                                                                   :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                                                                                                                                                                                                                   :name (format "%s Dataset 1" search-term) :type :model :creator_id user-id}])
                [{dashboard-id :id}] (dashboard/create-dashboards! [{:name (format "%s Dashboard 1" search-term) :creator_id user-id}])
                [{action-id :id}]    (action/create-actions! [{:name          (format "%s Action 1" search-term)
                                                               :model_id      model-id
                                                               :creator_id    user-id
                                                               :type          :query
                                                               :database_id   (mt/id)
                                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}])]
            (testing "sanity check that without search by created_by we have more results than if a filter is provided"
              (is (> (:total (mt/user-http-request :crowberto :get 200 "search" :q search-term))
                     5)))
            (testing "Able to filter by creator"
              (let [resp (mt/user-http-request :crowberto :get 200 "search"
                                               :q search-term
                                               :created_by user-id
                                               :calculate_available_models true)]
                (testing "only a subset of models are applicable"
                  (is (= #{"card" "dataset" "dashboard" "action"} (set (:available_models resp)))))
                (testing "results contains only entities with the specified creator"
                  (is (= #{[dashboard-id "dashboard" "Created by Filter Dashboard 1"]
                           [card-id      "card"      "Created by Filter Card 1"]
                           [card-id-2    "card"      "Created by Filter Card 2"]
                           [model-id     "dataset"   "Created by Filter Dataset 1"]
                           [action-id    "action"    "Created by Filter Action 1"]}
                         (->> (:data resp)
                              (map (juxt :id :model :name))
                              set))))))
            (testing "Able to filter by multiple creators"
              (let [resp (mt/user-http-request :crowberto :get 200 "search"
                                               :q search-term
                                               :created_by user-id
                                               :created_by user-id-2
                                               :calculate_available_models true)]
                (testing "only a subset of models are applicable"
                  (is (= #{"card" "dataset" "dashboard" "action"} (set (:available_models resp)))))
                (testing "results contains only entities with the specified creator"
                  (is (= #{[dashboard-id "dashboard" "Created by Filter Dashboard 1"]
                           [card-id      "card"      "Created by Filter Card 1"]
                           [card-id-2    "card"      "Created by Filter Card 2"]
                           [card-id-4    "card"      "Created by Filter Card 4"]
                           [model-id     "dataset"   "Created by Filter Dataset 1"]
                           [action-id    "action"    "Created by Filter Action 1"]}
                         (->> (:data resp)
                              (map (juxt :id :model :name))
                              set))))))
            (testing "Works with archived filter"
              (is (=? [{:model "card"
                        :id     card-id-3
                        :archived true}]
                      (:data (mt/user-http-request :crowberto :get 200 "search" :q search-term :created_by user-id :archived true)))))
            (testing "Works with models filter"
              (testing "return intersections of supported models with provided models"
                (is (= #{"dashboard" "card"}
                       (->> (mt/user-http-request :crowberto :get 200 "search" :q search-term :created_by user-id :models "card" :models "dashboard")
                            :data
                            (map :model)
                            set))))
              (testing "return nothing if there is no intersection"
                (is (= #{}
                       (->> (mt/user-http-request :crowberto :get 200 "search" :q search-term :created_by user-id :models "table" :models "database")
                            :data
                            (map :model)
                            set)))))
            (testing "respect the read permissions"
              (let [resp (mt/user-http-request :rasta :get 200 "search" :q search-term :created_by user-id)]
                (is (not (contains?
                          (->> (:data resp)
                               (filter #(= (:model %) "card"))
                               (map :id)
                               set)
                          card-id-2)))))
            (testing "error if creator_id is not an integer"
              (let [resp (mt/user-http-request :crowberto :get 400 "search" :q search-term :created_by "not-a-valid-user-id")]
                (is (= {:created_by "nullable vector of value must be an integer greater than zero."}
                       (:errors resp)))))))))))

(deftest filter-by-last-edited-by-test
  (let [search-term "last-edited-by"]
    (mt/with-model-cleanup [:model/Card]
      (let [[{rasta-card-id :id} {lucky-card-id :id} {rasta-model-id :id} {lucky-model-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                                                                      :database_id (mt/id)
                                                                                                                      :display :table
                                                                                                                      :visualization_settings {}
                                                                                                                      :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                      :name search-term} {:creator_id (mt/user->id :rasta)
                                                                                                                                          :database_id (mt/id)
                                                                                                                                          :display :table
                                                                                                                                          :visualization_settings {}
                                                                                                                                          :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                          :name search-term} {:creator_id (mt/user->id :rasta)
                                                                                                                                                              :database_id (mt/id)
                                                                                                                                                              :display :table
                                                                                                                                                              :visualization_settings {}
                                                                                                                                                              :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                              :name search-term :type :model} {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                               :database_id (mt/id)
                                                                                                                                                                                               :display :table
                                                                                                                                                                                               :visualization_settings {}
                                                                                                                                                                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                               :name search-term :type :model}])]
        (mt/with-temp [:model/Dashboard {rasta-dash-id :id} {:name search-term} :model/Dashboard {lucky-dash-id :id} {:name search-term}]
          (let [[{rasta-metric-id :id} {lucky-metric-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                                    :database_id (mt/id)
                                                                                    :display :table
                                                                                    :visualization_settings {}
                                                                                    :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                    :name search-term :type :metric} {:creator_id (mt/user->id :rasta)
                                                                                                                      :database_id (mt/id)
                                                                                                                      :display :table
                                                                                                                      :visualization_settings {}
                                                                                                                      :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                      :name search-term :type :metric}])
                rasta-user-id (mt/user->id :rasta)
                lucky-user-id (mt/user->id :lucky)]
            (doseq [[model id user-id] [[:model/Card rasta-card-id rasta-user-id] [:model/Card rasta-model-id rasta-user-id]
                                        [:model/Dashboard rasta-dash-id rasta-user-id] [:model/Card rasta-metric-id rasta-user-id]
                                        [:model/Card lucky-card-id lucky-user-id] [:model/Card lucky-model-id lucky-user-id]
                                        [:model/Dashboard lucky-dash-id lucky-user-id] [:model/Card lucky-metric-id lucky-user-id]]]
              (push-revision-and-reindex!
               {:entity       model
                :id           id
                :user-id      user-id
                :is-creation? true
                :object       (merge {:id id}
                                     (when (= model :model/Card)
                                       {:type :question}))}))
            (testing "Able to filter by last editor"
              (let [resp (mt/user-http-request :crowberto :get 200 "search"
                                               :q search-term
                                               :last_edited_by rasta-user-id
                                               :calculate_available_models true)]
                (testing "only a subset of models are applicable"
                  (is (= #{"dashboard" "dataset" "metric" "card"} (set (:available_models resp)))))
                (testing "results contains only entities with the specified creator"
                  (is (= #{[rasta-metric-id "metric"]
                           [rasta-card-id   "card"]
                           [rasta-model-id  "dataset"]
                           [rasta-dash-id   "dashboard"]}
                         (->> (:data resp)
                              (map (juxt :id :model))
                              set))))))
            (testing "Able to filter by multiple last editor"
              (let [resp (mt/user-http-request :crowberto :get 200 "search"
                                               :q search-term
                                               :last_edited_by rasta-user-id
                                               :last_edited_by lucky-user-id
                                               :calculate_available_models true)]
                (testing "only a subset of models are applicable"
                  (is (= #{"dashboard" "dataset" "metric" "card"} (set (:available_models resp)))))
                (testing "results contains only entities with the specified creator"
                  (is (= #{[rasta-metric-id "metric"]
                           [rasta-card-id   "card"]
                           [rasta-model-id  "dataset"]
                           [rasta-dash-id   "dashboard"]
                           [lucky-metric-id "metric"]
                           [lucky-card-id   "card"]
                           [lucky-model-id  "dataset"]
                           [lucky-dash-id   "dashboard"]}
                         (->> (:data resp)
                              (map (juxt :id :model))
                              set))))))
            (testing "error if last_edited_by is not an integer"
              (let [resp (mt/user-http-request :crowberto :get 400 "search" :q search-term :last_edited_by "not-a-valid-user-id")]
                (is (= {:last_edited_by "nullable vector of value must be an integer greater than zero."}
                       (:errors resp)))))))))))

(deftest verified-filter-test
  (let [search-term "Verified filter"]
    (mt/with-model-cleanup [:model/Card]
      (let [[{v-card-id :id} {_card-id :id} {_model-id :id} {v-model-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                                                    :database_id (mt/id)
                                                                                                    :display :table
                                                                                                    :visualization_settings {}
                                                                                                    :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                    :name (format "%s Verified Card" search-term)} {:creator_id (mt/user->id :rasta)
                                                                                                                                                    :database_id (mt/id)
                                                                                                                                                    :display :table
                                                                                                                                                    :visualization_settings {}
                                                                                                                                                    :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                    :name (format "%s Normal Card" search-term)} {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                  :database_id (mt/id)
                                                                                                                                                                                                  :display :table
                                                                                                                                                                                                  :visualization_settings {}
                                                                                                                                                                                                  :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                  :name (format "%s Normal Model" search-term) :type :model} {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                                                                              :database_id (mt/id)
                                                                                                                                                                                                                                                              :display :table
                                                                                                                                                                                                                                                              :visualization_settings {}
                                                                                                                                                                                                                                                              :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                                                                              :name (format "%s Verified Model" search-term) :type :model}])]
        (mt/with-temp [:model/Dashboard {v-dash-id :id} {:name (format "%s Verified Dashboard" search-term)}]
          (mt/with-verified! {:card      [v-card-id v-model-id]
                              :dashboard [v-dash-id]}
            (mt/with-premium-features #{:content-verification}
              (testing "Able to filter only verified items"
                (let [resp (mt/user-http-request :crowberto :get 200 "search"
                                                 :q search-term
                                                 :verified true
                                                 :calculate_available_models true)]
                  (testing "do not returns duplicated verified cards"
                    (is (= 1 (->> resp
                                  :data
                                  (filter #(= {:model "card" :id v-card-id} (select-keys % [:model :id])))
                                  count))))
                  (testing "only a subset of models are applicable"
                    (is (= #{"card" "dataset" "dashboard"} (set (:available_models resp)))))
                  (testing "results contains only verified entities"
                    (is (= #{[v-card-id  "card"       "Verified filter Verified Card"]
                             [v-model-id "dataset"    "Verified filter Verified Model"]
                             [v-dash-id  "dashboard"  "Verified filter Verified Dashboard"]}
                           (->> (:data resp)
                                (map (juxt :id :model :name))
                                set))))))
              (testing "Returns schema error if attempt to search for non-verified items"
                (is (= {:verified "nullable true"}
                       (:errors (mt/user-http-request :crowberto :get 400 "search" :q "x" :verified false)))))
              (testing "Works with models filter"
                (testing "return intersections of supported models with provided models"
                  (is (= #{"card" "dashboard"}
                         (->> (mt/user-http-request :crowberto :get 200 "search"
                                                    :q search-term :verified true :models "card" :models "dashboard" :model "table")
                              :data
                              (map :model)
                              set))))))
            (mt/with-premium-features #{:content-verification}
              (testing "Returns verified cards and models only if :content-verification is enabled"
                (let [resp (mt/user-http-request :crowberto :get 200 "search"
                                                 :q search-term
                                                 :verified true
                                                 :calculate_available_models true)]
                  (testing "only a subset of models are applicable"
                    (is (= #{"card" "dataset" "dashboard"} (set (:available_models resp)))))
                  (testing "results contains only verified entities"
                    (is (= #{[v-card-id  "card"    "Verified filter Verified Card"]
                             [v-model-id "dataset" "Verified filter Verified Model"]
                             [v-dash-id  "dashboard" "Verified filter Verified Dashboard"]}
                           (->> (:data resp)
                                (map (juxt :id :model :name))
                                set)))))))
            (testing "error with official collections and without content verification"
              (mt/with-premium-features #{:official-collections}
                (mt/assert-has-premium-feature-error
                 "Content verification"
                 (mt/user-http-request :crowberto :get 402 "search" :q search-term :verified true))))))))))

(deftest curated-and-verified-filters-differ-test
  (mt/with-premium-features #{:content-verification :official-collections}
    (mt/with-temp [:model/Collection {coll-id :id} {:authority_level :official}]
      (mt/with-model-cleanup [:model/Card]
        (let [search-term (mt/random-name)
              card-attrs  {:creator_id (mt/user->id :crowberto)
                           :database_id (mt/id)
                           :display :table
                           :visualization_settings {}
                           :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                           :name search-term}
              [{official-id :id} {verified-id :id}]
              (card/create-cards! [(assoc card-attrs :collection_id coll-id) card-attrs])]
          (mt/with-verified! {:card [verified-id]}
            (letfn [(search-ids [filter-key]
                      (into #{} (map :id)
                            (:data (mt/user-http-request :crowberto :get 200 "search"
                                                         :q search-term :models "card" filter-key true))))]
              (is (= #{official-id verified-id} (search-ids :curated)))
              (is (= #{verified-id} (search-ids :verified))))))))))

(deftest search-filters-follow-official-signals-test
  (mt/with-temp [:model/Collection {synced-id :id}   {:name "Synced", :is_remote_synced true}
                 :model/Collection {plain-id :id}    {:name "Plain"}
                 :model/Collection {library-id :id}  {:type "library-dashboards", :is_remote_synced false}
                 :model/Card       _                {:name "verifiedsignal synced card", :collection_id synced-id}
                 :model/Card       {verified-id :id} {:name "verifiedsignal verified card", :collection_id plain-id}
                 :model/Card       _                {:name "verifiedsignal library card", :collection_id library-id}
                 :model/Card       _                {:name "verifiedsignal plain card", :collection_id plain-id}]
    (mt/with-verified! {:card [verified-id]}
      (search.tu/with-appdb-search-and-legacy-search
        (mt/with-premium-features #{:content-verification :library :remote-sync}
          (let [search       (fn [& params]
                               (apply mt/user-http-request :crowberto :get 200 "search"
                                      :q "verifiedsignal" :models "card" params))
                search-names #(into #{} (map :name) (:data (apply search %&)))]
            (testing (:engine (search))
              (testing "when synced content is official"
                (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly true)]
                  (is (= #{"verifiedsignal library card" "verifiedsignal synced card"}
                         (search-names :curated true)))
                  (is (= #{} (search-names :verified true)))))
              (testing "when traditional official signals count"
                (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly false)]
                  (is (= #{"verifiedsignal library card" "verifiedsignal verified card"}
                         (search-names :curated true)))
                  (is (= #{"verifiedsignal verified card"} (search-names :verified true))))))))))))

(deftest created-at-api-test
  (let [search-term "created-at-filtering"]
    (with-search-items-in-root-collection search-term
      (testing "returns only applicable models"
        (is (=? {:available_models #(= #{"dashboard" "table" "dataset" "collection" "database" "action" "card" "metric" "measure"}
                                       (set %))}
                (mt/user-http-request :crowberto :get 200 "search" :q search-term :created_at "today"
                                      :calculate_available_models true))))
      (testing "works with others filter too"
        (is (= #{"dashboard" "table" "dataset" "collection" "database" "action" "card" "metric" "measure"}
               (-> (mt/user-http-request :crowberto :get 200 "search" :q search-term :created_at "today" :creator_id (mt/user->id :rasta)
                                         :calculate_available_models true)
                   :available_models
                   set))))
      (testing "error if invalids created_at string"
        (is (= "Failed to parse datetime value: today~"
               (mt/user-http-request :crowberto :get 400 "search" :q search-term :created_at "today~" :creator_id (mt/user->id :rasta))))))))

(deftest action-without-model-not-searchable-test
  (testing "search returns an Action with a model but not one without a model"
    (let [search-term "action-without-model-search"]
      (mt/with-model-cleanup [:model/Card]
        (let [[{model-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                     :database_id (mt/id)
                                                     :display :table
                                                     :visualization_settings {}
                                                     :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                     :name (str search-term " model") :type :model}])]
          (mt/with-temp [:model/Action {action-id :id} {:name (str search-term " with model") :model_id model-id :type :query} :model/Action _ {:name (str search-term " without model") :model_id nil :type :query}]
            (search.tu/with-appdb-search-and-legacy-search
              (is (= #{action-id}
                     (->> (mt/user-http-request :crowberto :get 200 "search" :q search-term :models "action")
                          :data
                          (map :id)
                          set))))))))))

(deftest filter-by-last-edited-at-test
  (let [search-term "last-edited-at-filtering"]
    (mt/with-model-cleanup [:model/Card]
      (let [[{card-id :id} {model-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                 :database_id (mt/id)
                                                                 :display :table
                                                                 :visualization_settings {}
                                                                 :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                 :name search-term} {:creator_id (mt/user->id :rasta)
                                                                                     :database_id (mt/id)
                                                                                     :display :table
                                                                                     :visualization_settings {}
                                                                                     :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                     :name search-term :type :model}])]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:name search-term}]
          (let [[{metric-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                        :database_id (mt/id)
                                                        :display :table
                                                        :visualization_settings {}
                                                        :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                        :name search-term :type :metric}])]
            (mt/with-temp [:model/Action {action-id :id} {:name       search-term
                                                          :model_id   model-id
                                                          :type       :query}]
              (doseq [[model id] [[:model/Card card-id] [:model/Card model-id]
                                  [:model/Dashboard dash-id] [:model/Card metric-id]]]
                (push-revision-and-reindex!
                 {:entity       model
                  :id           id
                  :user-id      (mt/user->id :rasta)
                  :is-creation? true
                  :object       (merge {:id id}
                                       (when (= model :model/Card)
                                         {:type :question}))}))
              (testing "returns only applicable models"
                (let [resp (mt/user-http-request :crowberto :get 200 "search" :q search-term :last_edited_at "today"
                                                 :calculate_available_models true)]
                  (is (= #{[action-id "action"]
                           [card-id   "card"]
                           [dash-id   "dashboard"]
                           [model-id  "dataset"]
                           [metric-id "metric"]}
                         (->> (:data resp)
                              (map (juxt :id :model))
                              set)))
                  (is (= #{"action" "card" "dashboard" "dataset" "metric"}
                         (-> resp
                             :available_models
                             set)))))
              (testing "works with the last_edited_by filter too"
                (doseq [[model id] [[:model/Card card-id] [:model/Card model-id]
                                    [:model/Dashboard dash-id] [:model/Card metric-id]]]
                  (push-revision-and-reindex!
                   {:entity       model
                    :id           id
                    :user-id      (mt/user->id :rasta)
                    :is-creation? true
                    :object       (merge {:id id}
                                         (when (= model :model/Card)
                                           {:type :question}))}))
                (is (= #{"dashboard" "dataset" "metric" "card"}
                       (-> (mt/user-http-request :crowberto :get 200 "search" :q search-term :last_edited_at "today" :last_edited_by (mt/user->id :rasta)
                                                 :calculate_available_models true)
                           :available_models
                           set))))
              (testing "error if invalids last_edited_at string"
                (is (= "Failed to parse datetime value: today~"
                       (mt/user-http-request :crowberto :get 400 "search" :q search-term :last_edited_at "today~" :creator_id (mt/user->id :rasta))))))))))))

(deftest available-models-should-be-independent-of-models-param-test
  (testing "if a search request includes `models` params, the `available_models` from the response should not be restricted by it"
    (let [search-term "Available models"]
      (with-search-items-in-root-collection search-term
        (testing "GET /api/search"
          (is (= #{"dashboard" "dataset" "segment" "measure" "collection" "action" "metric" "card" "table" "database"}
                 (-> (mt/user-http-request :crowberto :get 200 "search" :q search-term :models "card"
                                           :calculate_available_models true)
                     :available_models
                     set)))
          (is (= #{"dashboard" "dataset" "segment" "measure" "collection" "action" "metric" "card" "table" "database"}
                 (-> (mt/user-http-request :crowberto :get 200 "search" :q search-term :models "card" :models "dashboard"
                                           :calculate_available_models true)
                     :available_models
                     set))))))))

(defn- result-model-counts
  "The number of results of each model in a plain search for `search-term`."
  [search-term & args]
  (->> (apply mt/user-http-request :crowberto :get 200 "search" :q search-term args)
       :data
       (map :model)
       frequencies))

(deftest model-counts-test
  (let [search-term "Model counts"]
    (with-search-items-in-root-collection search-term
      (doseq [engine ["appdb" "in-place"]]
        (testing (str engine ": include_model_counts counts the results of each model")
          (is (=? {:model_counts (update-keys (result-model-counts search-term :search_engine engine) keyword)}
                  (mt/user-http-request :crowberto :get 200 "search" :q search-term :search_engine engine
                                        :include_model_counts true :limit 1))))
        (testing (str engine ": the counts follow the models filter, like the results")
          (is (= {:card 1}
                 (-> (mt/user-http-request :crowberto :get 200 "search" :q search-term :search_engine engine
                                           :models "card" :include_model_counts true)
                     :model_counts
                     (select-keys [:card :dashboard])))))))))

(deftest model-counts-past-the-result-cap-test
  (let [search-term "Capped counts"]
    (with-search-items-in-root-collection search-term
      (let [all-models (set (keys (result-model-counts search-term :search_engine "appdb")))]
        (testing "under the cap, the counts are exact and every type has one"
          (let [response (mt/user-http-request :crowberto :get 200 "search" :q search-term :search_engine "appdb"
                                               :include_model_counts true)]
            (is (= all-models (set (map name (keys (:model_counts response))))))
            (is (not (contains? response :model_counts_capped)))))
        (testing "a search with exactly as many results as the cap is not capped, and one more result is"
          (doseq [engine ["appdb" "in-place"]
                  :let   [total (reduce + (vals (result-model-counts search-term :search_engine engine)))]
                  [cap capped?] [[total false] [(dec total) true]]]
            (testing (str engine ", cap " cap " of " total " results")
              (with-redefs [search.config/*db-max-results* cap]
                (let [response (mt/user-http-request :crowberto :get 200 "search" :q search-term
                                                     :search_engine engine :include_model_counts true)]
                  (is (= cap (:total response)))
                  (is (= capped? (boolean (:total_capped response))))
                  (is (= capped? (boolean (:model_counts_capped response)))))))))
        (testing "at the cap, the counts are lower bounds and the types the cap left out are still listed"
          (with-redefs [search.config/*db-max-results* 2]
            (doseq [[engine context] [["appdb" "search-app"] ["appdb" "type-filter"] ["in-place" "search-app"]]]
              (testing (str engine " " context)
                (let [response (mt/user-http-request :crowberto :get 200 "search" :q search-term
                                                     :search_engine engine :include_model_counts true
                                                     :context context)]
                  (is (=? {:model_counts_capped true
                           :model_counts        #(<= (reduce + (vals %)) 2)
                           :available_models    #(= all-models (disj (set %) "document"))}
                          response)))))
            (testing "a page with a selected type can report the cap without a types query"
              (with-redefs [search.engine/model-set (fn [_] (throw (ex-info "unexpected types query" {})))
                            search.config/*db-max-results* 1]
                (let [response (mt/user-http-request :crowberto :get 200 "search" :q search-term
                                                     :models ["card" "dashboard"] :search_engine "appdb"
                                                     :context "search-app")]
                  (is (true? (:total_capped response)))
                  (is (not (contains? response :available_models))))))
            (testing "the type lookup ignores paging, which would otherwise turn off scoring and change the capped set"
              (let [lookup #(-> (apply mt/user-http-request :crowberto :get 200 "search" :q search-term
                                       :search_engine "appdb" :context "type-filter" %&)
                                (select-keys [:data :model_counts]))]
                (is (= (lookup) (lookup :limit 0 :offset 1)))))
            (testing "a capped search that also asks for the available models runs the types query once"
              ;; `model-set` is a multimethod, which `with-dynamic-fn-redefs` cannot proxy.
              (let [calls     (atom 0)
                    model-set search.engine/model-set]
                (with-redefs [search.engine/model-set (fn [ctx] (swap! calls inc) (model-set ctx))]
                  (mt/user-http-request :crowberto :get 200 "search" :q search-term :search_engine "appdb"
                                        :include_model_counts true :calculate_available_models true))
                (is (= 1 @calls))))))))))

(deftest type-filter-context-test
  (let [search-term "Type filter models"]
    (with-search-items-in-root-collection search-term
      (testing "the type-filter context lists the types of the search's results and counts them, whatever `models` says"
        (let [counts (result-model-counts search-term :search_engine "appdb")]
          (is (=? {:data             []
                   :total            (reduce + (vals counts))
                   :available_models #(= (set (keys counts)) (set %))
                   :model_counts     (update-keys counts keyword)}
                  (mt/user-http-request :crowberto :get 200 "search" :q search-term :search_engine "appdb"
                                        :models "card" :context "type-filter")))))
      (testing "a search with no results has no types"
        (is (=? {:data [] :available_models [] :model_counts {}}
                (mt/user-http-request :crowberto :get 200 "search" :q "no result matches this term"
                                      :search_engine "appdb" :context "type-filter"))))
      (testing "the in-place engine lists the types without running the search, and gives no counts"
        (let [models   (set (keys (result-model-counts search-term :search_engine "in-place")))
              ;; `results` is a multimethod, which `with-dynamic-fn-redefs` cannot proxy.
              response (with-redefs [search.engine/results (fn [_] (throw (ex-info "ran the ranked search" {})))]
                         (mt/user-http-request :crowberto :get 200 "search" :q search-term
                                               :search_engine "in-place" :context "type-filter"))]
          (is (=? {:data [] :available_models #(= models (set %))} response))
          (is (not (contains? response :model_counts))))))))

(deftest ^:synchronized search-native-query-test
  (let [search-term "search-native-query"]
    (mt/with-model-cleanup [:model/Card]
      (let [[{mbql-card :id} {native-card-in-name :id} {native-card-in-query :id} {mbql-model :id} {native-model-in-name :id} {native-model-in-query :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                                                                                                                                 :database_id (mt/id)
                                                                                                                                                                                 :display :table
                                                                                                                                                                                 :visualization_settings {}
                                                                                                                                                                                 :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                 :name search-term} {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                     :database_id (mt/id)
                                                                                                                                                                                                     :display :table
                                                                                                                                                                                                     :visualization_settings {}
                                                                                                                                                                                                     :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                     :name search-term} {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                                         :database_id (mt/id)
                                                                                                                                                                                                                         :display :table
                                                                                                                                                                                                                         :visualization_settings {}
                                                                                                                                                                                                                         :name (mt/random-name)
                                                                                                                                                                                                                         :dataset_query (lib/native-query (mt/metadata-provider) (format "select %s" search-term))} {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                                                                                                                                     :database_id (mt/id)
                                                                                                                                                                                                                                                                                                                     :display :table
                                                                                                                                                                                                                                                                                                                     :visualization_settings {}
                                                                                                                                                                                                                                                                                                                     :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                                                                                                                                     :name search-term :type :model} {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                                                                                                                                                                      :database_id (mt/id)
                                                                                                                                                                                                                                                                                                                                                      :display :table
                                                                                                                                                                                                                                                                                                                                                      :visualization_settings {}
                                                                                                                                                                                                                                                                                                                                                      :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                                                                                                                                                                      :name search-term :type :model} {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                                                                                                                                                                                                       :database_id (mt/id)
                                                                                                                                                                                                                                                                                                                                                                                       :display :table
                                                                                                                                                                                                                                                                                                                                                                                       :visualization_settings {}
                                                                                                                                                                                                                                                                                                                                                                                       :name (mt/random-name)
                                                                                                                                                                                                                                                                                                                                                                                       :dataset_query (lib/native-query (mt/metadata-provider) (format "select %s" search-term)) :type :model}])]
        (is (= :native
               (t2/select-one-fn :query_type :model/Card :id native-card-in-query)))
        (mt/with-actions
         [_                         {:type :model :dataset_query (mt/mbql-query venues)}
          {named-action :action-id} {:type :implicit :name search-term}
          {query-action :action-id} {:type :query :dataset_query (mt/native-query {:query (format "delete from %s" search-term)})}]
          ;; TODO investigate why the actions don't get indexed automatically
          (search.tu/sync-reindex!)
          (testing "by default do not search for native content"
            (is (= #{["card" mbql-card]
                     ["card" native-card-in-name]
                     ["dataset" mbql-model]
                     ["dataset" native-model-in-name]
                     ["action" named-action]}
                   (->> (mt/user-http-request :crowberto :get 200 "search" :q search-term)
                        :data
                        (map (juxt :model :id))
                        set))))
          (testing "if search-native-query is true, search both dataset_query and the name"
            (is (= #{["card" mbql-card]
                     ["card" native-card-in-name]
                     ["dataset" mbql-model]
                     ["dataset" native-model-in-name]
                     ["action" named-action]
                     ["card" native-card-in-query]
                     ["dataset" native-model-in-query]
                     ["action" query-action]}
                   (->> (mt/user-http-request :crowberto :get 200 "search" :q search-term :search_native_query true)
                        :data
                        (map (juxt :model :id))
                        set)))))))))

(deftest search-result-with-user-metadata-test
  (let [search-term "with-user-metadata"]
    (mt/with-temp [:model/User {user-id-1 :id} {:first_name "Ngoc"
                                                :last_name  "Khuat"} :model/User {user-id-2 :id} {:first_name nil
                                                                                                  :last_name  nil
                                                                                                  :email      "ngoc@metabase.com"}]
      (mt/with-model-cleanup [:model/Card]
        (let [[{card-id-1 :id} {card-id-2 :id}] (card/create-cards! [{:database_id (mt/id)
                                                                      :display :table
                                                                      :visualization_settings {}
                                                                      :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                      :creator_id user-id-1
                                                                      :name       search-term} {:database_id (mt/id)
                                                                                                :display :table
                                                                                                :visualization_settings {}
                                                                                                :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                :creator_id user-id-2
                                                                                                :name       search-term}])]
          (push-revision-and-reindex!
           {:entity       :model/Card
            :id           card-id-1
            :user-id      user-id-1
            :is-creation? true
            :object       {:id card-id-1 :type :question}})
          (push-revision-and-reindex!
           {:entity       :model/Card
            :id           card-id-2
            :user-id      user-id-2
            :is-creation? true
            :object       {:id card-id-2 :type :question}})
          (testing "search result should returns creator_common_name and last_editor_common_name"
            (is (= #{["card" card-id-1 "Ngoc Khuat" "Ngoc Khuat"]
                     ;; for user that doesn't have first_name or last_name, should fall backs to email
                     ["card" card-id-2 "ngoc@metabase.com" "ngoc@metabase.com"]}
                   (->> (mt/user-http-request :crowberto :get 200 "search" :q search-term)
                        :data
                        (map (juxt :model :id :creator_common_name :last_editor_common_name))
                        set)))))))))

(deftest models-archived-string-test
  (testing "search request includes `archived-string` param"
    (with-search-items-in-root-collection "Available models"
      (mt/with-model-cleanup [:model/Card]
        (let [[{model-id :id}] (card/create-cards! [(merge {:creator_id (mt/user->id :rasta)
                                                            :database_id (mt/id)
                                                            :display :table
                                                            :visualization_settings {}
                                                            :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                            :name (mt/random-name)} action-model-params)])
              _                (action/create-actions! [(merge (mt/with-temp-defaults :model/Action)
                                                               (archived {:name          "test action"
                                                                          :type          :query
                                                                          :model_id      model-id
                                                                          :database_id   (mt/id)
                                                                          :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}))])]
          (testing "`archived-string` is 'false'"
            (is (= #{"dashboard" "table" "dataset" "segment" "measure" "collection" "database" "action" "metric" "card"}
                   (get-available-models :archived "false"))))
          (testing "`archived-string` is 'true'"
            (is (= #{"action"}
                   (get-available-models :archived "true")))))))))

(deftest filter-items-in-personal-collection-test
  (let [search-term "filter-items-in-personal-collection"
        rasta-personal-coll-id     (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :rasta))
        crowberto-personal-coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :crowberto))
        search                      (fn [user filter-type]
                                      (->> (mt/user-http-request user :get 200 "search" :q search-term
                                                                 :filter_items_in_personal_collection filter-type)
                                           :data
                                           (map (juxt :model :id))
                                           set))]
    (mt/with-model-cleanup [:model/Dashboard :model/Card :model/Collection]
      (let [[{coll-sub-public :id} {coll-sub-rasta :id} {coll-sub-crowberto :id}]
            (collection/create-collections! [{:location "/" :name search-term}
                                             {:location (format "/%d/" rasta-personal-coll-id) :name search-term}
                                             {:location (format "/%d/" crowberto-personal-coll-id) :name search-term}])
            [{dash-public :id} {dash-sub-public :id}]
            (dashboard/create-dashboards! [{:collection_id nil :name search-term :creator_id (mt/user->id :rasta)}
                                           {:collection_id coll-sub-public :name search-term :creator_id (mt/user->id :rasta)}])
            [{card-rasta :id} {card-sub-rasta :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                          :database_id (mt/id)
                                                                          :display :table
                                                                          :visualization_settings {}
                                                                          :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                          :collection_id rasta-personal-coll-id :name search-term} {:creator_id (mt/user->id :rasta)
                                                                                                                                    :database_id (mt/id)
                                                                                                                                    :display :table
                                                                                                                                    :visualization_settings {}
                                                                                                                                    :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                    :collection_id coll-sub-rasta :name search-term}])
            [{model-crowberto :id} {model-sub-crowberto :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                                    :database_id (mt/id)
                                                                                    :display :table
                                                                                    :visualization_settings {}
                                                                                    :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                    :collection_id crowberto-personal-coll-id :type :model :name search-term} {:creator_id (mt/user->id :rasta)
                                                                                                                                                               :database_id (mt/id)
                                                                                                                                                               :display :table
                                                                                                                                                               :visualization_settings {}
                                                                                                                                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                               :collection_id coll-sub-crowberto :type :model :name search-term}])]
        (testing "admin only"
          (is (= #{["dataset" model-crowberto]
                   ["dataset" model-sub-crowberto]
                   ["card" card-rasta]
                   ["card" card-sub-rasta]
                   ["collection" coll-sub-crowberto]
                   ["collection" coll-sub-rasta]}
                 (search :crowberto "only"))))
        (testing "non-admin only"
          (is (= #{["card" card-rasta]
                   ["card" card-sub-rasta]
                   ["collection" coll-sub-rasta]}
                 (search :rasta "only"))))
        (testing "admin exclude"
          (is (= #{["dashboard" dash-public]
                   ["dashboard" dash-sub-public]
                   ["collection" coll-sub-public]}
                 (search :crowberto "exclude"))))
        (testing "non-admin exclude"
          (is (= #{["dashboard" dash-public]
                   ["dashboard" dash-sub-public]
                   ["collection" coll-sub-public]}
                 (search :rasta "exclude"))))
        (testing "non-admin `all` is not exposed to other users' personal collection items"
          (let [rasta-all     (search :rasta "all")
                crowberto-all (search :crowberto "all")
                crowberto-items #{["dataset" model-crowberto]
                                  ["dataset" model-sub-crowberto]
                                  ["collection" coll-sub-crowberto]}
                rasta-items   #{["card" card-rasta]
                                ["card" card-sub-rasta]
                                ["collection" coll-sub-rasta]}
                public-items  #{["dashboard" dash-public]
                                ["dashboard" dash-sub-public]
                                ["collection" coll-sub-public]}]
            (is (= (into rasta-items public-items) rasta-all)
                "rasta sees only their own personal items plus public items, none of crowberto's")
            (testing "positive control: admin with `all` sees everyone's items"
              (is (= (into (into rasta-items crowberto-items) public-items) crowberto-all)))))
        (testing "getting models should return only models that are applied"
          (is (= #{"dashboard" "collection"}
                 (get-available-models :q search-term :filter_items_in_personal_collection "exclude"))))
        (testing "admin exclude-others excludes other users' personal collection items"
          (is (= #{["dashboard" dash-public]
                   ["dashboard" dash-sub-public]
                   ["collection" coll-sub-public]
                   ["dataset" model-crowberto]
                   ["dataset" model-sub-crowberto]
                   ["collection" coll-sub-crowberto]}
                 (search :crowberto "exclude-others"))))
        (testing "non-admin exclude-others sees own personal items plus public"
          (is (= #{["dashboard" dash-public]
                   ["dashboard" dash-sub-public]
                   ["collection" coll-sub-public]
                   ["card" card-rasta]
                   ["card" card-sub-rasta]
                   ["collection" coll-sub-rasta]}
                 (search :rasta "exclude-others"))))
        (testing "admin only-mine"
          (is (= #{["dataset" model-crowberto]
                   ["dataset" model-sub-crowberto]
                   ["collection" coll-sub-crowberto]}
                 (search :crowberto "only-mine"))))
        (testing "non-admin only-mine"
          (is (= #{["card" card-rasta]
                   ["card" card-sub-rasta]
                   ["collection" coll-sub-rasta]}
                 (search :rasta "only-mine"))))
        (testing "search-app context default excludes others' personal collections for admin"
          (let [search-with-context (fn [user]
                                      (->> (mt/user-http-request user :get 200 "search"
                                                                 :q search-term
                                                                 :context "search-app")
                                           :data
                                           (map (juxt :model :id))
                                           set))]
            (is (not (contains? (search-with-context :crowberto) ["card" card-rasta]))
                "Admin should not see rasta's card in search-app context with default filter")
            (is (not (contains? (search-with-context :crowberto) ["card" card-sub-rasta]))
                "Admin should not see rasta's sub-collection card in search-app context with default filter")
            (is (contains? (search-with-context :crowberto) ["dataset" model-crowberto])
                "Admin should still see their own personal collection items")))
        (testing "in-place engine: search-app context default should still exclude others' personal collections (#UXW-3238)"
          (search.tu/with-legacy-search
            (let [search-with-context (fn [user]
                                        (->> (mt/user-http-request user :get 200 "search"
                                                                   :q search-term
                                                                   :context "search-app")
                                             :data
                                             (map (juxt :model :id))
                                             set))]
              (is (not (contains? (search-with-context :crowberto) ["card" card-rasta]))
                  "Admin should not see rasta's card even with in-place engine")
              (is (not (contains? (search-with-context :crowberto) ["card" card-sub-rasta]))
                  "Admin should not see rasta's sub-collection card even with in-place engine"))))))))

(deftest collection-effective-parent-test
  (mt/with-model-cleanup [:model/Collection]
    (let [[coll-1] (collection/create-collections! [{:name "Collection 1"}])
          [coll-2] (collection/create-collections! [{:name "Collection 2", :location (collection/location-path coll-1)}])
          _        (collection/create-collections! [{:name "Collection 3", :location (collection/location-path coll-1 coll-2)}])]
      (testing "Collection search results are properly hydrated with their effective parent in the :collection field"
        (let [result (mt/user-http-request :rasta :get 200 "search" :q "Collection 3" :models ["collection"])]
          (is (= {:id              (u/the-id coll-2)
                  :name            "Collection 2"
                  :authority_level nil
                  :type            nil}
                 (-> result :data first :collection))))
        (perms/revoke-collection-permissions! (perms/all-users-group) coll-2)
        (let [result (mt/user-http-request :rasta :get 200 "search" :q "Collection 3" :models ["collection"])]
          (is (= {:id              (u/the-id coll-1)
                  :name            "Collection 1"
                  :authority_level nil
                  :type            nil}
                 (-> result :data first :collection))))
        (perms/revoke-collection-permissions! (perms/all-users-group) coll-1)
        (let [result (mt/user-http-request :rasta :get 200 "search" :q "Collection 3" :models ["collection"])]
          (is (= {:id              "root"
                  :name            "Our analytics"
                  :authority_level nil
                  :type            nil}
                 (-> result :data first :collection))))))))

(deftest official-collection-search-result-authority-level-test
  (testing "Collection search results carry their own official authority level, which the UI badges"
    (let [search-name (str (random-uuid))]
      (mt/with-model-cleanup [:model/Collection]
        (let [[{coll-id :id}] (collection/create-collections! [{:name            (str search-name "-collection")
                                                                :authority_level "official"}])]
          (is (=? [{:id                         coll-id
                    :collection_authority_level "official"}]
                  (:data (mt/user-http-request :crowberto :get 200 "search"
                                               :q search-name :models ["collection"])))))))))

(deftest official-collection-item-search-result-authority-level-test
  (testing "Card and dashboard search results carry the official authority level of their collection, which the UI badges"
    (let [search-name (str (random-uuid))]
      (mt/with-model-cleanup [:model/Dashboard :model/Card :model/Collection]
        (let [[{coll-id :id}]   (collection/create-collections! [{:name            "Official parent"
                                                                  :authority_level "official"}])
              [{card-id :id}]   (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                      :database_id (mt/id)
                                                      :display :table
                                                      :visualization_settings {}
                                                      :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                      :name          (str search-name "-card")
                                                      :collection_id coll-id}])
              [{dash-id :id}]   (dashboard/create-dashboards! [{:name          (str search-name "-dashboard")
                                                                :creator_id    (mt/user->id :rasta)
                                                                :collection_id coll-id}])
              results           (:data (mt/user-http-request :crowberto :get 200 "search"
                                                             :q search-name :models ["card" "dashboard"]))]
          (is (=? {"card"      [{:id card-id :collection {:id coll-id :authority_level "official"}}]
                   "dashboard" [{:id dash-id :collection {:id coll-id :authority_level "official"}}]}
                  (group-by :model results))))))))

(deftest archived-search-results-with-no-write-perms-test
  (testing "Results which the searching user has no write permissions for are filtered out. (#24018, #33602)"
    ;; note that the collection does not start out archived, so that we can revoke/grant permissions on it
    (mt/with-temp [:model/Collection {collection-id :id} {:name "collection test collection"}]
      (mt/with-model-cleanup [:model/Card]
        (let [[{card-1-id :id} {card-2-id :id} {card-3-id :id}] (card/create-cards! [(merge {:creator_id (mt/user->id :rasta)
                                                                                             :database_id (mt/id)
                                                                                             :display :table
                                                                                             :visualization_settings {}
                                                                                             :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                             :name (mt/random-name)} (archived-with-trashed-from-id {:name "card test card is returned"})) (merge {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                   :database_id (mt/id)
                                                                                                                                                                                                   :display :table
                                                                                                                                                                                                   :visualization_settings {}
                                                                                                                                                                                                   :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                   :name (mt/random-name)} (archived-with-trashed-from-id {:name "card test card"
                                                                                                                                                                                                                                                           :collection_id collection-id})) (merge {:creator_id (mt/user->id :rasta)
                                                                                                                                                                                                                                                                                                   :database_id (mt/id)
                                                                                                                                                                                                                                                                                                   :display :table
                                                                                                                                                                                                                                                                                                   :visualization_settings {}
                                                                                                                                                                                                                                                                                                   :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                                                                                                                                                                                                   :name (mt/random-name)} (archived-with-trashed-from-id {:name "dataset test dataset"
                                                                                                                                                                                                                                                                                                                                                           :type :model
                                                                                                                                                                                                                                                                                                                                                           :collection_id collection-id}))])]
          (mt/with-temp [:model/Dashboard _ (archived-with-trashed-from-id {:name          "dashboard test dashboard"
                                                                            :collection_id collection-id})]
            ;; remove read/write access and add back read access to the collection
            (perms/revoke-collection-permissions! (perms/all-users-group) collection-id)
            (perms/grant-collection-read-permissions! (perms/all-users-group) collection-id)
            (mt/with-current-user (mt/user->id :crowberto)
              (collection/update-collections! [{:id collection-id :archived true}] nil))
            (testing "Sanity check: Lucky should not be able to write our test Collection"
              (mt/with-test-user :lucky
                (is (not (mi/can-write? (t2/hydrate (t2/select-one :model/Collection :id collection-id) :can_write))))))
            (is (= ["card test card is returned"]
                   (->> (mt/user-http-request :lucky :get 200 "search" :archived true :q "test" :models ["card"])
                        :data
                        (filter #(#{card-1-id card-2-id card-3-id} (:id %)))
                        (map :name))))))))))

(deftest collection-type-is-returned
  (testing "Users without perms for a collection can't see search results that were trashed from that collection"
    (let [search-name (random-uuid)
          named       #(str search-name "-" %)]
      (mt/with-model-cleanup [:model/Card :model/Dashboard :model/Collection]
        (let [[{parent-id :id :as parent}] (collection/create-collections! [{:name (mt/random-name)}])
              _ (collection/create-collections! [{:location (collection/children-location parent) :name (named "collection") :type "library-data"}])
              _ (dashboard/create-dashboards! [{:collection_id parent-id :name (named "dashboard") :creator_id (mt/user->id :rasta)}])
              [_ _] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                          :database_id (mt/id)
                                          :display :table
                                          :visualization_settings {}
                                          :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                          :collection_id parent-id :name (named "card")} {:creator_id (mt/user->id :rasta)
                                                                                          :database_id (mt/id)
                                                                                          :display :table
                                                                                          :visualization_settings {}
                                                                                          :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                          :collection_id parent-id :type :model :name (named "model")}])]
          (testing "the collection data includes the type under `item.type` for collections"
            (is (every? #(contains? % :type)
                        (->> (mt/user-http-request :crowberto :get 200 "/search" :q search-name)
                             :data
                             (filter #(= (:model %) "collection")))))
            (is (not-any? #(contains? % :type)
                          (->> (mt/user-http-request :crowberto :get 200 "/search" :q search-name)
                               :data
                               (remove #(= (:model %) "collection"))))))
          (testing "`item.type` is correct for collections"
            (is (= #{"library-data"} (->> (mt/user-http-request :crowberto :get 200 "/search" :q search-name)
                                          :data
                                          (keep :type)
                                          set))))))
      (testing "Type is on the containing collection"
        (mt/with-model-cleanup [:model/Card :model/Collection]
          (let [[{top-col-id :id}] (collection/create-collections! [{:name "top level col" :location "/" :type "library-dashboards"}])
                [{mid-col-id :id}] (collection/create-collections! [{:name "middle level col" :type "library-dashboards" :location (str "/" top-col-id "/")}])
                [{leaf-card-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                           :database_id (mt/id)
                                                           :display :table
                                                           :visualization_settings {}
                                                           :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                           :type :model :collection_id mid-col-id :name "leaf model"}])
                leaf-card-response (->> (mt/user-http-request :rasta :get 200 "search" :q "model" :models ["dataset"])
                                        :data
                                        (filter #(= (:id %) leaf-card-id))
                                        first)]
            (is (= {:id              mid-col-id
                    :name            "middle level col"
                    :type            "library-dashboards"
                    :authority_level nil}
                   (:collection leaf-card-response)))))))))

(deftest reset-contention-is-a-retryable-conflict-test
  (doseq [busy [:search.engine/appdb :search.engine/semantic]]
    (testing (str "a busy " (name busy) " lease")
      (let [events (atom [])]
        (mt/with-dynamic-fn-redefs [analytics/inc! (fn [& args] (swap! events conj args))
                                    search.engine/active-engines (constantly [:search.engine/semantic
                                                                              :search.engine/appdb])
                                    search/with-engine-lease (fn [engine _operation _thunk]
                                                               {:acquired? (not= busy engine)})]
          (is (= {:engine     (name busy)
                  :error-code "search-index-busy"
                  :message    "Another search index rebuild is running. Retry the reset after it finishes."}
                 (mt/user-http-request :crowberto :post 409 "search/re-init")))
          (is (not-any? (comp #{:metabase-api/unhandled-errors :metabase-search/index-error} first) @events)
              "expected contention is not counted as an initialization or unhandled API error"))))))

(deftest reset-open-api-declares-the-busy-response-test
  (let [responses (get-in (open-api/open-api-spec search.api/routes "/api/search")
                          [:paths "/api/search/re-init" :post :responses])]
    (is (contains? responses "2XX"))
    (is (= {:type       :object
            :required   ["engine" "error-code" "message"]
            :properties {"engine"     {:type :string}
                         "error-code" {:type :string, :const "search-index-busy"}
                         "message"    {:type :string}}}
           (get-in responses ["409" :content "application/json" :schema])))))

(deftest ^:synchronized force-reindex-test
  (when (search/supports-index?)
    (search.tu/with-temp-index-table
      (mt/with-model-cleanup [:model/Card]
        (let [[{id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                               :database_id (mt/id)
                                               :display :table
                                               :visualization_settings {}
                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                               :name "It boggles the mind!"}])]
          (mt/user-http-request :crowberto :post 200 "search/re-init")
          (let [search-results #(:data (mt/user-http-request :rasta :get % "search" :q "boggle" :search_engine "appdb"))]
            (is (try (t2/delete! (search.index/active-table)) (catch Exception _ :already-deleted)))
            (is (empty? (search-results 200)))
            (mt/user-http-request :crowberto :post 200 "search/force-reindex")
            (is (loop [attempts-left 5]
                  (if (and (pos? (try (t2/count (search.index/active-table)) (catch Exception _ 0)))
                           (some (comp #{id} :id) (search-results 200)))
                    ::success
                    (when (pos? attempts-left)
                      (Thread/sleep 200)
                      (recur (dec attempts-left))))))))))))

(defn- weights-url
  ([]
   "search/weights")
  ([params]
   (str (weights-url)
        (when (seq params) "?")
        (str/join "&" (map (fn [[k v]]
                             (str
                              (namespace k)
                              (when (namespace k) "/")
                              (name k)
                              "=" v))
                           params))))
  ([context params]
   (weights-url (assoc params :context (name context)))))

(deftest ^:synchronized weights-test
  (let [base-url         (weights-url)
        original-weights (search.config/weights)]
    (mt/with-temporary-setting-values [experimental-search-weight-overrides nil]
      (testing "default weights"
        (is (= original-weights (mt/user-http-request :crowberto :get 200 base-url)))
        (is (mt/user-http-request :rasta :put 403 (weights-url {:recency 4})))
        (is (= (assoc original-weights :recency 4.0)
               (mt/user-http-request :crowberto :put 200 (weights-url {:recency 4}))))
        (is (= (assoc original-weights :recency 4.0 :text 30.0)
               (mt/user-http-request :crowberto :put 200 (weights-url {:text 30}))))
        (is (= (assoc original-weights :recency 4.0 :text 30.0)
               (mt/user-http-request :crowberto :get 200 base-url)))))))

(deftest ^:synchronized weights-test-2
  (mt/with-temporary-setting-values [experimental-search-weight-overrides nil]
    (testing "custom context"
      (let [context          :none-given
            search-ctx       {:context context}
            context-url      (weights-url context {})
            original-weights (search.config/weights search-ctx)]
        (is (= original-weights (mt/user-http-request :crowberto :get 200 context-url)))
        (mt/user-http-request :rasta :put 403 (weights-url context {:recency 5}))
        (is (= original-weights
               (mt/user-http-request :crowberto :get 200 (weights-url context {:recency 5}))))
        (is (= (assoc original-weights :recency 5.0)
               (mt/user-http-request :crowberto :put 200 (weights-url context {:recency 5}))))
        (is (= (assoc original-weights :recency 5.0 :text 40.0)
               (mt/user-http-request :crowberto :put 200 (weights-url context {:text 40}))))
        (is (= (assoc original-weights :recency 5.0 :text 40.0)
               (mt/user-http-request :crowberto :get 200 context-url)))))))

(deftest ^:synchronized weights-test-3
  (let [base-url (weights-url)]
    (mt/with-temporary-setting-values [experimental-search-weight-overrides nil]
      (testing "all weights (nested)"
        (let [context     :all
              search-ctx  {:context context}
              context-url (weights-url context {})
              all-weights (search.config/weights search-ctx)]
          (is (= all-weights (mt/user-http-request :crowberto :get 200 context-url)))
          (is (= (mt/user-http-request :crowberto :get 200 base-url)
                 (:default (mt/user-http-request :crowberto :get 200 context-url))))
          (is (= (mt/user-http-request :crowberto :get 200 (weights-url :none-given {}))
                 (merge
                  (:default (mt/user-http-request :crowberto :get 200 context-url))
                  (:none-given (mt/user-http-request :crowberto :get 200 context-url)))))
          (mt/user-http-request :rasta :put 403 (weights-url context {:recency 4}))
          (mt/user-http-request :crowberto :put 400 (weights-url context {:recency 4}))
          (mt/user-http-request :crowberto :put 400 (weights-url context {:text 30}))
          (is (= all-weights (mt/user-http-request :crowberto :get 200 context-url))))))))

(deftest ^:synchronized weights-test-4
  (mt/with-temporary-setting-values [experimental-search-weight-overrides nil]
    (testing "ranker parameters"
      (let [context    :just-for-fun
            search-ctx {:context context}]
        (is (=? {:model/dataset 10.0}
                (mt/user-http-request :crowberto :put 200 (weights-url context {:model/dataset 10}))))
        (is (= 10.0 (search.config/scorer-param search-ctx :model :dataset)))
        (is (=? {:model/dataset 5.0}
                (mt/user-http-request :crowberto :put 200 (weights-url context {:model/dataset 5}))))
        (is (= 5.0 (search.config/scorer-param search-ctx :model :dataset)))))))

(deftest ^:synchronized weights-normalize-context-test
  (mt/with-temporary-setting-values [experimental-search-weight-overrides nil]
    (testing "the /weights endpoints normalize context, so introspection and overrides match search"
      (testing "surfaces that share a normalized context report the same weights"
        (is (= (mt/user-http-request :crowberto :get 200 (weights-url :global {}))
               (mt/user-http-request :crowberto :get 200 (weights-url :command-palette {})))))
      (testing "an override set via one normalized surface is read back via another"
        (mt/user-http-request :crowberto :put 200 (weights-url :command-palette {:recency 9}))
        (is (= 9.0 (:recency (mt/user-http-request :crowberto :get 200 (weights-url :search-app {})))))))))

(deftest ^:synchronized dashboard-questions
  (testing "Dashboard questions get a dashboard_id when searched"
    (let [search-name (random-uuid)
          named #(str search-name "-" %)]
      (mt/with-temp [:model/Dashboard {dash-id :id} {:name (named "dashboard")}]
        (mt/with-model-cleanup [:model/Card]
          (let [[{card-id :id} {reg-card-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                                        :database_id (mt/id)
                                                                        :display :table
                                                                        :visualization_settings {}
                                                                        :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                        :dashboard_id dash-id :name (named "dashboard card")} {:creator_id (mt/user->id :rasta)
                                                                                                                               :database_id (mt/id)
                                                                                                                               :display :table
                                                                                                                               :visualization_settings {}
                                                                                                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                                                               :name (named "regular card")}])]
            (mt/with-temp [:model/DashboardCard _ {:dashboard_id dash-id :card_id card-id}]
              ;; We need to update the entry for the card once the join is created.
              ;; This is not necessary in the real app because of how the index updates are batched.
              ;; Another solution would be to explicitly mark this data dependency, which we explicitly chose not to do for
              ;; now (see note of the Card spec).
              (search/update! (t2/instance :model/Card {:id card-id}))
              (testing "The card data also include `dashboard` info"
                (let [card (->> (mt/user-http-request :crowberto :get 200 "/search" :q search-name :include_dashboard_questions "true")
                                :data
                                (filter #(and (= "card" (:model %)) (= card-id (:id %))))
                                first)]
                  (is (some? card))
                  (is (= {:id dash-id
                          :name (named "dashboard")
                          :moderation_status nil}
                         (:dashboard card)))))
              (testing "Regular cards don't have it"
                (let [card (->> (mt/user-http-request :crowberto :get 200 "/search" :q search-name :include_dashboard_questions "true")
                                :data
                                (filter #(and (= "card" (:model %)) (= reg-card-id (:id %))))
                                first)]
                  (is (some? card))
                  (is (nil? (:dashboard card)))))
              (testing "Dashboard questions are only returned if you pass `include_dashboard_questions=true`"
                (is (= []
                       (->> (mt/user-http-request :crowberto :get 200 "/search" :q search-name :include_dashboard_questions "false")
                            :data
                            (filter #(and (= "card" (:model %)) (= card-id (:id %))))))))))))))
  (testing "Dashboard questions aren't searchable without a DashboardCard"
    (let [search-name (random-uuid)
          named #(str search-name "-" %)]
      (mt/with-temp [:model/Dashboard {dash-id :id} {:name "Dashboard"}]
        (mt/with-model-cleanup [:model/Card]
          (let [[_] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                          :database_id (mt/id)
                                          :display :table
                                          :visualization_settings {}
                                          :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                          :dashboard_id dash-id :name (named "dashboard card")}])]
            (is (= {:total 0
                    :data []}
                   (select-keys
                    (mt/user-http-request :crowberto :get 200 "/search" :q search-name :include_dashboard_questions "true")
                    [:total :data])))))))))

(deftest ^:synchronized include-metadata
  (testing "Include card result_metadata if include-metadata is set"
    (let [search-name (random-uuid)
          named #(str search-name "-" %)]
      (mt/with-model-cleanup [:model/Card]
        (let [[{reg-card-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                        :database_id (mt/id)
                                                        :display :table
                                                        :visualization_settings {}
                                                        :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                        :name            (named "regular card")
                                                        :result_metadata [{:name         "STATE"
                                                                           :display_name "State"
                                                                           :base_type    :type/Text
                                                                           :description  "The state or province of the account’s billing address."}]}])]
          (testing "Can include `result_metadata` info"
            (is (=? [{:description "The state or province of the account’s billing address."}]
                    (->> (mt/user-http-request :crowberto :get 200 "/search" :q search-name :include_metadata "true")
                         :data
                         (filter #(= reg-card-id (:id %)))
                         first
                         :result_metadata))))
          (testing "result_metadata not included by default"
            (is (nil?
                 (->> (mt/user-http-request :crowberto :get 200 "/search" :q search-name)
                      :data
                      (filter #(= reg-card-id (:id %)))
                      first
                      :result_metadata)))))))))

(deftest ^:synchronized prometheus-response-metrics-test
  (testing "Prometheus counters get incremented for error responses"
    (let [calls    (atom nil)
          observed (atom [])]
      (mt/with-dynamic-fn-redefs [analytics/inc!     (fn [metric & _] (swap! calls conj metric))
                                  analytics/observe! (fn [& args] (swap! observed conj (vec args)))]
        (testing "Success response"
          (let [response (search-request :crowberto :q "test")]
            (is (= 1 (count (filter #{:metabase-search/response-ok} @calls))))
            (is (= 0 (count (filter #{:metabase-search/response-error} @calls))))
            (testing "result count is observed and matches the response :total"
              (is (= [[:metabase-search/response-results (:total response)]]
                     (filter (comp #{:metabase-search/response-results} first) @observed))))))
        (testing "Bad request (400)"
          (mt/user-http-request :crowberto :get 400 "/search" :archived "meow")
          (is (= 1 (count (filter #{:metabase-search/response-ok} @calls))))
          ;; We do not treat client side errors as errors for our alerts.
          (is (= 0 (count (filter #{:metabase-search/response-error} @calls))))
          (is (= 1 (count (filter (comp #{:metabase-search/response-results} first) @observed)))
              "result count is not observed on error responses"))
        (testing "Unexpected server error (500)"
          (mt/with-dynamic-fn-redefs [search/search (fn [& _] (throw (Exception.)))]
            (mt/user-http-request :crowberto :get 500 "/search" :q "test")
            (is (= 1 (count (filter #{:metabase-search/response-ok} @calls))))
            (is (= 1 (count (filter #{:metabase-search/response-error} @calls))))
            (is (= 1 (count (filter (comp #{:metabase-search/response-results} first) @observed)))
                "result count is not observed on error responses")))))))

(deftest ^:synchronized multiple-limits-test
  (testing "Multiple `limit` query args should be handled correctly (#45345)"
    ;; The mock client sends repeated `:limit` keys as `limit=1&limit=3`, the same shape a real request would.
    (let [q (str "multiplelimits" (u/lower-case-en (mt/random-name)))]
      (mt/with-model-cleanup [:model/Card]
        (let [[_ _] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                          :database_id (mt/id)
                                          :display :table
                                          :visualization_settings {}
                                          :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                          :name (str q " one")} {:creator_id (mt/user->id :rasta)
                                                                 :database_id (mt/id)
                                                                 :display :table
                                                                 :visualization_settings {}
                                                                 :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                 :name (str q " two")}])
              total-count  (-> (mt/user-http-request :crowberto :get 200 "search" :q q)
                               :data count)
              result-count (-> (mt/user-http-request :crowberto :get 200 "search" :q q :limit 1 :limit 3)
                               :data count)]
          (is (= 2 total-count))
          (is (= 1 result-count)))))))

(deftest ^:synchronized delete-database-hides-cards-from-search-test
  (testing "When deleting a database, cards referring to that database should be hidden from search"
    (let [card-name (str (random-uuid))]
      ;; The search purge runs after the delete commits, and `with-temp` normally wraps its body in a rollback-only
      ;; transaction that never commits; this makes it commit for real, with explicit cleanup.
      (mt/test-helpers-set-global-values!
        (mt/with-temp [:model/Database {db-id :id} {:name "Test Database"} :model/Table {table-id :id} {:db_id db-id :name "Test Table"}]
          (mt/with-model-cleanup [:model/Card]
            (let [[{card-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                        :display :table
                                                        :visualization_settings {}
                                                        :name card-name
                                                        :database_id db-id
                                                        :table_id table-id
                                                        :dataset_query (let [mp (lib-be/application-database-metadata-provider db-id)]
                                                                         (lib/query mp (lib.metadata/table mp table-id)))}])]
              (search.tu/sync-reindex!)
              (testing "Card should be visible in search before database deletion"
                (let [search-results (mt/user-http-request :crowberto :get 200 "search" :q card-name)]
                  (is (some #(= (:id %) card-id) (:data search-results))
                      "Card should be found in search results before database deletion")))
              (testing "Card should be hidden from search after database deletion"
                (database/delete-databases! [db-id])
                (is (not (t2/exists? :model/Card :id card-id)))
                (let [search-results (mt/user-http-request :crowberto :get 200 "search" :q card-name)]
                  (is (not (some #{card-id}
                                 (mapv :id (:data search-results))))
                      "Card should not be found in search results after database deletion"))))))))))

(deftest collection-filter-test
  (mt/with-model-cleanup [:model/Dashboard :model/Card :model/Collection]
    (let [card-row      {:creator_id             (mt/user->id :rasta)
                         :database_id            (mt/id)
                         :display                :table
                         :visualization_settings {}
                         :dataset_query          (lib/native-query (mt/metadata-provider) "SELECT 1")}
          [{parent-coll :id}]     (collection/create-collections! [{:name "Parent Collection"
                                                                    :location "/"}])
          [{child-coll :id}]      (collection/create-collections! [{:name "Child Collection"
                                                                    :location (collection/location-path parent-coll)}])
          [{grandchild-coll :id}] (collection/create-collections! [{:name "Grandchild Collection"
                                                                    :location (collection/location-path parent-coll child-coll)}])
          [{parent-card :id} {child-card :id} {grandchild-card :id}]
          (card/create-cards! [(assoc card-row :collection_id parent-coll :name "Parent Card")
                               (assoc card-row :collection_id child-coll :name "Child Card")
                               (assoc card-row :collection_id grandchild-coll :name "Grandchild Card")])
          [{parent-dash :id}]     (dashboard/create-dashboards! [{:collection_id parent-coll
                                                                  :name          "Parent Dashboard"
                                                                  :creator_id    (mt/user->id :rasta)}])
          [{other-card :id}]      (card/create-cards! [(assoc card-row :collection_id nil :name "No Collection Card")])]
      (testing "Filter by parent collection returns parent and all descendants"
        (let [results (mt/user-http-request :crowberto :get 200 "search" :collection parent-coll)]
          (is (= #{["card" child-card]
                   ["card" grandchild-card]
                   ["card" parent-card]
                   ["collection" child-coll]
                   ["collection" grandchild-coll]
                   ["collection" parent-coll]
                   ["dashboard" parent-dash]}
                 (set (map (juxt :model :id) (:data results)))))))
      (testing "Filter by child collection returns child and descendants only"
        (let [results (mt/user-http-request :crowberto :get 200 "search" :collection child-coll)]
          (is (= #{["card" child-card]
                   ["card" grandchild-card]
                   ["collection" child-coll]
                   ["collection" grandchild-coll]}
                 (set (map (juxt :model :id) (:data results)))))))
      (testing "Filter by leaf collection returns only that collection's items"
        (let [results (mt/user-http-request :crowberto :get 200 "search" :collection grandchild-coll)]
          (is (= #{["card" grandchild-card] ["collection" grandchild-coll]}
                 (set (map (juxt :model :id) (:data results)))))))
      (testing "Filter by non-existent collection returns no results"
        (let [results (mt/user-http-request :crowberto :get 200 "search" :collection 99999)]
          (is (empty? (:data results)))))
      (testing "Items with no collection are not included when filtering by collection"
        (let [results (mt/user-http-request :crowberto :get 200 "search" :collection parent-coll)]
          (is (not-any? #{["card" other-card]} (map (juxt :model :id) (:data results)))))))))

(deftest collection-filter-with-search-string-test
  (mt/with-temp [:model/Collection {coll-1 :id} {:name "Collection 1"} :model/Collection _ {:name "Collection 2"}]
    (mt/with-model-cleanup [:model/Card]
      (let [[{card-1 :id} _] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                   :database_id (mt/id)
                                                   :display :table
                                                   :visualization_settings {}
                                                   :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                   :collection_id coll-1 :name "Test Card"} {:creator_id (mt/user->id :rasta)
                                                                                             :database_id (mt/id)
                                                                                             :display :table
                                                                                             :visualization_settings {}
                                                                                             :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                                                             :collection_id coll-1 :name "Other Card"}])]
        (testing "Search string filters results within the specified collection"
          (let [results (mt/user-http-request :crowberto :get 200 "search"
                                              :q "Test"
                                              :collection coll-1)]
            (is (= #{card-1}
                   (set (map :id (:data results)))))))))))

(deftest published-table-not-in-collection-search-oss-test
  (testing "In OSS, published tables should NOT appear in collection-filtered search"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Collection {parent-coll :id} {:name "OSS Test Collection" :location "/"}]
        (mt/with-model-cleanup [:model/Card]
          (let [[{card-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                      :database_id (mt/id)
                                                      :display :table
                                                      :visualization_settings {}
                                                      :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                      :collection_id parent-coll :name "OSS Test Card"}])]
            (mt/with-temp [:model/Table {table-id :id} {:name "OSS Published Table"}
                           :model/TableUserSettings _ {:table_id table-id :is_published true :collection_id parent-coll}]
              (testing "Collection-filtered search should NOT include published tables in OSS"
                (let [results (mt/user-http-request :crowberto :get 200 "search" :collection parent-coll)
                      found   (set (map (juxt :model :id) (:data results)))]
                  (is (contains? found ["card" card-id])
                      "Card in collection should be included")
                  (is (not (contains? found ["table" table-id]))
                      "Published table should NOT be included in collection search in OSS"))))))))))

(deftest collection-filter-respects-permissions-test
  (testing "GET /api/search?collection=<id> excludes results the user cannot read, and includes them once granted (metabase#entity-picker)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Card :model/Collection]
        (let [[{coll-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
              [{card-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                    :database_id (mt/id)
                                                    :display :table
                                                    :visualization_settings {}
                                                    :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                    :collection_id coll-id :name "scoped one"}])]
          (is (empty? (:data (mt/user-http-request :rasta :get 200 "search" :collection coll-id))))
          (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
          (is (= #{["card" card-id] ["collection" coll-id]}
                 (set (map (juxt :model :id)
                           (:data (mt/user-http-request :rasta :get 200 "search" :collection coll-id)))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         Measure Search Tests (Phase 4)                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest measure-search-by-description-test
  (testing "Should be able to find measures by description"
    (let [unique-desc (mt/random-name)]
      (mt/with-model-cleanup [:model/Measure]
        (measure/create-measures! [(assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id) :name "Some Measure" :description unique-desc)])
        (is (=? [{:name "Some Measure" :model "measure" :description unique-desc}]
                (search-request-data :crowberto :q unique-desc)))))))

(deftest measure-table-db-id-filter-test
  (testing "Measures are returned when searching with matching table_db_id"
    (let [measure-name (mt/random-name)]
      (mt/with-model-cleanup [:model/Measure]
        (measure/create-measures! [(assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id) :name measure-name)])
        (is (=? [{:name measure-name :model "measure"}]
                (search-request-data :crowberto :q measure-name
                                     :table_db_id (mt/id)))))))
  (testing "Measures are NOT returned when searching with non-matching table_db_id"
    (let [measure-name (mt/random-name)]
      (mt/with-temp [:model/Database {other-db-id :id} {}]
        (mt/with-model-cleanup [:model/Measure]
          (measure/create-measures! [(assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id) :name measure-name)])
          (is (= []
                 (binding [*search-request-results-database-id* other-db-id]
                   (search-request-data :crowberto :q measure-name
                                        :table_db_id other-db-id)))))))))

(deftest measure-search-result-shape-test
  (testing "Measure search results contain table and database context fields"
    (let [measure-name (mt/random-name)]
      (mt/with-model-cleanup [:model/Measure]
        (measure/create-measures! [(assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id)
                                          :name       measure-name
                                          :definition (table-count-definition (mt/id) (mt/id :venues)))])
        (is (=? [{:name        measure-name
                  :model       "measure"
                  :table_id    true
                  :table_name  "VENUES"
                  :database_id true}]
                (search-request-data-with identity :crowberto
                                          :q measure-name :models "measure")))))))

(deftest measure-models-filter-test
  (testing "Filtering by models=measure returns only measures"
    (with-search-items-in-root-collection "test"
      (let [results (search-request-data :crowberto :q "test" :models "measure")]
        (is (= 1 (count results)))
        (is (= "measure" (-> results first :model)))))))

(deftest measure-permissions-with-data-access-test
  (testing "User with view-data access can see measures in search"
    (mt/with-temp [:model/Database                   {db-id :id} {}
                   :model/Table                      {table-id :id} {:db_id db-id :schema nil}
                   :model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _ {:group_id group-id :user_id (mt/user->id :rasta)}]
      (mt/with-model-cleanup [:model/Measure]
        (measure/create-measures! [(assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id) :name "test measure" :definition (table-count-definition db-id table-id))])
        (mt/with-no-data-perms-for-all-users!
          (perms/set-database-permission! group-id db-id :perms/view-data :unrestricted)
          (perms/set-table-permission! group-id (t2/select-one :model/Table :id table-id) :perms/create-queries :query-builder)
          (is (=? [{:name "test measure" :model "measure"}]
                  (binding [*search-request-results-database-id* db-id]
                    (search-request-data :rasta :q "test measure")))))))))

(deftest measure-archive-round-trip-test
  (testing "Archived measures appear in archived results and not in default results"
    (let [measure-name (mt/random-name)]
      (mt/with-model-cleanup [:model/Measure]
        (let [[{measure-id :id}] (measure/create-measures! [(assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id) :name measure-name)])]
          (testing "measure appears in default (non-archived) results"
            (is (=? [{:name measure-name :model "measure"}]
                    (search-request-data :crowberto :q measure-name))))
          (testing "after archiving, measure disappears from default results"
            (measure/update-measures! [{:id measure-id :archived true}])
            (is (= [] (search-request-data :crowberto :q measure-name))))
          (testing "archived measure appears in archived=true results"
            (is (=? [{:name measure-name :model "measure" :archived true}]
                    (search-request-data :crowberto :q measure-name :archived "true"))))
          (testing "after unarchiving, measure returns to default results"
            (measure/update-measures! [{:id measure-id :archived false}])
            (is (=? [{:name measure-name :model "measure"}]
                    (search-request-data :crowberto :q measure-name)))))))))

(deftest ^:synchronized measure-appdb-engine-test
  (when (search/supports-index?)
    (testing "Measures are indexed and returned by the appdb search engine"
      (let [measure-name (mt/random-name)]
        (search.tu/with-temp-index-table
          (mt/with-temp [:model/Measure _ {:name measure-name}]
            (search.tu/sync-reindex!)
            (is (=? [{:name measure-name :model "measure"}]
                    (search-request-data :crowberto :q measure-name
                                         :search_engine "appdb"
                                         :models "measure")))))))))

(deftest ^:synchronized search-results-do-not-expose-is-published-test
  ;; Create the index table before `with-temp` opens its transaction. On H2 and MySQL, DDL on the ambient
  ;; connection would commit that transaction, preventing rollback and leaking rows into later tests. The nested
  ;; scope below reuses this table. Use `-if-supported` because the rest of the test does not require an index and
  ;; should still run where the app DB cannot support one.
  (search.tu/with-temp-index-table-if-supported
    (testing "the internal is_published permission signal never carries a value in search API responses"
      (let [table-name (mt/random-name)]
        (mt/with-temp [:model/Table {table-id :id} {:name table-name}
                       :model/TableUserSettings _ {:table_id table-id :is_published true}]
          (testing "in-place engine"
            (let [rows (:data (mt/user-http-request :crowberto :get 200 "search"
                                                    :q table-name :models "table" :search_engine "in-place"))]
              (is (seq rows))
              (is (every? (comp nil? :is_published) rows))))
          (when (search/supports-index?)
            (testing "appdb engine"
              (search.tu/with-temp-index-table
                (search.tu/sync-reindex!)
                (let [rows (:data (mt/user-http-request :crowberto :get 200 "search"
                                                        :q table-name :models "table" :search_engine "appdb"))]
                  (is (seq rows))
                  (is (every? (comp nil? :is_published) rows)))))))))))

(deftest exploration-description-searchable-in-place-test
  (testing "explorations match on :description in the in-place engine (parity with the appdb spec)"
    (let [description (mt/random-name)]
      (mt/with-temp [:model/Exploration _ {:name        "desc-probe-exploration"
                                           :description description
                                           :creator_id  (mt/user->id :crowberto)}]
        (is (=? [{:model "exploration" :name "desc-probe-exploration"}]
                (search-request-data :crowberto :q description :search_engine "in-place")))))))

(deftest ^:synchronized collection-search-by-description-test
  ;; Create the index table before `with-temp` opens its transaction, as in
  ;; `search-results-do-not-expose-is-published-test`, so DDL on H2 and MySQL cannot commit it.
  (search.tu/with-temp-index-table-if-supported
    (testing "collections match on their description"
      (let [description (mt/random-name)
            expected    [{:model "collection", :name "desc-probe-collection", :description description}]]
        (mt/with-temp [:model/Collection _ {:name "desc-probe-collection", :description description}]
          (testing "in-place engine"
            (is (=? expected (search-request-data :crowberto :q description :search_engine "in-place"))))
          (when (search/supports-index?)
            (testing "appdb engine"
              (search.tu/with-temp-index-table
                (search/reindex! {:async? false :in-place? true})
                (is (=? expected (search-request-data :crowberto :q description :search_engine "appdb")))))))))))

(deftest ^:synchronized collection-description-permissions-test
  (search.tu/with-temp-index-table-if-supported
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [description (mt/random-name)
            expected    [{:model "collection", :name "Readable collection", :description description}]]
        (mt/with-temp [:model/Collection                 readable {:name "Readable collection", :description description}
                       :model/Collection                 _        {:name "Hidden collection", :description description}
                       :model/PermissionsGroup           group    {}
                       :model/PermissionsGroupMembership _        {:user_id  (mt/user->id :rasta)
                                                                   :group_id (u/the-id group)}]
          (perms/grant-collection-read-permissions! group (u/the-id readable))
          (is (=? expected (search-request-data :rasta :q description :search_engine "in-place")))
          (search.tu/with-temp-index-table
            (search/reindex! {:async? false :in-place? true})
            (is (=? expected (search-request-data :rasta :q description :search_engine "appdb")))))))))

(deftest ^:synchronized search-in-worktree-test
  (when (and config/ee-available? (search/supports-index?))
    (worktree.tu/with-committed-worktree [worktree-id]
      (mt/with-additional-premium-features #{:remote-sync}
        (mdb/with-worktree-scope worktree-id
          (remote-sync/ensure-built-ins!)
          (search/build-worktree-index!))
        (try
          (search.tu/with-sync-search-indexing
            (mt/with-model-cleanup [:model/Card]
              (let [search-term "Worktree search endpoint card"
                    opts        (worktree.tu/worktree-request-options worktree-id)
                    mp          (mt/metadata-provider)
                    card        {:name                   search-term
                                 :display                "table"
                                 :visualization_settings {}
                                 :dataset_query          (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                    main-id     (:id (mt/user-http-request :crowberto :post 200 "card" card))
                    wt-card-id  (:id (mt/user-http-request :crowberto :post 200 "card" opts card))
                    found       (fn [& args]
                                  (->> (apply mt/user-http-request :crowberto :get 200 "search" args)
                                       :data
                                       (filter (comp #{search-term} :name))
                                       (into #{} (map :id))))]
                (testing "search in worktree finds its content and not main app's"
                  (is (= #{wt-card-id} (found opts :q search-term :models "card" :search_engine "appdb"))))
                (testing "search in main app finds its content and not worktree's"
                  (is (= #{main-id} (found :q search-term :models "card")))))))
          (finally
            ;; The fixture's temporary index tables have no metadata, so no sweep finds the worktree's.
            (mdb/with-worktree-scope worktree-id
              (some-> (search.index/active-table) search.db/drop-search-index-table-if-exists!))))))))

(deftest ^:synchronized curated-filter-library-in-worktree-test
  (when (and config/ee-available? (search/supports-index?))
    (worktree.tu/with-committed-worktree [worktree-id]
      (mt/with-additional-premium-features #{:library :remote-sync}
        (mdb/with-worktree-scope worktree-id
          (remote-sync/ensure-built-ins!))
        (try
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/Collection {library-id :id}  {:type "library-dashboards", :is_remote_synced false}
                           :model/Collection {child-id :id}    {:type             "library-dashboards"
                                                                :location         (str "/" library-id "/")
                                                                :is_remote_synced false}
                           :model/Collection {plain-id :id}    {:is_remote_synced false}
                           :model/Collection {synced-id :id}   {:is_remote_synced true}
                           :model/Collection {imported-id :id} {:type             "library-dashboards"
                                                                :location         (str "/" plain-id "/")
                                                                :is_remote_synced false}
                           :model/Card       _                 {:name "Quixotic library card", :collection_id library-id}
                           :model/Dashboard  _                 {:name          "Quixotic library dashboard"
                                                                :collection_id child-id}
                           :model/Card       _                 {:name "Quixotic imported card", :collection_id imported-id}
                           :model/Card       _                 {:name "Quixotic synced card", :collection_id synced-id}
                           :model/Card       _                 {:name "Quixotic plain card", :collection_id plain-id}
                           :model/Document   {doc-id :id}      {:name "Quixotic document", :collection_id library-id}
                           :model/Card       _                 {:name          "Quixotic card in a document"
                                                                :collection_id library-id
                                                                :document_id   doc-id}]
              (search/build-worktree-index!)
              (doseq [engine         ["appdb" "in-place"]
                      mark-official? [false true]]
                (testing (str engine ", mark official " mark-official?)
                  (mt/with-temp-env-var-value! [mb-git-sync-mode "git"
                                                mb-git-sync-type "read-write"
                                                mb-git-sync-url "https://example.com/repo.git"
                                                mb-git-sync-mark-official mark-official?]
                    (let [response (mt/user-http-request :crowberto :get 200 "search"
                                                         (worktree.tu/worktree-request-options worktree-id)
                                                         :q "quixotic" :curated true :search_engine engine)]
                      (is (= (str "search.engine/" engine) (:engine response)))
                      (is (= (cond-> #{"Quixotic library card" "Quixotic library dashboard"}
                               mark-official? (conj "Quixotic synced card"))
                             (into #{} (map :name) (:data response))))))))))
          (finally
            ;; The fixture's temporary index tables have no metadata, so no sweep finds the worktree's.
            (mdb/with-worktree-scope worktree-id
              (some-> (search.index/active-table) search.db/drop-search-index-table-if-exists!))))))))

(deftest ^:synchronized segment-created-by-filter-test
  (testing "Segments are filtered by their creator"
    (let [segment-name "Creator Filter Segment Probe"
          search       (fn [user-id]
                         (search-request-data :crowberto :q segment-name :models "segment" :created_by user-id))]
      (search.tu/with-appdb-search-and-legacy-search
        (mt/with-model-cleanup [:model/Segment]
          (segment/create-segments! [(assoc (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id)
                                            :name       segment-name
                                            :creator_id (mt/user->id :rasta))])
          (is (=? [{:model "segment" :name segment-name}]
                  (search (mt/user->id :rasta))))
          (is (= []
                 (search (mt/user->id :crowberto)))))))))

(defn- keyword-engines []
  (filter search.engine/supported-engine? [:search.engine/in-place :search.engine/appdb]))

(deftest native-query-false-preserves-models-test
  (let [search-term (mt/random-name)]
    (mt/with-temp [:model/Card {card-id :id} {:name search-term}
                   :model/Dashboard {dashboard-id :id} {:name search-term}
                   :model/Collection {collection-id :id} {:name search-term}]
      (search/reindex! {:async? false, :in-place? true})
      (doseq [engine (keyword-engines)]
        (testing (name engine)
          (let [search! (fn [& params]
                          (->> (apply mt/user-http-request :crowberto :get 200 "search"
                                      :q search-term :search_engine (name engine) params)
                               :data
                               (map (juxt :model :id))
                               set))]
            (is (= #{["card" card-id] ["dashboard" dashboard-id] ["collection" collection-id]}
                   (search!)
                   (search! :search_native_query false)))))))))

(deftest verified-feature-consistency-test
  (let [search-term (mt/random-name)]
    (mt/with-temp [:model/Card {verified-id :id} {:name search-term}
                   :model/Card _ {:name search-term}]
      (mt/with-verified! {:card [verified-id]}
        (doseq [engine (keyword-engines)]
          (testing (name engine)
            (mt/with-premium-features #{:content-verification}
              (is (= #{verified-id}
                     (->> (mt/user-http-request :crowberto :get 200 "search" :q search-term
                                                :search_engine (name engine) :verified true)
                          :data (map :id) set))))
            (doseq [features [#{} #{:official-collections}]]
              (mt/with-premium-features features
                (mt/assert-has-premium-feature-error
                 "Content verification"
                 (mt/user-http-request :crowberto :get 402 "search" :q search-term
                                       :search_engine (name engine) :verified true))))))))))

(deftest archived-available-models-requires-write-test
  (let [search-term (mt/random-name)]
    (mt/with-temp [:model/Collection {read-only-id :id} {}
                   :model/Collection {writable-id :id} {}
                   :model/Dashboard {dashboard-id :id} {:name search-term, :collection_id read-only-id}
                   :model/Card {card-id :id} {:name search-term, :collection_id writable-id}
                   :model/Card {card-2-id :id} {:name search-term, :collection_id writable-id}]
      (perms/revoke-collection-permissions! (perms/all-users-group) read-only-id)
      (perms/grant-collection-read-permissions! (perms/all-users-group) read-only-id)
      (perms/grant-collection-readwrite-permissions! (perms/all-users-group) writable-id)
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id) {:archived true})
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived true})
      (mt/user-http-request :crowberto :put 200 (str "card/" card-2-id) {:archived true})
      (doseq [engine (keyword-engines)]
        (testing (name engine)
          (let [response (mt/user-http-request :rasta :get 200 "search" :q search-term
                                               :search_engine (name engine) :archived true
                                               :calculate_available_models true)]
            (is (= #{card-id card-2-id} (set (map :id (:data response)))))
            (with-redefs [search.config/*db-max-results* 1]
              (let [capped (mt/user-http-request :rasta :get 200 "search" :q search-term
                                                 :search_engine (name engine) :archived true
                                                 :include_model_counts true)]
                (is (=? {:total_capped true :model_counts {:card 1}} capped))
                (is (= #{"card"} (set (:available_models capped))))))
            (is (= #{"card"} (set (:available_models response))))))))))

(deftest open-date-boundary-test
  (let [search-term   (mt/random-name)
        day-before    #t "2023-05-03T10:30Z[UTC]"
        minute-before #t "2023-05-04T10:29Z[UTC]"
        boundary      #t "2023-05-04T10:30Z[UTC]"
        within-minute #t "2023-05-04T10:30:20Z[UTC]"
        minute-after  #t "2023-05-04T10:31Z[UTC]"
        day-after     #t "2023-05-05T10:30Z[UTC]"]
    (mt/with-temp [:model/Card {day-before-id :id}    {:name search-term, :created_at day-before}
                   :model/Card {minute-before-id :id} {:name search-term, :created_at minute-before}
                   :model/Card {boundary-id :id}      {:name search-term, :created_at boundary}
                   :model/Card {within-minute-id :id} {:name search-term, :created_at within-minute}
                   :model/Card {minute-after-id :id}  {:name search-term, :created_at minute-after}
                   :model/Card {day-after-id :id}     {:name search-term, :created_at day-after}]
      (doseq [[card-id timestamp] [[day-before-id day-before]
                                   [minute-before-id minute-before]
                                   [boundary-id boundary]
                                   [within-minute-id within-minute]
                                   [minute-after-id minute-after]
                                   [day-after-id day-after]]]
        (t2/insert! :model/Revision {:model     "Card"
                                     :model_id  card-id
                                     :user_id   (mt/user->id :crowberto)
                                     :timestamp timestamp
                                     :object    {}}))
      (search/reindex! {:async? false, :in-place? true})
      (doseq [engine (keyword-engines)
              param [:created_at :last_edited_at]
              [date-range expected] {"2023-05-04~"          #{day-after-id}
                                     "2023-05-04T10:30:00~" #{minute-after-id day-after-id}
                                     "~2023-05-04"          #{day-before-id}
                                     "~2023-05-04T10:30:00" #{day-before-id minute-before-id}}]
        (testing (str (name engine) " " param " " date-range)
          (is (= expected
                 (->> (mt/user-http-request :crowberto :get 200 "search" :q search-term
                                            :search_engine (name engine) param date-range)
                      :data (map :id) set))))))))

(deftest archived-writable-collections-test
  (mt/with-temp [:model/Collection {shared-id :id} {}]
    (perms/grant-collection-readwrite-permissions! (perms/all-users-group) shared-id)
    (let [personal-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :rasta))]
      (doseq [[location collection-id] [[:root nil] [:personal personal-id] [:shared shared-id]]]
        (testing (name location)
          (let [search-term (mt/random-name)]
            (mt/with-temp [:model/Card {card-id :id} {:name search-term, :collection_id collection-id}]
              (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:archived true})
              (doseq [engine (keyword-engines)]
                (testing (name engine)
                  (let [response (mt/user-http-request :rasta :get 200 "search" :q search-term
                                                       :search_engine (name engine) :archived true
                                                       :calculate_available_models true)]
                    (is (= #{card-id} (set (map :id (:data response)))))
                    (is (= #{"card"} (set (:available_models response))))))))))))))

(deftest ^:parallel internal-search-options-are-not-documented-test
  (let [spec (open-api/open-api-spec search.api/routes "/api/search")]
    (doseq [path ["/api/search" "/api/search/debug"]
            :let [operation (get-in spec [:paths path :get])]]
      (testing path
        (is (some? operation))
        (is (not (contains? operation :requestBody)))
        (is (some #{"q"} (map :name (:parameters operation))))
        (is (not-any? #{"ids" "display_type" "model_ancestors"} (map :name (:parameters operation))))
        (is (not-any? #(str/starts-with? (:name %) "vector_search_") (:parameters operation)))
        (is (not (str/includes? (:description operation) "vector_search_")))))))

(deftest http-parameter-coverage-test
  (let [context-keys (set (map first (drop 2 search.config/SearchContext)))
        vector-keys  #{:allow-missing-index?
                       :ef-search
                       :explain?
                       :force-index?
                       :max-scan-tuples
                       :strategy}]
    (doseq [[param] (drop 2 @#'search.api/search-debug-request-schema)]
      (testing (str param)
        (if (@#'search.api/http-only-params param)
          (is (contains? #{:expected_result_type :expected_result_id :for_user_id} param))
          (let [[k nested :as path] (#'search.api/http-param->context-path param)]
            (is (contains? context-keys k))
            (case k
              :filters (is (contains? search.config/filters nested))
              :vector-search (is (contains? vector-keys nested))
              (is (= 1 (count path))))))))))

(deftest removed-http-filters-test
  (mt/with-dynamic-fn-redefs [search/search (fn [_] (throw (AssertionError. "Search must not run")))
                              search/diagnose (fn [& _] (throw (AssertionError. "Diagnosis must not run")))]
    (doseq [[endpoint params] [["search" [:q "bird"]]
                               ["search/debug" [:q "bird" :expected_result_type "card" :expected_result_id 1]]]
            param [:ids :display_type]
            value ["" "1" ["1" "2"]]]
      (testing (str endpoint " " param " " value)
        (is (= (str "The search parameter " (name param) " is no longer supported. Remove it from your request.")
               (apply mt/user-http-request :crowberto :get 400 endpoint (concat params [param value]))))))))
