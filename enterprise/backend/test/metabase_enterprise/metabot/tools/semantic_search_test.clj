(ns metabase-enterprise.metabot.tools.semantic-search-test
  "Semantic search tests specific to the Metabot search tool integration."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tools :as metabot.tools]
   [metabase.metabot.tools.search :as search]
   [metabase.permissions.core :as perms]
   [metabase.search.core :as search-core]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]))

(use-fixtures :once #'semantic.tu/once-fixture)

(defmacro with-semantic-search-if-available! [mock-embeddings & body]
  `(mt/with-additional-premium-features #{:semantic-search}
     (when (search.engine/supported-engine? :search.engine/semantic)
       (semantic.tu/with-mock-embeddings ~mock-embeddings
         (binding [search.ingestion/*disable-updates* false
                   search.ingestion/*force-sync* true]
           ~@body)))))

(defmacro with-and-without-semantic-search! [mock-embeddings & body]
  `(do ~@body (with-semantic-search-if-available! ~mock-embeddings ~@body)))

(deftest search-test
  ;; Fully mocked: each sub-test redefs search-core/ranked-results (and search-results passes through, set
  ;; up below), so no engine or index runs. active-engines is
  ;; pinned to include semantic so search/search takes the two-engine fusion branch (term queries via the
  ;; fallback engine, semantic queries via semantic), regardless of whether this instance has pgvector.
  (mt/with-additional-premium-features #{:content-verification}
    (mt/with-test-user :rasta
      (let [order-table {:id 1
                         :model "table"
                         :table_name "orders"
                         :name "Orders"
                         :description "Order table"
                         :database_id 42
                         :table_schema "public"}
            dashboard {:id 2
                       :model "dashboard"
                       :name "Sales Dashboard"
                       :description "Dashboard for sales"
                       :verified true}]
        (mt/with-dynamic-fn-redefs [perms/impersonated-user? (fn [] false)
                                    perms/sandboxed-user? (fn [] false)
                                    search.engine/active-engines (constantly [:search.engine/semantic :search.engine/appdb])
                                    ;; The per-query search now runs through ranked-results (each sub-test mocks that).
                                    ;; search-results — the one-time hydrate step — is a passthrough so the mocked ranked
                                    ;; records reach postprocess-search-result unchanged.
                                    search-core/search-results (fn [_ctx _model-set ranked] {:data (vec ranked)})]
          (testing "search returns postprocessed results for term queries"
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [_] [order-table])]
              (let [args {:term-queries ["orders"]
                          :entity-types ["table"]}
                    results (search/search args)
                    expected [(#'search/postprocess-search-result order-table)]]
                (is (= expected results)))))
          (testing "search returns postprocessed results for semantic queries"
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [_] [dashboard])]
              (let [args {:semantic-queries ["sales metrics"]
                          :entity-types ["dashboard"]}
                    results (search/search args)
                    expected [(#'search/postprocess-search-result dashboard)]]
                (is (= expected results)))))
          (testing "search combines term and semantic queries using RRF"
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [context]
                                                                     (if (= (:search-string context) "orders")
                                                                       [order-table]
                                                                       [dashboard]))]
              (let [args {:term-queries ["orders"]
                          :semantic-queries ["sales"]
                          :entity-types ["table" "dashboard"]}
                    results (search/search args)]
                ;; Should return both results combined via RRF
                (is (= 2 (count results)))
                (is (some #(= (:id %) 1) results))
                (is (some #(= (:id %) 2) results)))))
          (testing "with no semantic engine active, semantic queries fold into the default engine"
            (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [:search.engine/appdb])
                                        search.engine/default-engine (constantly :search.engine/appdb)
                                        search-core/ranked-results (fn [context]
                                                                     (if (= (:search-string context) "orders")
                                                                       [order-table]
                                                                       [dashboard]))]
              (let [args {:term-queries ["orders"]
                          :semantic-queries ["sales"]
                          :entity-types ["table" "dashboard"]}
                    results (search/search args)]
                ;; The semantic query is not dropped — it is searched via the default engine and fused in.
                (is (= 2 (count results)))
                (is (some #(= (:id %) 1) results))
                (is (some #(= (:id %) 2) results)))))
          (testing "search applies RRF to overlapping results"
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [_]
                                                                     [order-table dashboard])]
              (let [args {:term-queries ["orders" "sales"]
                          :entity-types ["table" "dashboard"]}
                    results (search/search args)]
                ;; Both queries return same results, RRF should boost them
                (is (= 2 (count results)))
                (is (some #(= (:id %) 1) results))
                (is (some #(= (:id %) 2) results)))))
          (testing "search handles empty results"
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [_] [])]
              (let [args {:term-queries ["nonexistent"]
                          :entity-types ["table"]}
                    results (search/search args)]
                (is (empty? results)))))
          (testing "search with metabot verified-or-curated content flag"
            (let [metabot {:entity_id "test-bot"
                           :use_verified_content true}]
              (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [context]
                                                                       ;; use_verified_content now drives the curated filter, not :verified
                                                                       (is (true? (:curated? context)))
                                                                       [dashboard])]
                (let [results (search/search {:term-queries ["test"]
                                              :metabot metabot
                                              :entity-types ["dashboard"]})]
                  (is (= 1 (count results)))
                  (is (= 2 (:id (first results)))))))))))))

;; Mock embeddings: similar vectors for semantic synonym pairs, orthogonal vectors for unrelated terms.
(def ^:private test-mock-embeddings
  {"belligerent" [1.0 0.0 0.0 0.0]
   "combative"   [0.99 0.01 0.0 0.0]
   "bellicose"   [0.0 1.0 0.0 0.0]
   "quarrelsome" [0.01 0.99 0.0 0.0]
   "quixotic"    [0.0 0.0 1.0 0.0]
   "ancillary"   [0.0 0.0 0.0 0.9]
   "adjunct"     [0.0 0.0 0.0 1.0]
   "baseline"    [0.5 0.5 0.0 0.0]})

(deftest split-keywords-only-test
  (testing "search returns only exact matches for keyword terms, regardless of whether semantic search is enabled\n"
    (mt/with-test-user :rasta
      (semantic.tu/with-test-db! {:mode :mock-initialized}
        (with-and-without-semantic-search! test-mock-embeddings
          (search.tu/with-appdb-search-and-legacy-search
            (let [semantic-support? (search.engine/supported-engine? :search.engine/semantic)]
              ;; "belligerent" and "bellicose" are semantically similar to our search terms
              ;; ("combative", "quarrelsome") but should NOT match since we're only doing keyword search
              (mt/with-model-cleanup [:model/Dashboard]
                (let [[{id-1 :id} {id-2 :id} {id-3 :id}]
                      (dashboard/create-dashboards! (for [dashboard-name ["belligerent" "bellicose" "baseline"]]
                                                      {:name dashboard-name :creator_id (mt/user->id :rasta)}))]
                  (when semantic-support?
                    (semantic.tu/index-all!))
                  (let [test-entity? (every-pred (comp #{"dashboard"} :type) (comp #{id-1 id-2 id-3} :id))
                        query        (fn [base-query]
                                       (->> (search/search base-query)
                                            (filter test-entity?)
                                            (map :name)
                                            set))]
                    (testing "Semantic results are not returned for keyword terms"
                      (is (= #{"baseline"}
                             (query {:term-queries     ["combative" "quarrelsome" "baseline"]
                                     :semantic-queries []}))))))))))))))

(deftest split-keyword-and-semantic-test
  (testing "search returns only exact matches for keyword terms\n"
    (mt/with-test-user :rasta
      (semantic.tu/with-test-db! {:mode :mock-initialized}
        (with-semantic-search-if-available! test-mock-embeddings
          (search.tu/with-appdb-search-and-legacy-search
            ;; "belligerent" and "baseline" will match via keyword search (exact match in term-queries)
            ;; "ancillary" and "adjunct" will match via semantic search (similar embeddings)
            ;; "bellicose" and "quixotic" should NOT match (not in search terms)
            (mt/with-model-cleanup [:model/Dashboard]
              (let [[{id-1 :id} {id-2 :id} {id-3 :id} {id-4 :id} {id-5 :id} {id-6 :id}]
                    (dashboard/create-dashboards! (for [dashboard-name ["belligerent" "bellicose" "ancillary" "adjunct" "quixotic" "baseline"]]
                                                    {:name dashboard-name :creator_id (mt/user->id :rasta)}))]
                (semantic.tu/index-all!)
                (let [test-entity? (every-pred (comp #{"dashboard"} :type) (comp #{id-1 id-2 id-3 id-4 id-5 id-6} :id))
                      query        (fn [base-query]
                                     (->> (search/search base-query)
                                          (filter test-entity?)
                                          (map :name)
                                          set))]
                  (testing "Semantic results are only returned for semantic terms"
                    (is (= #{"baseline" "belligerent" "ancillary" "adjunct"}
                           (query {:term-queries     ["baseline" "belligerent"]
                                   :semantic-queries ["ancillary"]})))))))))))))

(deftest search-by-query-test
  ;; Fully mocked: each sub-test redefs search-core/search, so no engine or index runs. active-engines is
  ;; pinned to include semantic so search/search-by-query picks the semantic engine, regardless of whether this
  ;; instance has pgvector.
  (mt/with-additional-premium-features #{:content-verification}
    (mt/with-test-user :rasta
      (let [order-table {:id 1
                         :model "table"
                         :table_name "orders"
                         :name "Orders"
                         :description "Order table"
                         :database_id 42
                         :table_schema "public"}
            dashboard {:id 2
                       :model "dashboard"
                       :name "Sales Dashboard"
                       :description "Dashboard for sales"
                       :verified true}]
        (mt/with-dynamic-fn-redefs [perms/impersonated-user? (fn [] false)
                                    perms/sandboxed-user? (fn [] false)
                                    search.engine/active-engines (constantly [:search.engine/semantic :search.engine/appdb])]
          (testing "search returns postprocessed results"
            (mt/with-dynamic-fn-redefs [search-core/search (fn [_] {:data [order-table]})]
              (let [args {:query "orders"
                          :entity-types ["table"]}
                    results (search/search-by-query args)
                    expected [(#'search/postprocess-search-result order-table)]]
                (is (= expected results)))))
          (testing "search returns postprocessed results for a natural-language query"
            (mt/with-dynamic-fn-redefs [search-core/search (fn [_] {:data [dashboard]})]
              (let [args {:query "sales metrics"
                          :entity-types ["dashboard"]}
                    results (search/search-by-query args)
                    expected [(#'search/postprocess-search-result dashboard)]]
                (is (= expected results)))))
          (testing "search handles empty results"
            (mt/with-dynamic-fn-redefs [search-core/search (fn [_] {:data []})]
              (let [args {:query "nonexistent"
                          :entity-types ["table"]}
                    results (search/search-by-query args)]
                (is (empty? results)))))
          (testing "search with metabot verified-or-curated content flag"
            (let [metabot {:entity_id "test-bot"
                           :use_verified_content true}]
              (mt/with-dynamic-fn-redefs [search-core/search (fn [context]
                                                               ;; use_verified_content now drives the curated filter, not :verified
                                                               (is (true? (:curated? context)))
                                                               {:data [dashboard]})]
                (let [results (search/search-by-query {:query        "test"
                                                       :metabot      metabot
                                                       :entity-types ["dashboard"]})]
                  (is (= 1 (count results)))
                  (is (= 2 (:id (first results)))))))))))))

(defn- invoke-semantic-search
  "Call `semantic_search` with `args` through the runtime, in a profile that also offers `fulltext_search`."
  [args]
  (binding [scope/*current-user-scope* #{scope/agent-search}]
    ((get-in (metabot.tools/->entries [#'search/semantic-search-tool #'search/fulltext-search-tool] (atom {}) nil nil)
             ["semantic_search" :fn])
     args)))

(deftest semantic-search-tool-is-vector-only-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-test-user :rasta
      (mt/with-dynamic-fn-redefs [perms/impersonated-user? (fn [] false)
                                  perms/sandboxed-user?    (fn [] false)]
        (testing "semantic_search asks the semantic engine for meaning alone"
          (let [captured (atom nil)]
            (mt/with-dynamic-fn-redefs [search/search-by-query (fn [args] (reset! captured args) [])]
              (invoke-semantic-search {:query "how much did we make"}))
            (is (=? {:engine       :search.engine/semantic
                     :query        "how much did we make"
                     :vector-only? true}
                    @captured))))
        (testing "a semantic search failure points the model at the keyword search tool"
          (mt/with-dynamic-fn-redefs [search-core/search (fn [_]
                                                           (throw (ex-info "Error executing semantic search"
                                                                           {:type :semantic-search-error}
                                                                           (ex-info "pgvector is down" {}))))]
            (is (= {:error  {:class :recoverable :code ::search/semantic-search-failed}
                    :output (str "Semantic search isn't working right now.\nUse `fulltext_search` instead, with the "
                                 "likely words.\nDo not call `semantic_search` again in this turn.")}
                   (invoke-semantic-search {:query "how much did we make"})))))))))
