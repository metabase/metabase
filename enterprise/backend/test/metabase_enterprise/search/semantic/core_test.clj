(ns metabase-enterprise.search.semantic.core-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.search.semantic.core :as semantic.core]
   [metabase-enterprise.search.semantic.embedding :as semantic.embedding]
   [metabase-enterprise.search.semantic.env :as semantic.env]
   [metabase-enterprise.search.semantic.index-metadata :as semantic.index-metadata]
   [metabase-enterprise.search.semantic.pgvector-api :as semantic.pgvector-api]
   [metabase-enterprise.search.semantic.repair :as semantic.repair]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]
   [metabase-enterprise.search.semantic.util :as semantic.util]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.search.appdb.core :as appdb]
   [metabase.search.config :as search.config]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   ;; fallback results scored by the in-place engine, until it is removed (BOT-2874)
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.search.in-place.scoring :as in-place.scoring]
   [metabase.search.settings :as search.settings]
   [metabase.test :as mt])
  (:import
   (java.util.concurrent CountDownLatch TimeUnit)))

(set! *warn-on-reflection* true)

(use-fixtures :once #'semantic.tu/once-fixture)

(deftest supported?-requires-an-embedder-test
  (testing "a pgvector store alone is not enough to select the engine — auto-activation without a
            configured embedding backend would loop every index and query embed into failure"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-dynamic-fn-redefs [semantic.util/semantic-search-available? (constantly true)]
        (mt/with-dynamic-fn-redefs [semantic.embedding/get-configured-model
                                    (constantly {:provider "no-such-provider"})]
          (is (false? (semantic.core/supported?))))
        (mt/with-dynamic-fn-redefs [semantic.embedding/get-configured-model
                                    (constantly semantic.tu/mock-embedding-model)]
          (is (true? (semantic.core/supported?))))))))

(deftest ^:synchronized build-hnsw-index-async-deduplicates-local-builds-test
  (let [started        (CountDownLatch. 1)
        release        (CountDownLatch. 1)
        reset-complete (CountDownLatch. 1)
        build-running? (atom false)
        calls          (atom 0)]
    (add-watch build-running? ::reset-complete
               (fn [_ _ previous current]
                 (when (and previous (not current))
                   (.countDown reset-complete))))
    (with-redefs-fn {#'semantic.core/hnsw-index-build-running? build-running?}
      #(mt/with-dynamic-fn-redefs
         [semantic.util/semantic-search-active?            (constantly true)
          semantic.env/get-pgvector-datasource!             (constantly ::pgvector)
          semantic.env/get-index-metadata                   (constantly ::index-metadata)
          semantic.pgvector-api/ensure-active-hnsw-index!
          (fn [& _]
            (swap! calls inc)
            (.countDown started)
            (.await release))]
         (try
           (semantic.core/build-hnsw-index-async!)
           (is (.await started 5 TimeUnit/SECONDS) "the first build started")
           (semantic.core/build-hnsw-index-async!)
           (is (= 1 @calls) "the overlapping request did not start another future")
           (finally
             (.countDown release)))
         (is (.await reset-complete 5 TimeUnit/SECONDS) "the build future reset its local gate")))))

(deftest ^:synchronized repair-snapshot-precedes-canonical-document-read-test
  (let [events       (atom [])
        active-state (atom [nil {:metadata-row {:id 17}}])
        documents    (map (fn [document]
                            (swap! events conj :document-read)
                            document)
                          [{}])]
    (mt/with-premium-features #{:semantic-search}
      (mt/with-dynamic-fn-redefs
        [semantic.core/capture-repair-snapshot-at       (fn [_]
                                                          (swap! events conj :snapshot)
                                                          ::snapshot-at)
         semantic.env/get-pgvector-datasource!          (constantly ::pgvector)
         semantic.env/get-index-metadata                (constantly ::index-metadata)
         semantic.env/get-configured-embedding-model    (constantly ::embedding-model)
         semantic.index-metadata/get-active-index-state (fn [& _]
                                                          (let [state (first @active-state)]
                                                            (swap! active-state subvec 1)
                                                            state))
         semantic.pgvector-api/init-semantic-search!    (fn [& _])
         semantic.repair/with-repair-table!             (fn [_ _ f] (f "repair"))
         semantic.pgvector-api/gate-updates!            (fn [_ _ docs & _] (dorun docs))]
        (is (= {:index-id 17, :orphans 0, :snapshot-at ::snapshot-at}
               (semantic.core/repair-index! documents))))
      (is (= [:snapshot :document-read] @events)))))

(deftest fallback-engine-available-with-semantic-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [search.settings/search-engine "semantic"]
      (with-open [_ (semantic.tu/open-temp-index!)]
        (semantic.tu/cleanup-index-metadata! (semantic.env/get-pgvector-datasource!)
                                             semantic.tu/mock-index-metadata)
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (is (search.engine/supported-engine? (if (= :mysql (mdb/db-type))
                                                 ;; appdb is not supported on :mysql, should fallback to in-place
                                                 :search.engine/in-place
                                                 :search.engine/appdb))))))))

(deftest api-engine-switching-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [search.settings/search-engine "semantic"]
      (with-open [_ (semantic.tu/open-temp-index!)]
        ;; Disable falling back to appdb / in-place search engine when not enough semantic results are returned
        (mt/with-temporary-setting-values [semantic-search-min-results-threshold 0]
          (let [semantic-called? (atom false)
                appdb-called? (atom false)
                legacy-called? (atom false)
                reset-called-atoms! #(do (reset! semantic-called? false)
                                         (reset! appdb-called? false)
                                         (reset! legacy-called? false))]
            (mt/with-dynamic-fn-redefs [;; supported? requires a configured embedder; pin the mock so semantic is selectable
                                        semantic.embedding/get-configured-model
                                        (constantly semantic.tu/mock-embedding-model)
                                        semantic.pgvector-api/query
                                        (fn [& _]
                                          (reset! semantic-called? true)
                                          {:results [{:id 1 :name "semantic-result" :model "card" :collection_id 1  :score 0}]
                                           :raw-count 0})
                                        appdb/results
                                        (fn [_]
                                          (reset! appdb-called? true)
                                          [{:id 2 :name "appdb-result" :model "card" :collection_id 1 :score 0.9}])
                                        in-place.scoring/score-and-result
                                        (fn [result _]
                                          {:result (dissoc result :score)
                                           :score  (:score result)})
                                        search.db/in-place-search-reducible
                                        (fn [_]
                                          (reset! legacy-called? true)
                                          (reify clojure.lang.IReduceInit
                                            (reduce [_this rf init]
                                              (reduce rf init [{:id 2 :name "legacy-result" :model "card" :collection_id 1 :score 0.7}]))))]
              (testing "API defaults to semantic engine when configured"
                (let [response (mt/user-http-request :crowberto :get 200 "search" :q "test")]
                  (is @semantic-called? "Semantic search should be called by default")
                  (is (not @appdb-called?) "AppDB search should not be called by default")
                  (is (not @legacy-called?) "Legacy search should not be called by default")
                  (is (= "search.engine/semantic" (:engine response)))))
              (reset-called-atoms!)
              (testing "API can override engine with search_engine parameter"
                (when (search.engine/supported-engine? :search.engine/appdb)
                  (let [response (mt/user-http-request :crowberto :get 200 "search" :q "test" :search_engine "appdb")]
                    (is (= "search.engine/appdb" (:engine response)))
                    (is @appdb-called? "AppDB search should be called when specified")
                    (is (not @semantic-called?) "Semantic search should not be called when overridden")
                    (is (not @legacy-called?) "Legacy search should not be called when overridden")))
                (reset-called-atoms!)
                (when (search.engine/supported-engine? :search.engine/in-place)
                  (let [response (mt/user-http-request :crowberto :get 200 "search" :q "test" :search_engine "in-place")]
                    (is (= "search.engine/in-place" (:engine response)))
                    (is @legacy-called? "Legacy search should be called when specified")
                    (is (not @semantic-called?) "Semantic search should not be called when overridden")
                    (is (not @appdb-called?) "AppDB search should not be called when overridden")))))))))))

(def ^:private search-context
  {:search-string "test"
   :search-engine :search.engine/semantic})

(defn- with-search-engine-mocks!
  "Sets up search engine mocks for the semantic & appdb backends for testing fallback behavior.
   fallback-results can be a collection of results or a function that takes a context."
  [semantic-results fallback-results thunk]
  (with-redefs [semantic.pgvector-api/query (fn [_pgvector _index-metadata _search-ctx]
                                              (if (map? semantic-results)
                                                semantic-results
                                                {:results semantic-results
                                                 ;; Set raw-count to a non-zero value to ensure fallback logic is
                                                 ;; triggered
                                                 :raw-count 1}))
                search.engine/score (fn [result _ctx]
                                      {:result (dissoc result :score)
                                       :score  (:score result)})
                search.engine/results (fn [ctx]
                                        (let [fallback-results* #(if (fn? fallback-results)
                                                                   (fallback-results ctx)
                                                                   fallback-results)]
                                          (case (:search-engine ctx)
                                            :search.engine/semantic (semantic.core/results ctx)
                                            :search.engine/in-place (reify clojure.lang.IReduceInit
                                                                      (reduce [_this rf init]
                                                                        (reduce rf init (fallback-results*))))
                                            (fallback-results*))))]
    (thunk)))

(defn- make-card-result
  "Creates a card result with the given id and name."
  [id name & {:keys [model score] :or {model "card"}}]
  (cond-> {:id id :name name :model model}
    score (assoc :score score)))

(deftest test-semantic-search-fallback-supplementation
  (testing "semantic search results below threshold are supplemented with fallback results"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temporary-setting-values [semantic-search-min-results-threshold 3]
        (let [semantic-result  (make-card-result 1 "semantic-card" :score 0.9)
              fallback-results [(make-card-result 1 "fallback-card-1")
                                (make-card-result 2 "fallback-card-2")
                                (make-card-result 3 "fallback-card-3")
                                (make-card-result 4 "fallback-dashboard" :model "dashboard")]
              search-ctx       search-context
              metrics (atom {:metabase-search/semantic-fallback-results-usage 0
                             :metabase-search/semantic-fallback-triggered 0
                             :metabase-search/semantic-results-before-fallback 0})]
          (mt/with-dynamic-fn-redefs [analytics/inc! (fn [metric & _args]
                                                       (case metric
                                                         :metabase-search/semantic-fallback-triggered
                                                         (swap! metrics update
                                                                :metabase-search/semantic-fallback-triggered
                                                                inc))
                                                       nil)
                                      analytics/observe! (fn [metric cnt]
                                                           (case metric
                                                             :metabase-search/semantic-fallback-results-usage
                                                             (swap! metrics update
                                                                    :metabase-search/semantic-fallback-results-usage
                                                                    + cnt)
                                                             :metabase-search/semantic-results-before-fallback
                                                             (swap! metrics update
                                                                    :metabase-search/semantic-results-before-fallback
                                                                    + cnt))
                                                           nil)]
            (with-search-engine-mocks! [semantic-result] (fn [ctx]
                                                           (is (= :search.engine/semantic (:telemetry-engine ctx)))
                                                           fallback-results)
              (fn []
                (let [results (semantic.core/results search-ctx)]
                  (testing "semantic result comes first"
                    (is (= semantic-result (first results))))
                  (testing "fallback results are appended, and duplicate model/id pairs are removed"
                    (is (= (rest fallback-results)
                           (rest results))))
                  (testing "Results metrics are collected"
                    (is (= 4 (:metabase-search/semantic-fallback-results-usage @metrics)))
                    (is (= 1 (:metabase-search/semantic-fallback-triggered @metrics)))
                    (is (= 1 (:metabase-search/semantic-results-before-fallback @metrics)))))))))))))

(deftest fallback-keeps-indexed-entities-of-other-model-indexes-test
  (testing "indexed entities with the same primary key in different model indexes are different results"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temporary-setting-values [semantic-search-min-results-threshold 3]
        (let [indexed  (fn [model-index-id name]
                         (assoc (make-card-result 7 name :model "indexed-entity") :model_index_id model-index-id))
              semantic (indexed 1 "semantic row of index 1")]
          (with-search-engine-mocks! [semantic] [(indexed 1 "fallback row of index 1")
                                                 (indexed 2 "fallback row of index 2")]
            (fn []
              (is (= ["semantic row of index 1" "fallback row of index 2"]
                     (map :name (semantic.core/results search-context)))))))))))

(deftest metabot-search-is-not-topped-up-test
  (testing "a Metabot search that finds fewer results than the threshold returns only what semantic search found"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temporary-setting-values [semantic-search-min-results-threshold 3]
        (let [semantic-result (make-card-result 1 "semantic-card" :score 0.9)]
          (with-search-engine-mocks! [semantic-result] [(make-card-result 2 "fallback-card")]
            (fn []
              (is (= [semantic-result]
                     (vec (semantic.core/results (assoc search-context :context :metabot)))))
              (testing "other searches are still topped up"
                (is (= 2 (count (semantic.core/results search-context))))))))))))

(deftest fallback-results-zero-semantic-distance-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [semantic-search-min-results-threshold 3]
      (let [distance    {:name :semantic-distance, :score 0.95}
            text-scores (lazy-seq [{:name :text, :score 1}])
            semantic    (assoc (make-card-result 1 "semantic" :score 0.9) :all-scores [distance])
            fallback    (assoc (make-card-result 2 "keyword" :score 0.5) :all-scores text-scores)
            ctx         (assoc search-context :weights {:semantic-distance 10})]
        (with-search-engine-mocks! [semantic] [fallback]
          (fn []
            (let [results (vec (semantic.core/results ctx))]
              (testing "Supplementing the results leaves the fallback scores unrealized"
                (is (not (realized? text-scores))))
              (testing "The fallback gets a zero distance score after its text score"
                (is (= [[distance]
                        [{:name :text, :score 1}
                         {:name         :semantic-distance
                          :score        0
                          :weight       10
                          :contribution 0}]]
                       (mapv :all-scores results)))))))))))

(deftest test-semantic-search-fallback-failure-resilient
  (testing "semantic search is resilient to fallback engine failure"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temporary-setting-values [semantic-search-min-results-threshold 3]
        (let [semantic-result (make-card-result 1 "semantic-card" :score 0.9)
              search-ctx      search-context]
          (with-search-engine-mocks! [semantic-result] (fn [_] (throw (ex-info "Fallback fail" {})))
            (fn []
              (let [results (into [] (semantic.core/results search-ctx))]
                (is (= [semantic-result] results))))))))))

(deftest test-semantic-search-above-threshold-no-fallback
  (testing "semantic search results above threshold are not supplemented"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temporary-setting-values [semantic-search-min-results-threshold 3]
        (let [semantic-results [(make-card-result 1 "semantic-card-1" :score 0.9)
                                (make-card-result 2 "semantic-card-2" :score 0.8)
                                (make-card-result 3 "semantic-card-3" :score 0.7)
                                (make-card-result 4 "semantic-card-4" :score 0.6)]
              search-ctx       search-context
              fallback-fn      (fn [ctx] (throw (ex-info "Should not call fallback engine" {:engine (:search-engine ctx)})))]
          (with-search-engine-mocks! semantic-results fallback-fn
            (fn []
              (let [results (semantic.core/results search-ctx)]
                (testing "returns only semantic results without fallback"
                  (is (= semantic-results results))
                  (is (= 4 (count results))))))))))))

(deftest test-semantic-search-max-combined-results-limit
  (testing "combined results are limited by semantic-search-results-limit"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temporary-setting-values [semantic-search-min-results-threshold 3
                                         semantic-search-results-limit 5]
        (let [semantic-result  (make-card-result 1 "semantic-card" :score 0.9)
              fallback-results (for [i (range 2 10)]
                                 (make-card-result i (str "fallback-card-" i)))
              search-ctx       search-context]
          (with-search-engine-mocks! [semantic-result] fallback-results
            (fn []
              (let [results (semantic.core/results search-ctx)]
                (testing "semantic result is included first"
                  (is (= semantic-result (first results))))
                (testing "remaining slots filled with fallback results"
                  (let [remaining (rest results)]
                    (is (= 4 (count remaining)))
                    (is (every? #(contains? (set fallback-results) %) remaining))))))))))))

(deftest test-semantic-search-no-fallback-when-nothing-matches
  (testing "a non-blank query that matches nothing in the index returns nothing, without asking the fallback engine"
    (mt/with-premium-features #{:semantic-search}
      (let [fallback-called? (atom false)]
        (with-search-engine-mocks! {:results [] :raw-count 0}
          (fn [_ctx]
            (reset! fallback-called? true)
            [(make-card-result 1 "fallback-card-1")])
          (fn []
            (is (empty? (semantic.core/results search-context)))
            (is (not @fallback-called?))))))))

(deftest test-semantic-search-fallback-empty-or-nil-search-string
  (testing "fallback to backup search engine if :search-string is empty or nil"
    (mt/with-premium-features #{:semantic-search}
      (let [semantic-results {:results [] :raw-count 0}
            fallback-results [(make-card-result 1 "fallback-card-1")]
            search-ctx       search-context]
        (with-search-engine-mocks! semantic-results fallback-results
          (fn []
            (testing ":search-string is nil"
              (let [results (semantic.core/results (assoc search-ctx :search-string nil))]
                (is (= fallback-results results))))
            (testing ":search-string is empty"
              (let [results (semantic.core/results (assoc search-ctx :search-string ""))]
                (is (= fallback-results results))))))))))

(deftest test-semantic-search-error-fallback
  (testing "a failed semantic search records both engine attempts and returns the keyword results"
    (mt/with-premium-features #{:semantic-search}
      (let [fallback-results [(make-card-result 1 "fallback-card-1")
                              (make-card-result 2 "fallback-card-2")]
            engines          (atom [])
            metrics          (atom {})]
        (mt/with-dynamic-fn-redefs
          [semantic.pgvector-api/query          (fn [& _] (throw (ex-info "Semantic search unavailable" {})))
           search.engine/fallback-engine        (constantly :search.engine/in-place)
           search.db/in-place-search-reducible  (fn [ctx]
                                                  (is (= :search.engine/semantic (:telemetry-engine ctx)))
                                                  fallback-results)
           analytics/inc!                       (fn [metric & _] (swap! metrics update metric (fnil inc 0)))]
          (let [results (search.engine/results (assoc search-context :on-engine #(swap! engines conj %)))]
            (is (= [:search.engine/semantic :search.engine/in-place] @engines))
            (is (= fallback-results results))
            (is (= 1 (:metabase-search/semantic-error-fallback @metrics))
                "Should increment semantic-error-fallback metric on error")))))))

(deftest model-counts-include-fallback-results-test
  (testing "the type filter counts the semantic results and the fallback results that top them up, like the search"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temporary-setting-values [search.settings/search-engine           "semantic"
                                         semantic-search-min-results-threshold 5]
        (with-open [_ (semantic.tu/open-temp-index!)]
          (mt/with-temp [:model/Card      {card-1 :id} {:name "Counted card one"}
                         :model/Card      {card-2 :id} {:name "Counted card two"}
                         :model/Dashboard {dash-id :id} {:name "Counted dashboard"}]
            (let [row (fn [model id] {:id id :name (str model id) :model model :collection_id nil :score 0})]
              (mt/with-dynamic-fn-redefs [semantic.embedding/get-configured-model (constantly semantic.tu/mock-embedding-model)
                                          semantic.pgvector-api/query             (fn [& _]
                                                                                    {:results   [(row "card" card-1)]
                                                                                     :raw-count 1})
                                          appdb/results                           (fn [_]
                                                                                    [(row "card" card-1)
                                                                                     (row "card" card-2)
                                                                                     (row "dashboard" dash-id)])]
                (let [search  (mt/user-http-request :crowberto :get 200 "search" :q "counted" :include_model_counts true)
                      ;; `calculate_available_models` must not swap in the types query, which ignores the search text here.
                      filter* (mt/user-http-request :crowberto :get 200 "search" :q "counted" :context "type-filter"
                                                    :calculate_available_models true)]
                  (is (=? {:engine       "search.engine/semantic"
                           :model_counts {:card 2 :dashboard 1}
                           :total        3}
                          search))
                  (is (= (frequencies (map :model (:data search)))
                         (update-keys (:model_counts search) name)))
                  (is (=? {:data             []
                           :total            3
                           :model_counts     {:card 2 :dashboard 1}
                           :available_models #(= #{"card" "dashboard"} (set %))}
                          filter*)))))))))))

(defn- card-row [id]
  {:id id, :name (str "card" id), :model "card", :collection_id nil, :score 0})

(defn- search-with-semantic-hits
  "The search response for `q` when the semantic SQL returns the cards `hit-ids` from `raw-count` rows, and the
  fallback engine returns the cards `fallback-ids`."
  [q hit-ids raw-count fallback-ids]
  (mt/with-dynamic-fn-redefs [semantic.embedding/get-configured-model (constantly semantic.tu/mock-embedding-model)
                              semantic.pgvector-api/query             (fn [& _]
                                                                        {:results   (mapv card-row hit-ids)
                                                                         :raw-count raw-count})
                              appdb/results                           (fn [_] (map card-row fallback-ids))]
    (mt/user-http-request :crowberto :get 200 "search" :q q :include_model_counts true)))

(deftest semantic-cap-survives-permission-filter-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [search.settings/search-engine           "semantic"
                                       semantic-search-min-results-threshold 1
                                       semantic-search-results-limit         3]
      (with-open [_ (semantic.tu/open-temp-index!)]
        (mt/with-temp [:model/Card {card-1 :id} {:name "Capped card one"}
                       :model/Card {card-2 :id} {:name "Capped card two"}]
          (with-redefs [search.config/*db-max-results* 3]
            (testing "a semantic search whose SQL reached its limit is capped, even when permissions drop some hits"
              (is (=? {:engine              "search.engine/semantic"
                       :total               2
                       :total_capped        true
                       :model_counts_capped true}
                      (search-with-semantic-hits "capped" [card-1 card-2] 3 []))))
            (testing "a semantic search under its SQL limit is not capped"
              (is (not (contains? (search-with-semantic-hits "capped" [card-1 card-2] 2 []) :total_capped))))))))))

(deftest semantic-cap-covers-fallback-results-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [search.settings/search-engine           "semantic"
                                       semantic-search-min-results-threshold 5
                                       semantic-search-results-limit         3]
      (with-open [_ (semantic.tu/open-temp-index!)]
        (mt/with-temp [:model/Card {card-1 :id} {:name "Topped card one"}
                       :model/Card {card-2 :id} {:name "Topped card two"}
                       :model/Card {card-3 :id} {:name "Topped card three"}
                       :model/Card {card-4 :id} {:name "Topped card four"}]
          (testing "a short semantic list topped up from the fallback engine is capped when the fallback overflows it"
            (is (=? {:total 3, :total_capped true}
                    (search-with-semantic-hits "topped" [card-1] 1 [card-1 card-2 card-3 card-4]))))
          (testing "a short semantic list topped up to exactly the limit is not capped"
            (is (not (contains? (search-with-semantic-hits "topped" [card-1] 1 [card-1 card-2 card-3])
                                :total_capped))))
          (testing "a topped-up list is capped when the semantic SQL reached its limit before permissions dropped hits"
            (is (=? {:total 2, :total_capped true}
                    (search-with-semantic-hits "topped" [card-1] 3 [card-2])))))))))
