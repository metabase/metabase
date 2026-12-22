(ns metabase.lib.js.metadata-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [goog.object :as gobject]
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
                                                :required_filter_default  #js {:type     "filter"
                                                                               :operator "time-interval"
                                                                               :args     #js [-30 "day"]}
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
                                                :name                     "WITH_OPTIONS"
                                                :required_filter_field_id 101
                                                :required_filter_default  #js {:type     "filter"
                                                                               :operator "contains"
                                                                               :args     #js ["vip"]
                                                                               :options  #js {:case-sensitive false}}}}}
        mp       (lib.js.metadata/metadata-provider 1 metadata)]
    (testing "a Table with a rule returns its required filter and default segment"
      (is (=? {:required-filter-field-id 100
               :required-filter-default  {:type "filter" :operator "time-interval" :args [-30 "day"]}
               :required-filter-set-at   "2026-12-15T00:00:00Z"
               :default-segment-id       200}
              (lib.metadata/table mp 10))))
    (testing "a filter default with options keeps its option keys and matches the Lib schema"
      (let [table (lib.metadata/table mp 12)]
        (is (= {:type     "filter"
                :operator "contains"
                :args     ["vip"]
                :options  {:case-sensitive false}}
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

(defn- deep-frozen
  "Freeze `x` and every JS array and object inside it, as Immer does to the Redux store, and return `x`. Use it only on
  objects the test creates."
  [x]
  (when (or (array? x)
            (object? x))
    (doseq [k (js-keys x)]
      (deep-frozen (gobject/get x k)))
    (js/Object.freeze x))
  x)

(deftest ^:parallel parse-frozen-nfc-path-test
  (testing "a frozen JS `nfc_path` array is converted, so the column hashes the same every time (#90629)"
    (let [field (deep-frozen #js {"id"           22
                                  "table_id"     2
                                  "name"         "DATA → a"
                                  "base_type"    "type/Text"
                                  "nfc_path"     #js ["DATA" "a"]
                                  "json_unfolding" false})
          col-1 (lib.js.metadata/parse-column field)
          col-2 (lib.js.metadata/parse-column field)]
      (is (= ["DATA" "a"]
             (:nfc-path col-1)))
      (is (vector? (:nfc-path col-1)))
      (is (= (hash col-1)
             (hash col-2))))))

(def ^:private unfolded-json-keys
  "More than 8 unfolded columns, so that sets of visible columns are hash sets rather than array maps."
  (mapv #(str "k" %) (range 10)))

(defn- unfolded-json-metadata
  "JS metadata as the FE metadata store hands it to Lib: plain store records, deeply frozen. Table 1 (ORDERS) has an
  FK to table 2 (USERS), whose JSON column DATA is unfolded into one column per key in [[unfolded-json-keys]]."
  []
  (let [field  (fn [id table-id field-name base-type & {:as extra}]
                 (clj->js (merge {"id"               id
                                  "table_id"         table-id
                                  "name"             field-name
                                  "display_name"     field-name
                                  "base_type"        base-type
                                  "effective_type"   base-type
                                  "visibility_type"  "normal"
                                  "has_field_values" "none"
                                  "active"           true
                                  "position"         id}
                                 extra)))
        fields (concat
                [(field 10 1 "ID" "type/BigInteger" "semantic_type" "type/PK")
                 (field 11 1 "USER_ID" "type/Integer" "semantic_type" "type/FK" "fk_target_field_id" 20)
                 (field 20 2 "ID" "type/BigInteger" "semantic_type" "type/PK")
                 (field 21 2 "DATA" "type/JSON" "json_unfolding" true)]
                (map-indexed (fn [i k]
                               (field (+ 30 i) 2 (str "DATA → " k) "type/Text"
                                      "nfc_path" ["DATA" k]))
                             unfolded-json-keys))]
    (deep-frozen
     #js {:databases #js {"1" #js {:id       1
                                   :engine   "postgres"
                                   :name     "db"
                                   :features #js ["foreign-keys" "left-join" "nested-field-columns"]}}
          :tables    #js {"1" #js {:id 1, :db_id 1, :name "ORDERS", :display_name "Orders", :schema "PUBLIC"}
                          "2" #js {:id 2, :db_id 1, :name "USERS", :display_name "Users", :schema "PUBLIC"}}
          :fields    (clj->js (into {}
                                    (map (juxt #(str (gobject/get % "id")) identity))
                                    fields))})))

(defn- join-field-names [query]
  (let [fields (lib/join-fields (first (lib/joins query -1)))]
    (if (keyword? fields)
      fields
      (into #{}
            (map (fn [[_tag _opts id]]
                   (:name (lib.metadata/field query id))))
            fields))))

(defn- joined-column [query column-name]
  (let [a-join (first (lib/joins query -1))]
    (some #(when (= (:name %) column-name) %)
          (lib/join-fieldable-columns query -1 a-join))))

(deftest ^:parallel toggle-joined-unfolded-json-column-test
  (testing "selecting and deselecting one unfolded JSON column of a joined table changes only that column (#90629)"
    (let [mp            (lib.js.metadata/metadata-provider 1 (unfolded-json-metadata))
          query         (lib/join (lib/query mp (lib.metadata/table mp 1))
                                  (lib/join-clause (lib.metadata/table mp 2)
                                                   [(lib/= (lib.metadata/field mp 11)
                                                           (lib.metadata/field mp 20))]))
          all-names     (into #{"ID" "DATA"}
                              (map #(str "DATA → " %))
                              unfolded-json-keys)
          k3            "DATA → k3"]
      (is (= :all
             (join-field-names query)))
      (testing "deselect one column when all are selected"
        (is (= (disj all-names k3)
               (join-field-names (lib/remove-field query -1 (joined-column query k3))))))
      (testing "select one column when none are selected"
        (let [none-query (lib/replace-clause query -1
                                             (first (lib/joins query -1))
                                             (lib/with-join-fields (first (lib/joins query -1)) :none))]
          (is (= :none
                 (join-field-names none-query)))
          (is (= #{k3}
                 (join-field-names (lib/add-field none-query -1 (joined-column none-query k3))))))))))
