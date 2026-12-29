(ns metabase.lib-be.raw-query-test
  "Native-SQL detection is the boundary that keeps opaque payloads (MCP query handles and continuation tokens,
  Metabot's stored queries) from smuggling SQL past MBQL-only paths, so it is exercised exhaustively here."
  (:require
   [clojure.set :as set]
   [clojure.test :refer [are deftest is testing]]
   [metabase.lib-be.raw-query :as raw-query]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private caller-named-native-queries
  "Queries that hold the key `native` only inside a map whose keys the caller names."
  [;; legacy expression named native
   {:database 1 :type :query :query {:source-table 1 :expressions {"native" [:+ 1 2]}}}
   ;; legacy template tag named native
   {:database 1 :type :query :query {:source-table 1} :template-tags {"native" {:type :text}}}
   ;; MBQL 5 expression named native
   {:stages [{:lib/type :mbql.stage/mbql :source-table 1 :expressions {"native" [:+ 1 2]}}]}
   ;; decoded without keywordizing
   {"query" {"source-table" 1 "expressions" {"native" [:+ 1 2]}}}])

(deftest ^:parallel native-marker?-test
  (testing "every native-marker form is detected"
    (are [node] (true? (#'raw-query/native-marker? node))
      {:native "SELECT 1"}                    ; universal :native body
      {:native {:query "SELECT 1"}}
      {:type :native}                         ; legacy keyword
      {:type "native"}                        ; legacy json-decoded string
      {:lib/type :mbql.stage/native}          ; MBQL 5 keyword
      {:lib/type "mbql.stage/native"}))       ; MBQL 5 json-decoded string
  (testing "a payload decoded without keywordizing is detected too"
    (are [node] (true? (#'raw-query/native-marker? node))
      {"native" "SELECT 1"}
      {"type" "native"}
      {"lib/type" "mbql.stage/native"}))
  (testing "clean MBQL nodes are not markers"
    (are [node] (false? (#'raw-query/native-marker? node))
      {:type :query}
      {:type "query"}
      {"type" "query"}
      {:lib/type :mbql.stage/mbql}
      {:lib/type "mbql.stage/mbql"}
      {"lib/type" "mbql.stage/mbql"}
      {:source-table 1}
      {}))
  (testing "non-map and junk values never throw and are never markers"
    (are [node] (false? (#'raw-query/native-marker? node))
      nil 42 "native" :native [:native] #{:native} '(:native))))

(deftest ^:parallel raw-native-query?-test
  (testing "native SQL is detected at every depth of the tree"
    (are [query-map] (true? (raw-query/raw-native-query? query-map))
      {:type :native :native {:query "SELECT 1"}}                                    ; legacy top-level
      {:database 1 :type :query :query {:source-query {:native "SELECT 1"}}}          ; legacy nested source-query
      {:stages [{:lib/type :mbql.stage/native :native "SELECT 1"}]}                   ; MBQL 5 native stage
      {:stages [{:lib/type :mbql.stage/mbql
                 :joins [{:stages [{:lib/type :mbql.stage/native :native "x"}]}]}]}   ; native inside a join
      {:stages [{:lib/type :mbql.stage/mbql
                 :joins [{:stages [{:lib/type :mbql.stage/mbql
                                    :joins [{:stages [{:lib/type :mbql.stage/native}]}]}]}]}]}   ; nested join
      {"database" 1 "type" "native" "native" {"query" "SELECT 1"}}                     ; decoded without keywordizing
      {"stages" [{"lib/type" "mbql.stage/native" "native" "SELECT 1"}]}
      ;; snake_case source_query: legacy normalization canonicalizes it too, so it reaches the QP
      ;; as a native stage — missing this edge let an MBQL-only-scoped caller run raw SQL.
      {"type" "query" "database" 1 "query" {"source_query" {"native" "SELECT 1"}}}
      {:database 1 :type :query :query {:source_query {:native "SELECT 1"}}}))
  (testing "a payload MBQL 5 normalization cannot make sense of still fails closed"
    ;; The guard cannot delegate detection to `lib-be/normalize-query` + `lib/any-native-stage?`:
    ;; normalization swallows its own failure and hands back `{}`, so a normalize-then-inspect check
    ;; sees no stages and waves these through instead of rejecting them.
    (are [query-map] (true? (raw-query/raw-native-query? query-map))
      {:stages [{:lib/type :mbql.stage/native :native "SELECT 1"} 42]}
      {:stages {:garbage [{:native "SELECT 1"}]}}))
  (testing "a non-map element where a stage belongs never throws: it is deep-scanned, and a marker after it still trips"
    ;; `/v2/query` must answer a 400 from shape validation for `{:stages [1]}`, not a 500 from the guard.
    (is (false? (raw-query/raw-native-query? {:stages [1]})))
    (is (false? (raw-query/raw-native-query? {:stages [42 {:lib/type :mbql.stage/mbql :source-table 1}]})))
    (is (true? (raw-query/raw-native-query? {:stages [42 {:lib/type :mbql.stage/native :native "SELECT 1"}]}))))
  (testing "the deep-scan fallbacks fail closed: a marker buried inside a malformed edge value still trips"
    (are [query-map] (true? (raw-query/raw-native-query? query-map))
      {:stages [[{:native "SELECT 1"}]]}                                  ; non-map stage element wrapping a marker
      {:query [{:native "SELECT 1"}]}                                     ; :query edge holding a vector, not a map
      {:stages [{:source-query [[{:type "native"}]]}]}))                  ; nested non-map :source-query
  (testing "clean MBQL queries are not native"
    (are [query-map] (false? (raw-query/raw-native-query? query-map))
      {:stages [{:lib/type :mbql.stage/mbql :source-table 1}]}
      {:stages [{:lib/type :mbql.stage/mbql :source-table 1
                 :joins [{:stages [{:lib/type :mbql.stage/mbql :source-table 2}]}]}]}
      {:database 1 :type :query :query {:source-table 1}}
      {}
      {:stages []}))
  (testing "GHY-4136 C1: a query with an expression or template tag named `native` is not native"
    ;; `:expressions` is keyed by expression name and `:template-tags` by tag name, so the scan follows only the
    ;; query-nesting edges, never these caller-named maps.
    (doseq [query-map caller-named-native-queries]
      (is (false? (raw-query/raw-native-query? query-map)) (pr-str query-map)))))

(deftest ^:parallel raw-native-anywhere?-test
  (testing "native SQL along the nesting edges counts, JSON-encoded edges included"
    (are [query-map] (true? (raw-query/raw-native-anywhere? query-map))
      {:type :native, :native {:query "select 1"}}
      {:query (json/encode {:source_query {:native "select 1"}})}))
  (testing "so does a marker off the nesting edges, which `raw-native-query?` ignores, also inside an encoded edge"
    (are [query-map] (true? (raw-query/raw-native-anywhere? query-map))
      {:stages [{:lib/type :mbql.stage/mbql, :extra {:native "select 1"}}]}
      {:database 0, :type :query, :query (json/encode {:extra {:native "select 1"}})}
      ;; a map key on a malformed edge, which `raw-native-query?` also catches
      {:stages {{:native "select 1"} 0}}))
  (testing "and so does a caller-named map called `native`: it is wider than `raw-native-query?` on purpose"
    (doseq [query-map caller-named-native-queries]
      (is (true? (raw-query/raw-native-anywhere? query-map)) (pr-str query-map))))
  (testing "a query with no marker anywhere is not native"
    (is (false? (raw-query/raw-native-anywhere? {:stages [{:lib/type :mbql.stage/mbql, :source-table 1}]})))))

(deftest ^:parallel raw-native-query?-is-case-and-separator-insensitive-test
  (testing "the QP normalizer canonicalizes keys case-insensitively and treats `_` and `-` alike, so a payload
            spelled `:SOURCE_QUERY` still reaches the query processor as a native stage. Matching edge names and
            markers case-exactly let a caller walk straight past the guard by changing the spelling — and with
            `check-mcp-ui-native-query!` wired onto /api/dataset by this slice, this scan is the only gate
            standing between an unrestricted-stamped MCP UI credential and raw SQL."
    (testing "nested-query edges, however spelled"
      (are [q] (true? (raw-query/raw-native-query? q))
        {:query {:source-query {:native "select 1"}}}
        {:query {:source_query {:native "select 1"}}}
        {:query {:SOURCE_QUERY {:native "select 1"}}}
        {:query {:Source-Query {:native "select 1"}}}
        {"QUERY" {"Source_Query" {"native" "select 1"}}}))
    (testing "the markers themselves, however spelled"
      (are [q] (true? (raw-query/raw-native-query? q))
        {:query {:source_query {:NATIVE "select 1"}}}
        {:type "NATIVE"}
        {:TYPE :Native}
        {:lib/type "MBQL.STAGE/NATIVE"}
        {:stages [{:LIB/TYPE "mbql.stage/native"}]}))
    (testing "sequence edges, however spelled"
      (are [q] (true? (raw-query/raw-native-query? q))
        {:STAGES [{:native "select 1"}]}
        {:query {:JOINS [{:source-query {:native "select 1"}}]}}))
    (testing "and a legitimate MBQL query is still not native, whatever its columns are called"
      (are [q] (false? (raw-query/raw-native-query? q))
        {:query {:source-table 1}}
        {:stages [{:lib/type "mbql.stage/mbql" :source-table 1}]}
        ;; caller-named sub-maps are never scanned: an expression or tag called `native` is not a marker
        {:stages [{:lib/type "mbql.stage/mbql" :expressions {:NATIVE [:+ 1 1]}}]}
        {:query {:source-table 1 :template-tags {:Source_Query {:name "x"}}}}))))

(deftest ^:parallel raw-native-query?-sees-a-json-encoded-query-test
  (testing "`POST /api/dataset/:export-format` accepts `query` as a JSON STRING for `<form>`-submit
            back-compat, decoding it in Malli (`:decode/api`). `+refuse-unscoped-native-sql` runs ahead of that
            decoding, so the guard is handed the raw string — and a string edge fell through to `deep-scan`,
            which finds no marker inside text. The guard therefore could not see native SQL in that shape.

            Unreachable today only because that route is absent from the MCP UI credential's allowlist, which
            is exactly the coupling the middleware's docstring promises does NOT matter: \"a route later added
            to the allowlist is covered the day it is added\"."
    (testing "a JSON-encoded query is decoded and scanned, not skipped"
      (are [q] (true? (raw-query/raw-native-query? q))
        {:query (json/encode {:type "native" :native {:query "select 1"}})}
        {:query (json/encode {:query {:source_query {:native "select 1"}}})}
        {:query (json/encode {:lib/type "mbql/query"
                              :stages [{:lib/type "mbql.stage/native" :native "select 1"}]})}))
    (testing "an encoded MBQL query is still not native"
      (is (false? (raw-query/raw-native-query? {:query (json/encode {:type "query"
                                                                     :query {:source-table 1}})}))))
    (testing "sequence edges decode symmetrically, so a JSON-string `stages` cannot become the one shape the
              scan is blind to"
      (is (true? (raw-query/raw-native-query?
                  {:stages (json/encode [{:lib/type "mbql.stage/native" :native "select 1"}])})))
      (is (false? (raw-query/raw-native-query?
                   {:stages (json/encode [{:lib/type "mbql.stage/mbql" :source-table 1}])}))))
    (testing "JSON of the wrong shape for its edge is scanned whole, so a marker inside it still counts"
      (are [q] (true? (raw-query/raw-native-query? q))
        {:stages (json/encode {:native "select 1"})}
        {:query (json/encode [{:lib/type "mbql.stage/native" :native "select 1"}])})
      (are [q] (false? (raw-query/raw-native-query? q))
        {:stages (json/encode {:source-table 1})}
        {:query (json/encode [{:source-table 1}])}))
    (testing "a string that is not JSON at all is left to the existing fallback rather than throwing"
      (are [q] (false? (raw-query/raw-native-query? q))
        {:query "not json at all"}
        {:query ""}
        {:query "[1,2,3]"}))))

(deftest raw-native-query?-agrees-with-lib-test
  (testing "native queries built by lib are native to the raw scan too, in every serialized form"
    (let [mp       (mt/metadata-provider)
          native   (lib/native-query mp "SELECT 1")
          venues   (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          queries  {"a native stage"                   native
                    "a native stage under an MBQL one" (lib/append-stage native)
                    "a native stage only in a join"    (lib/join venues (lib/join-clause native [(lib/= 1 1)]))
                    "an MBQL query"                    venues}]
      (doseq [[description query] queries
              :let [lib-native? (lib/any-native-stage? query)]
              form [query
                    (json/decode (json/encode query))
                    (json/decode (json/encode query) true)
                    {:query (json/encode query)}]]
        (testing description
          (is (= lib-native? (raw-query/raw-native-query? form)) (pr-str form)))))))

(deftest ^:parallel raw-database-id-test
  (testing "the database id is read under any key spelling the scan reads"
    (are [query-map] (= 7 (raw-query/raw-database-id query-map))
      {:database 7}
      {"database" 7}
      {:DATABASE 7, :type :query}))
  (testing "a payload that is not a map has no database id"
    (are [x] (nil? (raw-query/raw-database-id x))
      nil
      "7"
      [[:database 7]])))

(deftest ^:parallel scan-entity-ids-covers-lib-test
  (let [mp       (mt/metadata-provider)
        venues   (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        card-mp  (lib.tu/metadata-provider-with-cards-for-queries mp [venues])
        category (lib.metadata/field mp (mt/id :categories :name))
        implicit (lib/breakout venues (lib/ref (assoc category :fk-field-id (mt/id :venues :category_id)
                                                      :lib/source :source/implicitly-joinable)))
        joined   (lib/join venues (lib/join-clause (lib.metadata/table mp (mt/id :categories))
                                                   [(lib/= (lib.metadata/field mp (mt/id :venues :category_id))
                                                           (lib.metadata/field mp (mt/id :categories :id)))]))]
    (testing "the scan finds every id that Lib's own collectors find"
      (doseq [query [venues implicit joined]
              :let [{:keys [table card field]} (raw-query/scan-entity-ids query)]]
        (is (set/subset? (set (lib/all-source-table-ids query)) table))
        (is (set/subset? (set (lib/all-source-card-ids query)) card))
        (is (set/subset? (lib/all-field-ids query) field))))
    (testing "a card counts as a source, a metric ref and a template tag"
      (doseq [[description query]
              {"source"       (lib/query card-mp (lib.metadata/card card-mp 1))
               "metric ref"   (assoc-in venues [:stages 0 :aggregation] [[:metric {:lib/uuid (str (random-uuid))} 1]])
               "template tag" (lib/native-query card-mp "SELECT * FROM {{#1}}")}]
        (testing description
          (is (= #{1}
                 (lib/all-source-card-ids query)
                 (:card (raw-query/scan-entity-ids query)))))))
    (testing "the foreign key of an implicit join counts, which lib/all-field-ids leaves out"
      (is (contains? (:field (raw-query/scan-entity-ids implicit)) (mt/id :venues :category_id))))
    (testing "a field that a parameter targets counts"
      (is (contains? (:field (raw-query/scan-entity-ids
                              (assoc venues :parameters [{:type :category, :target [:dimension [:field 123 nil]]}])))
                     123)))))
