(ns metabase-enterprise.workspaces.query-processor.corpus-test
  "Test runner for the workspace remapping SQL corpus.

   Reads test cases from `test_resources/remapping_corpus/*.sql`, applies remappings
   via `sql-tools/replace-names`, and verifies the output contains no production refs.

   Corpus file format (see postgres.sql for examples):
     -- ;;;;                              <- separator
     -- remap: from_schema.table to_schema.table
     -- tags: simple, join, cte           <- for filtering
     -- expect: ok | parse-error          <- expected outcome
     <SQL query>"
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.advanced-config.file.workspace :as advanced-config.file.workspace]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.test :as mt]
   [metabase.util.yaml :as yaml]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Parser ----------------------------------------------------

(defn- parse-remap-directive
  "Parse '-- remap: from_schema.table to_schema.table' into [[from-schema from-table] [to-schema to-table]]."
  [line]
  (let [[_ from to] (re-matches #"--\s*remap:\s+(\S+)\s+(\S+)" line)]
    (when (and from to)
      (let [[fs ft] (str/split from #"\." 2)
            [ts tt] (str/split to #"\." 2)]
        [[fs ft] [ts tt]]))))

(defn- parse-tags-directive
  "Parse '-- tags: foo, bar, baz' into a set of keyword tags."
  [line]
  (let [[_ tags-str] (re-matches #"--\s*tags:\s+(.*)" line)]
    (when tags-str
      (into #{} (map (comp keyword str/trim)) (str/split tags-str #",")))))

(defn- parse-expect-directive
  "Parse '-- expect: ok | parse-error' into a keyword."
  [line]
  (let [[_ expect] (re-matches #"--\s*expect:\s+(\S+)" line)]
    (when expect
      (keyword expect))))

(defn- parse-corpus-entry
  "Parse a single corpus entry (lines between separators) into a test case map."
  [lines]
  (let [remappings (atom {})
        tags       (atom #{})
        expect     (atom :ok)
        sql-lines  (atom [])]
    (doseq [line lines]
      (if-let [remap (parse-remap-directive line)]
        (swap! remappings conj remap)
        (if-let [t (parse-tags-directive line)]
          (reset! tags t)
          (if-let [e (parse-expect-directive line)]
            (reset! expect e)
            ;; Skip blank comment-only lines, collect SQL
            (when-not (re-matches #"--.*" line)
              (swap! sql-lines conj line))))))
    (let [sql (str/trim (str/join "\n" @sql-lines))]
      (when (seq sql)
        {:remappings @remappings
         :tags       @tags
         :expect     @expect
         :sql        sql}))))

(defn- parse-corpus-file
  "Parse a corpus .sql file into a seq of test case maps."
  [resource-path]
  (let [content (slurp (io/resource resource-path))
        ;; Split on "-- ;;;;" separator, drop leading empty chunk
        chunks  (rest (str/split content #"(?m)^--\s*;;;;+\s*$"))]
    (keep (fn [chunk]
            (let [lines (str/split-lines (str/trim chunk))]
              (parse-corpus-entry lines)))
          chunks)))

;;; ---------------------------------------------- Test runner -------------------------------------------------

(defn- build-replacements
  "Build the replacements map for sql-tools/replace-names from a remappings map."
  [remappings]
  {:tables (into {}
                 (map (fn [[[from-schema from-table] [to-schema to-table]]]
                        [{:schema from-schema :table from-table}
                         {:schema to-schema :table to-table}]))
                 remappings)})

(defn- from-ref-pattern
  "Build a regex that matches any 'from' schema.table reference in SQL output."
  [remappings]
  (let [patterns (map (fn [[[from-schema from-table] _]]
                        (str "(?i)"
                             (java.util.regex.Pattern/quote from-schema)
                             "\\s*\\.\\s*"
                             (java.util.regex.Pattern/quote from-table)))
                      remappings)]
    (when (seq patterns)
      (re-pattern (str/join "|" patterns)))))

(defn- run-corpus-entry
  "Run a single corpus test case. Returns nil on success, error string on failure."
  [driver {:keys [remappings tags expect sql]}]
  (try
    (let [replacements (build-replacements remappings)
          rewritten    (sql-tools/replace-names driver sql replacements {:allow-unused? true})]
      (if (= expect :parse-error)
        (format "Expected parse error but got success. Tags: %s\nSQL: %s\nRewritten: %s"
                tags sql rewritten)
        ;; Verify no "from" references remain in the rewritten SQL
        (let [pattern (from-ref-pattern remappings)]
          (when (and pattern (re-find pattern rewritten))
            (format "Rewritten SQL still contains production refs. Tags: %s\nOriginal: %s\nRewritten: %s"
                    tags sql rewritten)))))
    (catch Exception e
      (if (= expect :parse-error)
        nil ;; Expected
        (format "Unexpected parse error. Tags: %s\nSQL: %s\nError: %s"
                tags sql (ex-message e))))))

;;; ---------------------------------------------- Tests -------------------------------------------------------

(deftest postgres-corpus-test
  (let [entries (parse-corpus-file "remapping_corpus/postgres.sql")]
    (is (pos? (count entries))
        "Corpus file should contain at least one test case")
    (doseq [{:keys [tags sql] :as entry} entries]
      (testing (format "tags=%s sql=%.60s..." tags (str/replace sql #"\n" " "))
        (let [error (run-corpus-entry :postgres entry)]
          (is (nil? error) error))))))

;;; ----------------------------- Per-driver SQL emission snapshots ------------------------------
;;;
;;; Ground truth: real Metabase-emitted SQL captured from production-ish instances. Sources:
;;;   - ClickHouse: Metabase Cloud Storage / Pa Events   (screenshot 2026-04-28 #proj-table-remappings)
;;;   - BigQuery:   BigQuery Census (test) / Population By Zip 2010
;;;
;;; Each test:
;;;   1. takes a canonical SQL string emitted by Metabase
;;;   2. runs it through `sql-tools/replace-names` with a workspace remapping
;;;   3. parses the rewritten SQL with `sql-tools/referenced-tables-raw`
;;;   4. asserts the *parsed table references* match expected slot values per driver
;;;
;;; Asserting on parsed-AST table refs (not regex on the SQL string) means we sidestep
;;; quoting/case differences in driver-specific re-emission and verify the semantic
;;; rewrite directly.

(defn- rewrite-and-parse
  "Run a remapping through the rewriter, then parse the result. Returns the set of
   `{:schema?, :table}` references in the rewritten SQL."
  [driver canonical-sql remappings]
  (let [rewritten (sql-tools/replace-names driver canonical-sql {:tables remappings} {:allow-unused? true})]
    {:rewritten rewritten
     :tables    (set (sql-tools/referenced-tables-raw driver rewritten))}))

(deftest clickhouse-rewriter-emission-snapshot-test
  (testing "ClickHouse: db-name lives at AST :schema; rewrite swaps it"
    (let [{:keys [tables rewritten]}
          (rewrite-and-parse
           :clickhouse
           "SELECT `db_c6633c128ed24e74`.`pa_events`.`tag` FROM `db_c6633c128ed24e74`.`pa_events`"
           {(ws.table-remapping/prune-no-level {:schema "db_c6633c128ed24e74" :table "pa_events"})
            (ws.table-remapping/prune-no-level {:schema "ws_alice" :table "pa_events"})})]
      (is (contains? tables {:schema "ws_alice" :table "pa_events"})
          (str "expected workspace db-as-schema ref in parsed tables; got: " tables
               "\n  rewritten SQL: " rewritten))
      (is (not-any? #(= (:schema %) "db_c6633c128ed24e74") tables)
          (str "expected canonical db-name gone from parsed tables; got: " tables)))))

;;; `referenced-tables-raw` returns `{:schema, :table}` even when the SQL names a catalog
;;; (SQL Server, BigQuery), so for these drivers we check the catalog in the rewritten SQL.

(deftest bigquery-rewriter-emission-snapshot-test
  (testing "BigQuery: project.dataset.table input gets its dataset and table rewritten, and keeps its project"
    (let [{:keys [tables rewritten]}
          (rewrite-and-parse
           :bigquery-cloud-sdk
           "SELECT `bigquery-public-data.census_bureau_usa.population_by_zip_2010`.`geo_id` FROM `bigquery-public-data.census_bureau_usa.population_by_zip_2010`"
           {(ws.table-remapping/prune-no-level {:schema "census_bureau_usa" :table "population_by_zip_2010"})
            (ws.table-remapping/prune-no-level {:schema "ws_alice" :table "population_by_zip_2010"})})]
      (is (contains? tables {:schema "ws_alice" :table "population_by_zip_2010"})
          (str "expected workspace dataset+table in parsed refs; got: " tables
               "\n  rewritten SQL: " rewritten))
      (is (not-any? #(= (:schema %) "census_bureau_usa") tables)
          (str "expected canonical dataset gone from parsed refs; got: " tables))
      ;; Asserting on FROM clause specifically -- SELECT-clause column refs intentionally
      ;; keep canonical names because we only declared :tables replacements, not :columns.
      (let [from-text (re-find #"(?i)\bFROM\b.*$" rewritten)]
        (is (re-find #"bigquery-public-data" from-text)
            (str "expected the project as written in FROM; got: " from-text))))))

;;; ----------------- Wire-format -> rewriter end-to-end -----------------
;;;
;;; This block closes the loop: it loads each per-driver fixture YAML through the real
;;; loader (`apply-workspace-section!`), reads the workspace schema via the production
;;; reader (`db-workspace-namespace`), assembles a remapping the way `add-transform-target-mapping!` would, and runs
;;; the rewriter against canonical SQL. If any link in the chain breaks
;;; (loader/atom/reader/spec drift), this test catches it.
;;;
;;; Each fixture-row pairs the per-driver YAML with: a representative
;;; canonical SQL (Metabase-shaped emission for the input table), the
;;; from-side `::table-spec` of the source, and per-driver assertions on the rewritten SQL.

(defn- load-fixture-section [driver-kw]
  (-> (str "metabase_enterprise/workspaces/resources/workspace_config_" (name driver-kw) ".yml")
      io/resource slurp yaml/parse-string :config :workspace))

(defn- fixture-wsd
  "Pull the single workspace-database entry from a fixture: returns
   `[<db-name-string>, <wsd-config-map>]` where wsd-config has `:input_schemas`
   and `:output`."
  [section]
  (let [[db-name-kw wsd] (-> section :databases first)]
    [(name db-name-kw) wsd]))

(def ^:private fixture-rewriter-test-cases
  "Per-driver chain test cases. The fixture YAML carries `:input_schemas` and
   `:output`. Each test case adds the engine + details of the Database, whose
   catalog `:catalog` is, plus the SQL the QP would emit for a representative
   source table."
  [{:fixture-driver :postgres
    :driver         :postgres
    :engine         :postgres
    :details        {}
    :source-table   "orders"
    :canonical-sql  "SELECT \"public\".\"orders\".\"id\" FROM \"public\".\"orders\""}
   {:fixture-driver :clickhouse
    :driver         :clickhouse
    :engine         :clickhouse
    :details        {}
    :source-table   "events"
    :canonical-sql  "SELECT `prod_events`.`events`.`tag` FROM `prod_events`.`events`"}
   {:fixture-driver :sqlserver
    :driver         :sqlserver
    :engine         :sqlserver
    :details        {:db "AnalyticsDB"}
    :catalog        "AnalyticsDB"
    :source-table   "orders"
    :canonical-sql  "SELECT [AnalyticsDB].[dbo].[orders].[id] FROM [AnalyticsDB].[dbo].[orders]"}
   {:fixture-driver :bigquery
    :driver         :bigquery-cloud-sdk
    :engine         :bigquery-cloud-sdk
    :details        {:project-id "metabase-prod"}
    :catalog        "metabase-prod"
    :source-table   "orders"
    :canonical-sql  "SELECT `metabase-prod.core.orders`.`id` FROM `metabase-prod.core.orders`"}])

(deftest per-driver-fixture-rewriter-chain-test
  (testing "Each per-driver fixture YAML loads, sets up a TableRemapping, and the rewriter swaps slots correctly"
    (doseq [{:keys [fixture-driver driver engine details catalog source-table canonical-sql]}
            fixture-rewriter-test-cases
            :when (workspaces.tu/driver-loadable? driver)]
      (testing (str fixture-driver " fixture -> rewriter chain")
        (let [section          (load-fixture-section fixture-driver)
              [db-name wsd]    (fixture-wsd section)
              first-input      (first (:input_schemas wsd))
              expected-schema  (:schema (:output wsd))
              from-spec        {:schema first-input :table source-table}]
          (mt/with-empty-h2-app-db!
            (mt/with-temp [:model/Database {db-id :id} {:name db-name :engine engine :details details}]
              (mt/with-premium-features #{:workspaces}
                (try
                  ;; 1. Load through the production loader. Sets the workspace settings.
                  (advanced-config.file.workspace/apply-workspace-section! section)
                  ;; 2. Read the schema via the production reader.
                  (let [ws-schema  (:schema (ws/db-workspace-namespace db-id))
                        to-spec    (assoc from-spec :schema ws-schema)
                        {:keys [tables rewritten]} (rewrite-and-parse
                                                    driver canonical-sql
                                                    {(ws.table-remapping/prune-no-level from-spec)
                                                     (ws.table-remapping/prune-no-level to-spec)})]
                    (testing "db-workspace-namespace matches the fixture's :output"
                      (is (= expected-schema ws-schema)))
                    (testing "rewritten SQL parses to the workspace :schema slot"
                      (is (contains? tables {:schema expected-schema :table source-table})
                          (str "expected {:schema " expected-schema ", :table " source-table
                               "} in parsed tables; got: " tables
                               "\n  rewritten SQL: " rewritten)))
                    (testing "rewritten SQL no longer references the canonical schema"
                      (is (not-any? #(= (:schema %) first-input) tables)
                          (str "expected canonical schema " (pr-str first-input)
                               " gone from parsed refs; got: " tables)))
                    (when catalog
                      (let [from-text (str (re-find #"(?i)\bFROM\b.*$" rewritten))]
                        (testing "rewritten FROM clause keeps the catalog"
                          (is (re-find (re-pattern (java.util.regex.Pattern/quote catalog)) from-text)
                              (str "expected " (pr-str catalog) " in FROM; got: " from-text))))))
                  (finally
                    (ws/clear-instance-workspace!)))))))))))
