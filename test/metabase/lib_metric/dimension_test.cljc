(ns metabase.lib-metric.dimension-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib-metric.dimension :as lib-metric.dimension]))

;;; -------------------------------------------------- Test Data --------------------------------------------------

(def ^:private uuid-1 "550e8400-e29b-41d4-a716-446655440001")
(def ^:private uuid-2 "550e8400-e29b-41d4-a716-446655440002")

;;; -------------------------------------------------- field-ref->key --------------------------------------------------

(deftest ^:parallel field-ref->key-ignores-transient-opts-test
  (testing ":lib/uuid and type hints are not part of the key"
    (is (= (lib-metric.dimension/field-ref->key
            [:field {:lib/uuid "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa" :effective-type :type/Integer} 100])
           (lib-metric.dimension/field-ref->key
            [:field {:lib/uuid "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb" :base-type :type/BigInteger} 100])))))

(deftest ^:parallel field-ref->key-ignores-transformation-added-base-type-test
  (testing "the :lib/transformation-added-base-type flag stamped by legacy-MBQL conversion is not part of the key"
    ;; A pre-curation metric's query is stored as legacy MBQL; converting it tags every field ref with this flag,
    ;; which a mapping target built from column metadata never carries. The two must still key the same column.
    (is (= (lib-metric.dimension/field-ref->key
            [:field {:lib/uuid "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa" :source-field 1} 100])
           (lib-metric.dimension/field-ref->key
            [:field {:lib/uuid                           "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
                     :source-field                       1
                     :base-type                          :type/Text
                     :lib/transformation-added-base-type true}
             100])))))

(deftest ^:parallel field-ref->key-distinguishes-source-field-test
  (testing "the SAME field id reached via different FKs (:source-field) yields DISTINCT keys"
    ;; This is the bug this function exists to prevent: field ids are not unique within a query when
    ;; a table has multiple FKs to the same foreign table.
    (is (not= (lib-metric.dimension/field-ref->key [:field {:source-field 1} 100])
              (lib-metric.dimension/field-ref->key [:field {:source-field 2} 100]))))
  (testing "the same field id + same :source-field yields the same key (regardless of :lib/uuid)"
    (is (= (lib-metric.dimension/field-ref->key
            [:field {:lib/uuid "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa" :source-field 1} 100])
           (lib-metric.dimension/field-ref->key
            [:field {:lib/uuid "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb" :source-field 1} 100])))))

(deftest ^:parallel field-ref->key-includes-bucketing-test
  (testing "binning is part of the key"
    (is (not= (lib-metric.dimension/field-ref->key [:field {:binning {:strategy :default}} 100])
              (lib-metric.dimension/field-ref->key [:field {} 100]))))
  (testing "temporal-unit is part of the key"
    (is (not= (lib-metric.dimension/field-ref->key [:field {:temporal-unit :month} 100])
              (lib-metric.dimension/field-ref->key [:field {:temporal-unit :day} 100])))))

;;; -------------------------------------------------- Dimension Resolution --------------------------------------------------

(deftest ^:parallel get-dimension-or-throw-test
  (testing "finds dimension by id"
    (let [dimensions [{:id uuid-1 :name "Dimension 1"}
                      {:id uuid-2 :name "Dimension 2"}]]
      (is (= {:id uuid-1 :name "Dimension 1"}
             (lib-metric.dimension/get-dimension-or-throw dimensions uuid-1)))
      (is (= {:id uuid-2 :name "Dimension 2"}
             (lib-metric.dimension/get-dimension-or-throw dimensions uuid-2)))))
  (testing "throws for missing dimension"
    (let [dimensions [{:id uuid-1 :name "Dimension 1"}]]
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                            #"Dimension not found"
                            (lib-metric.dimension/get-dimension-or-throw dimensions "nonexistent"))))))

(deftest ^:parallel get-dimension-mapping-or-throw-test
  (testing "finds mapping by dimension id"
    (let [mappings [{:type :table :dimension-id uuid-1 :target [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} 123]}
                    {:type :table :dimension-id uuid-2 :target [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} 456]}]]
      (is (= {:type :table :dimension-id uuid-1 :target [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} 123]}
             (lib-metric.dimension/get-dimension-mapping-or-throw mappings uuid-1)))
      (is (= {:type :table :dimension-id uuid-2 :target [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} 456]}
             (lib-metric.dimension/get-dimension-mapping-or-throw mappings uuid-2)))))
  (testing "throws for missing mapping"
    (let [mappings [{:type :table :dimension-id uuid-1 :target [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} 123]}]]
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                            #"Dimension mapping not found"
                            (lib-metric.dimension/get-dimension-mapping-or-throw mappings "nonexistent"))))))

(deftest ^:parallel dimension-target->field-id-test
  (testing "extracts field ID from field ref"
    (is (= 123 (lib-metric.dimension/dimension-target->field-id [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} 123])))
    (is (= 456 (lib-metric.dimension/dimension-target->field-id [:field {:source-field 789} 456]))))
  (testing "returns nil for non-field refs"
    (is (nil? (lib-metric.dimension/dimension-target->field-id nil)))
    (is (nil? (lib-metric.dimension/dimension-target->field-id [:expression {} "foo"]))))
  (testing "returns nil for field refs with string names instead of IDs"
    (is (nil? (lib-metric.dimension/dimension-target->field-id [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} "field_name"])))))

(deftest ^:parallel resolve-dimension-to-field-id-test
  (testing "resolves active dimension to field ID"
    (let [dimensions [{:id uuid-1 :name "Dimension 1" :status "status/active"}]
          mappings   [{:type :table :dimension-id uuid-1 :target [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} 123]}]]
      (is (= 123 (lib-metric.dimension/resolve-dimension-to-field-id dimensions mappings uuid-1))))))

(deftest ^:parallel resolve-dimension-to-field-id-throws-for-orphaned-test
  (testing "throws for orphaned dimension"
    (let [dimensions [{:id uuid-1 :name "Dimension 1" :status :status/orphaned}]
          mappings   [{:type :table :dimension-id uuid-1 :target [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} 123]}]]
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                            #"Cannot use orphaned dimension"
                            (lib-metric.dimension/resolve-dimension-to-field-id dimensions mappings uuid-1))))))

(deftest ^:parallel resolve-dimension-to-field-id-throws-for-missing-dimension-test
  (testing "throws for missing dimension"
    (let [dimensions []
          mappings   [{:type :table :dimension-id uuid-1 :target [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd"} 123]}]]
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                            #"Dimension not found"
                            (lib-metric.dimension/resolve-dimension-to-field-id dimensions mappings uuid-1))))))

(deftest ^:parallel resolve-dimension-to-field-id-throws-for-missing-mapping-test
  (testing "throws for missing mapping"
    (let [dimensions [{:id uuid-1 :name "Dimension 1" :status "status/active"}]
          mappings   []]
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                            #"Dimension mapping not found"
                            (lib-metric.dimension/resolve-dimension-to-field-id dimensions mappings uuid-1))))))

(deftest ^:parallel resolve-dimension-to-field-id-throws-for-unresolvable-target-test
  (testing "throws when target cannot be resolved to field ID"
    (let [dimensions [{:id uuid-1 :name "Dimension 1" :status "status/active"}]
          mappings   [{:type :table :dimension-id uuid-1 :target [:field {:lib/uuid "dddddddd-dddd-dddd-dddd-dddddddddddd", :base-type :type/Text} "field_name"]}]]
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                            #"Cannot resolve dimension target to field ID"
                            (lib-metric.dimension/resolve-dimension-to-field-id dimensions mappings uuid-1))))))

;;; -------------------------------------------------- Normalization --------------------------------------------------

(deftest ^:parallel normalize-persisted-dimension-test
  (testing "normalizes string enum values from JSON round-trip"
    (let [raw        {:id               "dim-1"
                      :name             "category"
                      :status           "status/active"
                      :has-field-values "search"
                      :default-temporal-unit "week"
                      :sources          [{:type "field" :field-id 42}]}
          normalized (lib-metric.dimension/normalize-persisted-dimension raw)]
      (is (= :status/active (:status normalized)))
      (is (= :search (:has-field-values normalized)))
      (is (= :week (:default-temporal-unit normalized)))
      (is (= :field (get-in normalized [:sources 0 :type])))))
  (testing "leaves already-keywordized values unchanged"
    (let [dim        {:id "dim-2" :name "col" :status :status/active :has-field-values :list}
          normalized (lib-metric.dimension/normalize-persisted-dimension dim)]
      (is (= :status/active (:status normalized)))
      (is (= :list (:has-field-values normalized)))))
  (testing "no-op when optional fields are absent"
    (let [dim {:id "dim-3" :name "col"}]
      (is (= dim (lib-metric.dimension/normalize-persisted-dimension dim))))))

;;; -------------------------------------------------- group-by-source --------------------------------------------------

(deftest ^:parallel group-by-source-empty-input-test
  (is (= [] (lib-metric.dimension/group-by-source []))))

(deftest ^:parallel group-by-source-single-dimension-test
  (let [dim {:id "d1" :sources [{:type :field :field-id 1}]}]
    (is (= [[dim]] (lib-metric.dimension/group-by-source [dim])))))

(deftest ^:parallel group-by-source-shared-source-groups-together-test
  (let [dim-a {:id "a" :sources [{:type :field :field-id 1}]}
        dim-b {:id "b" :sources [{:type :field :field-id 1}]}]
    (is (= [[dim-a dim-b]]
           (lib-metric.dimension/group-by-source [dim-a dim-b])))))

(deftest ^:parallel group-by-source-disjoint-sources-separate-test
  (let [dim-a {:id "a" :sources [{:type :field :field-id 1}]}
        dim-b {:id "b" :sources [{:type :field :field-id 2}]}]
    (is (= #{#{"a"} #{"b"}}
           (set (map (fn [g] (set (map :id g)))
                     (lib-metric.dimension/group-by-source [dim-a dim-b])))))))

(deftest ^:parallel group-by-source-transitive-grouping-test
  (testing "A shares source 1 with B, B shares source 2 with C → all three in one group"
    (let [dim-a {:id "a" :sources [{:type :field :field-id 1}]}
          dim-b {:id "b" :sources [{:type :field :field-id 1} {:type :field :field-id 2}]}
          dim-c {:id "c" :sources [{:type :field :field-id 2}]}]
      (is (= #{#{"a" "b" "c"}}
             (set (map (fn [g] (set (map :id g)))
                       (lib-metric.dimension/group-by-source [dim-a dim-b dim-c]))))))))

(deftest ^:parallel group-by-source-deduplicates-by-id-test
  (let [dim-1a {:id "d1" :display-name "Version A" :sources [{:type :field :field-id 1}]}
        dim-1b {:id "d1" :display-name "Version B" :sources [{:type :field :field-id 1}]}
        groups (lib-metric.dimension/group-by-source [dim-1a dim-1b])]
    (is (= 1 (count groups)))
    (is (= 1 (count (first groups))))
    (is (= "Version A" (:display-name (ffirst groups))))))

(deftest ^:parallel group-by-source-no-sources-get-own-group-test
  (let [dim-a {:id "a" :sources [{:type :field :field-id 1}]}
        dim-b {:id "b"}
        dim-c {:id "c" :sources []}
        groups (lib-metric.dimension/group-by-source [dim-a dim-b dim-c])]
    (is (= 3 (count groups)))))

(deftest ^:parallel group-by-source-multiple-sources-test
  (testing "dimension with multiple sources is grouped with all that share any source"
    (let [dim-a {:id "a" :sources [{:type :field :field-id 1}]}
          dim-b {:id "b" :sources [{:type :field :field-id 2}]}
          dim-c {:id "c" :sources [{:type :field :field-id 1} {:type :field :field-id 2}]}]
      (is (= #{#{"a" "b" "c"}}
             (set (map (fn [g] (set (map :id g)))
                       (lib-metric.dimension/group-by-source [dim-a dim-b dim-c]))))))))
