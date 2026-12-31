(ns metabase.metabot.tools.entity-details-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.metabot.tools.entity-details-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.agent-lib.representations.resolve :as repr.resolve]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.metabot.tools.field-stats :as field-stats]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.tools.test-util :as tools.tu]
   [metabase.metabot.tools.util :as metabot.tools.u]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest get-document-details-invalid-document-id-test
  (testing "returns error for invalid document-id"
    (is (= {:output "invalid document_id"} (entity-details/get-document-details {:document-id "invalid"})))
    (is (= {:output "invalid document_id"} (entity-details/get-document-details {:document-id nil})))
    (is (= {:output "invalid document_id"} (entity-details/get-document-details {:document-id 1.5})))))

(deftest get-document-details-valid-document-test
  (testing "returns document details for valid document-id"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Test Collection"}
                   :model/Document {doc-id :id} {:name "Test Document"
                                                 :document "{\"type\":\"doc\",\"content\":[{\"type\":\"paragraph\",\"content\":[{\"type\":\"text\",\"text\":\"Hello World\"}]}]}"
                                                 :collection_id coll-id
                                                 :creator_id (mt/user->id :crowberto)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [result (entity-details/get-document-details {:document-id doc-id})]
          (is (contains? result :structured-output))
          (let [doc-info (:structured-output result)]
            (is (= doc-id (:id doc-info)))
            (is (= "Test Document" (:name doc-info)))
            (is (= {:content [{:content [{:text "Hello World", :type "text"}], :type "paragraph"}], :type "doc"}
                   (:document doc-info)))))))))

(deftest get-document-details-nonexistent-document-test
  (testing "returns 'document not found' for non-existent document"
    (let [result (entity-details/get-document-details {:document-id 99999})]
      (is (= {:output "error fetching document: Not found."} result)))))

(deftest get-document-details-archived-document-test
  (testing "returns document details for archived document"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Test Collection"}
                   :model/Document {doc-id :id} {:name "Archived Document"
                                                 :document "{\"type\":\"doc\",\"content\":[]}"
                                                 :collection_id coll-id
                                                 :creator_id (mt/user->id :crowberto)
                                                 :archived true}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [result (entity-details/get-document-details {:document-id doc-id})]
          (is (contains? result :structured-output))
          (let [doc-info (:structured-output result)]
            (is (= doc-id (:id doc-info)))
            (is (= "Archived Document" (:name doc-info)))
            (is (= {:content [], :type "doc"} (:document doc-info)))))))))

(deftest get-document-details-minimal-document-test
  (testing "returns document details for document with minimal fields"
    (mt/with-temp [:model/Document {doc-id :id} {:name "Minimal Document"
                                                 :document "{\"type\":\"doc\"}"
                                                 :creator_id (mt/user->id :crowberto)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [result (entity-details/get-document-details {:document-id doc-id})]
          (is (contains? result :structured-output))
          (let [doc-info (:structured-output result)]
            (is (= doc-id (:id doc-info)))
            (is (= "Minimal Document" (:name doc-info)))
            (is (= {:type "doc"} (:document doc-info)))))))))

(deftest get-document-details-empty-document-content-test
  (testing "returns document details for document with empty content"
    (mt/with-temp [:model/Document {doc-id :id} {:name "Empty Document"
                                                 :document ""
                                                 :creator_id (mt/user->id :crowberto)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [result (entity-details/get-document-details {:document-id doc-id})]
          (is (contains? result :structured-output))
          (let [doc-info (:structured-output result)]
            (is (= doc-id (:id doc-info)))
            (is (= "Empty Document" (:name doc-info)))
            (is (= nil (:document doc-info)))))))))

(deftest get-document-no-user-access-test
  (testing "does not return details if the user can't access the document"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Document {doc-id :id} {:name "Empty Document"
                                                   :document ""
                                                   :creator_id (mt/user->id :crowberto)}]
        (mt/with-current-user (mt/user->id :rasta)
          (is (= {:output "error fetching document: You don't have permissions to do that."}
                 (entity-details/get-document-details {:document-id doc-id}))))))))

(deftest get-query-details-mbql-v4-test
  (testing "get-query-details works with MBQL v4 (legacy) queries"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [legacy-query {:database (mt/id)
                            :type :query
                            :query {:source-table (mt/id :venues)
                                    :limit 10}}
              result (entity-details/get-query-details {:query legacy-query})]
          (is (contains? result :structured-output))
          (let [output (:structured-output result)]
            (is (= :query (:type output)))
            (is (string? (:query-id output)))
            (is (map? (:query output)))
            (is (= (mt/id) (get-in output [:query :database])))
            (is (sequential? (:result-columns output)))
            (is (pos? (count (:result-columns output))))))))))

(deftest get-query-details-mbql-v5-test
  (testing "get-query-details works with MBQL v5 queries"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [mbql-v5-query (lib/query (mt/metadata-provider) (mt/mbql-query venues {:limit 10}))
              result (entity-details/get-query-details {:query mbql-v5-query})]
          (is (contains? result :structured-output))
          (let [output (:structured-output result)]
            (is (= :query (:type output)))
            (is (string? (:query-id output)))
            (is (map? (:query output)))
            (is (= (mt/id) (get-in output [:query :database])))
            (is (sequential? (:result-columns output)))
            (is (pos? (count (:result-columns output))))))))))

(deftest get-query-details-native-query-test
  (testing "get-query-details works with native queries"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [native-query (lib/native-query (mt/metadata-provider) "SELECT * FROM VENUES LIMIT 10")
              result (entity-details/get-query-details {:query native-query})]
          (is (contains? result :structured-output))
          (let [output (:structured-output result)]
            (is (= :query (:type output)))
            (is (string? (:query-id output)))
            (is (map? (:query output)))
            (is (= (mt/id) (get-in output [:query :database])))
            (is (sequential? (:result-columns output)))))))))

(deftest related-tables-exclude-implicitly-joinable-fields-test
  (testing "Related tables should only include fields from the table itself, not implicitly joinable fields"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [orders-id (mt/id :orders)
              products-id (mt/id :products)
              ;; Get expected field count for Products table (without implicitly joinable fields)
              products-query (lib/query (mt/metadata-provider) (mt/mbql-query products))
              expected-products-field-count (count (lib/visible-columns products-query -1 {:include-implicitly-joinable? false}))
              ;; Get Orders table details with related tables
              result (entity-details/get-table-details {:entity-type :table
                                                        :entity-id orders-id})
              output (:structured-output result)
              related-tables (:related_tables output)
              products-related (first (filter #(= products-id (:id %)) related-tables))]
          (testing "Orders table has Products as a related table"
            (is (some? products-related)))
          (testing "Related Products table has correct number of fields (excluding implicitly joinable fields)"
            (is (= expected-products-field-count
                   (count (:fields products-related)))
                (str "Products related table should have " expected-products-field-count
                     " fields (only its own fields, not implicitly joinable fields)"))))))))

(defn- measure-definition
  "Create an MBQL5 measure definition with a sum aggregation."
  [table-id field-id]
  (let [mp (mt/metadata-provider)
        table (lib.metadata/table mp table-id)
        query (lib/query mp table)
        field (lib.metadata/field mp field-id)]
    (lib/aggregate query (lib/sum field))))

(defn- segment-definition
  "Create an MBQL5 segment definition with a filter."
  [table-id field-id value]
  (let [mp (mt/metadata-provider)
        table (lib.metadata/table mp table-id)
        query (lib/query mp table)
        field (lib.metadata/field mp field-id)]
    (lib/filter query (lib/> field value))))

(deftest get-table-details-with-measures-test
  (testing "get-table-details returns measures when with_measures is true"
    (let [measure-def (measure-definition (mt/id :orders) (mt/id :orders :total))]
      (mt/with-temp [:model/Measure {measure-id :id} {:name       "Total Revenue"
                                                      :definition measure-def}]
        (mt/with-current-user (mt/user->id :crowberto)
          (testing "with_measures: false (default) does not include measures"
            (let [result (entity-details/get-table-details {:entity-type :table
                                                            :entity-id (mt/id :orders)})
                  output (:structured-output result)]
              (is (nil? (:measures output)))))
          (testing "with_measures: true includes measures for the table"
            (let [result (entity-details/get-table-details {:entity-type :table
                                                            :entity-id (mt/id :orders)
                                                            :with-measures? true})
                  output (:structured-output result)
                  measures (:measures output)]
              (is (sequential? measures))
              (is (= 1 (count measures)))
              (let [measure (first measures)
                    definition (:definition measure)]
                (is (= measure-id (:id measure)))
                (is (= "Total Revenue" (:name measure)))
                (is (string? (:definition-description measure)))
                (testing "portable_entity_id is surfaced (21-char NanoID for `[measure, {}, <pid>]` clauses)"
                  (is (string? (:portable-entity-id measure)))
                  (is (= 21 (count (:portable-entity-id measure)))))
                (testing "definition is a portable aggregation clause array"
                  (is (vector? definition))
                  (is (= 1 (count definition))
                      "measures have exactly one aggregation clause")
                  (let [[head opts arg] (first definition)]
                    (is (= "sum" head) "head is a string operator")
                    (is (map? opts) "options map at position 1")
                    (is (= "field" (first arg)) "argument is a field clause")
                    (is (vector? (nth arg 2))
                        "field's FK is a portable string array (not numeric id)")
                    (is (every? (some-fn string? nil?) (nth arg 2))
                        "every portable FK segment is a string (or null for schemaless)")))))))))))

(deftest get-table-details-with-segments-test
  (testing "get-table-details returns segments when with_segments is true"
    (let [segment-def (segment-definition (mt/id :orders) (mt/id :orders :total) 100)]
      (mt/with-temp [:model/Segment {segment-id :id} {:name       "High Value Orders"
                                                      :definition segment-def}]
        (mt/with-current-user (mt/user->id :crowberto)
          (testing "with_segments: false (default) does not include segments"
            (let [result (entity-details/get-table-details {:entity-type :table
                                                            :entity-id (mt/id :orders)})
                  output (:structured-output result)]
              (is (nil? (:segments output)))))
          (testing "with_segments: true includes segments for the table"
            (let [result (entity-details/get-table-details {:entity-type :table
                                                            :entity-id (mt/id :orders)
                                                            :with-segments? true})
                  output (:structured-output result)
                  segments (:segments output)]
              (is (sequential? segments))
              (is (= 1 (count segments)))
              (let [segment (first segments)
                    definition (:definition segment)]
                (is (= segment-id (:id segment)))
                (is (= "High Value Orders" (:name segment)))
                (is (string? (:definition-description segment)))
                (testing "portable_entity_id is surfaced (21-char NanoID for `[segment, {}, <pid>]` clauses)"
                  (is (string? (:portable-entity-id segment)))
                  (is (= 21 (count (:portable-entity-id segment)))))
                (testing "definition is a portable filter clause array"
                  (is (vector? definition))
                  (is (>= (count definition) 1)
                      "segments have one or more filter clauses")
                  (let [[head opts field-clause value] (first definition)]
                    (is (= ">" head) "head is a string operator")
                    (is (map? opts) "options map at position 1")
                    (is (= "field" (first field-clause)) "argument is a field clause")
                    (is (vector? (nth field-clause 2))
                        "field's FK is a portable string array")
                    (is (= 100 value) "literal comparison value is preserved")))))))))))

(deftest measure-segment-definition-round-trips-through-construct-test
  (testing (str "the exported measure/segment definition is in the exact portable form "
                "an agent can paste into construct_notebook_query's external-query — "
                "regression test for benchmark/5 Tables - Measures and Segments failures")
    (let [measure-def (measure-definition (mt/id :orders) (mt/id :orders :total))
          segment-def (segment-definition (mt/id :orders) (mt/id :orders :total) 100)
          table-fk    [(:name (lib.metadata/database (mt/metadata-provider)))
                       (:schema (lib.metadata/table (mt/metadata-provider) (mt/id :orders)))
                       "ORDERS"]]
      (mt/with-temp [:model/Measure _ {:name "Round-trip Measure"
                                       :definition measure-def}
                     :model/Segment _ {:name "Round-trip Segment"
                                       :definition segment-def}]
        (mt/with-current-user (mt/user->id :crowberto)
          (let [result   (entity-details/get-table-details
                          {:entity-type :table :entity-id (mt/id :orders)
                           :with-measures? true :with-segments? true})
                output   (:structured-output result)
                m-clause (-> output :measures first :definition)
                s-clause (-> output :segments first :definition)
                ;; Simulate the agent pasting these clauses into a fresh external-query.
                fresh-query {:lib/type "mbql/query"
                             :stages [{:lib/type "mbql.stage/mbql"
                                       :source-table table-fk
                                       :aggregation m-clause
                                       :filters s-clause}]}]
            (testing "external-query containing the pasted clauses resolves cleanly"
              ;; require the construct-tool pipeline lazily — it's the agent-facing entry point
              (let [repr      (requiring-resolve 'metabase.agent-lib.representations/external-query->portable)
                    repair    (requiring-resolve 'metabase.agent-lib.representations.repair/repair)
                    resolve-q (requiring-resolve 'metabase.agent-lib.representations.resolve/resolve-query)
                    mp        ((requiring-resolve 'metabase.lib-be.core/application-database-metadata-provider) (mt/id))
                    cs        @(requiring-resolve 'metabase.serialization.protocol.mp/unchecked-app-db-content-store)
                    portable  (repr fresh-query)
                    repaired  (repair mp portable cs)
                    resolved  (resolve-q mp repaired cs)]
                (is (= :mbql/query (:lib/type resolved)))
                (is (= 1 (count (get-in resolved [:stages 0 :aggregation]))))
                (is (= 1 (count (get-in resolved [:stages 0 :filters]))))))))))))

(deftest measure-segment-opaque-id-clause-round-trips-test
  (testing (str "the `portable_entity_id` surfaced on `<measure>` / `<segment>` can be used in "
                "`[measure, {}, pid]` / `[segment, {}, pid]` clauses end-to-end — regression "
                "test for benchmark/6 Tables-MS rubric (data_source must reference the ids)")
    (let [measure-def (measure-definition (mt/id :orders) (mt/id :orders :total))
          segment-def (segment-definition (mt/id :orders) (mt/id :orders :total) 100)
          table-fk    [(:name (lib.metadata/database (mt/metadata-provider)))
                       (:schema (lib.metadata/table (mt/metadata-provider) (mt/id :orders)))
                       "ORDERS"]]
      (mt/with-temp [:model/Measure {measure-id :id measure-pid :entity_id}
                     {:name "Opaque Measure"
                      :definition measure-def}
                     :model/Segment {segment-id :id segment-pid :entity_id}
                     {:name "Opaque Segment"
                      :definition segment-def}]
        (mt/with-current-user (mt/user->id :crowberto)
          (let [;; Mirrors what the agent does: paste `[measure, {}, "<pid>"]` and
                ;; `[segment, {}, "<pid>"]` into a fresh external-query and send it.
                fresh-query {:lib/type "mbql/query"
                             :stages [{:lib/type "mbql.stage/mbql"
                                       :source-table table-fk
                                       :aggregation [["measure" {} measure-pid]]
                                       :filters [["segment" {} segment-pid]]}]}
                repr      (requiring-resolve 'metabase.agent-lib.representations/external-query->portable)
                repair    (requiring-resolve 'metabase.agent-lib.representations.repair/repair)
                resolve-q (requiring-resolve 'metabase.agent-lib.representations.resolve/resolve-query)
                mp        ((requiring-resolve 'metabase.lib-be.core/application-database-metadata-provider) (mt/id))
                cs        @(requiring-resolve 'metabase.serialization.protocol.mp/unchecked-app-db-content-store)
                portable  (repr fresh-query)
                repaired  (repair mp portable cs)
                resolved  (resolve-q mp repaired cs)]
            (testing "measure clause resolves to numeric id (rubric's `data_source` check)"
              (let [agg (get-in resolved [:stages 0 :aggregation])]
                (is (= 1 (count agg)))
                (is (= :measure (first (first agg))))
                (is (= measure-id (nth (first agg) 2)))))
            (testing "segment clause resolves to numeric id"
              (let [filters (get-in resolved [:stages 0 :filters])]
                (is (= 1 (count filters)))
                (is (= :segment (first (first filters))))
                (is (= segment-id (nth (first filters) 2)))))))))))

(deftest get-table-details-measures-scoped-to-table-test
  (testing "get-table-details only returns measures for the requested table, not other tables"
    (let [orders-measure-def (measure-definition (mt/id :orders) (mt/id :orders :total))
          products-measure-def (measure-definition (mt/id :products) (mt/id :products :price))]
      (mt/with-temp [:model/Measure {orders-measure-id :id} {:name       "Orders Total"
                                                             :definition orders-measure-def}
                     :model/Measure {_products-measure-id :id} {:name       "Products Price"
                                                                :definition products-measure-def}]
        (mt/with-current-user (mt/user->id :crowberto)
          (let [result (entity-details/get-table-details {:entity-type :table
                                                          :entity-id (mt/id :orders)
                                                          :with-measures? true})
                output (:structured-output result)
                measures (:measures output)]
            (is (= 1 (count measures)))
            (is (= orders-measure-id (:id (first measures))))))))))

(deftest get-metric-details-with-segments-test
  (testing "get-metric-details returns segments when with_segments is true"
    ;; Note: lib/available-segments requires the query to have a direct source-table-id.
    ;; For metrics, this means the underlying card must be based on a table (not another card).
    (let [mp (mt/metadata-provider)
          metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total)))))
          segment-def (segment-definition (mt/id :orders) (mt/id :orders :total) 50)]
      (mt/with-temp [:model/Card {metric-id :id} {:dataset_query metric-query
                                                  :database_id   (mt/id)
                                                  :name          "Total Orders"
                                                  :type          :metric}
                     :model/Segment {segment-id :id} {:name       "Large Orders"
                                                      :definition segment-def}]
        (mt/with-current-user (mt/user->id :crowberto)
          (testing "with_segments: false (default) does not include segments"
            (let [result (entity-details/get-metric-details {:metric-id metric-id})
                  output (:structured-output result)]
              (is (nil? (:segments output)))))
          (testing "with_segments: true includes segments for the metric"
            (let [result (entity-details/get-metric-details {:metric-id metric-id
                                                             :with-segments? true})
                  output (:structured-output result)
                  segments (:segments output)]
              (is (sequential? segments))
              (is (= 1 (count segments)))
              (let [segment (first segments)]
                (is (= segment-id (:id segment)))
                (is (= "Large Orders" (:name segment)))))))))))

(deftest get-field-values-has-stable-shape-test
  (let [field-id   (mt/id :categories :name)
        raw-values ["African" "American"]]
    (testing "cache hits return raw values"
      (is (= raw-values
             (#'entity-details/get-field-values {field-id {:values raw-values}} field-id))))))

(deftest table-details-read-cached-field-values-in-one-query-test
  (testing "table details read the cached values of unrestricted columns in one query, not one per column"
    (mt/with-temp-copy-of-db
      (mt/with-current-user (mt/user->id :rasta)
        (let [field-ids   (t2/select-pks-set :model/Field :table_id (mt/id :venues))
              details     #(:structured-output
                            (entity-details/get-table-details {:entity-type :table, :entity-id (mt/id :venues)}))
              query-count (fn [field-ids-with-values]
                            (mt/with-dynamic-fn-redefs [field-values/field-should-have-field-values?
                                                        #(contains? field-ids-with-values (:id %))]
                              ;; creates the FieldValues and warms the memoized field and table lookups
                              (is (= field-ids-with-values
                                     (set (keep #(when (:field_values %) (:field_id %)) (:fields (details))))))
                              (t2/with-call-count [call-count]
                                (details)
                                (call-count))))]
          (is (= (query-count #{(first field-ids)})
                 (query-count field-ids))))))))

;;; ============================================================
;;; Base-table surfacing on get-metric-details (regression)
;;; ============================================================

(deftest get-metric-details-exposes-base-table-test
  (testing (str "get-metric-details must populate `:base_table_id`, `:base_table_name`, and\n"
                "`:base_table_portable_fk` so the LLM can write `source-table:` verbatim.\n"
                "Regression: earlier code read `(some-> (:dataset-query card) :query :source-table)`,\n"
                "which silently produced nil because the t2 row uses `:dataset_query` (snake_case)\n"
                "and the query is MBQL 5 with `:stages[0] :source-table`, not legacy `:query`.\n"
                "The fix reads `:table_id` directly from the card row.")
    (let [mp (mt/metadata-provider)
          metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total)))))]
      (mt/with-temp [:model/Card {metric-id :id} {:dataset_query metric-query
                                                  :database_id   (mt/id)
                                                  :name          "Base-table Sample Metric"
                                                  :type          :metric}]
        (mt/with-current-user (mt/user->id :crowberto)
          (let [output  (:structured-output (entity-details/get-metric-details
                                             {:metric-id metric-id
                                              :with-queryable-dimensions? false
                                              :with-field-values? false}))
                db-name (t2/select-one-fn :name :model/Database :id (mt/id))
                orders  (t2/select-one [:model/Table :schema :name] :id (mt/id :orders))]
            (is (= (mt/id :orders) (:base_table_id output)))
            (is (= (:name orders)  (:base_table_name output)))
            (is (= [db-name (:schema orders) (:name orders)]
                   (:base_table_portable_fk output))
                "portable FK should be `[database_name, schema, table_name]`")))))))

(deftest get-metric-details-hides-unreadable-base-table-test
  (testing "metric details do not reveal metadata for a base table the user cannot read"
    (let [mp (mt/metadata-provider)
          metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total)))))]
      (mt/with-temp [:model/Card {metric-id :id} {:dataset_query metric-query
                                                  :database_id   (mt/id)
                                                  :name          "Restricted base-table metric"
                                                  :type          :metric}]
        (mt/with-no-data-perms-for-all-users!
          (mt/with-current-user (mt/user->id :rasta)
            (mt/with-dynamic-fn-redefs
              [params.field-values/get-or-create-field-values-by-field-id!
               (fn [_]
                 (throw (ex-info "field values must not be fetched" {})))]
              (let [output (:structured-output
                            (entity-details/get-metric-details {:metric-id     metric-id
                                                                :with-segments? true}))]
                (is (= metric-id (:id output)) "collection access still makes the metric readable")
                (is (not-any? #(contains? output %)
                              [:base_table_id
                               :base_table_name
                               :base_table_portable_fk
                               :default_time_dimension_field_id
                               :queryable-dimensions
                               :segments]))))))))))

(deftest get-metric-details-card-based-metric-surfaces-source-card-test
  (testing "Metric details name the source card required by a single-stage card metric"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name          "Orders question"
                    :type          :question
                    :dataset_query (mt/mbql-query orders)}
                   :model/Card {metric-id :id}
                   {:name          "Card-based metric"
                    :type          :metric
                    :dataset_query (mt/mbql-query nil {:source-table (str "card__" question-id)
                                                       :aggregation  [[:count]]})}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [output (:structured-output (entity-details/get-metric-details
                                          {:metric-id          metric-id
                                           :with-field-values? false}))]
          (testing "the source card includes the entity ID needed for `source-card:`"
            (is (=? {:source_card_id                 question-id
                     :source_card_name               "Orders question"
                     :source_card_portable_entity_id question-eid}
                    output)))
          (testing "the dimensions come from the metric query, so they stay usable on that source"
            (is (= ["ID" "USER_ID" "PRODUCT_ID" "SUBTOTAL" "TAX" "TOTAL" "DISCOUNT" "CREATED_AT" "QUANTITY"]
                   (->> (:queryable-dimensions output)
                        (remove :table_reference)
                        (mapv :name)))
                "every column of the card's own table")
            (is (= #{"User" "Product"}
                   (into #{} (keep :table_reference) (:queryable-dimensions output)))
                "plus the FK-reachable tables"))
          (testing "and the base table is not offered as a source"
            (is (not-any? #(contains? output %)
                          [:base_table_id :base_table_name :base_table_portable_fk]))))))))

(defn- rendered-dimension-row
  "The metric dimensions table row for `dim`, as a map from column header to cell text.

    (rendered-dimension-row dim) ;=> {\"Field ID\" \"NAME_2\", \"Source table\" \"PUBLIC.VENUES\", ...}"
  [dim]
  (let [cells          #(mapv str/trim (rest (str/split % #"\|")))
        [header _ row] (str/split-lines (llm-shape/format-metric-dimensions-table [dim]))]
    (zipmap (cells header) (cells row))))

(deftest get-metric-details-joined-copy-row-test
  (testing "the renamed joined copy on a card metric gets its own row with a usable Reference"
    (mt/with-temp [:model/Card {card-id :id}
                   {:name "Venues with peer" :type :question :dataset_query (tools.tu/venues-self-join-query)}
                   :model/Card {metric-id :id}
                   {:name          "Venue count"
                    :type          :metric
                    :dataset_query (mt/mbql-query nil {:source-table (str "card__" card-id)
                                                       :aggregation  [[:count]]})}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [dims (:queryable-dimensions (:structured-output (entity-details/get-metric-details
                                                               {:metric-id          metric-id
                                                                :with-field-values? false})))
              row  (rendered-dimension-row (m/find-first #(= "Peer → Name" (:display_name %)) dims))]
          (is (=? {"Field ID"     "NAME_2"
                   "Source table" "PUBLIC.VENUES"
                   "Reference (copy as is if it starts with [\"field\"; else put it in a field clause)" "\"NAME_2\""}
                  row)))))))

(deftest get-metric-details-hides-unreadable-source-card-test
  (testing "metric details do not reveal a source card the user cannot read"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Private"}
                   :model/Card {question-id :id}
                   {:name          "Orders question"
                    :type          :question
                    :collection_id coll-id
                    :dataset_query (mt/mbql-query orders)}
                   :model/Card {metric-id :id}
                   {:name          "Card-based metric"
                    :type          :metric
                    :dataset_query (mt/mbql-query nil {:source-table (str "card__" question-id)
                                                       :aggregation  [[:count]]})}]
      (perms/revoke-collection-permissions! (perms-group/all-users) coll-id)
      (mt/with-current-user (mt/user->id :rasta)
        ;; Request dimensions too, since access to the base table does not make the source card readable.
        (let [output (:structured-output (entity-details/get-metric-details
                                          {:metric-id          metric-id
                                           :with-field-values? false}))]
          (is (= metric-id (:id output)) "collection access still makes the metric readable")
          (is (not-any? #(contains? output %)
                        [:source_card_id :source_card_name :source_card_portable_entity_id]))
          (testing "the base table is not offered as a substitute for the unreadable card"
            (is (not-any? #(contains? output %)
                          [:base_table_id :base_table_name :base_table_portable_fk])))
          (testing "the metric is marked unavailable"
            (is (true? (:source_unavailable output))))
          (testing "an unavailable metric has no dimensions"
            (is (not-any? #(contains? output %)
                          [:queryable-dimensions :default_time_dimension_field_id :segments]))))))))

(defn- card-column
  "The column named `column-name` that a query on `query` can break out by."
  [query column-name]
  (m/find-first #(= column-name (:name %)) (lib/breakoutable-columns query)))

(defn- two-stage-metric-query
  "A metric query over the card `card-id`: stage 0 counts rows by the columns named `breakouts`, stage 1 averages it.

  With no `breakouts`, stage 1 counts the rows of stage 0."
  [card-id & breakouts]
  (let [mp     (mt/metadata-provider)
        stage0 (lib/query mp (lib.metadata/card mp card-id))]
    (if (empty? breakouts)
      (-> stage0 lib/append-stage (lib/aggregate (lib/count)))
      (let [query (-> (reduce (fn [query [column-name unit]]
                                (lib/breakout query (cond-> (card-column query column-name)
                                                      unit (lib/with-temporal-bucket unit))))
                              stage0
                              breakouts)
                      (lib/aggregate (lib/count))
                      lib/append-stage)]
        (lib/aggregate query (lib/avg (m/find-first #(= "count" (:name %)) (lib/visible-columns query))))))))

(defn- dimension-keys
  "The display name and portable FK of each dimension, as a frequency map."
  [dims]
  (frequencies (map (juxt :display_name :portable_fk) dims)))

(defn- orders-dimensions
  "[[dimension-keys]] of the filterable columns of a query on ORDERS."
  []
  (let [mp    (mt/metadata-provider)
        query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
    (dimension-keys (map #(metabot.tools.u/->result-column query %) (lib/filterable-columns query)))))

(defn- metric-output
  "The structured output of `get-metric-details` for `metric-id` with `options`."
  [metric-id & {:as options}]
  (:structured-output (entity-details/get-metric-details (merge {:metric-id metric-id :with-field-values? false}
                                                                options))))

(deftest get-metric-details-multi-stage-card-based-metric-surfaces-base-table-test
  (testing "Metric details offer the base table for a multi-stage card metric"
    (mt/with-temp [:model/Card {question-id :id}
                   {:name          "Orders question"
                    :type          :question
                    :dataset_query (mt/mbql-query orders)}
                   :model/Card {metric-id :id}
                   {:name          "Multi-stage card metric"
                    :type          :metric
                    :dataset_query (mt/mbql-query nil {:source-query {:source-table (str "card__" question-id)}
                                                       :aggregation  [[:count]]})}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [output (:structured-output (entity-details/get-metric-details
                                          {:metric-id          metric-id
                                           :with-field-values? false}))]
          (testing "the base table is offered as the source"
            (is (=? {:base_table_id (mt/id :orders)
                     :base_table_name "ORDERS"}
                    output))
            (is (vector? (:base_table_portable_fk output))))
          (testing "the card named by the definition is not offered as a source"
            (is (not-any? #(contains? output %)
                          [:source_card_id :source_card_name :source_card_portable_entity_id])))
          (testing "the metric is available on its base table"
            (is (not (contains? output :source_unavailable))))
          (testing "and it describes the dimensions of that source, so the LLM can filter and group on it"
            (is (= (orders-dimensions) (dimension-keys (:queryable-dimensions output))))))))))

(deftest multi-stage-metric-over-model-dimensions-test
  (testing "A multi-stage metric over a model lists the dimensions of the model's base table, not the model's columns"
    (mt/with-temp [:model/Card {model-id :id}  {:name "Orders model" :type :model
                                                :dataset_query (tools.tu/orders-model-query)}
                   :model/Card {metric-id :id} {:name "Order count" :type :metric
                                                :dataset_query (two-stage-metric-query model-id)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [dims (:queryable-dimensions (metric-output metric-id))]
          (is (not-any? #(= "Doubled Total" (:display_name %)) dims))
          (is (= (orders-dimensions) (dimension-keys dims))))))))

(deftest multi-stage-metric-over-model-segments-test
  (testing "A multi-stage metric over a model offers the segments of the model's base table"
    (mt/with-temp [:model/Card {model-id :id}    {:name "Orders model" :type :model
                                                  :dataset_query (tools.tu/orders-model-query)}
                   :model/Card {metric-id :id}   {:name "Order count" :type :metric
                                                  :dataset_query (two-stage-metric-query model-id)}
                   :model/Segment {segment-id :id} {:name       "Large Orders"
                                                    :definition (segment-definition (mt/id :orders)
                                                                                    (mt/id :orders :total)
                                                                                    50)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (is (= [segment-id] (map :id (:segments (metric-output metric-id :with-segments? true)))))))))

(deftest multi-stage-metric-over-model-keeps-created-at-default-time-dimension-test
  (testing "A stage 0 breakout on a base table column stays the default time dimension"
    (mt/with-temp [:model/Card {model-id :id}  {:name "Orders model" :type :model
                                                :dataset_query (tools.tu/orders-model-query)}
                   :model/Card {metric-id :id} {:name "Average daily orders" :type :metric
                                                :dataset_query (two-stage-metric-query model-id ["CREATED_AT" :day])}]
      (mt/with-current-user (mt/user->id :crowberto)
        (is (= (mt/id :orders :created_at)
               (:default_time_dimension_field_id (metric-output metric-id))))))))

(defn- people-created-at-metric-query
  "A metric query over the card `card-id`: stage 0 counts rows by month of the `PEOPLE.CREATED_AT` column that
  `pick?` selects, stage 1 averages it."
  [card-id pick?]
  (let [mp     (mt/metadata-provider)
        stage0 (lib/query mp (lib.metadata/card mp card-id))
        column (m/find-first #(and (= (mt/id :people :created_at) (:id %)) (pick? %))
                             (lib/breakoutable-columns stage0))
        query  (-> stage0
                   (lib/breakout (lib/with-temporal-bucket column :month))
                   (lib/aggregate (lib/count))
                   lib/append-stage)]
    (lib/aggregate query (lib/avg (m/find-first #(= "count" (:name %)) (lib/visible-columns query))))))

(deftest multi-stage-metric-over-model-keeps-implicit-fk-default-time-dimension-test
  (testing "A stage 0 breakout on PEOPLE.CREATED_AT through USER_ID stays the default time dimension"
    (mt/with-temp [:model/Card {model-id :id}  {:name "Orders model" :type :model
                                                :dataset_query (tools.tu/orders-model-query)}
                   :model/Card {metric-id :id} {:name          "Average orders by signup month" :type :metric
                                                :dataset_query (people-created-at-metric-query
                                                                model-id
                                                                #(= (mt/id :orders :user_id) (:fk-field-id %)))}]
      (mt/with-current-user (mt/user->id :crowberto)
        (is (= (mt/id :people :created_at)
               (:default_time_dimension_field_id (metric-output metric-id))))))))

(deftest multi-stage-metric-over-model-keeps-joined-model-column-default-time-dimension-test
  (testing "A stage 0 breakout on a model column from PEOPLE through USER_ID stays the default time dimension"
    (let [model-query (let [query (tools.tu/orders-model-query)]
                        (lib/add-field query -1 (m/find-first #(and (= (mt/id :people :created_at) (:id %))
                                                                    (= (mt/id :orders :user_id) (:fk-field-id %)))
                                                              (lib/visible-columns query))))]
      (mt/with-temp [:model/Card {model-id :id}  {:name "Orders model with signup date" :type :model
                                                  :dataset_query model-query}
                     :model/Card {metric-id :id} {:name          "Average orders by signup month" :type :metric
                                                  :dataset_query (people-created-at-metric-query
                                                                  model-id
                                                                  #(= :source/card (:lib/source %)))}]
        (mt/with-current-user (mt/user->id :crowberto)
          (is (= (mt/id :people :created_at)
                 (:default_time_dimension_field_id (metric-output metric-id)))))))))

(deftest multi-stage-metric-over-model-drops-model-only-default-time-dimension-test
  (testing "A stage 0 breakout on a model-only column is not a default time dimension on the base table"
    (mt/with-temp [:model/Card {model-id :id}  {:name "Orders model" :type :model
                                                :dataset_query (tools.tu/orders-model-query)}
                   :model/Card {metric-id :id} {:name "Average daily shipments" :type :metric
                                                :dataset_query (two-stage-metric-query model-id
                                                                                       ["Ship Date" :day]
                                                                                       ["Doubled Total"])}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [output (metric-output metric-id)]
          (is (= metric-id (:id output)))
          (is (nil? (:default_time_dimension_field_id output))))))))

(deftest multi-stage-metric-over-self-joined-model-drops-joined-copy-default-time-dimension-test
  (testing "A stage 0 breakout on the joined copy of a base table column is not a default time dimension"
    ;; The joined copy has the field ID of ORDERS.CREATED_AT and no FK, so its ID alone matches the base column.
    (let [mp          (mt/metadata-provider)
          orders      (lib.metadata/table mp (mt/id :orders))
          id          (lib.metadata/field mp (mt/id :orders :id))
          model-query (lib/join (lib/query mp orders)
                                (-> (lib/join-clause orders [(lib/= id (lib/with-join-alias id "Peer"))])
                                    (lib/with-join-alias "Peer")
                                    (lib/with-join-fields :all)))]
      (mt/with-temp [:model/Card {model-id :id} {:name "Orders with peer orders" :type :model
                                                 :dataset_query model-query}]
        (let [stage0 (lib/query mp (lib.metadata/card mp model-id))
              column (m/find-first #(and (= (mt/id :orders :created_at) (:id %))
                                         (= "Peer" (:lib/original-join-alias %)))
                                   (lib/breakoutable-columns stage0))
              query  (-> stage0
                         (lib/breakout (lib/with-temporal-bucket column :day))
                         (lib/aggregate (lib/count))
                         lib/append-stage)
              query  (lib/aggregate query (lib/avg (m/find-first #(= "count" (:name %)) (lib/visible-columns query))))]
          (mt/with-temp [:model/Card {metric-id :id} {:name "Average daily peer orders" :type :metric
                                                      :dataset_query query}]
            (mt/with-current-user (mt/user->id :crowberto)
              (let [output (metric-output metric-id)]
                (is (= metric-id (:id output)))
                (is (nil? (:default_time_dimension_field_id output)))))))))))

(deftest get-metric-details-marks-unreadable-base-table-unavailable-test
  (testing "A table metric with no queryable source is marked unavailable"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Card {metric-id :id}
                     {:name          "Table-based metric"
                      :type          :metric
                      :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
        (mt/with-current-user (mt/user->id :rasta)
          (let [output (:structured-output (entity-details/get-metric-details
                                            {:metric-id          metric-id
                                             :with-field-values? false}))]
            (is (= metric-id (:id output)) "collection access still makes the metric readable")
            (is (not-any? #(contains? output %)
                          [:base_table_id :base_table_name :base_table_portable_fk]))
            (testing "the source is explicitly marked unavailable"
              (is (true? (:source_unavailable output))))))))))

(deftest tool-arguments-cannot-carry-a-card-read-verdict-test
  (testing "Tool arguments cannot supply trusted source-card read permissions"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Private"}
                   :model/Card {question-id :id}
                   {:name          "Orders question"
                    :type          :question
                    :collection_id coll-id
                    :dataset_query (mt/mbql-query orders)}
                   :model/Card {metric-id :id}
                   {:name          "Card-based metric"
                    :type          :metric
                    :dataset_query (mt/mbql-query nil {:source-table (str "card__" question-id)
                                                       :aggregation  [[:count]]})}]
      (perms/revoke-collection-permissions! (perms-group/all-users) coll-id)
      (mt/with-current-user (mt/user->id :rasta)
        (let [output (:structured-output (entity-details/get-metric-details
                                          {:metric-id               metric-id
                                           :with-field-values?      false
                                           ;; a read verdict, supplied the way a tool call would
                                           :known-readable-card-ids #{question-id}
                                           :card-read-verdicts      {question-id true}}))]
          (is (not-any? #(contains? output %)
                        [:source_card_id :source_card_name :source_card_portable_entity_id])
              "the unreadable source card is still withheld")
          (is (true? (:source_unavailable output))))))))

(deftest get-metric-details-survives-a-deleted-source-card-test
  (testing "A metric whose source card was deleted is marked unavailable"
    (mt/with-temp [:model/Card {question-id :id}
                   {:name          "Doomed question"
                    :type          :question
                    :dataset_query (mt/mbql-query orders)}
                   :model/Card {metric-id :id}
                   {:name          "Metric on a deleted question"
                    :type          :metric
                    :dataset_query (mt/mbql-query nil {:source-table (str "card__" question-id)
                                                       :aggregation  [[:count]]})}]
      (t2/delete! :model/Card :id question-id)
      (mt/with-current-user (mt/user->id :crowberto)
        (let [output (:structured-output (entity-details/get-metric-details
                                          {:metric-id          metric-id
                                           :with-field-values? false}))]
          (is (= metric-id (:id output)) "the metric itself still renders")
          (is (true? (:source_unavailable output))
              "the missing source is marked unavailable")
          (is (not-any? #(contains? output %)
                        [:source_card_id :source_card_name :source_card_portable_entity_id
                         :base_table_id :base_table_name :base_table_portable_fk])))))))

(deftest get-metric-details-marks-unreadable-definition-unavailable-test
  (testing "A metric with a blank definition is marked unavailable"
    (mt/with-temp [:model/Card {metric-id :id}
                   {:name          "Blank metric"
                    :type          :metric
                    :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
      ;; Straight to the table: the model's `:in` transform would not store a blank query.
      (t2/update! (t2/table-name :model/Card) :id metric-id {:dataset_query "{}"})
      (is (= (mt/id :orders) (t2/select-one-fn :table_id :model/Card :id metric-id))
          "the base table is still recorded, so it is there to be wrongly offered")
      (mt/with-current-user (mt/user->id :crowberto)
        (let [output (:structured-output (entity-details/get-metric-details
                                          {:metric-id          metric-id
                                           :with-field-values? false}))]
          (is (=? {:id metric-id, :source_unavailable true} output))
          (is (not-any? #(contains? output %)
                        [:source_card_id :source_card_name :source_card_portable_entity_id
                         :base_table_id :base_table_name :base_table_portable_fk])))))))

(deftest cards-details-metric-branch-reports-each-source-kind-test
  (testing "Bulk card details report the source required by each metric"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name          "Orders question"
                    :type          :question
                    :dataset_query (mt/mbql-query orders)}
                   :model/Card {table-metric-id :id}
                   {:name          "Table metric"
                    :type          :metric
                    :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}
                   :model/Card {card-metric-id :id}
                   {:name          "Card metric"
                    :type          :metric
                    :dataset_query (mt/mbql-query nil {:source-table (str "card__" question-id)
                                                       :aggregation  [[:count]]})}
                   :model/Card {multi-metric-id :id}
                   {:name          "Multi-stage card metric"
                    :type          :metric
                    :dataset_query (mt/mbql-query nil {:source-query {:source-table (str "card__" question-id)}
                                                       :aggregation  [[:count]]})}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [cards   (t2/select :model/Card :id [:in [table-metric-id card-metric-id multi-metric-id]])
              by-id   (into {} (map (juxt :id identity))
                            (entity-details/cards-details :metric (mt/id) cards {:with-field-values? false}))]
          (testing "table-based: its own base table"
            (is (=? {:base_table_id (mt/id :orders)} (get by-id table-metric-id)))
            (is (not (contains? (get by-id table-metric-id) :source_card_id))))
          (testing "single-stage card-based: the card it sits on"
            (is (=? {:source_card_id                 question-id
                     :source_card_portable_entity_id question-eid}
                    (get by-id card-metric-id)))
            (is (not (contains? (get by-id card-metric-id) :base_table_id))))
          (testing "multi-stage card-based: the base table, not the card it names"
            (is (=? {:base_table_id (mt/id :orders)} (get by-id multi-metric-id)))
            (is (not (contains? (get by-id multi-metric-id) :source_card_id)))))))))

(deftest metric-details-carries-default-time-dimension-name-without-dimensions-test
  (testing "The default temporal breakout includes its ID and name without requesting dimensions"
    (mt/with-temp [:model/Card {metric-id :id}
                   {:name          "Orders over time"
                    :type          :metric
                    :dataset_query (mt/mbql-query orders {:aggregation [[:count]]
                                                          :breakout    [!month.created_at]})}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [output (:structured-output (entity-details/get-metric-details
                                          {:metric-id                  metric-id
                                           :with-field-values?         false
                                           :with-queryable-dimensions? false}))]
          (is (=? {:default_time_dimension_field_id   (mt/id :orders :created_at)
                   :default_time_dimension_field_name "CREATED_AT"}
                  output)
              "the name is available without requesting dimensions")
          (is (not (contains? output :queryable-dimensions))))))))

(deftest card-details-lists-card-based-metrics-test
  (testing "Card details accept lib metadata cards when listing available metrics"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name "Orders question" :type :question :dataset_query (mt/mbql-query orders)}
                   :model/Card {metric-id :id}
                   {:name "Card-based metric" :type :metric
                    :dataset_query (mt/mbql-query nil {:source-table (str "card__" question-id)
                                                       :aggregation  [[:count]]})}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [details (first (entity-details/cards-details
                              :question (mt/id)
                              [(t2/select-one :model/Card :id question-id)]
                              {:with-metrics?              true
                               :with-queryable-dimensions? false
                               :with-field-values?         false
                               :field-values-fn            identity}))
              metric  (first (:metrics details))]
          (is (= [metric-id] (mapv :id (:metrics details)))
              "the card metric is listed")
          (testing "and it points back at the card being described, not its underlying table"
            (is (= question-id (:source_card_id metric)))
            (is (= question-eid (:source_card_portable_entity_id metric)))
            (is (not-any? #(contains? metric %)
                          [:base_table_id :base_table_name :base_table_portable_fk]))))))))

(deftest metric-details-on-native-source-question-test
  (testing "A metric on a native question reports the source card and its columns"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name "Native question" :type :question
                    :dataset_query (mt/native-query {:query "SELECT 1 AS n, 'x' AS s"})
                    ;; `with-temp` does not run the native query, so its output columns must be supplied explicitly.
                    :result_metadata [{:name "N" :display_name "N" :base_type :type/Integer}
                                      {:name "S" :display_name "S" :base_type :type/Text}]}
                   :model/Card {metric-id :id}
                   {:name "Metric on native question" :type :metric
                    :dataset_query (mt/mbql-query nil {:source-table (str "card__" question-id)
                                                       :aggregation  [[:count]]})}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "the metric has no base table at all"
          (is (nil? (t2/select-one-fn :table_id :model/Card :id metric-id))))
        (testing "the single-arg (t2 row) path reports the source card"
          (is (=? {:source_card_id                 question-id
                   :source_card_portable_entity_id question-eid}
                  (:structured-output (entity-details/get-metric-details
                                       {:metric-id                  metric-id
                                        :with-queryable-dimensions? false
                                        :with-field-values?         false})))))
        (testing "a metric on a native question describes the columns returned by its source card"
          (let [dims (:queryable-dimensions
                      (:structured-output (entity-details/get-metric-details
                                           {:metric-id          metric-id
                                            :with-field-values? false})))]
            (is (=? [{:name "N" :field_id "N"}
                     {:name "S" :field_id "S"}]
                    dims))
            (testing (str "with no portable FK -- a native card's output column has no database field behind it, "
                          "so the machine name in `:field_id` is the only reference")
              (is (not-any? :portable_fk dims)))))
        (testing "and so does the lib-metadata-map path through card-details"
          (let [details (first (entity-details/cards-details
                                :question (mt/id)
                                [(t2/select-one :model/Card :id question-id)]
                                {:with-metrics?              true
                                 :with-queryable-dimensions? false
                                 :with-field-values?         false
                                 :field-values-fn            identity}))]
            (is (=? [{:id metric-id, :source_card_id question-id}]
                    (:metrics details)))))))))

(deftest get-metric-details-hides-unreadable-fk-target-test
  (testing "metric dimensions do not reveal metadata for an unreadable FK target table"
    (mt/with-temp [:model/Database db         {}
                   :model/Table    target     {:db_id              (:id db)
                                               :name               "secret_table"
                                               :schema             "private"}
                   :model/Field    target-id  {:table_id           (:id target)
                                               :name               "secret_id"
                                               :database_type      "INTEGER"
                                               :base_type          :type/Integer}
                   :model/Table    source     {:db_id              (:id db)
                                               :name               "orders"
                                               :schema             "public"}
                   :model/Field    _source-id {:table_id           (:id source)
                                               :name               "id"
                                               :database_type      "INTEGER"
                                               :base_type          :type/Integer}
                   :model/Field    _source-fk {:table_id           (:id source)
                                               :name               "user_id"
                                               :database_type      "INTEGER"
                                               :base_type          :type/Integer
                                               :semantic_type      :type/FK
                                               :fk_target_field_id (:id target-id)}]
      (let [mp           (lib-be/application-database-metadata-provider (:id db))
            metric-query (-> (lib/query mp (lib.metadata/table mp (:id source)))
                             (lib/aggregate (lib/count)))]
        (mt/with-temp [:model/Card {metric-id :id} {:dataset_query metric-query
                                                    :database_id   (:id db)
                                                    :table_id      (:id source)
                                                    :name          "Readable source metric"
                                                    :type          :metric}]
          (mt/with-no-data-perms-for-all-users!
            (perms/set-database-permission! (perms-group/all-users) db :perms/view-data :unrestricted)
            (perms/set-table-permission! (perms-group/all-users) source
                                         :perms/create-queries :query-builder-and-native)
            (mt/with-current-user (mt/user->id :rasta)
              (let [output     (:structured-output
                                (entity-details/get-metric-details {:metric-id          metric-id
                                                                    :with-field-values? false}))
                    dimensions (:queryable-dimensions output)
                    source-fk  (some #(when (= "user_id" (:name %)) %) dimensions)]
                (is (= "orders" (:base_table_name output)))
                (is (some? source-fk) "the readable source FK column is returned")
                (is (not (contains? source-fk :fk_target_portable_fk)))
                (is (not (str/includes? (pr-str output) "secret_table")))
                (is (not (str/includes? (pr-str output) "secret_id")))))))))))

;;; ============================================================
;;; Portable entity_id in card details (step 11.2)
;;; ============================================================

(deftest get-entity-details-question-exposes-portable-entity-id-test
  (testing "card details (question) expose :portable_entity_id for the agent to use in source-card"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id card-eid :entity_id}
                       {:database_id  (mt/id)
                        :type         :question
                        :name         "My Saved Q"
                        :dataset_query {:database (mt/id)
                                        :type     :query
                                        :query    {:source-table (mt/id :venues)}}}]
          (let [result (entity-details/get-table-details {:entity-type :question :entity-id card-id})
                output (:structured-output result)]
            (is (= :question (:type output)))
            (is (= card-id (:id output)))
            (is (= card-eid (:portable_entity_id output)))
            (is (string? (:portable_entity_id output)))))))))

(deftest get-entity-details-model-exposes-portable-entity-id-test
  (testing "card details (model) also expose :portable_entity_id"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id card-eid :entity_id}
                       {:database_id  (mt/id)
                        :type         :model
                        :name         "My Model"
                        :dataset_query {:database (mt/id)
                                        :type     :query
                                        :query    {:source-table (mt/id :venues)}}}]
          (let [result (entity-details/get-table-details {:entity-type :model :entity-id card-id})
                output (:structured-output result)]
            (is (= :model (:type output)))
            (is (= card-id (:id output)))
            (is (= card-eid (:portable_entity_id output)))))))))

(deftest card-details-exposes-query-json-structured-test
  (testing "card-details surfaces the saved structured query as a portable representations map"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id}
                       {:database_id  (mt/id)
                        :type         :question
                        :name         "Venues by Price"
                        :dataset_query (mt/mbql-query venues {:aggregation [[:count]]
                                                              :breakout    [$price]})}]
          (let [output (-> (entity-details/get-table-details {:entity-type :question :entity-id card-id})
                           :structured-output)
                exported (:query_json output)]
            (is (map? exported)
                "`:query_json` is present for an MBQL question")
            (is (= "mbql/query" (get exported "lib/type")))
            ;; Portable FK paths use the human-readable database name, not numeric ids.
            (is (vector? (get-in exported ["stages" 0 "source-table"])))
            (is (not (contains? exported "lib/metadata")))))))))

(deftest card-details-tolerates-a-query-that-will-not-build-test
  (testing "one Card whose stored query has no stages does not take down the response the others are in"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card broken {:name "Broken", :type :question, :dataset_query {}}
                       :model/Card good   {:database_id   (mt/id)
                                           :type          :question
                                           :name          "Venues by Price"
                                           :dataset_query (mt/mbql-query venues
                                                            {:aggregation [[:count]]
                                                             :breakout    [$price]})}]
          ;; Exercise `cards-details`, the batch path used by the data app schema endpoint. Calling
          ;; `get-table-details` for each Card would miss a failure that terminates the complete sequence.
          (let [details (->> (entity-details/cards-details :question (mt/id) [broken good] {})
                             (into [] (map #(select-keys % [:name :query_json]))))]
            (is (= ["Broken" "Venues by Price"] (mapv :name details)))
            (is (nil? (:query_json (first details))))
            (is (map? (:query_json (second details))))))))))

(deftest card-details-exposes-query-json-native-test
  (testing "card-details surfaces native saved queries as a portable repr map, preserving the SQL inside"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id}
                       {:database_id  (mt/id)
                        :type         :question
                        :name         "Native Venues"
                        :dataset_query {:database (mt/id)
                                        :type     :native
                                        :native   {:query "SELECT * FROM VENUES LIMIT 5"}}}]
          (let [output (-> (entity-details/get-table-details {:entity-type :question :entity-id card-id})
                           :structured-output)
                exported (:query_json output)]
            (is (map? exported))
            (is (= "mbql/query" (get exported "lib/type")))
            (is (= "mbql.stage/native" (get-in exported ["stages" 0 "lib/type"]))
                "native stage is exported in the canonical repr form, not as a bare SQL string")
            (is (= "SELECT * FROM VENUES LIMIT 5"
                   (get-in exported ["stages" 0 "native"]))
                "the SQL body itself is preserved verbatim inside `native:`")))))))

(deftest get-report-details-includes-query-json-test
  (testing "get-report-details (slim payload) carries `:query_json` so question->xml can render it"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id}
                       {:database_id  (mt/id)
                        :type         :question
                        :name         "Q"
                        :dataset_query (mt/mbql-query venues {:limit 3})}]
          (let [output (-> (entity-details/get-report-details {:report-id card-id})
                           :structured-output)]
            (is (map? (:query_json output)))
            (is (= "mbql/query" (get-in output [:query_json "lib/type"])))))))))

(deftest get-report-details-skips-related-tables-test
  (testing "get-report-details never computes related-tables"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id}
                       {:database_id   (mt/id)
                        :type          :question
                        :name          "Orders question"
                        :dataset_query (mt/mbql-query orders {:limit 3})}]
          (let [calls (atom 0)
                orig  (mt/original-fn #'entity-details/related-tables)]
            (mt/with-dynamic-fn-redefs [entity-details/related-tables (fn [& args]
                                                                        (swap! calls inc)
                                                                        (apply orig args))]
              (let [output (-> (entity-details/get-report-details {:report-id card-id})
                               :structured-output)]
                (is (=? {:id card-id :type :question} output))
                (is (not (contains? output :related_tables)))
                (is (= 0 @calls))))))))))

(deftest get-report-details-skips-metrics-test
  (testing "get-report-details never computes metrics"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id}
                       {:database_id   (mt/id)
                        :type          :question
                        :name          "Orders question"
                        :dataset_query (mt/mbql-query orders {:limit 3})}]
          (let [calls (atom 0)
                orig  (mt/original-fn #'lib/available-metrics)]
            (mt/with-dynamic-fn-redefs [lib/available-metrics (fn [& args]
                                                                (swap! calls inc)
                                                                (apply orig args))]
              (let [output (-> (entity-details/get-report-details {:report-id card-id})
                               :structured-output)]
                (is (=? {:id card-id :type :question} output))
                (is (not (contains? output :metrics)))
                (is (= 0 @calls))))))))))

(deftest answer-sources-omits-models-with-no-visible-fields-test
  (testing "a model built on a table the user has no view-data permission on is omitted entirely from
            list_available_data_sources, rather than listed with :fields []"
    (mt/with-temp [:model/Card    {model-id :id} {:dataset_query (mt/mbql-query orders)
                                                  :type          :model
                                                  :collection_id nil}
                   :model/Metabot metabot {:name          "root metabot"
                                           :collection_id nil
                                           :use_verified_content false}]
      (mt/with-no-data-perms-for-all-users!
        (mt/with-current-user (mt/user->id :rasta)
          (let [{:keys [structured-output]} (entity-details/answer-sources
                                             {:metabot metabot})]
            (is (not (contains? (set (map :id (:models structured-output))) model-id)))))))))

(deftest related-tables-with-fields-capped-test
  (testing (str "FK-related-table *column* expansion is capped at `max-related-tables-with-fields` so a table "
                "with a very large / highly-connected schema can't fetch and pin an unbounded number of columns "
                "during a single MetaBot context build (metabase#76493)")
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [with-fields-tables (fn []
                                   (-> (entity-details/get-table-details {:entity-type :table
                                                                          :entity-id (mt/id :orders)})
                                       :structured-output
                                       :related_tables))]
          (testing "Orders has more than one FK-related table by default (Products + People)"
            (is (> (count (with-fields-tables)) 1)))
          (testing "with the cap lowered, no more than `max-related-tables-with-fields` related tables carry columns"
            (with-redefs-fn {#'entity-details/max-related-tables-with-fields 1}
              (fn []
                (let [tables (with-fields-tables)]
                  (is (= 1 (count tables)))
                  (is (every? (comp seq :fields) tables)
                      "the surfaced column-bearing table actually carries its fields"))))))))))

(deftest related-tables-without-fields-list-test
  (testing (str "FK-related tables beyond the column-expansion cap are still surfaced by identity (no column "
                "fetch) in :related_tables_without_fields, so the LLM knows they exist and can look them up "
                "individually (metabase#76493)")
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [details (fn []
                        (:structured-output
                         (entity-details/get-table-details {:entity-type :table
                                                            :entity-id (mt/id :orders)})))]
          (testing "no without-fields list when every related table fits under the column cap"
            (let [output (details)]
              (is (nil? (:related_tables_without_fields output)))
              (is (nil? (:related_tables_total output)))))
          (testing "lowering the column cap moves the remaining tables into the without-fields list"
            (with-redefs-fn {#'entity-details/max-related-tables-with-fields 1}
              (fn []
                (let [output      (details)
                      with-fields (:related_tables output)
                      without     (:related_tables_without_fields output)]
                  (is (= 1 (count with-fields)))
                  (is (= 1 (count without)))
                  (testing "list entries carry id/name but no columns"
                    (is (every? :id without))
                    (is (every? :name without))
                    (is (every? (comp empty? :fields) without)))
                  (testing ":related_tables and the list are disjoint FK paths"
                    (let [shown-paths (into #{} (map (juxt :id :related_by)) with-fields)]
                      (is (not-any? (comp shown-paths (juxt :id :related_by)) without))))
                  (testing "no tables were dropped entirely, so no :related_tables_total"
                    (is (nil? (:related_tables_total output)))))))))))))

(deftest related-tables-total-truncation-test
  (testing (str "FK-related tables beyond `max-related-tables` are dropped entirely and the drop is reported via "
                ":related_tables_total so the LLM knows the surfaced set is itself truncated (metabase#76493)")
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        ;; surface only one of Orders' two FK-related tables; the other is dropped entirely
        (with-redefs-fn {#'entity-details/max-related-tables 1}
          (fn []
            (let [output (:structured-output
                          (entity-details/get-table-details {:entity-type :table
                                                             :entity-id (mt/id :orders)}))]
              (is (= 1 (count (:related_tables output))))
              (is (nil? (:related_tables_without_fields output))
                  "with only one table surfaced and it carrying fields, the without-fields list is empty")
              (is (= 2 (:related_tables_total output))
                  ":related_tables_total reports the full FK-related count before the cap")
              (is (> (:related_tables_total output)
                     (+ (count (:related_tables output))
                        (count (:related_tables_without_fields output))))
                  "total exceeds the surfaced set, signalling tables were dropped"))))))))

(deftest related-tables-without-fields-omitted-when-no-fields-requested-test
  (testing (str "with `with-fields?` false every related table is column-free, so there is no with/without "
                "distinction: the whole capped set is surfaced in :related_tables and :related_tables_without_fields "
                "is omitted, while the :related_tables cap is still enforced")
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [orders-query (let [mp (mt/metadata-provider)]
                             (lib/query mp (lib.metadata/table mp (mt/id :orders))))
              related      (fn [] (#'entity-details/related-tables orders-query false identity))]
          (testing "Orders has more than one FK-related table (Products + People)"
            (is (> (count (:related_tables (related))) 1)))
          (testing "lowering the column-expansion cap does NOT spill into a without-fields list"
            (with-redefs-fn {#'entity-details/max-related-tables-with-fields 1}
              (fn []
                (let [output (related)]
                  (is (> (count (:related_tables output)) 1)
                      "every surfaced table stays in :related_tables")
                  (is (every? (comp empty? :fields) (:related_tables output))
                      "no table carries columns when with-fields? is false")
                  (is (nil? (:related_tables_without_fields output))
                      ":related_tables_without_fields is omitted entirely when with-fields? is false")))))
          (testing "the :related_tables cap still applies (and reports drops) when with-fields? is false"
            (with-redefs-fn {#'entity-details/max-related-tables 1}
              (fn []
                (let [output (related)]
                  (is (= 1 (count (:related_tables output))))
                  (is (nil? (:related_tables_without_fields output)))
                  (is (= 2 (:related_tables_total output))
                      "tables dropped by the cap are still reported via :related_tables_total"))))))))))

(defn- orders+reviews-join-query
  "A query whose source table is Orders with an explicit join to Reviews.

  Both tables carry a `PRODUCT_ID` FK to Products, so `visible-columns` exposes two FK columns with the same name
  pointing at the same target table and therefore must be distinguished by field id, not name."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/join (lib/join-clause (lib.metadata/table mp (mt/id :reviews))
                                   [(lib/= (lib.metadata/field mp (mt/id :orders :id))
                                           (lib.metadata/field mp (mt/id :reviews :id)))])))))

(deftest fk-related-table-groups-distinguishes-same-named-fks-test
  (testing (str "two distinct FK fields that share a name and point at the same target table stay separate FK paths: "
                "`fk-related-table-groups` keys distinctness on the FK field id, not its name (so they don't collapse)")
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [groups   (#'entity-details/fk-related-table-groups (orders+reviews-join-query))
              products (mt/id :products)
              ;; the two PRODUCT_ID FK paths: orders.PRODUCT_ID and reviews.PRODUCT_ID, both -> products
              product-paths (filter (fn [[target-table-id _ fk-name]]
                                      (and (= target-table-id products) (= fk-name "PRODUCT_ID")))
                                    groups)]
          (testing "both PRODUCT_ID FKs survive distinct/sort as separate tuples"
            (is (= 2 (count product-paths))))
          (testing "they share a name and target table but differ by FK field id"
            (is (=? #{[products (mt/id :orders :product_id) "PRODUCT_ID"]
                      [products (mt/id :reviews :product_id) "PRODUCT_ID"]}
                    (set product-paths)))))))))

(deftest related-tables-related-by-field-id-test
  (testing (str "`:related_by` carries a `{:id :name}` map so the LLM can disambiguate two related-table entries that "
                "share a `:related_by` name and target table (e.g. orders.PRODUCT_ID vs reviews.PRODUCT_ID)")
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [output       (#'entity-details/related-tables (orders+reviews-join-query) false identity)
              products     (mt/id :products)
              product-rows (filter #(and (= (:id %) products) (= (-> % :related_by :name) "PRODUCT_ID"))
                                   (:related_tables output))]
          (testing "every related table's :related_by is a {:id :name} map"
            (is (every? #(and (-> % :related_by :id) (-> % :related_by :name)) (:related_tables output))))
          (testing "the two same-named PRODUCT_ID entries are present and distinguished only by :related_by :id"
            (is (=? #{{:id products :related_by {:id (mt/id :orders :product_id) :name "PRODUCT_ID"}}
                      {:id products :related_by {:id (mt/id :reviews :product_id) :name "PRODUCT_ID"}}}
                    (into #{} (map #(select-keys % [:id :related_by])) product-rows)))))))))

;;; ============================================================
;;; Explicit-join dimensions on metric-details (BOT-1612)
;;;
;;; A metric whose definition reaches a dimension through an EXPLICIT join with no foreign key.
;;; The consumer-framed `queryable-dimensions` drop that column; `metric-details` must instead
;;; surface it under `:join-required-dimensions`, carrying the exact portable join clause to paste.
;;; ============================================================

;;; These use real app-db tables rather than a `lib.tu/mock-metadata-provider`: `metric-details`
;;; gates its base table and every surfaced column on app-db Table/sandbox read permissions, so
;;; synthetic table ids that have no `:model/Table` row cannot get through the permission checks.

(defn- no-fk-join-metric-query
  "A metric query on ORDERS that reaches REVIEWS through an EXPLICIT join with no foreign key — there
  is no FK from ORDERS to REVIEWS, so REVIEWS.RATING is reachable only by re-adding this join."
  [mp]
  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
      (lib/join (lib/join-clause (lib.metadata/table mp (mt/id :reviews))
                                 [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                                         (lib.metadata/field mp (mt/id :reviews :product_id)))]))
      (lib/aggregate (lib/count))))

(defn- unjoined-metric-query
  "A metric query on ORDERS with no explicit joins at all."
  [mp]
  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
      (lib/aggregate (lib/count))))

(defn- metric-details-for
  "Create a temp metric Card whose definition is `(query-fn mp)`, then return `metric-details` for it.
  The provider is rebuilt after the insert so the new card is visible to `lib.metadata/card`."
  [query-fn]
  (mt/with-temp [:model/Card {metric-id :id} {:dataset_query (query-fn (mt/metadata-provider))
                                              :database_id   (mt/id)
                                              :name          "Metric with a no-FK join"
                                              :type          :metric}]
    (let [mp (lib-be/application-database-metadata-provider (mt/id))]
      (entity-details/metric-details (lib.metadata/card mp metric-id) mp {:field-values-fn identity}))))

(deftest metric-details-surfaces-explicit-join-dimensions-test
  (testing (str "metric-details surfaces FK-less join dimensions the consumer-framed dimension list "
                "drops, each with the portable join clause to paste into `joins:` (BOT-1612)")
    (mt/with-current-user (mt/user->id :crowberto)
      (let [rating-id (mt/id :reviews :rating)
            details   (metric-details-for no-fk-join-metric-query)
            jrd       (:join-required-dimensions details)]
        (testing "the base queryable-dimensions do NOT advertise the joined column"
          (is (not (some #(= rating-id (:field_id %)) (:queryable-dimensions details)))))
        (testing "join-required-dimensions surfaces REVIEWS.RATING under the REVIEWS join"
          (is (= 1 (count jrd)))
          (let [{:keys [target_table join dimensions]} (first jrd)
                reviews (t2/select-one [:model/Table :name :schema] :id (mt/id :reviews))]
            (is (= (:name reviews) target_table))
            (is (some #(= rating-id (:field_id %)) dimensions))
            (testing "the join clause is a pasteable portable mbql/join targeting REVIEWS"
              (is (= "mbql/join" (get join "lib/type")))
              (is (= "left-join" (get join "strategy")))
              (is (= [(t2/select-one-fn :name [:model/Database :name] :id (mt/id))
                      (:schema reviews)
                      (:name reviews)]
                     (get-in join ["stages" 0 "source-table"])))
              (testing "volatile lib/uuid keys are stripped so the clause can be pasted repeatedly"
                (is (nil? (get join "lib/uuid")))))))))))

(deftest metric-details-omits-join-required-dimensions-when-no-explicit-join-test
  (testing "a metric with only FK-reachable (or no) joins has no :join-required-dimensions"
    (mt/with-current-user (mt/user->id :crowberto)
      (is (nil? (:join-required-dimensions (metric-details-for unjoined-metric-query)))))))

(deftest metric-details-default-time-dimension-test
  (testing "metric-details finds the time dimension a metric breaks out by when its table has FK-reachable columns"
    (mt/with-current-user (mt/user->id :crowberto)
      (is (= (mt/id :orders :created_at)
             (:default_time_dimension_field_id
              (metric-details-for
               (fn [mp]
                 (lib/breakout (unjoined-metric-query mp)
                               (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at))
                                 :month))))))))))

(deftest metric-details-omits-join-required-dimensions-when-export-fails-test
  (testing (str "fail closed: when the portable join clause cannot be exported, the entry is DROPPED "
                "rather than surfaced with a nil join - instructing the LLM to paste `null` into "
                "`joins:` would be strictly worse than the :no-fk-path dead-end (BOT-1612)")
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-dynamic-fn-redefs [repr.resolve/try-export-query (constantly nil)]
        (is (nil? (:join-required-dimensions (metric-details-for no-fk-join-metric-query)))
            "no join-required-dimensions when the join clause failed to export")))))

(deftest metric-details-omits-join-required-dimensions-for-unreadable-join-target-test
  (testing (str "the FK-less join target is a table the consumer-framed query never reaches, so no "
                "other pass has permission-checked it: dimensions from a table the user cannot read "
                "must not be surfaced, and a join with no readable dimensions drops entirely")
    (mt/with-no-data-perms-for-all-users!
      (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
      (perms/set-table-permission! (perms-group/all-users) (mt/id :orders)
                                   :perms/create-queries :query-builder-and-native)
      (mt/with-current-user (mt/user->id :rasta)
        (let [details (metric-details-for no-fk-join-metric-query)]
          (is (seq (:queryable-dimensions details))
              "the readable base table still yields dimensions")
          (is (nil? (:join-required-dimensions details))
              "REVIEWS is unreadable, so its join-required dimensions are withheld")
          (is (not (str/includes? (pr-str details) "RATING"))))))))

(deftest get-metric-details-surfaces-join-required-dims-through-resource-path-test
  (testing (str "the REAL resource entry point (get-metric-details, as resources.clj calls it) "
                "surfaces join-required dimensions for a metric with an explicit no-FK join, with "
                "alias-qualified references - and omits them when queryable-dimensions are off. Guards "
                "the get-metric-details wiring + option keys the mock-provider tests bypass (BOT-1612).")
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :crowberto)
        (let [mp           (mt/metadata-provider)
              ;; ORDERS explicitly joins REVIEWS on PRODUCT_ID (there is NO FK from ORDERS to REVIEWS)
              ;; to reach REVIEWS.RATING.
              metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                               (lib/join (lib/join-clause
                                          (lib.metadata/table mp (mt/id :reviews))
                                          [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                                                  (lib.metadata/field mp (mt/id :reviews :product_id)))]))
                               (lib/aggregate (lib/count)))]
          (mt/with-temp [:model/Card {metric-id :id} {:dataset_query metric-query
                                                      :database_id   (mt/id)
                                                      :name          "Orders w/ no-FK Reviews join"
                                                      :type          :metric}]
            (testing "/dimensions path (with-queryable-dimensions? default true): join-required dims present"
              (let [out (:structured-output (entity-details/get-metric-details
                                             {:metric-id metric-id :with-field-values? false}))
                    jrd (:join-required-dimensions out)]
                (is (seq jrd) "join-required-dimensions surfaced through the real resource path")
                (let [{:keys [target_table dimensions]} (first jrd)
                      rating (first (filter #(= (mt/id :reviews :rating) (:field_id %)) dimensions))]
                  (is (= (t2/select-one-fn :name [:model/Table :name] :id (mt/id :reviews)) target_table))
                  (is (some? rating) "REVIEWS.RATING is surfaced")
                  (is (= "field" (first (:reference rating))))
                  (is (contains? (second (:reference rating)) "join-alias")
                      "the reference is alias-qualified, not a bare FK"))))
            (testing "plain metric resource (with-queryable-dimensions? false): dims omitted"
              (let [out (:structured-output (entity-details/get-metric-details
                                             {:metric-id metric-id
                                              :with-queryable-dimensions? false
                                              :with-field-values?         false}))]
                (is (nil? (:queryable-dimensions out)))
                (is (nil? (:join-required-dimensions out)))))))))))

(deftest card-details-check-types-before-reading-metadata-test
  (mt/as-admin
    (doseq [actual-type [:model :question :metric]]
      (mt/with-temp [:model/Card {card-id :id} {:type actual-type}]
        (doseq [expected-type [:model :question :metric]
                :when (not= actual-type expected-type)]
          (is (=? {:class :recoverable
                   :code :metabase.metabot.tools.util/wrong-source-type
                   :message (str "Card " card-id " is a " (name actual-type)
                                 ", not a " (name expected-type) ".")}
                  (tools.error/classify
                   (is (thrown? clojure.lang.ExceptionInfo
                                (if (= expected-type :metric)
                                  (entity-details/get-metric-details {:metric-id card-id})
                                  (entity-details/get-table-details
                                   {:entity-type expected-type :entity-id card-id}))))))))))))

(defn- result-or-refusal
  "What `thunk` returns, or the message and status code of the exception it throws."
  [thunk]
  (try
    (thunk)
    (catch clojure.lang.ExceptionInfo e
      [(ex-message e) (:status-code (ex-data e))])))

(deftest get-tables-details-answers-each-table-as-get-table-details-test
  (testing "details of several tables read together are those of each read alone, and a batch with one unreadable table is refused"
    (mt/with-no-data-perms-for-all-users!
      (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
      (perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/create-queries :query-builder)
      (perms/set-table-permission! (perms-group/all-users) (mt/id :users) :perms/create-queries :query-builder)
      (mt/with-current-user (mt/user->id :rasta)
        (let [arguments {:entity-type          :table
                         :with-fields?         true
                         :with-field-values?   false
                         :with-related-tables? false
                         :with-metrics?        false
                         :with-measures?       true
                         :with-segments?       true}
              together  (fn [table-ids]
                          (result-or-refusal
                           #(entity-details/get-tables-details (lib-be/application-database-metadata-provider (mt/id))
                                                               table-ids
                                                               arguments)))
              alone     (fn [table-id]
                          (result-or-refusal #(entity-details/get-table-details (assoc arguments :entity-id table-id))))]
          (is (= (mapv alone [(mt/id :venues) (mt/id :users)])
                 (together [(mt/id :venues) (mt/id :users)])))
          (is (every? :structured-output (together [(mt/id :venues) (mt/id :users)])))
          (is (= ["You don't have permissions to do that." 403]
                 (alone (mt/id :checkins))
                 (together [(mt/id :venues) (mt/id :checkins) (mt/id :users)]))))))))

(deftest get-metrics-details-answers-each-metric-as-get-metric-details-test
  (testing "details of several metrics read together are those of each read alone, and a batch with one unreadable metric is refused"
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [mp    (mt/metadata-provider)
            query (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))]
        (mt/with-temp [:model/Collection {readable-id :id}    {}
                       :model/Collection {forbidden-id :id}   {}
                       :model/Card       {first-id :id}       {:name "Venues A" :type :metric :collection_id readable-id
                                                               :database_id (mt/id) :dataset_query query}
                       :model/Card       {forbidden-card :id} {:name "Venues B" :type :metric :collection_id forbidden-id
                                                               :database_id (mt/id) :dataset_query query}
                       :model/Card       {last-id :id}        {:name "Venues C" :type :metric :collection_id readable-id
                                                               :database_id (mt/id) :dataset_query query}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) readable-id)
          (mt/with-current-user (mt/user->id :rasta)
            (let [arguments {:with-default-temporal-breakout? false
                             :with-field-values?              false
                             :with-queryable-dimensions?      true
                             :with-segments?                  false}
                  together  (fn [card-ids]
                              (result-or-refusal
                               #(entity-details/get-metrics-details (mt/id)
                                                                    (t2/select :model/Card :id [:in card-ids] {:order-by [[:name :asc]]})
                                                                    arguments)))
                  alone     (fn [card-id]
                              (result-or-refusal #(entity-details/get-metric-details (assoc arguments :metric-id card-id))))]
              (is (= (mapv alone [first-id last-id])
                     (together [first-id last-id])))
              (is (every? :structured-output (together [first-id last-id])))
              (is (= ["You don't have permissions to do that." 403]
                     (alone forbidden-card)
                     (together [first-id forbidden-card last-id]))))))))))

(defn- insert-metrics!
  "Inserts a count metric on each of the test Tables named `table-keys` and returns the Cards."
  [table-keys]
  (let [mp (mt/metadata-provider)]
    (t2/select :model/Card :id [:in (t2/insert-returning-pks! :model/Card
                                                              (for [table-key table-keys]
                                                                (assoc (mt/with-temp-defaults :model/Card)
                                                                       :name          (str "Count of " (name table-key))
                                                                       :type          :metric
                                                                       :database_id   (mt/id)
                                                                       :dataset_query (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id table-key)))
                                                                                                     (lib/count)))))]
               {:order-by [[:id :asc]]})))

(def ^:private metrics-details-arguments
  "The arguments the data app schema details metrics with."
  {:with-default-temporal-breakout? false
   :with-field-values?              false
   :with-queryable-dimensions?      true
   :with-segments?                  false})

(deftest get-metrics-details-statement-count-test
  (testing "details of metrics on many tables take as many statements as of metrics on few, as a non-admin, with their metadata loaded"
    (mt/with-model-cleanup [:model/Card]
      (let [details! (fn [cards]
                       (mt/with-test-user :rasta
                         (lib-be/with-metadata-provider-cache
                           (entity-details/get-metrics-details (mt/id) cards metrics-details-arguments)
                           (t2/with-call-count [call-count]
                             (is (every? :structured-output (entity-details/get-metrics-details (mt/id) cards metrics-details-arguments)))
                             (call-count)))))]
        (details! (insert-metrics! [:venues]))
        (is (= (details! (insert-metrics! [:venues :checkins]))
               (details! (insert-metrics! [:venues :checkins :users :categories :orders :products]))))))))

(deftest get-metrics-details-hides-same-dimensions-as-single-details-test
  (testing "the details of metrics read together hide the same dimensions as the details of each metric alone"
    (mt/with-model-cleanup [:model/Card]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
        (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder)
        (perms/set-table-permission! (perms-group/all-users) (mt/id :users) :perms/create-queries :no)
        (let [cards    (insert-metrics! [:venues :checkins :users])
              dims     (fn [response] (set (map :name (get-in response [:structured-output :queryable-dimensions]))))
              together (fn [user] (mt/with-test-user user
                                    (mapv dims (entity-details/get-metrics-details (mt/id) cards metrics-details-arguments))))
              alone    (fn [user] (mt/with-test-user user
                                    (mapv #(dims (entity-details/get-metric-details (assoc metrics-details-arguments :metric-id (:id %))))
                                          cards)))
              [venues checkins users] (together :rasta)
              [_ all-checkins _]      (together :crowberto)]
          (is (= (alone :rasta) (together :rasta)))
          (is (= (alone :crowberto) (together :crowberto)))
          (is (seq venues))
          (is (< (count checkins) (count all-checkins)))
          (is (empty? users)))))))

(deftest verified-review-follows-mark-official-test
  (mt/with-temp [:model/Card {verified-card :id} {}
                 :model/Card {plain-card :id}    {}
                 :model/ModerationReview _       {:moderated_item_id   verified-card
                                                  :moderated_item_type "card"
                                                  :moderator_id        (mt/user->id :crowberto)
                                                  :status              "verified"
                                                  :most_recent         true}]
    (let [ids          [verified-card plain-card]
          verified     #(into #{} (filter (fn [id] (entity-details/verified-review? id "card"))) ids)
          verified-ids #(#'entity-details/verified-review-ids ids "card")]
      (testing "while synced content is official, no card is verified"
        (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly true)]
          (is (= #{} (verified)))
          (is (= #{} (verified-ids)))))
      (testing "while synced content isn't official, the card whose latest review is verified is verified"
        (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly false)]
          (is (= #{verified-card} (verified)))
          (is (= #{verified-card} (verified-ids))))))))

(deftest question-on-unreadable-card-test
  (testing "the tools don't give what changed in a Card that the user can't read, only what was saved with a question on it"
    (mt/with-temp [:model/Collection {private-id :id} {}
                   :model/Collection {public-id :id} {}]
      (perms/revoke-collection-permissions! (perms/all-users-group) private-id)
      (perms/grant-collection-read-permissions! (perms/all-users-group) public-id)
      (let [mp       (mt/metadata-provider)
            orders   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
            on       (fn [card-id]
                       (let [mp (mt/metadata-provider)]
                         (lib/query mp (lib.metadata/card mp card-id))))
            question (fn [query collection-id]
                       (assoc (mt/card-with-source-metadata-for-query query) :collection_id collection-id))
            edited   (mapv #(cond-> % (= (:name %) "TOTAL") (assoc :display_name "Private total"))
                           (:result_metadata (mt/card-with-source-metadata-for-query orders)))]
        (mt/with-temp [:model/Card {model-id :id} (assoc (question orders private-id) :type :model)
                       :model/Card {inner-id :id} (question (on model-id) private-id)
                       :model/Card {direct-id :id} (question (on model-id) public-id)
                       :model/Card {outer-id :id} (question (on inner-id) public-id)]
          (t2/update! :model/Card :id model-id {:result_metadata edited})
          (t2/update! :model/Card :id inner-id
                      (-> (mt/card-with-source-metadata-for-query (lib/expression (on model-id) "Private bonus" (lib/+ 1 1)))
                          (select-keys [:dataset_query :result_metadata])))
          (let [details     (fn [user card-id]
                              (mt/with-test-user user
                                (into #{}
                                      (map :display_name)
                                      (get-in (entity-details/get-table-details {:entity-type        :question
                                                                                 :entity-id          card-id
                                                                                 :with-field-values? false})
                                              [:structured-output :fields]))))
                query-names (fn [user card-id]
                              (mt/with-test-user user
                                (into #{}
                                      (map :display_name)
                                      (get-in (entity-details/get-query-details {:query (dissoc (on card-id) :lib/metadata)})
                                              [:structured-output :result-columns]))))]
            (doseq [names   [details query-names]
                    card-id [direct-id outer-id]]
              (testing "a user who can read all of the Cards gets the changes"
                (is (contains? (names :crowberto card-id) "Private total")))
              (testing "a user who can only read the question doesn't"
                (is (contains? (names :rasta card-id) "Total"))
                (is (not-any? #{"Private total" "Private bonus"} (names :rasta card-id)))))))))))

(deftest pivot-question-on-unreadable-model-test
  (testing "the details of a question have the names of its model, also if it is a pivot table and the user can't read the model"
    (mt/with-temp [:model/Collection {private-id :id} {}
                   :model/Collection {public-id :id} {}]
      (perms/revoke-collection-permissions! (perms/all-users-group) private-id)
      (perms/grant-collection-read-permissions! (perms/all-users-group) public-id)
      (let [mp     (mt/metadata-provider)
            orders (mt/card-with-source-metadata-for-query (lib/query mp (lib.metadata/table mp (mt/id :orders))))]
        (mt/with-temp [:model/Card {model-id :id} (-> orders
                                                      (assoc :type :model, :collection_id private-id)
                                                      (update :result_metadata
                                                              (partial mapv #(cond-> %
                                                                               (= (:name %) "CREATED_AT") (assoc :display_name "Ordered on")))))]
          (let [mp       (mt/metadata-provider)
                query    (lib/query mp (lib.metadata/card mp model-id))
                question (lib/breakout query (m/find-first #(= (:name %) "CREATED_AT") (lib/breakoutable-columns query)))]
            ;; for a pivot table, the tool gives the columns that its query can group by
            (doseq [[display expected] {:table "Ordered on: Day", :pivot "Ordered on"}]
              (mt/with-temp [:model/Card {question-id :id} (assoc (mt/card-with-source-metadata-for-query question)
                                                                  :display       display
                                                                  :collection_id public-id)]
                (testing display
                  (is (=? [{:display_name expected}]
                          (mt/with-test-user :rasta
                            (get-in (entity-details/get-table-details {:entity-type        :question
                                                                       :entity-id          question-id
                                                                       :with-field-values? false})
                                    [:structured-output :fields])))))))))))))

(deftest metric-on-unreadable-card-test
  (testing "the metric tools don't give what changed in a Card that the user can't read"
    (mt/with-temp [:model/Collection {private-id :id} {}
                   :model/Collection {public-id :id} {}]
      (perms/revoke-collection-permissions! (perms/all-users-group) private-id)
      (perms/grant-collection-read-permissions! (perms/all-users-group) public-id)
      (let [mp     (mt/metadata-provider)
            orders (lib/query mp (lib.metadata/table mp (mt/id :orders)))
            on     (fn [card-id]
                     (let [mp (mt/metadata-provider)]
                       (lib/query mp (lib.metadata/card mp card-id))))
            card   (fn [query collection-id]
                     (assoc (mt/card-with-source-metadata-for-query query) :collection_id collection-id))]
        (mt/with-temp [:model/Card {inner-id :id} (card orders private-id)
                       :model/Card {outer-id :id} (card (on inner-id) public-id)
                       :model/Card {metric-id :id} (assoc (card (lib/aggregate (on outer-id) (lib/count)) public-id)
                                                          :type :metric)]
          (t2/update! :model/Card :id inner-id
                      (select-keys (card (lib/expression orders "Private bonus" (lib/+ 1 1)) private-id)
                                   [:dataset_query :result_metadata]))
          (let [dimensions   (fn [user]
                               (mt/with-test-user user
                                 (into #{}
                                       (map :name)
                                       (get-in (entity-details/get-metric-details {:metric-id metric-id})
                                               [:structured-output :queryable-dimensions]))))
                field-values (fn [user]
                               (mt/with-test-user user
                                 (try
                                   (field-stats/field-values {:entity-type "metric"
                                                              :entity-id   metric-id
                                                              :field-id    "Private bonus"
                                                              :limit       1})
                                   (catch clojure.lang.ExceptionInfo _
                                     ::no-field))))]
            (testing "a user who can read all of the Cards gets the changes"
              (is (contains? (dimensions :crowberto) "Private bonus"))
              (is (not= ::no-field (field-values :crowberto))))
            (testing "a user who can only read the metric and its question doesn't"
              (is (contains? (dimensions :rasta) "TOTAL"))
              (is (not (contains? (dimensions :rasta) "Private bonus")))
              (is (= ::no-field (field-values :rasta))))))))))

(deftest question-with-unreadable-metric-test
  (testing "the tools don't give the new name of a metric that the user can't read"
    (mt/with-temp [:model/Collection {private-id :id} {}
                   :model/Collection {public-id :id} {}]
      (perms/revoke-collection-permissions! (perms/all-users-group) private-id)
      (perms/grant-collection-read-permissions! (perms/all-users-group) public-id)
      (let [mp     (mt/metadata-provider)
            orders (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
        (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                    :name          "Old name"
                                                    :collection_id private-id
                                                    :dataset_query (lib/aggregate orders (lib/count))}]
          (mt/with-temp [:model/Card {question-id :id}
                         (assoc (mt/card-with-source-metadata-for-query
                                 (lib/aggregate orders (lib.metadata/metric (mt/metadata-provider) metric-id)))
                                :collection_id public-id)]
            (t2/update! :model/Card :id metric-id {:name "New name"})
            (let [names (fn [user]
                          (mt/with-test-user user
                            (map :display_name
                                 (get-in (entity-details/get-table-details {:entity-type        :question
                                                                            :entity-id          question-id
                                                                            :with-field-values? false})
                                         [:structured-output :fields]))))]
              (is (= ["New name"] (names :crowberto)))
              (is (= ["Old name"] (names :rasta))))))))))
