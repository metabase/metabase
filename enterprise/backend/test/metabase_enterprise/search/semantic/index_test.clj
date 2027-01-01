(ns metabase-enterprise.search.semantic.index-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.search.semantic.index-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [metabase-enterprise.search.semantic.core :as semantic.core]
   [metabase-enterprise.search.semantic.db :as semantic-search.db]
   [metabase-enterprise.search.semantic.embedding :as semantic.embedding]
   [metabase-enterprise.search.semantic.env :as semantic.env]
   ;; loaded for its :event/semantic-search-hnsw-enabled handler, which the setter test exercises
   [metabase-enterprise.search.semantic.events]
   [metabase-enterprise.search.semantic.index :as semantic.index]
   [metabase-enterprise.search.semantic.settings :as semantic.settings]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]
   [metabase-enterprise.search.semantic.util :as semantic.util]
   [metabase.analytics-interface.core :as analytics]
   [metabase.collections.models.collection :as collection]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.queries.core :as queries]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.util :as u]
   [next.jdbc :as jdbc]
   [next.jdbc.result-set :as jdbc.rs]
   [toucan2.core :as t2])
  (:import
   (org.postgresql.util PGobject)))

(set! *warn-on-reflection* true)

(use-fixtures :once #'semantic.tu/once-fixture)

(defn- vector-search-sql
  "Format the private vector subquery for `strategy` against a stub index, returning the SQL string."
  [strategy]
  (let [index     {:table-name "idx_tbl"}
        ctx       (cond-> {:search-string "pasta"
                           :archived?     false}
                    strategy (assoc-in [:vector-search :strategy] strategy))
        embedding [0.1 0.2 0.3]]
    (first (sql/format (#'semantic.index/semantic-search-query index embedding ctx) :quoted true))))

(deftest semantic-search-query-strategy-test
  (testing ":brute-force applies the non-vector filters inside a MATERIALIZED CTE (filter-first, exact)"
    (let [sql (vector-search-sql :brute-force)]
      (is (str/includes? sql "AS MATERIALIZED"))
      ;; filter lives inside the CTE, alongside the distance computation
      (is (re-find #"AS MATERIALIZED \(SELECT.*\"archived\" = FALSE.*\)" sql))
      ;; the distance expression appears once -- it is computed and stored in the materialized CTE, and the
      ;; outer query reads that column rather than recomputing it
      (is (= 1 (count (re-seq #"embedding <=>" sql))))
      ;; no pure-vector ORDER BY ... LIMIT that would trigger the HNSW index
      (is (not (re-find #"ORDER BY embedding <=>[^)]*LIMIT" sql)))))
  (testing ":hnsw does a pure vector search in the inner CTE then post-filters (approximate)"
    (let [sql (vector-search-sql :hnsw)]
      (is (not (str/includes? sql "MATERIALIZED")))
      (is (re-find #"ORDER BY embedding <=>" sql))
      ;; the filter is applied in the outer query, after the candidate set is chosen, so it appears *after*
      ;; the inner ORDER BY embedding <=> ... LIMIT in the generated SQL
      (is (str/includes? sql "\"archived\" = FALSE"))
      (is (not (re-find #"(?s)\"archived\" = FALSE.*ORDER BY embedding <=>" sql)))))
  (testing ":hnsw-iterative-* filters inline with the ordered/limited index scan (iterative scan)"
    (doseq [strategy [:hnsw-iterative-relaxed :hnsw-iterative-strict]]
      (let [sql (vector-search-sql strategy)]
        (is (not (str/includes? sql "MATERIALIZED")))
        ;; the filter lives *inside* the ordered+limited candidate scan (before the ORDER BY embedding <=>),
        ;; so the HNSW index sees it and the iterative scan can extend until the limit is met
        (is (re-find #"(?s)\"archived\" = FALSE.*ORDER BY embedding <=>" sql)))))
  (testing "no explicit strategy falls back to the configured default setting"
    (is (= (vector-search-sql (semantic.settings/semantic-search-vector-strategy))
           (vector-search-sql nil)))))

(deftest semantic-search-query-vector-selection-test
  (doseq [strategy [:brute-force :hnsw :hnsw-iterative-strict]]
    (testing strategy
      (let [sql (fn [selection]
                  (first (sql/format (#'semantic.index/semantic-search-query
                                      {:table-name "idx_tbl"}
                                      [0.1 0.2 0.3]
                                      (cond-> {:search-string "pasta"
                                               :archived?     false
                                               :vector-search {:strategy strategy}}
                                        selection (assoc :vector-selection selection)))
                                     :quoted true)))]
        (testing "the default and :cutoff drop hits past the cutoff in SQL"
          (is (str/includes? (sql nil) "\"distance\" <= ?"))
          (is (= (sql nil) (sql :cutoff))))
        (testing "the rules that keep hits past the cutoff leave the choice for after the permission checks"
          (is (not (str/includes? (sql :floor) "\"distance\" <=")))
          (is (str/includes? (sql :floor) "\"archived\" = FALSE")))))))

(def ^:private arctic-v2-model {:model-name "Snowflake/snowflake-arctic-embed-l-v2.0"})

(deftest ^:parallel semantic-search-query-model-cutoff-test
  (testing "the cutoff in SQL is the one of the index's embedding model"
    (are [expected model] (contains? (set (sql/format (#'semantic.index/semantic-search-query
                                                       {:table-name "idx_tbl", :embedding-model model}
                                                       [0.1 0.2 0.3]
                                                       {:search-string "pasta", :archived? false})))
                                     expected)
      0.8 arctic-v2-model
      0.7 {:model-name "text-embedding-3-small"})))

(deftest ^:parallel select-vector-hits-test
  (let [index   {:embedding-model arctic-v2-model}
        doc     (fn [id distance keyword-match?]
                  {:id id ::semantic.index/distance distance ::semantic.index/keyword-match? keyword-match?})
        ;; ids 1 and 2 are strong under every rule, 3 is within the cutoff but weak under :floor, 6 is past the cutoff,
        ;; 4 is past it but the keyword arm matched it too, and 5 only the keyword arm found
        docs    [(doc 1 0.2 false) (doc 2 0.65 false) (doc 3 0.75 false)
                 (doc 4 0.9 true) (doc 5 nil true) (doc 6 0.95 false)]
        select  (fn [ctx] (mapv (juxt :id :weak_match) (#'semantic.index/select-vector-hits index ctx docs)))]
    (testing ":cutoff keeps every hit, and marks the ones past the cutoff weak"
      (is (= [[1 nil] [2 nil] [3 nil] [4 nil] [5 nil] [6 true]]
             (select {:vector-selection :cutoff}))))
    (testing ":floor keeps every strong hit, and tops them up to k with the nearest weak ones"
      (is (= [[1 nil] [2 nil] [4 nil] [5 nil]]
             (select {:vector-selection :floor :vector-k 1})))
      (is (= [[1 nil] [2 nil] [3 true] [4 nil] [5 nil]]
             (select {:vector-selection :floor :vector-k 3}))))
    (testing "a rule keeps every hit the keyword arm matched, however far, and marks none of them weak"
      (let [matched [(doc 7 1.5 true) (doc 8 1.9 true)]]
        (is (= [[7 nil] [8 nil]]
               (mapv (juxt :id :weak_match)
                     (#'semantic.index/select-vector-hits index {:vector-selection :floor :vector-k 1} matched))))))
    (testing "a keyword hit counts toward k when its vector distance puts it among the nearest k"
      (doseq [[distance expected] [[0.5 [[1 nil] [2 true]]]
                                   [0.75 [[1 nil] [2 true]]]
                                   [0.99 [[1 nil] [2 true] [3 true]]]]]
        (let [hits [(doc 1 distance true) (doc 2 0.8 false) (doc 3 0.9 false)]]
          (is (= expected (mapv (juxt :id :weak_match)
                                (#'semantic.index/select-vector-hits
                                 index {:vector-selection :floor, :vector-k 2} hits)))))))
    (testing "a rule or count given as nil takes its default"
      (is (= (select {:vector-selection :cutoff}) (select {:vector-selection nil})))
      (is (= (select {:vector-selection :floor :vector-k 10}) (select {:vector-selection :floor :vector-k nil}))))
    (testing "the private keys are removed"
      (is (every? #(not-any? #{::semantic.index/distance ::semantic.index/keyword-match?} (keys %))
                  (#'semantic.index/select-vector-hits index {:vector-selection :floor :vector-k 2} docs))))))

(deftest ^:parallel hybrid-search-query-has-no-unordered-limit-test
  (testing "the join of the two arms is not limited, since it has no score to order by"
    (is (not (contains? (#'semantic.index/hybrid-search-query {:table-name "idx_tbl"} [0.1 0.2 0.3]
                                                              {:search-string "pasta" :archived? false})
                        :limit)))))

(deftest ^:parallel rank-windows-break-ties-test
  (testing "every arm's rank window ends in the unique (model, model_id), so tied scores rank the same on every run"
    (doseq [strategy [:hnsw :brute-force :hnsw-iterative-relaxed :hnsw-iterative-strict]]
      (testing strategy
        (let [[sql] (semantic.index/sql-format-quoted
                     (#'semantic.index/hybrid-search-query {:table-name "idx_tbl"} [0.1 0.2 0.3]
                                                           {:search-string "pasta"
                                                            :archived?     false
                                                            :vector-search {:strategy strategy}}))
              windows (re-seq #"row_number\(\) OVER \(ORDER BY (?:[^()]|\([^()]*\))*\)" sql)]
          (is (= 2 (count windows)) "one keyword window and one vector window")
          (is (every? #(str/ends-with? % ", model, model_id)") windows)))))))

(deftest scores-break-ties-test
  (testing "equal total scores are ordered by the index's unique (model, model_id) before the limit"
    (let [index   {:table-name "idx_tbl"}
          ctx     {:search-string "pasta" :archived? false}
          ;; Every scorer set has a `:model` scorer, an output column named model beside the index's own.
          scorers {:model [:inline 1]}
          [sql]   (semantic.index/sql-format-quoted
                   (#'semantic.index/scored-search-query index [0.1 0.2 0.3] ctx scorers))]
      (is (re-find #"ORDER BY \"total_score\" DESC, \"search_index\".\"model\" ASC, \"search_index\".\"model_id\" ASC LIMIT"
                   sql)))))

(deftest floor-preserves-keyword-hits-at-results-limit-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [semantic-search-results-limit 1000]
      (with-open [index (semantic.tu/open-temp-index! :hnsw? false)]
        (let [keyword-id 99999
              close-id   99998
              between-id 99997
              template   (first (semantic.tu/mock-documents))
              doc        (fn [id title]
                           (assoc template
                                  :id id
                                  :name title
                                  :searchable_text title
                                  :embeddable_text title
                                  :legacy_input {:id id, :model "card"}))
              embedding  [1.0 0.0 0.0 0.0]
              ctx        {:search-string "quixotic"
                          :archived?     false
                          :vector-search {:strategy :brute-force}}
              scored     (fn [rule & [model]]
                           (let [query (#'semantic.index/scored-search-query
                                        (update @index :embedding-model merge model)
                                        embedding
                                        (assoc ctx :vector-selection rule)
                                        {})]
                             (jdbc/execute! (semantic.env/get-pgvector-datasource!)
                                            (semantic.index/sql-format-quoted query)
                                            {:builder-fn jdbc.rs/as-unqualified-lower-maps})))]
          ;; Equal scores put the keyword-only hit after the full vector pool at the combined cap.
          ;; A close vector hit must also rank ahead of weak hits with the same score.
          ;; "In between" is at distance 0.75, so it is within Arctic v2's cutoff but weak under the floor.
          ;; Its ID sorts before the strong ones, so only its weakness can put it after them.
          (semantic.tu/with-mock-embeddings {"Unrelated"     [0.0 1.0 0.0 0.0]
                                             "In between"    [0.25 0.9682 0.0 0.0]
                                             "Quixotic"      [-1.0 0.0 0.0 0.0]
                                             "Close meaning" embedding}
            (semantic.tu/upsert-index!
             (into [(doc keyword-id "Quixotic") (doc close-id "Close meaning") (doc between-id "In between")]
                   (map #(doc % "Unrelated"))
                   (range 1 1212))))
          (let [strong-ids  #{(str keyword-id) (str close-id)}
                floor       (scored :floor arctic-v2-model)
                keyword-hit (u/seek #(= (str keyword-id) (:model_id %)) floor)]
            (is (= strong-ids (set (map :model_id (scored :cutoff)))))
            (is (= (conj strong-ids (str between-id)) (set (map :model_id (scored :cutoff arctic-v2-model)))))
            (is (= 1000 (count floor)))
            (is (= strong-ids (set (map :model_id (take 2 floor)))))
            (is (= {:keyword_rank 1, :semantic_rank nil}
                   (select-keys keyword-hit [:keyword_rank :semantic_rank]))
                "the keyword result is outside the vector pool")))))))

(defn- flattened-vector-candidates-cte
  "Build the brute-force/hnsw hybrid query, flatten it the way `scored-search-query` does, and return the
  hoisted `:vector_candidates` CTE binding (e.g. `[:vector_candidates <query> :materialized]`)."
  [strategy]
  (let [index  {:table-name "idx_tbl"}
        ctx    {:search-string "pasta"
                :archived?     false
                :vector-search {:strategy strategy}}
        hybrid (#'semantic.index/hybrid-search-query index [0.1 0.2 0.3] ctx)
        {:keys [ctes]} (#'semantic.index/flatten-ctes hybrid)]
    (first (filter #(= :vector_candidates (first %)) ctes))))

(deftest flatten-ctes-preserves-materialized-test
  (testing "the :materialized opt survives CTE hoisting (the path every real query takes via scored-search-query)"
    ;; A regression that dropped the opt would change only the query plan, not the results, so the
    ;; results-based end-to-end tests can't catch it -- assert on the hoisted binding directly.
    (is (= :materialized (last (flattened-vector-candidates-cte :brute-force)))))
  (testing ":hnsw hoists a plain CTE binding with no opts"
    (is (= 2 (count (flattened-vector-candidates-cte :hnsw))))))

(deftest semantic-search-vector-strategy-setting-test
  (testing "the setting rejects an unknown strategy"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid vector-search strategy"
                          (semantic.settings/semantic-search-vector-strategy! :nonsense))))
  (testing "valid strategies round-trip"
    (doseq [strategy [:hnsw :brute-force :hnsw-iterative-relaxed :hnsw-iterative-strict]]
      (mt/with-temporary-setting-values [semantic.settings/semantic-search-vector-strategy strategy]
        (is (= strategy (semantic.settings/semantic-search-vector-strategy))))))
  (testing "the setter kicks off the background build job on the transition into any HNSW-index-backed strategy"
    ;; This asserts *when* the build is triggered (the transition gating), not what the build does -- the
    ;; build itself is covered by pgvector-api-test/ensure-active-hnsw-index!-test. The setter publishes
    ;; :event/semantic-search-hnsw-enabled, whose handler (semantic-search.events) calls the async build; we
    ;; spy on that build so the trigger is verified deterministically without spawning a real future.
    (mt/with-premium-features #{:semantic-search}
      (let [triggers (atom 0)]
        (mt/with-dynamic-fn-redefs [semantic.core/build-hnsw-index-async! (fn [] (swap! triggers inc))]
          (mt/with-temporary-setting-values [semantic.settings/semantic-search-vector-strategy :brute-force]
            (semantic.settings/semantic-search-vector-strategy! :hnsw)
            (is (= 1 @triggers) "transitioning :brute-force -> :hnsw kicks off a build")
            (semantic.settings/semantic-search-vector-strategy! :hnsw)
            (is (= 1 @triggers) "setting :hnsw again when already :hnsw does not re-trigger")
            ;; switching between index-backed strategies reuses the existing index, so no rebuild
            (semantic.settings/semantic-search-vector-strategy! :hnsw-iterative-strict)
            (is (= 1 @triggers) "switching :hnsw -> :hnsw-iterative-strict does not re-trigger")
            (semantic.settings/semantic-search-vector-strategy! :brute-force)
            (is (= 1 @triggers) "switching away to :brute-force does not trigger")
            (semantic.settings/semantic-search-vector-strategy! :hnsw-iterative-relaxed)
            (is (= 2 @triggers) "transitioning :brute-force -> :hnsw-iterative-relaxed kicks off a build")))))))

(deftest vector-session-settings-test
  (testing ":hnsw and :brute-force need no session GUCs"
    (is (empty? (#'semantic.index/vector-session-settings {:vector-search {:strategy :hnsw}})))
    (is (empty? (#'semantic.index/vector-session-settings {:vector-search {:strategy :brute-force}}))))
  (testing ":hnsw-iterative-* emits iterative_scan/ef_search/max_scan_tuples SET LOCALs; the strategy sets the order"
    (is (= ["SET LOCAL hnsw.iterative_scan = strict_order"
            "SET LOCAL hnsw.ef_search = 100"
            "SET LOCAL hnsw.max_scan_tuples = 50000"]
           (map first (#'semantic.index/vector-session-settings
                       {:vector-search {:strategy        :hnsw-iterative-strict
                                        :ef-search       100
                                        :max-scan-tuples 50000}}))))
    (is (= "SET LOCAL hnsw.iterative_scan = relaxed_order"
           (first (first (#'semantic.index/vector-session-settings
                          {:vector-search {:strategy :hnsw-iterative-relaxed}}))))))
  (testing "force-index? appends enable_seqscan = off for any strategy"
    (is (= ["SET LOCAL enable_seqscan = off"]
           (map first (#'semantic.index/vector-session-settings
                       {:vector-search {:strategy     :hnsw
                                        :force-index? true}}))))))

(deftest ^:synchronized semantic-search-instrumentation-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (semantic.tu/upsert-index! (semantic.tu/mock-documents))
      (testing "vector-search-explain? runs EXPLAIN ANALYZE and emits the vector-scan instrumentation metrics"
        (let [analytics-calls (atom [])]
          (mt/with-dynamic-fn-redefs [analytics/inc! (fn [metric & args]
                                                       (swap! analytics-calls conj [metric args]))]
            (mt/with-test-user :crowberto
              (semantic.index/query-index (semantic.env/get-pgvector-datasource!) semantic.tu/mock-index
                                          {:search-string "dog training"
                                           :vector-search {:explain? true}}))
            (let [by-metric (into {} (map (juxt first (comp vec second))) @analytics-calls)]
              (testing "all four instrumentation metrics fire with numeric values"
                (doseq [metric [:metabase-search/semantic-vector-inner-ms
                                :metabase-search/semantic-vector-tuples-scanned
                                :metabase-search/semantic-prefilter-pool-size]]
                  (is (contains? by-metric metric))
                  ;; args are [labels amount]; the amount must be a non-negative number
                  (is (number? (second (by-metric metric))) (str metric " amount should be numeric"))
                  (is (<= 0 (second (by-metric metric))) (str metric " amount should be non-negative"))))
              (testing "the scan plan node is reported as a label"
                (is (contains? by-metric :metabase-search/semantic-vector-scan-used-index))
                (is (string? (get-in (by-metric :metabase-search/semantic-vector-scan-used-index)
                                     [0 :plan-node]))))))))
      (testing "with instrumentation off (the default) no instrumentation metrics are emitted"
        (let [analytics-calls (atom [])]
          (mt/with-dynamic-fn-redefs [analytics/inc! (fn [metric & args]
                                                       (swap! analytics-calls conj [metric args]))]
            (mt/with-test-user :crowberto
              (semantic.index/query-index (semantic.env/get-pgvector-datasource!) semantic.tu/mock-index
                                          {:search-string "dog training"}))
            (is (not (contains? (set (map first @analytics-calls))
                                :metabase-search/semantic-vector-inner-ms)))))))))

(deftest ^:parallel index-table-name?-test
  (testing "recognizes every shape the naming code produces"
    (are [table-name] (semantic.index/index-table-name? table-name)
      ;; model-table-name for the current default and mock models
      (semantic.index/model-table-name {:provider "ai-service" :model-name "text-embedding-3-small" :vector-dimensions 1536})
      (semantic.index/model-table-name semantic.tu/mock-embedding-model)
      "index_ollama_mxbai_lg_1024"
      ;; force-reset suffix, as pgvector-api/fresh-index builds it
      (str (semantic.index/model-table-name semantic.tu/mock-embedding-model) "_" (semantic.index/model-table-suffix))
      "index_ollama_mxbai_lg_1024_1234567"
      "index_ollama_mxbai_lg_1024_e0123456789ab"
      "index_ollama_mxbai_lg_1024_e0123456789ab_1234567"
      ;; hashed shape for names exceeding the pg identifier limit
      (semantic.index/hash-identifier-if-exceeds-pg-limit (apply str "index_" (repeat 60 "x")))
      (str "index_" (apply str (repeat 40 "a")))
      ;; legacy pre-BOT-337 era: anything under the index_table_ prefix is reapable
      "index_table_ollama_mxbai_lg_1024"
      "index_table_stale"))
  (testing "rejects the control-plane and other non-index tables"
    (are [table-name] (not (semantic.index/index-table-name? table-name))
      "index_metadata"
      "index_control"
      "index_gate"
      "migration"
      "dlq_1"
      "repair_1751000000000_1"
      ;; index_-prefixed but no trailing _<digits> and not the legacy index_table_ prefix
      "index_tablex"
      "index_table_"
      ;; a valid shape as a substring must not match
      "xindex_ollama_mxbai_lg_1024"
      "index_ollama_mxbai_lg_1024 junk"
      ;; wrong-length hex
      (str "index_" (apply str (repeat 39 "a")))
      (str "index_" (apply str (repeat 41 "a"))))))

(deftest ^:parallel model-table-name-embedding-space-test
  (let [model semantic.tu/mock-embedding-model]
    (is (not= (semantic.index/model-table-name model)
              (semantic.index/model-table-name (assoc model :embedding-space-id "another-space"))))
    (is (= (str "index_" (semantic.embedding/abbrev-provider-name "mock") "_model_4")
           (semantic.index/model-table-name (dissoc model :embedding-space-id))))
    (testing "plugin provider identifiers occupy a disjoint, collision-resistant namespace"
      (let [unsafe-name     "vendor/foo"
            encoded-name    (semantic.embedding/abbrev-provider-name unsafe-name)
            provider-names  [unsafe-name "vendor-foo" "vendor foo" encoded-name]
            table-names     (mapv #(semantic.index/model-table-name (assoc model :provider %)) provider-names)]
        (is (= (count provider-names) (count (distinct table-names))))
        (is (not= encoded-name (semantic.embedding/abbrev-provider-name encoded-name))
            "an encoded unsafe name must not collide when registered verbatim as another provider")
        (doseq [[built-in alias] [["ai-service" "ais"]
                                  ["in-process" "inproc"]
                                  ["ollama" "plugin_ollama"]
                                  ["openai" "plugin_openai"]]]
          (is (not= (semantic.index/model-table-name (assoc model :provider built-in))
                    (semantic.index/model-table-name (assoc model :provider alias)))
              (str "built-in alias must not collide with plugin provider " (pr-str alias))))
        (doseq [table-name table-names]
          (let [table-keyword (keyword table-name)]
            (is (nil? (namespace table-keyword)))
            (is (semantic.index/index-table-name? table-name))))))))

(defn- expected-index-defs
  "The index-DDL contract of [[semantic.index/create-index-table-if-not-exists!]] for `index`.
  Maps the name of each index it must create to a pattern its pg_indexes indexdef must match."
  [index]
  ;; the pkey and (model, model_id) unique-constraint indexes come from the table schema, not CREATE INDEX
  ;; statements, so they are deliberately absent here; =? tolerates them as extra keys in the actual
  {(semantic.index/hnsw-index-name index)         #"CREATE INDEX .* USING hnsw \(embedding vector_cosine_ops\)"
   (semantic.index/fts-index-name index)          #"CREATE INDEX .* USING gin \(text_search_vector\)"
   (semantic.index/fts-native-index-name index)   #"CREATE INDEX .* USING gin \(text_search_with_native_query_vector\)"
   (semantic.index/content-index-name index)      #"CREATE INDEX .* USING hash \(content\)"})

(deftest create-index-table!-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [index-ref (semantic.tu/open-temp-index! :hnsw? false)]
      (let [index      @index-ref
            table-name (:table-name index)]
        ;; open-temp-index! creates the temp table, so drop it in order to test create!.
        (semantic.index/drop-index-table! (semantic.env/get-pgvector-datasource!) index)
        (testing "neither the table nor any of its indexes is present before create!"
          (is (not (semantic.tu/table-exists-in-db? table-name)))
          (is (= {} (semantic.tu/table-indexes table-name))))
        (testing "under the default :brute-force strategy, create! builds the table and FTS indexes but not the HNSW index"
          (mt/with-dynamic-fn-redefs [semantic.settings/semantic-search-vector-strategy (constantly :brute-force)]
            (semantic.index/create-index-table-if-not-exists!
             (semantic.env/get-pgvector-datasource!) index {:force-reset? true}))
          (is (semantic.tu/table-exists-in-db? table-name))
          (is (=? (dissoc (expected-index-defs index) (semantic.index/hnsw-index-name index))
                  (semantic.tu/table-indexes table-name)))
          (is (not (semantic.tu/table-has-index? table-name (semantic.index/hnsw-index-name index)))))
        (testing "under the :hnsw strategy, force-reset? rebuilds the full contract (incl. HNSW) and wipes data"
          ;; seed rows first; rows that survive the reset would mean force-reset? was silently ignored
          (semantic.tu/upsert-index! (semantic.tu/mock-documents))
          (is (pos? (semantic.tu/index-count index)))
          (mt/with-dynamic-fn-redefs [semantic.settings/semantic-search-vector-strategy (constantly :hnsw)]
            (semantic.index/create-index-table-if-not-exists!
             (semantic.env/get-pgvector-datasource!) index {:force-reset? true}))
          (is (zero? (semantic.tu/index-count index)))
          (is (=? (expected-index-defs index) (semantic.tu/table-indexes table-name))))))))

(deftest create-index-table!-extension-failure-test
  (testing "a failed CREATE EXTENSION surfaces the actionable pgvector guidance, not the generic wrapper"
    (mt/with-premium-features #{:semantic-search}
      (with-open [index-ref (semantic.tu/open-temp-index! :hnsw? false)]
        ;; the extension is the first statement create! runs, so throwing here exercises the inner catch
        (mt/with-dynamic-fn-redefs [jdbc/execute!
                                    (fn [& _] (throw (RuntimeException. "permission denied to create extension")))]
          (let [e (is (thrown? clojure.lang.ExceptionInfo
                               (semantic.index/create-index-table-if-not-exists!
                                (semantic.env/get-pgvector-datasource!) @index-ref)))]
            (testing "the escaping error keeps the extension-install type and message, not \"Failed to create index table\""
              (is (= ::semantic.index/extension-install-failed (:type (ex-data e))))
              (is (re-find #"pgvector extension" (ex-message e))))))))))

(deftest create-hnsw-index-if-not-exists!-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [index-ref (semantic.tu/open-temp-index! :hnsw? false)]
      (testing "HNSW index is absent until built explicitly"
        (is (not (semantic.tu/table-has-index? (:table-name @index-ref) (semantic.index/hnsw-index-name @index-ref))))
        (semantic.index/create-hnsw-index-if-not-exists! (semantic.env/get-pgvector-datasource!) @index-ref)
        (is (semantic.tu/table-has-index? (:table-name @index-ref) (semantic.index/hnsw-index-name @index-ref))))
      (testing "is idempotent: a second call does no work (reuses the existing index, no rebuild)"
        (let [before (semantic.tu/index-relfilenode (semantic.index/hnsw-index-name @index-ref))]
          (is (some? before) "the index exists before the second call")
          (semantic.index/create-hnsw-index-if-not-exists! (semantic.env/get-pgvector-datasource!) @index-ref)
          (is (= before (semantic.tu/index-relfilenode (semantic.index/hnsw-index-name @index-ref)))
              "relfilenode is unchanged, so the index was not dropped, rebuilt, or reindexed"))))))

(deftest query-index-hnsw-without-index-throws-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [index-ref (semantic.tu/open-temp-index! :hnsw? false)]
      (testing "a query under any HNSW-index-backed strategy fails fast when no usable HNSW index exists"
        (is (not (semantic.tu/table-has-index? (:table-name @index-ref) (semantic.index/hnsw-index-name @index-ref))))
        (doseq [strategy [:hnsw :hnsw-iterative-relaxed :hnsw-iterative-strict]]
          (testing strategy
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo #"no usable HNSW index exists"
                 (semantic.index/query-index (semantic.env/get-pgvector-datasource!)
                                             @index-ref
                                             {:search-string "puppy"
                                              :vector-search {:strategy strategy}}))))))
      (testing "an active concurrent build temporarily uses the exact-scan path"
        (let [query (atom nil)]
          (mt/with-dynamic-fn-redefs
            [semantic.util/index-state       (constantly :building)
             semantic.index/reducible-search-query (fn [_ q]
                                                     (reset! query q)
                                                     [])]
            (is (map? (semantic.index/query-index (semantic.env/get-pgvector-datasource!)
                                                  @index-ref
                                                  {:search-string "puppy"
                                                   :vector-search {:strategy :hnsw}}))))
          (let [query-sql (first (sql/format @query :quoted true))]
            (is (str/includes? query-sql "AS MATERIALIZED")
                "a building HNSW index must use the materialized exact-scan query")
            (is (not (re-find #"ORDER BY embedding <=>[^)]*LIMIT" query-sql))
                "a building HNSW index must not use the approximate HNSW scan")))))))

(deftest drop-index-table!-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [index-ref (semantic.tu/open-temp-index!)]
      (testing "index table is present before drop!"
        (is (semantic.tu/table-exists-in-db? (:table-name @index-ref))))
      (testing "index table is not present after drop!"
        (semantic.index/drop-index-table! (semantic.env/get-pgvector-datasource!) semantic.tu/mock-index)
        (is (not (semantic.tu/table-exists-in-db? (:table-name @index-ref))))))))

(deftest upsert-index!-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (semantic.tu/check-index-has-no-mock-docs)
      (testing "upsert-index! returns nil if you pass it an empty collection"
        (is (nil? (semantic.tu/upsert-index! [])))
        (semantic.tu/check-index-has-no-mock-docs))
      (testing "upsert-index! works on a fresh index"
        (is (= {"card" 1, "dashboard" 1}
               (semantic.tu/upsert-index! (semantic.tu/mock-documents))))
        (semantic.tu/check-index-has-mock-docs))
      (testing "upsert-index! works with duplicate documents"
        (is (= {"card" 1, "dashboard" 1}
               (semantic.tu/upsert-index! (semantic.tu/mock-documents))))
        (semantic.tu/check-index-has-mock-docs)))))

(deftest upsert-index!-long-content-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (testing "a document whose text is too long for a B-tree index entry is still indexed"
        (let [doc      (assoc (first (semantic.tu/mock-documents))
                              :embeddable_text (semantic.tu/incompressible-text 8000))
              embedded (atom [])
              embed    (mt/original-fn #'semantic.embedding/process-embeddings-streaming)]
          ;; :serial? keeps the upsert on this thread, where the dynamic redef applies
          (mt/with-dynamic-fn-redefs [semantic.embedding/process-embeddings-streaming
                                      (fn [model texts & args]
                                        (swap! embedded into texts)
                                        (apply embed model texts args))]
            (is (= {"card" 1} (semantic.tu/upsert-index! [doc] :serial? true)))
            (is (= 1 (count @embedded)))
            (testing "and indexing the same text again reuses the stored embedding"
              (is (= {"card" 1} (semantic.tu/upsert-index! [doc] :serial? true)))
              (is (= 1 (count @embedded))))))))))

(deftest upsert-index!-tsvectors-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (semantic.tu/check-index-has-no-mock-docs)
      (testing "upsert-index! works on a fresh index"
        (is (= {"card" 1, "dashboard" 1}
               (semantic.tu/upsert-index! (semantic.tu/mock-documents)))))
      (testing "indexed cards have text search vectors populated"
        (is (=? [{:model "card"
                  :model_id "123"
                  :creator_id 1
                  :content "Dog Training Guide"
                  :text_search_vector #(and (str/includes? % "dog")
                                            (str/includes? % "train"))
                  :text_search_with_native_query_vector #(and (str/includes? % "dog")
                                                              (str/includes? % "train")
                                                              (str/includes? % "select")
                                                              (str/includes? % "breed")
                                                              (str/includes? % "trick"))}]
                (semantic.tu/query-tsvectors {:model "card", :model_id "123"}))))
      (let [result (semantic.tu/query-tsvectors {:model "dashboard", :model_id "456"})
            valid-tsvector? (every-pred string? seq)]
        (testing "indexed dashboards have text search vectors populated"
          (is (=? [{:model "dashboard"
                    :model_id "456"
                    :creator_id 2
                    :content "Elephant Migration"
                    :text_search_vector valid-tsvector?
                    :text_search_with_native_query_vector valid-tsvector?}]
                  result)))
        (testing "both tsvectors are equal for models with no native query"
          (is (= (:text_search_vector result)
                 (:text_search_with_native_query_vector result))))))))

(deftest delete-from-index!-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (semantic.tu/check-index-has-no-mock-docs)
      (testing "upsert-index! before delete!"
        (is (= {"card" 1, "dashboard" 1}
               (semantic.tu/upsert-index! (semantic.tu/mock-documents))))
        (semantic.tu/check-index-has-mock-docs))
      (testing "delete-from-index! returns nil if you pass it an empty collection"
        (is (nil? (semantic.tu/delete-from-index! "card" [])))
        (semantic.tu/check-index-has-mock-docs))
      (testing "delete-from-index! works for cards"
        (is (= {"card" 1}
               (semantic.tu/delete-from-index! "card" ["123"])))
        (semantic.tu/check-index-has-no-mock-card)
        (semantic.tu/check-index-has-mock-dashboard))
      (testing "delete-from-index! works for dashboards"
        (is (= {"dashboard" 1}
               (semantic.tu/delete-from-index! "dashboard" ["456"])))
        (semantic.tu/check-index-has-no-mock-docs))
      (testing "delete-from-index! doesn't complain if you delete a document that doesn't exist"
        (is (= {"card" 1}
               (semantic.tu/delete-from-index! "card" ["123"])))
        (semantic.tu/check-index-has-no-mock-docs)))))

(deftest batch-process-mock-docs!-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (binding [semantic.index/*batch-size* 1]
        (let [extra-ids (->> (range 1337 1347) (map str))
              extra-docs (map (fn [id doc]
                                (assoc doc :id id))
                              extra-ids
                              (flatten (repeat (semantic.tu/mock-documents))))
              mock-docs (into (semantic.tu/mock-documents) extra-docs)]
          (testing "ensure upsert! and delete! work when batch size is exceeded"
            (semantic.tu/check-index-has-no-mock-docs)
            (testing "upsert-index! with batch processing"
              (is (= {"card" 6, "dashboard" 6}
                     (semantic.tu/upsert-index! mock-docs)))
              (semantic.tu/check-index-has-mock-docs))
            (testing "delete-from-index! with batch processing"
              (testing "delete just the card"
                (is (= {"card" 11}
                       (semantic.tu/delete-from-index! "card" (into ["123"] extra-ids))))
                (semantic.tu/check-index-has-no-mock-card)
                (semantic.tu/check-index-has-mock-dashboard)))
            (testing "delete the dashboard"
              (is (= {"dashboard" 11}
                     (semantic.tu/delete-from-index! "dashboard" (into ["456"] extra-ids))))
              (semantic.tu/check-index-has-no-mock-docs))))))))

(defn- only-first-call [r f]
  (let [is-first (atom true)]
    (fn [& args]
      (when @is-first
        (is (= @r semantic.index/*batch-size*))
        (reset! is-first false)
        (apply f args)))))

(deftest reducible-is-respected-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (binding [semantic.index/*batch-size* 2]
        (let [docs (semantic.tu/mock-documents)
              realized (atom 0)
              mock-docs (eduction (comp (map str)
                                        (map (fn [id]
                                               (swap! realized inc)
                                               (assoc (first docs) :id id))))
                                  (range 123 500))]
          (testing "ensure upsert! and delete! don't realize the full reducible at once"
            (semantic.tu/check-index-has-no-mock-docs)
            (testing "upsert-index!"
              (let [original-upsert-index-pooled! (mt/original-fn #'semantic.index/upsert-index-pooled!)]
                (mt/with-dynamic-fn-redefs
                  [semantic.index/upsert-index-pooled!
                   (only-first-call realized original-upsert-index-pooled!)]
                  (is (= {"card" 2} (semantic.tu/upsert-index! mock-docs)))))
              (semantic.tu/check-index-has-mock-card))
            (reset! realized 0)
            (testing "delete-from-index!"
              (let [original-delete-from-index-batch-sql (mt/original-fn #'semantic.index/delete-from-index-batch-sql)]
                (mt/with-dynamic-fn-redefs
                  [semantic.index/delete-from-index-batch-sql
                   (only-first-call realized original-delete-from-index-batch-sql)]
                  (is (= {"card" 2} (semantic.tu/delete-from-index! "card" (eduction (map :id) mock-docs))))))
              (semantic.tu/check-index-has-no-mock-docs))))))))

(defn- track-concurrency
  [max-concurrent f]
  (let [current-concurrent (atom 0)]
    (fn [& args]
      (swap! current-concurrent inc)
      (swap! max-concurrent (fn [m] (max m @current-concurrent)))
      (try
        (apply f args)
        (finally
          (swap! current-concurrent dec))))))

(deftest upsert-index-concurrent-batch-processing-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (testing "ensure upsert! batch processing is concurrent update to index-update-thread-count"
        (binding [semantic.index/*batch-size* 2]
          (let [max-concurrent (atom 0)
                update-fn      @#'semantic.index/upsert-index-batch!
                docs          (take 100 (map-indexed (fn [i doc] (assoc doc :id (str i)))
                                                     (cycle (semantic.tu/mock-documents))))]
            ;; This function is invoked by multiple index worker threads; dynamic redefs would not propagate to them.
            #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
            (with-redefs [semantic.index/upsert-index-batch! (track-concurrency
                                                              max-concurrent
                                                              (fn [& args] (apply update-fn args)))]
              (semantic.tu/check-index-has-no-mock-docs)
              (is (= {"card" 50, "dashboard" 50}
                     (semantic.tu/upsert-index! docs)))
              (is (= 2 @max-concurrent) "Expected up to 2 concurrent batches"))))))))

(deftest upsert-index-batched-embeddings-pairing-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (testing "Documents with different searchable texts get associated with their correct embeddings"
        (let [test-documents [{:model "card"
                               :id "1"
                               :name "Dog Training Guide"
                               :searchable_text "Dog Training Guide"
                               :embeddable_text "Dog Training Guide"
                               :creator_id 1
                               :legacy_input {:model "card" :id "1"}
                               :metadata {}}
                              {:model "card"
                               :id "2"
                               :name "Elephant Migration"
                               :searchable_text "Elephant Migration"
                               :embeddable_text "Elephant Migration"
                               :creator_id 2
                               :legacy_input {:model "card" :id "2"}
                               :metadata {}}
                              {:model "card"
                               :id "3"
                               :name "Tiger Conservation"
                               :searchable_text "Tiger Conservation"
                               :embeddable_text "Tiger Conservation"
                               :creator_id 3
                               :legacy_input {:model "card" :id "3"}
                               :metadata {}}]]
          ;; Each embedding should be processed separately
          (mt/with-temporary-setting-values [openai-max-tokens-per-batch 3]
            (binding [semantic.index/*batch-size* 1]
              (semantic.tu/upsert-index! test-documents)
              ;; Verify each document has its own correct embedding
              (is (= [{:model "card" :model_id "1" :creator_id 1
                       :content "Dog Training Guide"
                       :embedding (semantic.tu/get-mock-embedding "Dog Training Guide")}]
                     (semantic.tu/query-embeddings {:model "card" :model_id "1"})))
              (is (= [{:model "card" :model_id "2" :creator_id 2
                       :content "Elephant Migration"
                       :embedding (semantic.tu/get-mock-embedding "Elephant Migration")}]
                     (semantic.tu/query-embeddings {:model "card" :model_id "2"})))
              (is (= [{:model "card" :model_id "3" :creator_id 3
                       :content "Tiger Conservation"
                       :embedding (semantic.tu/get-mock-embedding "Tiger Conservation")}]
                     (semantic.tu/query-embeddings {:model "card" :model_id "3"}))))))))))

(defn- embedding-reuse-with-batch-size! [batch-size & {:keys [inter-batch? serial?]}]
  (let [test-documents [{:model "card"
                         :id "1"
                         :name "Dog Training Guide"
                         :searchable_text "Dog Training Guide"
                         :embeddable_text "Dog Training Guide"
                         :creator_id 1
                         :legacy_input {:model "card" :id "1"}
                         :metadata {}}
                        {:model "card"
                         :id "2"
                         :name "Elephant Migration"
                         :searchable_text "Elephant Migration"
                         :embeddable_text "Elephant Migration"
                         :creator_id 2
                         :legacy_input {:model "card" :id "2"}
                         :metadata {}}
                        {:model "card"
                         :id "3"
                         :name "Dog Training Guide"
                         :searchable_text "Dog Training Guide"
                         :embeddable_text "Dog Training Guide"
                         :creator_id 3
                         :legacy_input {:model "card" :id "3"}
                         :metadata {}}]]
    (binding [semantic.index/*batch-size* batch-size]
      (let [{:keys [calls proxy]} (semantic.tu/spy semantic.embedding/process-embeddings-streaming)
            inter-batch-cache-hit? (atom false)]
        ;; These functions are invoked by the embedding worker; dynamic redefs would not propagate to it.
        #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
        (with-redefs [semantic.embedding/process-embeddings-streaming proxy
                      semantic.index/partition-existing-embeddings
                      (let [orig @#'semantic.index/partition-existing-embeddings]
                        (fn [& args]
                          (let [ret (apply orig args)]
                            (when (seq (second ret))
                              (reset! inter-batch-cache-hit? true))
                            ret)))]
          (semantic.tu/upsert-index! test-documents :serial? serial?))
        (is (= inter-batch? @inter-batch-cache-hit?))
        (is (= 1 (count @calls)))
        (is (= ["Dog Training Guide" "Elephant Migration"]
               (second (:args (first @calls))))))
      (is (= [{:model "card" :model_id "1" :creator_id 1
               :content "Dog Training Guide"
               :embedding (semantic.tu/get-mock-embedding "Dog Training Guide")}]
             (semantic.tu/query-embeddings {:model "card" :model_id "1"})))
      (is (= [{:model "card" :model_id "2" :creator_id 2
               :content "Elephant Migration"
               :embedding (semantic.tu/get-mock-embedding "Elephant Migration")}]
             (semantic.tu/query-embeddings {:model "card" :model_id "2"})))
      (is (= [{:model "card" :model_id "3" :creator_id 3
               :content "Dog Training Guide"
               :embedding (semantic.tu/get-mock-embedding "Dog Training Guide")}]
             (semantic.tu/query-embeddings {:model "card" :model_id "3"}))))))

(deftest upsert-index-embeddings-caching-test
  (mt/with-premium-features #{:semantic-search}
    (testing "Documents with identical searchable texts lead to cached embedding"
      (testing "via intra-batch deduping"
        (with-open [_ (semantic.tu/open-temp-index!)]
          (embedding-reuse-with-batch-size! 3 :inter-batch? false)))
      (testing "via inter-batch caching"
        (with-open [_ (semantic.tu/open-temp-index!)]
          ;; Ensure batches are processed serially -- concurrent batches don't support inter-batch caching.
          (embedding-reuse-with-batch-size! 2 :inter-batch? true :serial? true))))))

(deftest prometheus-metrics-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (mt/with-prometheus-system! [_ system]
        (testing "semantic-index-size starts at zero"
          (is (= 0.0 (mt/metric-value system :metabase-search/semantic-index-size))))
        (testing "semantic-index-size is updated after upsert-index! on empty db"
          (is (= {"card" 1, "dashboard" 1}
                 (semantic.tu/upsert-index! (semantic.tu/mock-documents))))
          (is (= 2.0 (mt/metric-value system :metabase-search/semantic-index-size))))
        (testing "semantic-index-size is updated after delete-from-index!"
          (is (= {"card" 1}
                 (semantic.tu/delete-from-index! "card" ["123"])))
          (is (= 1.0 (mt/metric-value system :metabase-search/semantic-index-size))))
        (testing "semantic-index-size is updated after upsert-index! on populated db"
          (is (= {"card" 1, "dashboard" 1}
                 (semantic.tu/upsert-index! (semantic.tu/mock-documents))))
          (is (= 2.0 (mt/metric-value system :metabase-search/semantic-index-size))))))))

(deftest ^:synchronized semantic-search-analytics-test
  (mt/with-premium-features #{:semantic-search}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (semantic.tu/upsert-index! (semantic.tu/mock-documents))
      (testing "Analytics metrics are recorded for semantic search operations"
        (let [analytics-calls (atom [])]
          (mt/with-dynamic-fn-redefs [analytics/inc! (fn [metric & args]
                                                       (swap! analytics-calls conj [metric args]))]
            (testing "Permission filtering metrics"
              (reset! analytics-calls [])
              (mt/with-test-user :crowberto
                (semantic.index/query-index (semantic.env/get-pgvector-datasource!) semantic.tu/mock-index
                                            {:search-string "dog training"}))
              (let [permission-calls (filter #(= :metabase-search/semantic-permission-filter-ms (first %)) @analytics-calls)]
                (is (= 1 (count permission-calls)))
                (let [time-ms (first (second (first permission-calls)))]
                  (is (number? time-ms))
                  (is (< time-ms 1000) "Permission filtering should complete within 1000ms"))))
            (testing "Semantic search timing metrics"
              (reset! analytics-calls [])
              (mt/with-test-user :crowberto
                (semantic.index/query-index (semantic.env/get-pgvector-datasource!) semantic.tu/mock-index
                                            {:search-string                       "elephant migration"
                                             :filter-items-in-personal-collection "only"}))
              (let [metric-names (set (map first @analytics-calls))]
                (is (contains? metric-names :metabase-search/semantic-search-ms))
                (is (contains? metric-names :metabase-search/semantic-embedding-ms))
                (is (contains? metric-names :metabase-search/semantic-db-query-ms))
                (is (contains? metric-names :metabase-search/semantic-permission-filter-ms))
                (is (contains? metric-names :metabase-search/semantic-appdb-scores-ms)))
              (testing "timing values  are reasonable"
                (doseq [[metric args] @analytics-calls
                        :when (#{:metabase-search/semantic-search-ms
                                 :metabase-search/semantic-embedding-ms
                                 :metabase-search/semantic-db-query-ms
                                 :metabase-search/semantic-permission-filter-ms
                                 :metabase-search/semantic-appdb-scores-ms} metric)]
                  (let [time-ms (if (#{:metabase-search/semantic-permission-filter-ms
                                       :metabase-search/semantic-appdb-scores-ms}
                                     metric)
                                  (first args)
                                  (second args))]
                    (is (number? time-ms) (str "Time for " metric " should be numeric"))
                    (is (>= time-ms 0) (str "Time for " metric " should be non-negative"))
                    (is (< time-ms 1000) (str "Time for " metric " should be under 1000ms")))))
              (let [embedding-metrics (filter #(#{:metabase-search/semantic-search-ms
                                                  :metabase-search/semantic-embedding-ms
                                                  :metabase-search/semantic-db-query-ms} (first %)) @analytics-calls)]
                (doseq [[_ args] embedding-metrics]
                  (let [labels (first args)]
                    (is (map? labels) "Should have labels map")
                    (is (contains? labels :embedding-model) "Should include embedding-model label")))))))))))

(deftest personal-collection-filter-test
  (testing "personal-collection-filter generates correct SQL WHERE clauses"
    (let [user-id 42]
      (testing "filter-type 'all' returns nil (no filter)"
        (is (nil? (#'semantic.index/personal-collection-filter
                   {:filter-items-in-personal-collection "all" :current-user-id user-id}))))
      (testing "filter-type nil defaults to 'all' behavior"
        (is (nil? (#'semantic.index/personal-collection-filter
                   {:filter-items-in-personal-collection nil :current-user-id user-id}))))
      (testing "filter-type 'only-mine' returns only current user's personal collection items"
        (is (= [:= :personal_owner_id user-id]
               (#'semantic.index/personal-collection-filter
                {:filter-items-in-personal-collection "only-mine" :current-user-id user-id}))))
      (testing "filter-type 'only' returns all personal collection items (any user)"
        (is (= [:is-not :personal_owner_id nil]
               (#'semantic.index/personal-collection-filter
                {:filter-items-in-personal-collection "only" :current-user-id user-id}))))
      (testing "filter-type 'exclude' returns only shared and uncollected items"
        (is (= [:is :personal_owner_id nil]
               (#'semantic.index/personal-collection-filter
                {:filter-items-in-personal-collection "exclude" :current-user-id user-id}))))
      (testing "filter-type 'exclude-others' returns user's personal items plus shared/uncollected items"
        (is (= [:or
                [:is :personal_owner_id nil]
                [:= :personal_owner_id user-id]]
               (#'semantic.index/personal-collection-filter
                {:filter-items-in-personal-collection "exclude-others" :current-user-id user-id})))))))

(deftest batch-resolve-personal-owner-ids-test
  (testing "batch-resolve-personal-owner-ids correctly resolves personal collection ownership"
    (let [user1-id               (mt/user->id :rasta)
          user2-id               (mt/user->id :crowberto)
          user1-personal-coll-id (u/the-id (collection/user->personal-collection user1-id))
          user2-personal-coll-id (u/the-id (collection/user->personal-collection user2-id))]
      (mt/with-temp
        [:model/Collection {shared-coll-id :id} {:name "Shared Collection"}
         :model/Collection {user1-sub-coll-id :id} {:location (str "/" user1-personal-coll-id "/") :name "User1 Sub"}
         :model/Collection {user2-sub-coll-id :id} {:location (str "/" user2-personal-coll-id "/") :name "User2 Sub"}]
        (testing "empty input returns empty map"
          (is (empty? (#'semantic.index/batch-resolve-personal-owner-ids [])))
          (is (empty? (#'semantic.index/batch-resolve-personal-owner-ids [nil]))))
        (testing "shared collection is absent from result"
          (is (empty? (#'semantic.index/batch-resolve-personal-owner-ids [shared-coll-id]))))
        (testing "personal collections map to their owners"
          (is (= {user1-personal-coll-id user1-id
                  user2-personal-coll-id user2-id}
                 (#'semantic.index/batch-resolve-personal-owner-ids
                  [user1-personal-coll-id user2-personal-coll-id]))))
        (testing "sub-collections of personal collections map to root personal owner"
          (is (= {user1-sub-coll-id user1-id
                  user2-sub-coll-id user2-id}
                 (#'semantic.index/batch-resolve-personal-owner-ids
                  [user1-sub-coll-id user2-sub-coll-id]))))
        (testing "mixed input resolves all in one call"
          (is (= {user1-personal-coll-id user1-id
                  user2-sub-coll-id      user2-id}
                 (#'semantic.index/batch-resolve-personal-owner-ids
                  [user1-personal-coll-id user2-sub-coll-id shared-coll-id nil]))))))))

(deftest filter-read-permitted-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {readable-coll-id :id} {}
                     :model/Collection {unreadable-coll-id :id} {}]
        (perms/grant-collection-read-permissions! (perms/all-users-group) readable-coll-id)
        (testing "indexed-entity docs are filtered by Collection id of their index rows"
          (let [docs [{:id "1:123" :model "indexed-entity" :collection_id readable-coll-id}
                      {:id "2:456" :model "indexed-entity" :collection_id unreadable-coll-id}
                      {:id "3:789" :model "indexed-entity" :collection_id nil}]]
            (testing "superuser keeps all entities"
              (mt/with-test-user :crowberto
                (is (= 3 (count (#'semantic.index/filter-read-permitted docs))))))
            (testing "user keeps only entities in readable Collections"
              (mt/with-test-user :rasta
                (is (= ["1:123"] (map :id (#'semantic.index/filter-read-permitted docs))))))))
        (testing "dashboard docs without rows are filtered by Collection id of their index rows"
          (mt/with-test-user :rasta
            (is (= [1]
                   (map :id (#'semantic.index/filter-read-permitted
                             [{:id 1 :model "dashboard" :collection_id readable-coll-id}
                              {:id 2 :model "dashboard" :collection_id unreadable-coll-id}
                              {:id 3 :model "dashboard" :collection_id nil}]))))))
        (testing "card, metric and dataset docs are filtered by their rows"
          (doseq [[model card-type] [["card" :question] ["metric" :metric] ["dataset" :model]]]
            (testing (str "model=" model)
              (mt/with-temp [:model/Card {readable-id :id}   {:type card-type :collection_id readable-coll-id}
                             :model/Card {unreadable-id :id} {:type card-type :collection_id unreadable-coll-id}]
                (mt/with-test-user :rasta
                  (is (= [readable-id]
                         (map :id (#'semantic.index/filter-read-permitted
                                   [{:id readable-id   :model model :collection_id readable-coll-id}
                                    {:id unreadable-id :model model :collection_id unreadable-coll-id}
                                    {:id unreadable-id :model model :collection_id readable-coll-id}])))
                      "index row claiming readable Collection does not win over stored row"))))))
        (testing "handles empty input"
          (is (= [] (#'semantic.index/filter-read-permitted []))))))))

(deftest ^:synchronized collection-scope-filter-tables-test
  (testing "The SQL condition and the check on the results keep the same documents, and tables only with :library"
    (mt/with-premium-features #{:semantic-search}
      (with-open [_ (semantic.tu/open-temp-index!)]
        (mt/with-temp [:model/Collection {scope-id :id}   {}
                       :model/Collection {child-id :id}   {:location (str "/" scope-id "/")}
                       :model/Collection {outside-id :id} {}]
          (let [card     (first (semantic.tu/mock-documents))
                placed   (fn [id model collection-id]
                           (assoc card :id id, :model model, :collection_id collection-id))
                docs     [(placed 1 "card" scope-id)
                          (placed 2 "table" scope-id)
                          (placed 3 "card" child-id)
                          (placed 4 "card" outside-id)
                          (placed 5 "card" nil)]
                context  {:filters {:collection-id scope-id}}
                sql-kept (fn []
                           (->> (jdbc/execute! (semantic.env/get-pgvector-datasource!)
                                               (semantic.index/sql-format-quoted
                                                {:select   [:model_id]
                                                 :from     [(keyword (:table-name semantic.tu/mock-index))]
                                                 :where    (#'semantic.index/collection-scope-filter context)
                                                 :order-by [:model_id]})
                                               {:builder-fn jdbc.rs/as-unqualified-lower-maps})
                                (mapv (comp parse-long :model_id))))
                kept     (fn []
                           (mapv :id (#'semantic.index/apply-collection-id-filter context docs)))]
            (semantic.tu/upsert-index! docs)
            (mt/with-premium-features #{:semantic-search :library}
              (is (= [1 2 3] (sql-kept) (kept))))
            (is (= [1 3] (sql-kept) (kept)))))))))

(deftest collection-scope-resolved-once-test
  (testing "The SQL condition and the check on the results share the Collections resolved at the start of the search"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temp [:model/Collection {scope-id :id} {}
                     :model/Collection {child-id :id} {:location (str "/" scope-id "/")}]
        (let [context   {:filters {:collection-id scope-id}}
              resolved  (#'semantic.index/with-collection-scope context)
              docs      [{:id 1, :model "card", :collection_id child-id}]
              condition (#'semantic.index/collection-scope-filter resolved)]
          (t2/update! :model/Collection :id child-id {:location "/"})
          (is (= condition (#'semantic.index/collection-scope-filter resolved)))
          (is (= docs (#'semantic.index/apply-collection-id-filter resolved docs)))
          (testing "a new search sees the move"
            (is (= [] (#'semantic.index/apply-collection-id-filter context docs)))))))))

(deftest ^:synchronized analytics-cards-filter-test
  (testing "Cards in the audit app's collections are dropped in SQL, so they cannot take the slots under the results limit"
    (mt/with-premium-features #{:semantic-search :audit-app}
      (with-open [_ (semantic.tu/open-temp-index!)]
        ;; The audit card matches "puppy" exactly, so it ranks above the other card and takes the only slot unless
        ;; the query drops it. The filter-first strategy shows that; the default HNSW one post-filters its candidates
        ;; for every structural filter alike.
        (semantic.tu/with-mock-embeddings {"Puppy Guide"        (get semantic.tu/mock-embeddings "puppy")
                                           "Dog Training Guide" [0.12 -0.34 0.56 -0.78]}
          (let [card  (first (semantic.tu/mock-documents))
                found (fn [context]
                        (->> (semantic.index/query-index (semantic.env/get-pgvector-datasource!)
                                                         semantic.tu/mock-index
                                                         {:search-string "puppy"
                                                          :context       context
                                                          :vector-search {:strategy :brute-force}})
                             :results
                             (map :id)))]
            (semantic.tu/upsert-index!
             [(assoc card
                     :id                   1
                     :name                 "Puppy Guide"
                     :searchable_text      "Puppy Guide"
                     :embeddable_text      "Puppy Guide"
                     :legacy_input         (assoc (:legacy_input card) :id 1)
                     :root_collection_type collection/instance-analytics-collection-type)
              (assoc card :id 2 :legacy_input (assoc (:legacy_input card) :id 2))])
            ;; Every row is readable, so only the index query decides what comes back.
            (mt/with-dynamic-fn-redefs [semantic.index/filter-read-permitted identity]
              (mt/with-temporary-setting-values [semantic-search-results-limit 1]
                (testing "Broad search returns the audit card first"
                  (is (= [1] (found :command-palette))))
                (testing "Other contexts, and searches without one, return the other card"
                  (doseq [context [:data-picker :embedding-setup nil]]
                    (testing context
                      (is (= [2] (found context))))))
                (mt/with-premium-features #{:semantic-search}
                  (testing "Without the audit app, broad search drops it too"
                    (is (= [2] (found :command-palette)))))
                (testing "Diagnose names the filter that drops it"
                  (is (=? {:type :filtered, :details {:excluded-by :analytics-cards}}
                          (semantic.index/diagnose-row (semantic.env/get-pgvector-datasource!) semantic.tu/mock-index
                                                       {:context :data-picker} "card" 1))))))))))))

(deftest filter-read-permitted-document-scoped-cards-test
  (mt/with-premium-features #{:semantic-search}
    (testing "card scoped to document is filtered by that document, though filter loads only few columns"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {readable-coll :id}   {}
                       :model/Collection {unreadable-coll :id} {}
                       :model/Document   {readable-doc :id}    {:name          "Readable"
                                                                :creator_id    (mt/user->id :crowberto)
                                                                :collection_id readable-coll}
                       :model/Document   {hidden-doc :id}      {:name          "Hidden"
                                                                :creator_id    (mt/user->id :crowberto)
                                                                :collection_id unreadable-coll}
                       :model/Card       {plain :id}           {:collection_id readable-coll}
                       :model/Card       {other-plain :id}     {:collection_id readable-coll}
                       :model/Card       {in-readable-doc :id} {:collection_id readable-coll, :document_id readable-doc}
                       :model/Card       {in-hidden-doc :id}   {:collection_id readable-coll, :document_id hidden-doc}]
          (perms/grant-collection-read-permissions! (perms/all-users-group) readable-coll)
          (mt/with-test-user :rasta
            (let [ids          [plain in-readable-doc in-hidden-doc]
                  filter-cards (fn [ids]
                                 (mapv :id (#'semantic.index/filter-read-permitted
                                            (for [id ids] {:id id :model "card" :collection_id readable-coll}))))
                  query-count  (fn [ids]
                                 (t2/with-call-count [call-count]
                                   (filter-cards ids)
                                   (call-count)))
                  loaded       (atom [])
                  instances    (mt/original-fn #'semantic-search.db/instances)
                  recording    (fn [modelable pks]
                                 (let [rows (instances modelable pks)]
                                   (swap! loaded into rows)
                                   rows))
                  filtered-ids (mt/with-dynamic-fn-redefs [semantic-search.db/instances recording]
                                 (filter-cards ids))]
              (is (= [plain in-readable-doc]
                     filtered-ids
                     (into []
                           (comp (filter mi/can-read?) (map :id))
                           (t2/hydrate (t2/select :model/Card :id [:in ids] {:order-by [[:id :asc]]}) :can_read)))
                  "verdicts match mi/can-read? on full rows")
              (is (= (set queries/card-read-check-columns)
                     (set (mapcat keys @loaded)))
                  "filter loads only read-check columns")
              (is (= (query-count [plain])
                     (query-count [plain other-plain]))
                  "cards outside document add no query each"))))))))

(deftest to-boolean-test
  (testing "to-boolean function correctly converts various input types to booleans"
    (testing "boolean inputs are returned unchanged"
      (is (true? (#'semantic.index/to-boolean true)))
      (is (false? (#'semantic.index/to-boolean false))))
    (testing "MySQL-style integer booleans are converted correctly"
      (is (false? (#'semantic.index/to-boolean 0)))
      (is (true? (#'semantic.index/to-boolean 1))))))

(deftest decode-legacy-input-test
  (letfn [(pgo [s] (doto (PGobject.) (.setType "jsonb") (.setValue s)))]
    (testing "JSONB object value decodes to a map"
      (is (= {:legacy_input {:name "Top 10" :model "card"}}
             (#'semantic.index/decode-legacy-input
              {:legacy_input (pgo "{\"name\":\"Top 10\",\"model\":\"card\"}")}))))
    (testing "BOT-1543: JSONB string value (double-encoded) is decoded again"
      (is (= {:legacy_input {:name "Pro" :model "collection"}}
             (#'semantic.index/decode-legacy-input
              {:legacy_input (pgo "\"{\\\"name\\\":\\\"Pro\\\",\\\"model\\\":\\\"collection\\\"}\"")}))))))

(deftest doc->db-record-boolean-conversion-test
  (testing "doc->db-record properly converts boolean fields using to-boolean"
    (let [embedding-vec [0.1 0.2 0.3]
          base-doc {:model "card"
                    :id "123"
                    :searchable_text "test content"
                    :embeddable_text "test content"
                    :creator_id 1
                    :embedding embedding-vec}]
      (testing "MySQL-style integer booleans are converted to real booleans"
        (let [doc-with-mysql-booleans (assoc base-doc
                                             :archived 0
                                             :official_collection 1
                                             :pinned 0
                                             :verified 1)
              result (#'semantic.index/doc->db-record nil doc-with-mysql-booleans)]
          (is (false? (:archived result)))
          (is (true? (:official_collection result)))
          (is (false? (:pinned result)))
          (is (true? (:verified result)))))
      (testing "real boolean values are preserved"
        (let [doc-with-real-booleans (assoc base-doc
                                            :archived true
                                            :official_collection false
                                            :pinned true
                                            :verified false)
              result (#'semantic.index/doc->db-record nil doc-with-real-booleans)]
          (is (true? (:archived result)))
          (is (false? (:official_collection result)))
          (is (true? (:pinned result)))
          (is (false? (:verified result)))))
      (testing "nil boolean fields are handled correctly"
        (let [doc-with-nil-booleans base-doc
              result (#'semantic.index/doc->db-record nil doc-with-nil-booleans)]
          (is (nil? (:archived result)))
          (is (nil? (:official_collection result)))
          (is (nil? (:pinned result)))
          (is (nil? (:verified result))))))))

(deftest indexed-entity-collapse-id-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Card model-1 (assoc (mt/card-with-source-metadata-for-query
                                               (mt/mbql-query products {:fields [$id $title]
                                                                        :limit 1}))
                                              :type "model"
                                              :name "Fish Tank Setup"
                                              :database_id (mt/id)
                                              :collection_id coll-id)
                   :model/ModelIndex model-index-1 {:model_id (:id model-1)
                                                    :pk_ref (mt/$ids :products $id)
                                                    :value_ref (mt/$ids :products $title)
                                                    :schedule "0 0 0 * * *"
                                                    :state "initial"
                                                    :creator_id (mt/user->id :rasta)}]
      (let [docs [{:model "dataset"
                   :id (:id model-1)
                   :name (:name model-1)
                   :searchable_text (:name model-1)
                   :embeddable_text (:name model-1)
                   :created_at #t "2025-01-01T12:00:00Z"
                   :creator_id (mt/user->id :crowberto)
                   :archived false
                   :collection_id coll-id
                   :legacy_input {:id (:id model-1)
                                  :model "dataset"
                                  :dataset_query (:dataset_query model-1)}
                   :metadata {:title (:name model-1)}}
                  {:id (str (:id model-index-1) ":1234")
                   :name "Antarctic wildlife"
                   :model "indexed-entity"
                   :archived false
                   :collection_id coll-id
                   :searchable_text "Antarctic wildlife"
                   :embeddable_text "Antarctic wildlife"
                   :legacy_input {:id (str (:id model-index-1) ":1234")
                                  :name "Antarctic wildlife"
                                  :model "indexed-entity"}
                   :metadata {:title "Antarctic wildlife"}}]]
        (with-open [_ (semantic.tu/open-temp-index!)]
          (testing "indexed-entity can be inserted into index"
            (is (=
                 {"indexed-entity" 1, "dataset" 1}
                 (semantic.tu/upsert-index! docs))))
          (testing "indexed-entity has id collapsed"
            (is (= {:id 1234
                    :name "Antarctic wildlife"
                    :model "indexed-entity"}
                   (mt/as-admin
                     (-> (semantic.tu/query-index {:search-string "Antarctic wildlife"})
                         first
                         (select-keys [:id :name :model])))))))))))

(deftest search-filters-models-test
  (testing "the models predicate distinguishes an empty applicable-model set from an absent one"
    (let [conds (fn [ctx] (tree-seq coll? seq (#'semantic.index/search-filters ctx)))]
      (testing "a non-empty set filters to those models"
        (is (some #{[:in :model #{"card"}]} (conds {:models #{"card"}}))))
      (testing "an empty (but present) set matches nothing, rather than omitting the predicate (all models)"
        (is (some #{[:= [:inline 1] [:inline 0]]} (conds {:models  #{}
                                                          :filters {:curated true}}))))
      (testing "an absent :models adds no model predicate"
        (let [flat (conds {:archived? false})]
          (is (not-any? #(and (vector? %) (= [:in :model] (subvec % 0 (min 2 (count %))))) flat))
          (is (not-any? #{[:= [:inline 1] [:inline 0]]} flat)))))))

(deftest ^:parallel filter-conditions-verified-follows-official-signals-test
  (let [ctx {:filters {:verified true}, :models #{"card"}}
        verified-clause #(:verified (into {} (#'semantic.index/filter-conditions ctx)))]
    (testing "while synced content is official, the verified filter matches nothing, as verification doesn't count"
      (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly true)]
        (is (= [:= [:inline 0] [:inline 1]] (verified-clause)))))
    (testing "while it isn't, the verified filter keeps verified rows"
      (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly false)]
        (is (= [:= :verified true] (verified-clause)))))))

(deftest curated-follows-mark-official-test
  (mt/with-premium-features #{:semantic-search :remote-sync}
    (with-open [_ (semantic.tu/open-temp-index!)]
      (let [card  (first (semantic.tu/mock-documents))
            doc   (fn [id doc-name signals]
                    (merge (assoc card
                                  :id              id
                                  :name            doc-name
                                  :searchable_text doc-name
                                  :embeddable_text doc-name
                                  :legacy_input    (assoc (:legacy_input card)
                                                          :id id :name doc-name :curated (:curated signals)))
                           signals))
            label {1 "official" 2 "synced" 3 "verified" 4 "plain" 5 "unexplained"}]
        (is (= {"card" 5}
               (semantic.tu/upsert-index!
                [(doc 1 "markofficial official card" {:official_collection true :curated true})
                 (doc 2 "markofficial synced card" {:is_remote_synced true :curated true})
                 (doc 3 "markofficial verified card" {:verified true :curated true})
                 (doc 4 "markofficial plain card" {:curated false})
                 (doc 5 "markofficial unexplained card" {:curated true})])))
        (mt/with-dynamic-fn-redefs [semantic.index/filter-read-permitted identity]
          (let [search         #(semantic.tu/query-index (merge {:search-string          "markofficial"
                                                                 :vector-search {:strategy :brute-force}}
                                                                %))
                curated-filter #(into #{} (map (comp label :id)) (search {:filters {:curated true}}))
                curated-flags  #(into {} (map (juxt (comp label :id) :curated)) (search {}))]
            (mt/with-temporary-setting-values [git-sync-url "https://example.com/repo.git"]
              (testing "while synced content is official"
                (mt/with-temporary-setting-values [git-sync-mark-official true]
                  (testing "the curated filter keeps synced content, and a row that no signal makes curated"
                    (is (= #{"synced" "unexplained"} (curated-filter))))
                  (testing "results call synced content curated, and a row that no signal makes curated"
                    (is (= {"official" false "synced" true "verified" false "plain" false "unexplained" true}
                           (curated-flags))))))
              (testing "while it isn't"
                (mt/with-temporary-setting-values [git-sync-mark-official false]
                  (testing "the curated filter keeps Official collections, verified items, and a row that no signal
                           makes curated"
                    (is (= #{"official" "verified" "unexplained"} (curated-filter))))
                  (testing "results call Official collections, verified items, and a row that no signal makes curated
                           curated"
                    (is (= {"official" true "synced" false "verified" true "plain" false "unexplained" true}
                           (curated-flags)))))))))))))
