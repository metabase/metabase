(ns metabase.lib.js.metadata-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.core :as lib]
   [metabase.lib.js.metadata :as lib.js.metadata]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.test-runner.assert-exprs.approximately-equal]
   [metabase.util.malli.registry :as mr]))

(comment metabase.test-runner.assert-exprs.approximately-equal/keep-me)

(deftest ^:parallel parse-fields-test
  (let [metadata-fragment #js {:fields #js {"card__1234:5678" #js {:id 0}
                                            "5678" #js {:id 1}
                                            "8765" #js {:id 2}
                                            "card__1234:4321" #js {:id 3}}}
        parsed-fragment (lib.js.metadata/parse-objects :field metadata-fragment)]
    (is (every? delay? (vals parsed-fragment)))
    (is (= {4321 {:lib/type :metadata/column, :id 3}
            5678 {:lib/type :metadata/column, :id 1}
            8765 {:lib/type :metadata/column, :id 2}}
           (update-vals parsed-fragment deref)))))

(def ^:private mock-field-metadata-with-external-remap
  #js {"id"               36
       "name"             "CATEGORY_ID"
       "has_field_values" "none"
       "dimensions"       #js [#js {"id"                      72
                                    "field_id"                36
                                    "name"                    "Category ID [external remap]"
                                    "type"                    "external"
                                    "human_readable_field_id" 67}]})

(deftest ^:parallel parse-field-with-external-remap-test
  (let [metadata          #js {:fields #js {"36" mock-field-metadata-with-external-remap}}
        metadata-provider (lib.js.metadata/metadata-provider 1 metadata)]
    (is (= {:lib/type           :metadata/column
            :id                 36
            :name               "CATEGORY_ID"
            :has-field-values   :none
            :lib/external-remap {:lib/type :metadata.column.remapping/external
                                 :id       72
                                 :name     "Category ID [external remap]"
                                 :field-id 67}}
           (lib.metadata/field metadata-provider 36)))))

(deftest ^:parallel parse-card-result-metadata-with-external-remap-test
  (let [metadata          #js {:questions #js {"1" #js {"id"              1
                                                        "name"            "Model"
                                                        "type"            "model"
                                                        "result_metadata" #js [#js {"name"               "CATEGORY_ID"
                                                                                    "base_type"          "type/Integer"
                                                                                    "lib/external-remap" #js {"lib/type" "metadata.column.remapping/external"
                                                                                                              "id"       72
                                                                                                              "name"     "Category ID"
                                                                                                              "field-id" 67}}]}}}
        metadata-provider (lib.js.metadata/metadata-provider 1 metadata)]
    (is (=? [{:name               "CATEGORY_ID"
              :lib/external-remap {:lib/type :metadata.column.remapping/external
                                   :id       72
                                   :name     "Category ID"
                                   :field-id 67}}]
            (:result-metadata (lib.metadata/card metadata-provider 1))))))

(def ^:private mock-field-metadata-with-internal-remap
  #js {"id"               33
       "name"             "ID"
       "has_field_values" "none"
       "dimensions"       #js [#js {"id"                      66
                                    "field_id"                33
                                    "name"                    "ID [internal remap]"
                                    "type"                    "internal"
                                    "human_readable_field_id" nil}]})

(deftest ^:parallel parse-field-with-internal-remap-test
  (let [metadata          #js {:fields #js {"33" mock-field-metadata-with-internal-remap}}
        metadata-provider (lib.js.metadata/metadata-provider 1 metadata)]
    (is (= {:lib/type           :metadata/column
            :id                 33
            :name               "ID"
            :has-field-values   :none
            :lib/internal-remap {:lib/type :metadata.column.remapping/internal
                                 :id       66
                                 :name     "ID [internal remap]"}}
           (lib.metadata/field metadata-provider 33)))))

(deftest ^:parallel do-not-remove-during-normalization-test
  (let [metadata #js {:fields #js {"36" mock-field-metadata-with-external-remap}}
        mp       (lib.js.metadata/metadata-provider 1 metadata)
        query    {:lib/type :mbql/query, :database 1, :lib/metadata mp, :stages [{:lib/type :mbql.stage/mbql, :source-table 2}]}]
    (is (= query
           (lib/normalize query)))))

(deftest ^:parallel parse-column-lib-source-test
  ;; See issue #66721 - when both "source" and "lib/source" exist in a JS column object,
  ;; we should prefer "lib/source" and parse it correctly.
  ;; Will be resolved by QUE-1404.
  (testing "legacy 'source' key only"
    (let [column (lib.js.metadata/parse-column #js {"name" "count", "source" "aggregation"})]
      (is (= :source/aggregations (:lib/source column)))))
  (testing "modern 'lib/source' key only"
    (let [column (lib.js.metadata/parse-column #js {"name" "count", "lib/source" "source/aggregations"})]
      (is (= :source/aggregations (:lib/source column)))))
  (testing "both keys present - 'lib/source' should win"
    ;; This was the bug: when both keys exist, JS object iteration order is non-deterministic,
    ;; causing flaky behavior. Now we skip 'source' when 'lib/source' exists.
    (let [column (lib.js.metadata/parse-column #js {"name" "count"
                                                    "source" "aggregation"
                                                    "lib/source" "source/aggregations"})]
      (is (= :source/aggregations (:lib/source column)))))
  (testing "other lib/source values are handled correctly"
    (let [column (lib.js.metadata/parse-column #js {"name" "id", "lib/source" "source/table-defaults"})]
      (is (= :source/table-defaults (:lib/source column))))))

(deftest ^:parallel database-local-settings-test
  (testing "JS metadata provider should return database-local Settings over global ones"
    (let [metadata #js {:databases #js {"1" #js {:id 1
                                                 :engine "h2"
                                                 :name "test-db"
                                                 :settings #js {:unaggregated-query-row-limit 1234}}}
                        :settings  #js {:unaggregated-query-row-limit 2000}}
          mp (lib.js.metadata/metadata-provider 1 metadata)]
      (is (= 1234
             (lib.metadata/setting mp :unaggregated-query-row-limit))))))

(deftest ^:parallel parse-table-schema-name-test
  (testing "table schema is the schema name, not the store's schema ID"
    (let [metadata-fragment #js {:tables #js {"1" #js {:id          1
                                                       :schema      "2:PUBLIC"
                                                       :schema_name "PUBLIC"}
                                              "2" #js {:id     2
                                                       :schema "PUBLIC"}}}
          parsed-fragment   (lib.js.metadata/parse-objects :table metadata-fragment)]
      (is (=? {1 {:schema "PUBLIC"}
               2 {:schema "PUBLIC"}}
              (update-vals parsed-fragment deref)))
      (is (not (contains? @(get parsed-fragment 1) :schema-name))))))

(deftest ^:parallel table-required-filter-and-default-segment-test
  (let [metadata #js {:databases #js {"1" #js {:id 1 :engine "h2" :name "test-db"}}
                      :tables    #js {"10" #js {:id                       10
                                                :db_id                    1
                                                :name                     "WITH_RULE"
                                                :required_filter_field_id 100
                                                :required_filter_default  #js {:type "relative-date" :value -30 :unit "day"}
                                                :required_filter_set_at   "2026-12-15T00:00:00Z"
                                                :default_segment_id       200}
                                      "11" #js {:id                       11
                                                :db_id                    1
                                                :name                     "WITHOUT_RULE"
                                                :required_filter_field_id nil
                                                :required_filter_default  nil
                                                :required_filter_set_at   nil
                                                :default_segment_id       nil}
                                      "12" #js {:id                       12
                                                :db_id                    1
                                                :name                     "WITH_OFFSET"
                                                :required_filter_field_id 101
                                                :required_filter_default  #js {:type            "relative-date"
                                                                               :value           -7
                                                                               :unit            "day"
                                                                               :offset_value    -1
                                                                               :offset_unit     "month"
                                                                               :include_current true}}}}
        mp       (lib.js.metadata/metadata-provider 1 metadata)]
    (testing "a Table with a rule returns its required filter and default segment"
      (is (=? {:required-filter-field-id 100
               :required-filter-default  {:type "relative-date" :value -30 :unit "day"}
               :required-filter-set-at   "2026-12-15T00:00:00Z"
               :default-segment-id       200}
              (lib.metadata/table mp 10))))
    (testing "a default with an offset keeps its snake_case keys and matches the Lib schema"
      (let [table (lib.metadata/table mp 12)]
        (is (= {:type            "relative-date"
                :value           -7
                :unit            "day"
                :offset_value    -1
                :offset_unit     "month"
                :include_current true}
               (:required-filter-default table)))
        (is (mr/validate ::lib.schema.metadata/table table))))
    (testing "a Table with no rule returns the keys as nil"
      (is (= {:required-filter-field-id nil
              :required-filter-default  nil
              :required-filter-set-at   nil
              :default-segment-id       nil}
             (select-keys (lib.metadata/table mp 11)
                          [:required-filter-field-id :required-filter-default
                           :required-filter-set-at :default-segment-id]))))))
