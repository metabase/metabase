(ns metabase.search.impl-test
  "There are a lot more tests around search in [[metabase.search.api-test]]. TODO: we should move more of those tests
  into this namespace."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.queries-rest.api.card :as api.card]
   [metabase.queries.models.card :as card]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.config :as search.config]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.search.worktree :as search.worktree]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.test-util :as tracing.tu]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest ^:parallel parse-engine-test
  (testing "Default engine"
    (is (= "search.engine" (namespace (#'search.impl/parse-engine nil)))))
  (testing "Unknown engine resolves to the default"
    (is (=  (#'search.impl/parse-engine nil)
            (#'search.impl/parse-engine "vespa"))))
  (testing "Removed engine resolves to the default, in the search context too"
    (let [engine (fn [search-engine]
                   (:search-engine (search.impl/search-context (cond-> {:current-user-id       (mt/user->id :crowberto)
                                                                        :is-superuser?         true
                                                                        :is-impersonated-user? false
                                                                        :is-sandboxed-user?    false
                                                                        :is-routed-user?       false
                                                                        :search-string         "x"}
                                                                 search-engine (assoc :search-engine search-engine)))))]
      (is (= (engine nil) (engine "in-place")))))
  (testing "Registered engines"
    (when (search/supports-index?)
      (is (= :search.engine/appdb (#'search.impl/parse-engine "appdb"))))
    (testing "Legacy engine name"
      (when (search/supports-index?)
        (is (= :search.engine/appdb (#'search.impl/parse-engine "fulltext"))))))
  ;; We don't currently leverage subclasses.
  #_(when (search/supports-index?)
      (testing "Subclasses"
        (is (= :search.engine/hybrid (#'search.impl/parse-engine "hybrid"))))))

(deftest vector-search-knobs-absent-test
  ;; threading and gating of the knobs is covered end-to-end in [[metabase.search.api-test]]; this pins the
  ;; contract that search-context must never DEFAULT them -- absence is what lets the semantic engine fall
  ;; back to its setting-backed defaults, and the schema's default-value transformer makes that easy to
  ;; break by adding an innocent-looking :default
  (let [ctx (search.impl/search-context {:current-user-id       1
                                         :is-superuser?         true
                                         :is-impersonated-user? false
                                         :is-sandboxed-user?    false
                                         :is-routed-user?       false
                                         :models                nil
                                         :search-string         "x"})]
    (is (not (contains? ctx :vector-search)))))

(deftest ^:parallel top-results-ties-test
  (testing "equal scores are ordered by model and string id, including at the limit"
    (let [results [{:score [1], :model "table", :id 1}
                   {:score [1], :model "card", :id 2}
                   {:score [1], :model "card", :id 10}
                   {:score [2], :model "table", :id 9}]]
      (doseq [rows [results (reverse results)]]
        (is (= [["table" 9] ["card" 10] ["card" 2]]
               (map (juxt :model :id) (#'search.impl/top-results rows 3 identity))))))))

(deftest ^:parallel top-results-indexed-entity-ties-test
  (testing "indexed entities of two model indexes that share an id still come out in one order"
    (let [results [{:score [1], :model "indexed-entity", :id 5, :model_index_id 2}
                   {:score [1], :model "indexed-entity", :id 5, :model_index_id 1}]]
      (doseq [rows [results (reverse results)]]
        (is (= [1 2] (map :model_index_id (#'search.impl/top-results rows 2 identity))))))))

(deftest ^:parallel top-results-test
  (testing "fewer results than the limit come out in score order, without their scores"
    (let [items (for [i (reverse (range 10))]
                  {:score [2 2 i], :name (str "item " i)})]
      (is (= (map #(dissoc % :score) items)
             (#'search.impl/top-results (shuffle items) 200 identity)))))
  (testing "more results than the limit keep the best ones, in score order"
    (let [items (for [i (reverse (range (+ 10 search.config/max-filtered-results)))]
                  {:score [1 2 3 i], :name (str "item " i)})]
      (is (= (map :name (take 20 items))
             (map :name (#'search.impl/top-results (shuffle items) 20 identity)))))))

(deftest search-db-call-count-test
  (search.tu/with-appdb-search
    (testing "search takes the same number of DB calls for 1 result of each model and for 3 of each"
      (let [small (mt/random-name)
            large (mt/random-name)]
        (mt/with-temp
          [:model/Card      _ {:name (str "card db 1 " small)}
           :model/Dashboard _ {:name (str "dash 1 " small)}
           :model/Database  _ {:name (str "database 1 " small)}
           :model/Card      _ {:name (str "metric 1 " small) :type :metric}
           :model/Segment   _ {:name (str "segment 1 " small)}
           :model/Card      _ {:name (str "card db 1 " large)}
           :model/Card      _ {:name (str "card db 2 " large)}
           :model/Card      _ {:name (str "card db 3 " large)}
           :model/Dashboard _ {:name (str "dash 1 " large)}
           :model/Dashboard _ {:name (str "dash 2 " large)}
           :model/Dashboard _ {:name (str "dash 3 " large)}
           :model/Database  _ {:name (str "database 1 " large)}
           :model/Database  _ {:name (str "database 2 " large)}
           :model/Database  _ {:name (str "database 3 " large)}
           :model/Card      _ {:name (str "metric 1 " large) :type :metric}
           :model/Card      _ {:name (str "metric 2 " large) :type :metric}
           :model/Card      _ {:name (str "metric 3 " large) :type :metric}
           :model/Segment   _ {:name (str "segment 1 " large)}
           :model/Segment   _ {:name (str "segment 2 " large)}
           :model/Segment   _ {:name (str "segment 3 " large)}]
          (search/reindex! {:async? false :in-place? true})
          (mt/with-current-user (mt/user->id :crowberto)
            (let [counted (fn [search-string]
                            (binding [config/*request-id* (random-uuid)]
                              (let [ctx (search.impl/search-context
                                         {:search-string         search-string
                                          :search-engine         :search.engine/appdb
                                          :archived?             false
                                          :models                search.config/all-models
                                          :current-user-id       (mt/user->id :crowberto)
                                          :is-superuser?         true
                                          :is-impersonated-user? false
                                          :is-sandboxed-user?    false
                                          :is-routed-user?       false
                                          :limit-int             100})]
                                (t2/with-call-count [call-count]
                                  (let [results (search.impl/search ctx)]
                                    [(count (:data results)) (call-count)])))))]
              (counted small)
              (counted large)
              (let [[small-rows small-calls] (counted small)
                    [large-rows large-calls] (counted large)]
                (is (= [5 15] [small-rows large-rows]))
                (is (= small-calls large-calls))))))))))

(deftest card-permission-hydration-test
  (mt/with-test-user :crowberto
    (let [card (fn [id model]
                 (t2/instance :model/Card {:id            id
                                           :model         model
                                           :collection_id nil
                                           :document_id   nil}))
          rows [(card 1 "card") (card 2 "dataset") (card 3 "metric")]]
      (testing "Only active metrics need a read check"
        (is (= {[:model/Card 3] {:can_read true}}
               (#'search.impl/model-check-answers :read rows))))
      (testing "Archived Cards need only a write check"
        (is (= {[:model/Card 1] {:can_write true}
                [:model/Card 2] {:can_write true}
                [:model/Card 3] {:can_write true}}
               (#'search.impl/model-check-answers :archived rows)))))))

(deftest created-at-correctness-test
  (search.tu/with-appdb-search
    (let [search-term   "created-at-filtering"
          new           #t "2023-05-04T10:00Z[UTC]"
          two-years-ago (t/minus new (t/years 2))]
      (mt/with-clock new
        (mt/with-temp
          [:model/Dashboard  {dashboard-new :id} {:name       search-term
                                                  :created_at new}
           :model/Dashboard  {dashboard-old :id} {:name       search-term
                                                  :created_at two-years-ago}
           :model/Database   {db-new :id}       {:name       search-term
                                                 :created_at new}
           :model/Database   {db-old :id}      {:name       search-term
                                                :created_at two-years-ago}
           :model/Table      {table-new :id}    {:name       search-term
                                                 :db_id      db-new
                                                 :created_at new}
           :model/Table      {table-old :id}    {:name       search-term
                                                 :db_id      db-old
                                                 :created_at two-years-ago}
           :model/Collection {coll-new :id}     {:name       search-term
                                                 :created_at new}
           :model/Collection {coll-old :id}     {:name       search-term
                                                 :created_at two-years-ago}
           :model/Card       {card-new :id}     {:name       search-term
                                                 :created_at new}
           :model/Card       {card-old :id}     {:name       search-term
                                                 :created_at two-years-ago}
           :model/Card       {model-new :id}    {:name       search-term
                                                 :type       :model
                                                 :created_at new}
           :model/Card       {model-old :id}    {:name       search-term
                                                 :type       :model
                                                 :created_at two-years-ago}
           :model/Action     {action-new :id}   {:name       search-term
                                                 :model_id   model-new
                                                 :type       :query
                                                 :created_at new}
           :model/Action     {action-old :id}   {:name       search-term
                                                 :model_id   model-old
                                                 :type       :query
                                                 :created_at two-years-ago}
           :model/Segment    {_segment-new :id} {:name       search-term
                                                 :created_at new}
           :model/Card       {metric-new :id}   {:name       search-term
                                                 :type       :metric
                                                 :created_at new}
           :model/Card       {metric-old :id}   {:name       search-term
                                                 :type       :metric
                                                 :created_at two-years-ago}]
          ;; with clock doesn't work if calling via API, so we call the search function directly
          (search/reindex! {:async? false :in-place? true})
          (let [test-search (fn [created-at expected]
                              (testing (format "searching with created-at = %s" created-at)
                                (mt/with-current-user (mt/user->id :crowberto)
                                  (is (= expected
                                         (->> (search.impl/search (search.impl/search-context
                                                                   {:search-string         search-term
                                                                    :search-engine         "appdb"
                                                                    :archived?             false
                                                                    :models                search.config/all-models
                                                                    :current-user-id       (mt/user->id :crowberto)
                                                                    :is-superuser?         true
                                                                    :is-impersonated-user? false
                                                                    :is-sandboxed-user?    false
                                                                    :is-routed-user?       false
                                                                    :filters               {:created-at created-at}}))
                                              :data
                                              (map (juxt :model :id))
                                              set))))))
                new-result  #{["action"     action-new]
                              ["card"       card-new]
                              ["collection" coll-new]
                              ["database"   db-new]
                              ["dataset"    model-new]
                              ["dashboard"  dashboard-new]
                              ["table"      table-new]
                              ["metric"     metric-new]}
                old-result  #{["action"     action-old]
                              ["card"       card-old]
                              ["collection" coll-old]
                              ["database"   db-old]
                              ["dataset"    model-old]
                              ["dashboard"  dashboard-old]
                              ["table"      table-old]
                              ["metric"     metric-old]}]
            ;; absolute datetime
            (test-search "Q2-2021" old-result)
            (test-search "2023-05-04" new-result)
            (test-search "2021-05-03~" (set/union old-result new-result))
            ;; range is inclusive of the start but exclusive of the end, so this does not contain new-result
            (test-search "2021-05-04~2023-05-03" old-result)
            (test-search "2021-05-05~2023-05-04" new-result)
            (test-search "~2023-05-03" old-result)
            (test-search "2021-05-04T09:00:00~2021-05-04T10:00:10" old-result)
            ;; relative times
            (test-search "thisyear" new-result)
            (test-search "past1years-from-12months" old-result)
            (test-search "today" new-result)))))))

(deftest last-edited-at-correctness-test
  (search.tu/with-appdb-search
    (let [search-term   "last-edited-at-filtering"
          new           #t "2023-05-04T10:00Z[UTC]"
          two-years-ago (t/minus new (t/years 2))]
      (mt/with-clock new
        (mt/with-temp
          [:model/Dashboard  {dashboard-new :id} {:name search-term}
           :model/Dashboard  {dashboard-old :id} {:name search-term}
           :model/Card       {card-new :id}      {:name search-term}
           :model/Card       {card-old :id}      {:name search-term}
           :model/Card       {model-new :id}     {:name search-term
                                                  :type :model}
           :model/Card       {model-old :id}     {:name search-term
                                                  :type :model}
           :model/Card       {metric-new :id}    {:name search-term :type :metric}
           :model/Card       {metric-old :id}    {:name search-term :type :metric}
           :model/Action     {action-new :id}    {:name       search-term
                                                  :model_id   model-new
                                                  :type       :query
                                                  :updated_at new}
           :model/Action     {action-old :id}    {:name       search-term
                                                  :model_id   model-old
                                                  :type       :query
                                                  :updated_at two-years-ago}]
          (t2/insert! (t2/table-name :model/Revision) (for [[model model-id timestamp]
                                                            [["Dashboard" dashboard-new new]
                                                             ["Dashboard" dashboard-old two-years-ago]
                                                             ["Card" card-new new]
                                                             ["Card" card-old two-years-ago]
                                                             ["Card" model-new new]
                                                             ["Card" model-old two-years-ago]
                                                             ["Card" metric-new new]
                                                             ["Card" metric-old two-years-ago]]]
                                                        {:model       model
                                                         :model_id    model-id
                                                         :object      "{}"
                                                         :user_id     (mt/user->id :rasta)
                                                         :timestamp   timestamp
                                                         :most_recent true}))
          ;; with clock doesn't work if calling via API, so we call the search function directly
          (search/reindex! {:async? false :in-place? true})
          (let [test-search (fn [last-edited-at expected]
                              (testing (format "searching with last-edited-at = %s" last-edited-at)
                                (mt/with-current-user (mt/user->id :crowberto)
                                  (is (= expected
                                         (->> (search.impl/search (search.impl/search-context
                                                                   {:search-string         search-term
                                                                    :search-engine         "appdb"
                                                                    :archived?             false
                                                                    :models                search.config/all-models
                                                                    :current-user-id       (mt/user->id :crowberto)
                                                                    :is-superuser?         true
                                                                    :is-impersonated-user? false
                                                                    :is-sandboxed-user?    false
                                                                    :is-routed-user?       false
                                                                    :filters
                                                                    {:last-edited-at last-edited-at}}))
                                              :data
                                              (map (juxt :model :id))
                                              set))))))
                new-result  #{["action"    action-new]
                              ["card"      card-new]
                              ["dashboard" dashboard-new]
                              ["dataset"   model-new]
                              ["metric"    metric-new]}
                old-result  #{["action"    action-old]
                              ["card"      card-old]
                              ["dataset"   model-old]
                              ["dashboard" dashboard-old]
                              ["metric"    metric-old]}]
            ;; absolute datetime
            (test-search "Q2-2021" old-result)
            (test-search "2023-05-04" new-result)
            (test-search "2021-05-03~" (set/union old-result new-result))
            ;; range is inclusive of the start but exclusive of the end, so this does not contain new-result
            (test-search "2021-05-04~2023-05-03" old-result)
            (test-search "2021-05-05~2023-05-04" new-result)
            (test-search "~2023-05-03" old-result)
            (test-search "2021-05-04T09:00:00~2021-05-04T10:00:10" old-result)
            ;; relative times
            (test-search "thisyear" new-result)
            (test-search "past1years-from-12months" old-result)
            (test-search "today" new-result)))))))

(deftest old-values-removed-from-index
  (when (search/supports-index?)
    (#'search.index/sync-tracking-atoms!)
    (let [search-term (str (random-uuid))]
      (search.tu/with-temp-index-table
        (binding [search.ingestion/*force-sync* true]
          (mt/with-model-cleanup [:model/Card]
            (let [[{card-id :id}] (card/create-cards! [{:creator_id (mt/user->id :rasta)
                                                        :database_id (mt/id)
                                                        :display :table
                                                        :visualization_settings {}
                                                        :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")
                                                        :name search-term}])]
              (mt/with-current-user (mt/user->id :crowberto)
                (testing "Initially finds the question"
                  (is (= #{["card" card-id]}
                         (->> (search.impl/search (search.impl/search-context
                                                   {:search-string         search-term
                                                    :search-engine         "appdb"
                                                    :archived?             false
                                                    :models                search.config/all-models
                                                    :current-user-id       (mt/user->id :crowberto)
                                                    :is-superuser?         true
                                                    :is-impersonated-user? false
                                                    :is-sandboxed-user?    false
                                                    :is-routed-user?       false}))
                              :data
                              (map (juxt :model :id))
                              set))))
                (testing "Changing to a different type removes the old value from the index"
                  (api.card/update-card! card-id {:type :model} true)
                  (is (= #{["dataset" card-id]}
                         (->> (search.impl/search (search.impl/search-context
                                                   {:search-string         search-term
                                                    :search-engine         "appdb"
                                                    :archived?             false
                                                    :models                search.config/all-models
                                                    :current-user-id       (mt/user->id :crowberto)
                                                    :is-superuser?         true
                                                    :is-impersonated-user? false
                                                    :is-sandboxed-user?    false
                                                    :is-routed-user?       false}))
                              :data
                              (map (juxt :model :id))
                              set))))))))))))

(deftest limit-correct-with-permissions
  (search.tu/with-appdb-search
    (let [search-term "permissions-filtering"]
      (mt/with-temp
        [:model/Dashboard _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}
         :model/Card _ {:name search-term}]
        (search/reindex! {:async? false :in-place? true})
        (testing "searching with limit"
          (mt/with-current-user (mt/user->id :crowberto)
            (mt/with-dynamic-fn-redefs [search.impl/check-permissions-for-model (fn [_search-ctx search-result]
                                                                                  (and (= "card" (:model search-result))
                                                                                       (= 0 (mod (:id search-result) 2))))]
              (let [result (->> (search.impl/search (search.impl/search-context
                                                     {:search-string         search-term
                                                      :limit-int             4
                                                      :search-engine         "appdb"
                                                      :archived?             false
                                                      :models                search.config/all-models
                                                      :current-user-id       (mt/user->id :crowberto)
                                                      :is-superuser?         true
                                                      :is-impersonated-user? false
                                                      :is-sandboxed-user?    false
                                                      :is-routed-user?       false}))
                                :data
                                (map (juxt :model :id))
                                set)]
                (is (= 4 (count result)))
                (doseq [[model id] result]
                  (is (= "card" model))
                  (is (= 0 (mod id 2))))))))))))

(deftest indexed-entity-without-hydrated-checks-is-denied-test
  (testing "An indexed entity that `hydrate-checks` did not tag is denied, and the denial is logged"
    (mt/with-log-messages-for-level [messages [metabase.search.impl :warn]]
      (is (false? (#'search.impl/check-permissions-for-model
                   {:current-user-id       (mt/user->id :crowberto)
                    :is-superuser?         true
                    :is-impersonated-user? false
                    :is-sandboxed-user?    false
                    :is-routed-user?       false}
                   {:model "indexed-entity", :id 1, :database_id (mt/id)})))
      (is (=? [{:message #"Denying an indexed entity search result that was not tagged by hydrate-checks"}]
              (messages))))))

(deftest indexed-entity-without-database-is-denied-quietly-test
  (testing "An indexed entity with no database is tagged by `hydrate-checks`, so its denial is not logged"
    (mt/with-log-messages-for-level [messages [metabase.search.impl :warn]]
      (let [search-ctx {:current-user-id       (mt/user->id :crowberto)
                        :is-superuser?         true
                        :is-impersonated-user? false
                        :is-sandboxed-user?    false
                        :is-routed-user?       false}
            [row]      (#'search.impl/hydrate-checks search-ctx :read [{:model "indexed-entity", :id 1, :database_id nil}])]
        (is (false? (#'search.impl/check-permissions-for-model search-ctx row)))
        (is (= [] (messages)))))))

(deftest search-in-worktree-without-index-requests-build-test
  (when config/ee-available?
    (let [requests (atom 0)]
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
        (mdb/with-worktree-scope worktree-id
          ;; a real build would run on another thread, outside the transaction that holds this test's rows
          (with-redefs [config/is-test?                       false
                        search.worktree/request-index-build! #(swap! requests inc)]
            (testing "search in a worktree with no index throws, as in main, and requests the index's build"
              (is (= {:index-not-found? true, :requests 1}
                     {:index-not-found? (try (#'search.impl/parse-engine "appdb")
                                             false
                                             (catch Exception e (search/index-not-found? e)))
                      :requests         @requests})))))))))

(defn- timing-search-context [overrides]
  (merge {:search-engine                  :search.engine/appdb
          :search-string                  nil
          :models                         #{"card"}
          :archived?                      false
          :current-user-id                1
          :is-superuser?                  true
          :is-impersonated-user?           false
          :is-sandboxed-user?              false
          :is-routed-user?                 false
          :filters                         {}
          :enabled-transform-source-types #{}}
         overrides))

(deftest capped-semantic-fallback-types-test
  (let [ctx    (timing-search-context {:search-engine :search.engine/semantic
                                       :search-string "orders"
                                       :model-counts? true
                                       :limit-int     0})
        ranked (with-meta [{:model "card"}] {::search.impl/capped? true})]
    (mt/with-dynamic-fn-redefs [search.engine/fallback-engine (constantly :search.engine/appdb)]
      (is (=? {:total_capped     true
               :model_counts     {"card" 1}
               :available_models #{"card" "dashboard"}}
              (search.impl/search-results ctx
                                          (fn [lookup]
                                            (is (= :search.engine/appdb (:search-engine lookup)))
                                            (is (= "orders" (:search-string lookup)))
                                            #{"dashboard"})
                                          ranked))))))

(deftest ranked-results-timing-test
  (doseq [[ctx-overrides timed?] [[{:telemetry-caller :api, :search-string "orders"} true]
                                  [{:telemetry-caller :metabot, :search-string "orders"} true]
                                  [{:telemetry-caller :api, :search-string nil} false]
                                  [{:telemetry-caller :api, :search-engine :search.engine/semantic
                                    :search-string "orders"} true]
                                  [{:search-string "orders"} false]]
          fail? [false true]]
    (let [observed (atom [])
          failure  (ex-info "engine failed" {})
          ctx      (timing-search-context ctx-overrides)]
      (with-redefs [search.engine/results (fn [_] (if fail? (throw failure) []))]
        (mt/with-dynamic-fn-redefs [analytics/observe! (fn [& args] (swap! observed conj (vec args)))]
          (if fail?
            (is (identical? failure (try (search.impl/ranked-results ctx)
                                         (catch Exception e e))))
            (is (empty? (search.impl/ranked-results ctx))))
          (if (and timed? (not fail?))
            (is (=? [[:metabase-search/rank-duration-ms {:engine (name (:search-engine ctx))} #(<= 0 %)]]
                    @observed))
            (is (empty? @observed))))))))

(deftest stage-counter-sequence-test
  (let [counted (atom [])]
    (with-redefs [search.engine/results   (constantly [])
                  search.engine/model-set (constantly #{"card"})]
      (mt/with-dynamic-fn-redefs [analytics/inc! (fn [& args] (swap! counted conj (vec args)))]
        (search.impl/search (timing-search-context {:telemetry-caller            :api
                                                    :calculate-available-models? true}))))
    ;; Model counts finish after the page, so the stages do not overlap.
    (is (=? [[:metabase-search/stage-ms {:caller "api", :stage "rank"} #(<= 0 %)]
             [:metabase-search/stage-ms {:caller "api", :stage "page"} #(<= 0 %)]
             [:metabase-search/stage-ms {:caller "api", :stage "model-set"} #(<= 0 %)]]
            @counted))))

(deftest search-timing-spans-test
  (tracing.tu/with-span-exporter [exporter]
    (with-redefs [search.engine/results (constantly [])]
      (mt/with-dynamic-fn-redefs [tracing/group-enabled? (fn [group] (= group :search))]
        (search.impl/search (timing-search-context {}))
        (is (= #{"search.execute" "search.rank" "search.page"}
               (set (map :name (tracing.tu/finished-spans exporter)))))
        (doseq [{:keys [attrs]} (tracing.tu/finished-spans exporter)]
          (is (= "success" (get attrs "search.outcome")))
          (is (= "appdb" (get attrs "search.engine")))
          (is (false? (get attrs "search.has_query")))
          (is (= 0 (get attrs "search.row_count"))))))))

(deftest ranked-results-lazy-failure-timing-test
  (let [observed (atom [])
        failure  (ex-info "fetch failed" {})
        rows     (reify clojure.lang.IReduceInit
                   (reduce [_ _ _] (throw failure)))]
    (with-redefs [search.engine/results (constantly rows)]
      (mt/with-dynamic-fn-redefs [analytics/observe! (fn [& args] (swap! observed conj (vec args)))]
        (is (identical? failure
                        (try (search.impl/search (timing-search-context {:telemetry-caller :api
                                                                         :search-string    "orders"}))
                             (catch Exception e e))))
        (is (empty? @observed) "a failed rank is not timed")))))

(deftest vector-search-missing-index-override-test
  (doseq [allow-missing? [false true]]
    (let [ctx (search.impl/search-context {:current-user-id       1
                                           :is-superuser?         true
                                           :is-impersonated-user? false
                                           :is-sandboxed-user?    false
                                           :is-routed-user?       false
                                           :models                nil
                                           :search-string         "x"
                                           :vector-search         {:allow-missing-index? allow-missing?}})]
      (is (= allow-missing? (get-in ctx [:vector-search :allow-missing-index?]))))))

(deftest id-filter-requires-single-model-test
  (let [params {:current-user-id       1
                :is-superuser?         true
                :is-impersonated-user? false
                :is-sandboxed-user?    false
                :is-routed-user?       false
                :search-string         "x"
                :filters               {:id #{1}}}]
    (is (= #{"card"} (:models (search.impl/search-context (assoc params :models #{"card"})))))
    (doseq [models [nil #{"card" "dashboard"}]]
      (testing (pr-str models)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Filtering by ids work only when you ask for a single model"
                              (search.impl/search-context (assoc params :models models))))))))

(deftest search-option-context-consistency-test
  (mt/with-dynamic-fn-redefs [search.impl/parse-engine #(keyword "search.engine" %)]
    (doseq [engine ["appdb" "semantic"]]
      (testing engine
        (let [params {:current-user-id       1
                      :is-superuser?         true
                      :is-impersonated-user? false
                      :is-sandboxed-user?    false
                      :is-routed-user?       false
                      :models                #{"card"
                                               "collection"
                                               "dashboard"
                                               "table"}
                      :search-string         "x"
                      :search-engine         engine}]
          (is (= (search.impl/search-context params)
                 (search.impl/search-context (assoc params :search-native-query false))))
          (mt/with-premium-features #{:content-verification}
            (is (= #{"card" "dashboard"}
                   (:models (search.impl/search-context (assoc-in params [:filters :verified] true))))))
          (doseq [features [#{} #{:official-collections}]]
            (mt/with-premium-features features
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Content verification is a paid feature"
                                    (search.impl/search-context (assoc-in params [:filters :verified] true)))))))))))
