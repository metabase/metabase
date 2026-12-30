(ns metabase.lib.js-test
  (:require
   ["dayjs" :as dayjs]
   [clojure.test :refer [are deftest is testing]]
   [goog.object :as gobject]
   [medley.core :as m]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.field.util :as lib.field.util]
   [metabase.lib.js :as lib.js]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.test-runner.assert-exprs.approximately-equal]
   [metabase.test.util.js :as test.js]
   [metabase.util.malli.registry :as mr]
   [metabase.util.time.impl :as u.time.impl]))

(comment metabase.test-runner.assert-exprs.approximately-equal/keep-me)

(deftest ^:parallel format-relative-date-range-defaults-start-of-week-test
  (is (string? (lib.js/format-relative-date-range 0 "week" nil nil #js {}))))

(deftest ^:synchronized format-relative-date-range-uses-start-of-week-test
  (with-redefs [u.time.impl/now (fn [] (dayjs "2023-01-01T12:00:00"))]
    (is (= "Jan 1–7, 2023"
           (lib.js/format-relative-date-range 0 "week" nil nil #js {"start-of-week" "sunday"})))
    (is (= "Dec 26, 2022 – Jan 1, 2023"
           (lib.js/format-relative-date-range 0 "week" nil nil #js {"start-of-week" "monday"})))))

(deftest ^:parallel query=-test
  (doseq [q1 [nil js/undefined]
          q2 [nil js/undefined]]
    (is (lib.js/query= q1 q2))))

(deftest ^:parallel query=-test-2
  (testing "explicit fields vs. implied fields"
    (let [q1 #js {"type"  "query"
                  "query" #js {"source-table" 1}}
          q2 #js {"type"  "query"
                  "query" #js {"source-table" 1
                               "fields" #js [#js ["field" 1 nil]
                                             #js ["field" 2 nil]
                                             #js ["field" 3 nil]
                                             #js ["field" 4 nil]
                                             #js ["field" 4 nil] ; duplicates are okay
                                             #js ["field" 4 nil]
                                             #js ["field" 5 nil]
                                             #js ["field" 6 nil]
                                             #js ["field" 7 nil]]}}
          ;; Note that the order is not relevant; they get grouped.
          ;; Duplicates are okay, and are tracked.
          field-ids #js [1 2 6 7 3 5 4 4 4]]
      (is (not (lib.js/query= q1 q2))
          "the field-ids must be provided to populate q1")
      (is (lib.js/query= q1 q1 field-ids))
      (is (not (lib.js/query= q1 q2 (conj (vec field-ids) 2)))
          "duplicates are tracked, so an extra dupe breaks it"))))

(deftest ^:parallel query=-test-3
  (testing "missing and extra fields"
    (let [q1 #js {"type"  "query"
                  "query" #js {"source-table" 1
                               "fields" #js [#js ["field" 1 nil]
                                             #js ["field" 2 nil]]}}

          ;; Same fields, different order.
          q2 #js {"type"  "query"
                  "query" #js {"source-table" 1
                               "fields" #js [#js ["field" 2 nil]
                                             #js ["field" 1 nil]]}}
          ;; Different fields
          q3 #js {"type"  "query"
                  "query" #js {"source-table" 1
                               "fields" #js [#js ["field" 3 nil]
                                             #js ["field" 1 nil]]}}]
      (is (lib.js/query= q1 q2))
      (is (not (lib.js/query= q1 q3)))
      (is (not (lib.js/query= q2 q3))))))

(deftest ^:parallel query=-test-4
  (testing "lib/uuids are ignored for query="
    (testing "sanity check: legacy queries should be equal"
      (let [q1 #js {"type"  "query"
                    "query" #js {"source-table" 1
                                 "aggregation"  #js [#js ["count"]]
                                 "breakout"     #js [#js ["field" 3 nil]]
                                 "expressions"  #js {"some_expr" #js ["field" 12 nil]}}}
            q2 #js {"type"  "query"
                    "query" #js {"source-table" 1
                                 "aggregation"  #js [#js ["count"]]
                                 "breakout"     #js [#js ["field" 3 nil]]
                                 "expressions"  #js {"some_expr" #js ["field" 12 nil]}}}]
        (is (lib.js/query= q1 q2))))
    (testing "on MBQL 5 queries"
      (let [q1 (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                   (lib/expression "some_expr" (lib/+ (meta/field-metadata :orders :subtotal) 1))
                   (lib/aggregate (lib/count))
                   (lib/breakout (meta/field-metadata :products :category)))
            q2 (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                   (lib/expression "some_expr" (lib/+ (meta/field-metadata :orders :subtotal) 1))
                   (lib/aggregate (lib/count))
                   (lib/breakout (meta/field-metadata :products :category)))]
        (is (lib.js/query= q1 q2))))))

(deftype FakeJoin [guts]
  Object
  (raw [_this] guts))

(deftest ^:parallel query=-unwrapping-test
  (testing "JS wrapper types like Join get unwrapped"
    ;; This doesn't use the real Join classes, just pretends it has one.
    (let [join         #js {"alias" "Products"
                            "condition" #js ["=" #js ["field" 7 nil] #js ["field" 19 nil]]}
          join-class   (FakeJoin. join)
          basic-query  #js {"type"  "query"
                            "query" #js {"joins" #js [join]}}
          classy-query #js {"type"  "query"
                            "query" #js {"joins" #js [join-class]}}]
      (is (not= join join-class))
      (is (not= (js->clj join) (js->clj join-class)))
      (is (lib.js/query= basic-query classy-query)))))

(defn- query-with-field-opts [opts]
  #js {"type" "query"
       "query" #js {"source-table" 1
                    "filter" #js ["=" #js ["field" 12 opts] 7]}})

(deftest ^:parallel query=-field-types-test
  (testing "equal field types are equal"
    (is (lib.js/query= (query-with-field-opts #js {"base-type" "type/Text"})
                       (query-with-field-opts #js {"base-type" "type/Text"})))
    (is (lib.js/query= (query-with-field-opts #js {"effective-type" "type/Float"})
                       (query-with-field-opts #js {"effective-type" "type/Float"}))))
  (testing "mismatched field types are not equal"
    (is (not (lib.js/query= (query-with-field-opts #js {"base-type" "type/Text"})
                            (query-with-field-opts #js {"base-type" "type/Float"}))))
    (is (not (lib.js/query= (query-with-field-opts #js {"effective-type" "type/Text"})
                            (query-with-field-opts #js {"effective-type" "type/Float"})))))
  (testing "missing field types are equal"
    (is (lib.js/query= (query-with-field-opts #js {"base-type" "type/Text"})
                       (query-with-field-opts #js {})))
    (is (lib.js/query= (query-with-field-opts #js {})
                       (query-with-field-opts #js {"base-type" "type/Text"})))
    (is (lib.js/query= (query-with-field-opts #js {"effective-type" "type/Text"})
                       (query-with-field-opts nil)))
    (is (lib.js/query= (query-with-field-opts #js {})
                       (query-with-field-opts #js {"effective-type" "type/Text"})))
    (is (lib.js/query= (query-with-field-opts #js {})
                       (query-with-field-opts nil)))))

(deftest ^:parallel available-join-strategies-test
  (testing "available-join-strategies returns an array of opaque strategy objects (#32089)"
    (let [strategies (lib.js/available-join-strategies (lib.tu/query-with-join) -1)]
      (is (array? strategies))
      (is (= [{:lib/type :option/join.strategy, :strategy :left-join, :default true}
              {:lib/type :option/join.strategy, :strategy :right-join}
              {:lib/type :option/join.strategy, :strategy :inner-join}]
             (vec strategies))))))

(defn- add-undefined-params
  "This simulates the FE setting some parameters to js/undefined."
  [template-tags]
  (doseq [tag template-tags]
    (doto tag
      (gobject/add "options" js/undefined)
      (gobject/add "default" js/undefined)))
  template-tags)

(deftest ^:parallel template-tags-test
  (testing "Snippets in template tags round trip correctly (#33546)"
    (let [db       meta/database
          snippets [{:type         :snippet
                     :name         "snippet: my snippet"
                     :id           "fd5e96f7-08f8-486b-9919-b2ab72857db4"
                     :display-name "Snippet: My Snippet"
                     :snippet-name "my snippet"
                     :snippet-id   1}]
          query    (lib.js/with-template-tags
                     (lib.js/native-query (:id db) meta/metadata-provider "select * from foo {{snippet: my snippet}}")
                     (add-undefined-params (clj->js snippets)))]
      (is (= snippets
             (get-in query [:stages 0 :template-tags])))
      (is (test.js/= (clj->js snippets)
                     (lib.js/template-tags query))))))

(deftest ^:parallel template-tags-preserve-order-test
  (let [tags (mapv (fn [i]
                     {:name         (str "template_tag_" i)
                      :display-name (str "Template Tag " i)
                      :type         :number})
                   (range 10))
        expected-order ["template_tag_0"
                        "template_tag_1"
                        "template_tag_2"
                        "template_tag_3"
                        "template_tag_4"
                        "template_tag_5"
                        "template_tag_6"
                        "template_tag_7"
                        "template_tag_8"
                        "template_tag_9"]]
    (is (= expected-order
           (mapv :name tags)))
    (let [roundtripped-tags (-> tags
                                (#'lib.js/template-tags-cljs->js)
                                (#'lib.js/template-tags-js->cljs))]
      (is (= expected-order
             (mapv :name roundtripped-tags))))))

(deftest ^:parallel template-tags-js->cljs-test
  (testing "Should convert tag keys and types to keywords"
    (is (= [{:name "tag", :display-name "Tag", :type :number, :widget-type :number/=}]
           (#'lib.js/template-tags-js->cljs
            #js [#js {"name" "tag", "display-name" "Tag", "type" "number", "widget-type" "number/="}])))))

(deftest ^:parallel native-only-query?-test
  (let [native-query (lib.js/native-query (:id meta/database) meta/metadata-provider "select 1")]
    (testing "a single native stage"
      (is (true? (lib.js/native-only-query? native-query))))
    (testing "MBQL stages after a native first stage"
      (is (false? (lib.js/native-only-query? (lib/append-stage native-query)))))
    (testing "an MBQL query"
      (is (false? (lib.js/native-only-query? (lib.tu/venues-query)))))))

(deftest ^:parallel has-native-stage?-test
  (let [native-query (lib.js/native-query (:id meta/database) meta/metadata-provider "select 1")]
    (testing "a native query"
      (is (true? (lib.js/has-native-stage? native-query))))
    (testing "MBQL stages after a native first stage"
      (is (true? (lib.js/has-native-stage? (lib/append-stage native-query)))))
    (testing "a native stage inside a join of an MBQL query"
      (let [query (lib/query meta/metadata-provider
                             {:database (meta/id)
                              :type     :query
                              :query    {:source-table (meta/id :venues)
                                         :joins        [{:alias        "J"
                                                         :source-query {:native "select 1 as M"}
                                                         :condition    [:=
                                                                        [:field (meta/id :venues :id) nil]
                                                                        [:field "M" {:base-type  :type/Integer
                                                                                     :join-alias "J"}]]}]}})]
        (is (true? (lib.js/has-native-stage? query)))))
    (testing "an MBQL query"
      (is (false? (lib.js/has-native-stage? (lib.tu/venues-query)))))
    (testing "a query on top of a saved native question"
      (is (false? (lib.js/has-native-stage? (lib.tu/query-with-source-card)))))))

(deftest ^:parallel column-metadata?-test
  (is (true? (lib.js/column-metadata? (meta/field-metadata :venues :id))))
  (is (false? (lib.js/column-metadata? 1))))

(deftest ^:parallel cljs-key->js-key-test
  (is (= "isManyPks"
         (#'lib.js/cljs-key->js-key :many-pks?))))

(deftest ^:parallel string-filter-clauses-test
  (doseq [tag                          [:contains :starts-with :ends-with :does-not-contain]
          opts                         [{} {:case-sensitive false}]
          :let [field    [:field {} (meta/id :venues :name)]
                js-field #js ["field" (meta/id :venues :name) #js {"base-type" "type/Text"}]]
          [label legacy-expr exp-form] [["binary"
                                         (apply array (name tag) js-field "hotel"
                                                (when (seq opts) [(clj->js opts)]))
                                         [tag opts field "hotel"]]
                                        ["varargs"
                                         #js [(name tag) (clj->js opts) js-field "hotel" "motel"]
                                         [tag opts field "hotel" "motel"]]]]
    (testing (str tag " in " label " form with" (when (empty? opts) "out") " options")
      (let [legacy-query      #js {:type  "query"
                                   :query #js {:source_table (meta/id :venues)
                                               :filter       legacy-expr}}
            query             (lib.js/query (meta/id) meta/metadata-provider legacy-query)]
        (is (=? {:lib/type :mbql/query
                 :stages [{:lib/type     :mbql.stage/mbql
                           :filters      [exp-form]
                           :source-table (meta/id :venues)}]}
                query))))))

(deftest ^:parallel expression-parts-percentile-type-test
  (testing "the expression editor gets :percentile-type, so it can print the \"discrete\" argument"
    (let [query    (lib/query meta/metadata-provider (meta/table-metadata :venues))
          price    (meta/field-metadata :venues :price)
          discrete #(lib/update-options % assoc :percentile-type :discrete)]
      (doseq [[label clause] [["median" (lib/median price)]
                              ["percentile" (lib/percentile price 0.9)]]]
        (testing label
          (is (= {"percentile-type" "discrete"}
                 (js->clj (.-options (lib.js/expression-parts query -1 (discrete clause))))))
          (is (= {}
                 (js->clj (.-options (lib.js/expression-parts query -1 clause))))))))))

(deftest ^:parallel filter-drill-details-test
  (testing ":value field on the filter drill"
    (testing "returns directly for most values"
      (is (=? 7
              (.-value (lib.js/filter-drill-details {:value 7}))))
      (is (=? "some string"
              (.-value (lib.js/filter-drill-details {:value "some string"})))))
    (testing "converts :null keyword used by drill-thrus back to JS null"
      (is (=? nil
              (.-value (lib.js/filter-drill-details {:value :null})))))))

(deftest ^:parallel legacy-ref-test
  (let [query (lib/query meta/metadata-provider (meta/table-metadata :venues))
        array-checker #(when (array? %) (js->clj %))
        to-legacy-refs (comp array-checker #(lib.js/legacy-ref query -1 %))]
    (testing "field refs come with options"
      (is (= [["field" (meta/id :venues :id) {"base-type" "type/BigInteger"}]
              ["field" (meta/id :venues :name) {"base-type" "type/Text"}]
              ["field" (meta/id :venues :category-id) {"base-type" "type/Integer"}]
              ["field" (meta/id :venues :latitude) {"base-type" "type/Float"}]
              ["field" (meta/id :venues :longitude) {"base-type" "type/Float"}]
              ["field" (meta/id :venues :price) {"base-type" "type/Integer"}]]
             (->> query lib/returned-columns (map to-legacy-refs)))))
    (testing "aggregation references (#37698)"
      (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                      (lib/aggregate (lib/sum (meta/field-metadata :venues :price)))
                      ;; The display-name set here gets lost when the corresponding column
                      ;; is converted to a ref. Currently there is no option that would
                      ;; survive the aggregation -> column -> ref -> legacy ref conversion
                      ;; (cf. column-metadata->aggregation-ref and options->legacy-MBQL).
                      #_(lib/aggregate (lib.options/update-options (lib/avg (meta/field-metadata :venues :price))
                                                                   assoc :display-name "avg price")))]
        (is (= [["aggregation" 0]
                ;; add this back when the second aggregation is added back
                #_["aggregation-options" ["aggregation 1"] {"display-name" "avg price"}]]
               (map (comp array-checker #(lib.js/legacy-ref query -1 %))
                    (lib.js/returned-columns query -1))))))))

(deftest ^:parallel expression-clause-normalization-test
  (are [x y] (do
               (is (mr/validate :metabase.lib.schema.expression/expression y))
               (is (=? x y)))

    [:time-interval {} [:field {} int?] :current :day]
    (lib.js/expression-clause "time-interval" [(meta/field-metadata :products :created-at) "current" "day"] nil)

    [:time-interval {} [:field {} int?] 10 :day]
    (lib.js/expression-clause "time-interval" [(meta/field-metadata :products :created-at) 10 "day"] nil)

    [:relative-time-interval {} [:field {} int?] 10 :day 10 :month]
    (lib.js/expression-clause "relative-time-interval" [(meta/field-metadata :products :created-at) 10 "day" 10 "month"] nil)

    [:relative-datetime {} :current :day]
    (lib.js/expression-clause "relative-datetime" ["current" "day"] nil)

    [:relative-datetime {} 10 :day]
    (lib.js/expression-clause "relative-datetime" [10 "day"] nil)

    [:interval {} 10 :day]
    (lib.js/expression-clause "interval" [10 "day"] nil)

    [:datetime-add {} [:field {} int?] 10 :day]
    (lib.js/expression-clause "datetime-add" [(meta/field-metadata :products :created-at) 10 "day"] nil)

    [:datetime-subtract {} [:field {} int?] 10 :day]
    (lib.js/expression-clause "datetime-subtract" [(meta/field-metadata :products :created-at) 10 "day"] nil)

    [:get-week {} [:field {} int?] :iso]
    (lib.js/expression-clause "get-week" [(meta/field-metadata :products :created-at) "iso"] nil)

    [:get-week {} [:field {} int?]]
    (lib.js/expression-clause "get-week" [(meta/field-metadata :products :created-at)] nil)

    [:get-day-of-week {} [:field {} int?] :iso]
    (lib.js/expression-clause "get-day-of-week" [(meta/field-metadata :products :created-at) "iso"] nil)

    [:get-day-of-week {} [:field {} int?]]
    (lib.js/expression-clause "get-day-of-week" [(meta/field-metadata :products :created-at)] nil)

    [:temporal-extract {} [:field {} int?] :day-of-week]
    (lib.js/expression-clause "temporal-extract" [(meta/field-metadata :products :created-at) "day-of-week"] nil)

    [:temporal-extract {} [:field {} int?] :day-of-week :iso]
    (lib.js/expression-clause "temporal-extract" [(meta/field-metadata :products :created-at) "day-of-week" "iso"] nil)

    [:during {} [:field {} int?] "2024-12-05T22:13:54" :minute]
    (lib.js/expression-clause "during" [(meta/field-metadata :products :created-at) "2024-12-05T22:13:54" "minute"] nil)

    [:datetime-diff {} [:field {} int?] [:field {} int?] :day]
    (lib.js/expression-clause "datetime-diff" [(meta/field-metadata :products :created-at) (meta/field-metadata :products :created-at) "day"] nil))
  (testing "normalizes recursively"
    (is (=?
         [:time-interval {} [:field {} int?]
          [:interval {} 10 :day]
          :day]
         (lib.js/expression-clause "time-interval" [(meta/field-metadata :products :created-at)
                                                    (lib.js/expression-clause "interval" [10 "day"] nil) "day"] nil)))))

(defn- js= [a b]
  (cond
    ;; Compare objects recursively for each key. If either object contains keys the other does not, that's false.
    (and (object? a) (object? b))
    (and (every? (fn [k] (and (gobject/containsKey b k)
                              (js= (gobject/get a k) (gobject/get b k))))
                 (js-keys a))
         (every? (fn [k] (gobject/containsKey a k))
                 (js-keys b)))

    ;; Compare arrays by length and then pairwise recursively.
    (and (array? a) (array? b))
    (and (= (count a) (count b))
         (every? boolean (map js= (seq a) (seq b))))

    ;; Default to Clojure's = which will compare strings, numbers, Clojure values, etc.
    ;; That will return false for mismatched types as well.
    :else (= a b)))

(deftest ^:parallel js=-metatest
  (testing "check js= works correctly (who tests the tests?)"
    (testing "should be true"
      (are [a b] (= true (js= a b))
        7 7
        0 0
        -1 -1
        nil nil
        js/undefined nil
        nil js/undefined
        "foo" "foo"
        true true
        false false

        ;; Objects
        #js {:foo "bar"}
        #js {:foo "bar"}
        #js {:foo "bar", :baz "quux"}
        #js {:foo "bar", :baz "quux"}
        ;; Arrays
        #js ["foo" #js [1 2 3]]
        #js ["foo" #js [1 2 3]]
        ;; Nesting
        #js [#js {:foo "bar", :baz #js [4 5]}, #js [1 2 3]]
        #js [#js {:foo "bar", :baz #js [4 5]}, #js [1 2 3]]))
    (testing "should be false"
      (are [a b] (= false (js= a b))
        7 8
        0 1
        -1 1
        nil {}
        "foo" "bar"
        true false
        false 7

        ;; Objects
        #js {:foo "bar"} #js {:foo "baz"} ; Different value
        #js {:foo "bar"} #js {}           ; Missing an a key in b
        #js {}           #js {:foo "bar"} ; Missing a b key in a
        #js {:foo nil}   #js {}           ; Missing is not the same as present-but-nil
        #js {}           #js {:foo nil}   ; And likewise in reverse

        ;; Arrays
        #js ["foo" "bar"] #js ["foo" "baz"] ; Different values
        #js ["foo" "bar"] #js ["foo"]       ; Different lengths
        #js ["foo"]       #js ["foo" "bar"]

        ;; Nesting
        #js [#js {:foo "bar", :baz #js [4 5 6]}, #js [1 2 3]]
        #js [#js {:foo "bar", :baz #js [4 5]}, #js [1 2 3]]))))

(deftest ^:parallel display-info-test
  (let [query    (lib/query meta/metadata-provider (meta/table-metadata :orders))
        by-name  (m/index-by :name (lib/visible-columns query))
        discount (by-name "DISCOUNT")]
    (testing "description is present in the display-info for a column"
      (is (= (:description discount)
             (.-description (lib.js/display-info query -1 discount))))
      (testing "but if missing from the input, it's missing from the display-info"
        (let [di (lib.js/display-info query -1 (dissoc discount :fingerprint))]
          (is (not (gobject/containsKey di "description"))))))
    (testing "fingerprint is included in display-info"
      (let [query      (lib/query meta/metadata-provider (meta/table-metadata :orders))
            by-dca     (m/index-by :lib/desired-column-alias
                                   (into []
                                         (lib.field.util/add-source-and-desired-aliases-xform query)
                                         (lib/visible-columns query)))
            discount   (by-dca "DISCOUNT")
            vendor     (by-dca "PRODUCTS__via__PRODUCT_ID__VENDOR")
            created-at (by-dca "CREATED_AT")]
        (testing "for number columns"
          (is (js= #js {:global #js {:distinctCount 479
                                     :nil%          0.898}
                        :type   #js {"type/Number" #js {:avg 5.161009803921569
                                                        :min 0.17
                                                        :max 61.7
                                                        :q1  2.978591571097236
                                                        :q3  7.337323315325942
                                                        :sd  3.053736975739119}}}
                   (.-fingerprint (lib.js/display-info query -1 discount)))))
        (testing "for string columns"
          (is (js= #js {:global #js {:distinctCount 200
                                     :nil%          0}
                        :type   #js {"type/Text" #js {:percentJson   0
                                                      :percentUrl    0
                                                      :percentEmail  0
                                                      :percentState  0
                                                      :averageLength 20.6}}}
                   (.-fingerprint (lib.js/display-info query -1 vendor)))))
        (testing "for datetime columns"
          (is (js= #js {:global #js {:distinctCount 10000
                                     :nil%          0}
                        :type   #js {"type/DateTime" #js {:earliest "2016-04-30T18:56:13.352Z"
                                                          :latest   "2020-04-19T14:07:15.657Z"}}}
                   (.-fingerprint (lib.js/display-info query -1 created-at)))))
        (testing "unless it's missing in the input"
          (let [di (lib.js/display-info query -1 (dissoc discount :fingerprint))]
            (is (not (gobject/containsKey di "fingerprint")))))))))

(deftest ^:parallel returned-columns-unique-names-test
  (testing "returned-columns should ensure the :name fields are unique (#37517)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/join (lib/join-clause (meta/table-metadata :orders)
                                               [(lib/= (meta/field-metadata :orders :id)
                                                       (lib/with-join-alias (meta/field-metadata :orders :id)
                                                                            "Orders"))])))]
      (is (= #{1}
             (->> (lib.js/returned-columns query -1)
                  (map :name)
                  frequencies
                  vals
                  set))))))

(deftest ^:parallel diagnose-expression-test
  (let [exprs (update-vals {"a" 1
                            "c" [:+ 0 1]
                            "b" [:+ [:expression "a"] [:expression "c"]]
                            "x" [:+ [:expression "b"] 1]
                            "s" [:+ [:expression "a"] [:expression "b"] [:expression "c"]]}
                           lib.convert/->mbql5)
        query (reduce-kv (fn [query expr-name expr]
                           (lib/expression query 0 expr-name expr))
                         (lib.tu/venues-query)
                         exprs)
        c-pos (some (fn [[i e]]
                      (when (= (-> e lib.options/options :lib/expression-name) "c")
                        i))
                    (m/indexed (lib/expressions query)))]
    (testing "correct expression are accepted silently"
      (are [mode expr] (nil? (lib.js/diagnose-expression query 0 mode expr js/undefined))
        "expression"  (lib/* (meta/field-metadata :venues :price) 100)
        "aggregation" (lib/sum (meta/field-metadata :venues :price))
        "filter"      (lib/=  (meta/field-metadata :venues :price) 3)))
    (testing "type errors are reported"
      (are [mode expr] (-> (lib.js/diagnose-expression query 0 mode expr js/undefined)
                           .-message
                           string?)
        "expression"  (lib/* (meta/field-metadata :people :address) 100)))
    (testing "circular definition"
      (is (= "Cycle detected: c → x → b → c"
             (-> (lib.js/diagnose-expression
                  query 0 "expression"  (lib/+ (lib/expression-ref query "x") 1) c-pos)
                 .-message))))))

;; TODO: This wants `=?` to work on JS values. See https://github.com/metabase/hawk/issues/24
(deftest ^:parallel as-returned-test
  (testing `as-returned
    (let [simple-query  (lib/query meta/metadata-provider (meta/table-metadata :orders))
          ;; Two-stage query with no aggregations in second stage.
          base          (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                            (lib/aggregate (lib/count))
                            (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :month)))
          base-cols     (lib/returned-columns base)
          two-stage     (-> base
                            lib/append-stage
                            (lib/filter (lib/> (m/find-first #(= (:name "count") %) base-cols)
                                               100)))
          two-stage-agg (lib/aggregate two-stage (lib/count))]
      (testing "does not change a query with no aggregations or breakouts"
        (doseq [stage [0 -1]]
          (let [obj (lib.js/as-returned simple-query stage nil)]
            (is (=? simple-query (.-query obj)))
            (is (=? stage        (.-stageIndex obj)))))
        (testing "in the target stage"
          (doseq [stage [1 -1]]
            (let [obj (lib.js/as-returned two-stage stage nil)]
              (is (=? two-stage (.-query obj)))
              (is (=? stage     (.-stageIndex obj)))))))
      (testing "uses an existing later stage if it exists"
        (let [obj (lib.js/as-returned two-stage 0 nil)]
          (is (=? two-stage (.-query obj)))
          (is (=? 1         (.-stageIndex obj))))
        (let [obj   (lib.js/as-returned two-stage-agg 0 nil)]
          (is (=? two-stage-agg (.-query obj)))
          (is (=? 1             (.-stageIndex obj)))))
      (testing "appends a new stage if necessary"
        (let [obj (lib.js/as-returned two-stage-agg 1 nil)]
          (is (=? (lib/append-stage two-stage-agg)
                  (.-query obj)))
          (is (=? -1 (.-stageIndex obj)))))
      (testing "only breakouts"
        (let [brk-only  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                            (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :month)))
              two-stage (-> brk-only
                            lib/append-stage
                            (lib/filter (lib/> (first (lib/returned-columns brk-only)) 100)))]
          (testing "uses an existing later stage if it exists"
            (let [obj (lib.js/as-returned two-stage 0 nil)]
              (is (=? two-stage (.-query obj)))
              (is (=? 1         (.-stageIndex obj)))))
          (testing "appends a new stage if necessary"
            (let [obj (lib.js/as-returned brk-only 0 nil)]
              (is (=? (lib/append-stage brk-only)
                      (.-query obj)))
              (is (=? -1 (.-stageIndex obj)))))))
      (testing "only aggregations"
        (let [agg-only  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                            (lib/aggregate (lib/count)))
              two-stage (-> agg-only
                            lib/append-stage
                            (lib/filter (lib/> (first (lib/returned-columns agg-only)) 100)))]
          (testing "uses an existing later stage if it exists"
            (let [obj (lib.js/as-returned two-stage 0 nil)]
              (is (=? two-stage (.-query obj)))
              (is (=? 1         (.-stageIndex obj)))))
          (testing "appends a new stage if necessary"
            (let [obj (lib.js/as-returned agg-only 0 nil)]
              (is (=? (lib/append-stage agg-only)
                      (.-query obj)))
              (is (=? -1 (.-stageIndex obj))))))))))

(deftest ^:parallel display-info->js-test
  (testing "all data structures are converted correctly"
    (let [input        {:arr [:a {:inner true}]
                        :string  "passed"
                        :keyword :too
                        :value   nil}
          expected #js {:arr #js ["a" #js {:inner true}]
                        :string  "passed"
                        :keyword "too"
                        :value   nil}]
      (is (js= expected (lib.js/display-info->js input))))))

(deftest ^:parallel query-to-js-test
  (let [query    (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                     (lib/aggregate (lib/count))
                     lib/append-stage
                     (as-> $query (lib/filter $query (lib/> (first (lib/returned-columns $query)) 100))))
        js-query (lib.js/to-js-query query)
        ag-uuid (lib.options/uuid (first (lib/aggregations query 0)))
        filter-uuid (lib.options/uuid (first (lib/filters query)))
        field-uuid  (-> (first (lib/filters query))
                        (nth 2)
                        lib.options/uuid)]
    (testing "CLJS to JS"
      (is (js= #js {"database" (meta/id)
                    "lib/type" "mbql/query"
                    "stages"   #js [#js {"source-table" (meta/id :orders)
                                         "lib/type"     "mbql.stage/mbql"
                                         "aggregation"  #js [#js ["count" #js {"lib/uuid" ag-uuid}]]}
                                    #js {"lib/type" "mbql.stage/mbql"
                                         "filters"  #js [#js [">"
                                                              #js {"lib/uuid" filter-uuid}
                                                              #js ["field"
                                                                   #js {"effective-type" "type/Integer"
                                                                        "lib/uuid"       field-uuid
                                                                        "base-type"      "type/Integer"}
                                                                   "count"]
                                                              100]]}]}
               js-query)))
    (testing "JS to CLJS"
      (testing "MBQL 5"
        (is (= query
               (lib.js/from-js-query (:lib/metadata query) js-query))))
      (testing "Cache converted queries"
        (let [q1 (lib.js/from-js-query (:lib/metadata query) js-query)
              q2 (lib.js/from-js-query (:lib/metadata query) js-query)]
          (is (identical? q1 q2)))))))

(deftest ^:parallel from-js-query-preserve-database-id-test
  (is (=? {:lib/type :mbql/query,
           :stages   [{:lib/type :mbql.stage/mbql, :source-table 2}]
           :database 1}
          (lib.js/from-js-query
           (lib.js/metadataProvider 1 #js {})
           #js {:database 1, :type "query", :query #js {:source-table 2}}))))

(deftest ^:parallel query-equals-should-work-on-js-and-cljs-mbql-4-and-5
  (let [queries {"Cljs MBQL 4" {:database 1, :type :query, :query {:source-table 2}}
                 "JS MBQL 4"   #js {:database 1, :type :query, :query #js {:source-table 2}}
                 "Cljs MBQL 5" {:database 1, :lib/type :mbql/query, :stages [{:lib/type :mbql.stage/mbql, :source-table 2}]}
                 "JS MBQL 5"   #js {:database 1, "lib/type" :mbql/query, :stages #js [#js {"lib/type" :mbql.stage/mbql, :source-table 2}]}}]
    (doseq [[q1-type q1] queries
            [q2-type q2] queries]
      (testing (str "q1 = " q1-type ", q2 = " q2-type)
        (is (lib.js/query= q1 q2))))))

(deftest ^:parallel query=-legacy-vs-mbql5-test
  (let [mbql5  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                   (lib/expression "some_expr" (lib/+ (meta/field-metadata :orders :subtotal) 1))
                   (lib/filter (lib/> (meta/field-metadata :orders :total) 10))
                   (lib/aggregate (lib/count))
                   (lib/breakout (meta/field-metadata :orders :product-id))
                   (as-> query (lib/order-by query (lib/aggregation-ref query 0))))
        legacy #js {"database" (meta/id)
                    "type"     "query"
                    "query"    #js {"source-table" (meta/id :orders)
                                    "expressions"  #js {"some_expr" #js ["+" #js ["field" (meta/id :orders :subtotal) nil] 1]}
                                    "filter"       #js [">" #js ["field" (meta/id :orders :total) nil] 10]
                                    "aggregation"  #js [#js ["count"]]
                                    "breakout"     #js [#js ["field" (meta/id :orders :product-id) nil]]
                                    "order-by"     #js [#js ["asc" #js ["aggregation" 0]]]}}]
    (testing "a legacy query equals the same query in MBQL 5"
      (is (lib.js/query= mbql5 legacy))
      (is (lib.js/query= legacy mbql5)))
    (testing "a different filter value is a different query"
      (let [other (js/JSON.parse (js/JSON.stringify legacy))]
        (aset other "query" "filter" 2 11)
        (is (not (lib.js/query= mbql5 other)))
        (is (not (lib.js/query= other mbql5)))))))

(defn- mbql5-query-with-expression [expression-name]
  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
      (lib/expression expression-name (lib/+ (meta/field-metadata :orders :subtotal) 1))))

(deftest ^:parallel query=-expression-name-test
  (testing "renaming an expression makes a different query"
    (is (lib.js/query= (mbql5-query-with-expression "a")
                       (mbql5-query-with-expression "a")))
    (is (not (lib.js/query= (mbql5-query-with-expression "a")
                            (mbql5-query-with-expression "b"))))))

(deftest ^:parallel query=-mbql5-fields-test
  (let [query      (lib/query meta/metadata-provider (meta/table-metadata :venues))
        with-cols  (fn [& col-keys]
                     (lib/with-fields query (for [k col-keys]
                                              (meta/field-metadata :venues k))))]
    (testing "the order of :fields does not matter"
      (is (lib.js/query= (with-cols :id :name :price)
                         (with-cols :price :id :name))))
    (testing "different :fields"
      (is (not (lib.js/query= (with-cols :id :name)
                              (with-cols :id :price)))))
    (testing "a query without :fields defaults to field-ids"
      (let [ids (to-array (map #(meta/id :venues %) [:price :name :id]))]
        (is (not (lib.js/query= query (with-cols :id :name :price))))
        (is (lib.js/query= query (with-cols :id :name :price) ids))
        (is (not (lib.js/query= query (with-cols :id :name) ids)))))))

(deftest ^:parallel query=-invalid-clause-test
  (testing "queries that differ only in a clause that fails schema validation are not equal"
    (let [query-with-join-alias (fn [join-alias]
                                  #js {"type"  "query"
                                       "query" #js {"joins" #js [#js {"alias"     join-alias
                                                                      "condition" #js ["=" #js ["field" 7 nil] #js ["field" 19 nil]]}]}})]
      (is (lib.js/query= (query-with-join-alias "Products")
                         (query-with-join-alias "Products")))
      (is (not (lib.js/query= (query-with-join-alias "Products")
                              (query-with-join-alias "People")))))))

(deftest ^:parallel query=-native-test
  (let [native-query (fn [sql native-extras]
                       #js {"database" 1
                            "type"     "native"
                            "native"   (js/Object.assign #js {"query" sql} native-extras)})]
    (testing "no :template-tags is the same as empty :template-tags"
      (is (lib.js/query= (native-query "SELECT 1" #js {})
                         (native-query "SELECT 1" #js {"template-tags" #js {}})))
      (is (lib.js/query= (native-query "SELECT 1" #js {})
                         #js {"database" 1
                              "lib/type" "mbql/query"
                              "stages"   #js [#js {"lib/type" "mbql.stage/native", "native" "SELECT 1"}]})))
    (testing "different SQL"
      (is (not (lib.js/query= (native-query "SELECT 1" #js {})
                              (native-query "SELECT 2" #js {})))))
    (testing ":info is ignored"
      (let [with-info (native-query "SELECT 1" #js {})]
        (aset with-info "info" #js {"card-entity-id" "abc"})
        (is (lib.js/query= with-info (native-query "SELECT 1" #js {})))))))

(deftest ^:parallel card-metadata-test
  (let [mp   (lib.tu/metadata-provider-with-mock-cards)
        card (:orders (lib.tu/mock-cards))]
    (testing "returns metadata of card with given id"
      (is (=? {:lib/type :metadata/card
               :id       (:id card)
               :name     (:name card)}
              (lib.js/card-metadata mp (:id card)))))
    (testing "returns nil for unknown card id"
      (is (nil? (lib.js/card-metadata mp 999999))))))

(deftest ^:parallel database-metadata-test
  (let [database (lib.js/database-metadata meta/metadata-provider)]
    (testing "returns metadata of database"
      (is (=? {:lib/type :metadata/database
               :id       (meta/id)}
              database)))
    (testing "display info returns database name"
      (is (=? {:name        (:name database)
               :displayName (:name database)}
              (js->clj (lib.js/display-info (lib/query meta/metadata-provider (meta/table-metadata :orders))
                                            -1
                                            database)
                       :keywordize-keys true))))))

(deftest ^:parallel table-metadata-test
  (testing "returns metadata of table with given id"
    (is (=? {:lib/type :metadata/table
             :id       (meta/id :orders)}
            (lib.js/table-metadata meta/metadata-provider (meta/id :orders)))))
  (testing "returns nil for unknown table id"
    (is (nil? (lib.js/table-metadata meta/metadata-provider 999999)))))

(deftest ^:parallel primary-source-table-id-test
  (let [mp   (lib.tu/metadata-provider-with-mock-cards)
        card (:orders (lib.tu/mock-cards))]
    (testing "returns id of source table"
      (is (= (meta/id :orders)
             (lib.js/primary-source-table-id (lib/query mp (lib.metadata/table mp (meta/id :orders)))))))
    (testing "returns nil for source card"
      (is (nil? (lib.js/primary-source-table-id (lib/query mp (lib.metadata/card mp (:id card)))))))))

(deftest ^:parallel primary-source-card-id-test
  (let [mp   (lib.tu/metadata-provider-with-mock-cards)
        card (:orders (lib.tu/mock-cards))]
    (testing "returns id of source card"
      (is (= (:id card)
             (lib.js/primary-source-card-id (lib/query mp (lib.metadata/card mp (:id card)))))))
    (testing "returns nil for source table"
      (is (nil? (lib.js/primary-source-card-id (lib/query mp (lib.metadata/table mp (meta/id :orders)))))))))

(deftest ^:parallel legacy-column->type-info-test
  (testing "picks only base, effective, and semantic types as keywords"
    (is (= {:base-type      :type/Integer
            :effective-type :type/Integer
            :semantic-type  :type/PK}
           (lib.js/legacy-column->type-info #js {:id             1
                                                 :name           "ID"
                                                 :table_id       2
                                                 :base_type      "type/Integer"
                                                 :effective_type "type/Integer"
                                                 :semantic_type  "type/PK"}))))
  (testing "skips missing types"
    (is (= {:base-type :type/Text}
           (lib.js/legacy-column->type-info #js {:base_type "type/Text" :semantic_type nil}))))
  (testing "keeps Lib columns unchanged"
    (let [column (meta/field-metadata :orders :id)]
      (is (= column (lib.js/legacy-column->type-info column))))))

(deftest ^:parallel xray-cell-query-test
  (testing "returns the last stage filter as an MBQL 5 clause"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                    (lib/filter (lib/= (meta/field-metadata :venues :price) 2)))]
      (is (=? ["=" {"lib/uuid" string?}
               ["field" {"lib/uuid" string?, "base-type" "type/Integer"} (meta/id :venues :price)]
               2]
              (js->clj (lib.js/xray-cell-query query))))))
  (testing "combines several filters with :and"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                    (lib/filter (lib/= (meta/field-metadata :venues :price) 2))
                    (lib/filter (lib/> (meta/field-metadata :venues :id) 10)))]
      (is (=? ["and" {"lib/uuid" string?}
               ["=" {"lib/uuid" string?} ["field" map? (meta/id :venues :price)] 2]
               [">" {"lib/uuid" string?} ["field" map? (meta/id :venues :id)] 10]]
              (js->clj (lib.js/xray-cell-query query))))))
  (testing "reads the filters of the last stage"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                    (lib/filter (lib/= (meta/field-metadata :venues :price) 2))
                    lib/append-stage)]
      (is (nil? (lib.js/xray-cell-query query)))))
  (testing "returns nil without filter"
    (is (nil? (lib.js/xray-cell-query (lib/query meta/metadata-provider (meta/table-metadata :venues)))))))

(deftest ^:parallel same-clause?-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/aggregate (lib/count))
                  (lib/aggregate (lib/count))
                  (lib/aggregate (lib/sum (meta/field-metadata :venues :price))))
        [first-count second-count sum] (lib/aggregations query)]
    (testing "tells apart clauses that are otherwise equal"
      (is (true? (lib.js/same-clause? first-count first-count)))
      (is (false? (lib.js/same-clause? first-count second-count))))
    (testing "finds a clause again after another clause is removed"
      (let [[second-count' sum'] (lib/aggregations (lib/remove-clause query -1 first-count))]
        (is (true? (lib.js/same-clause? second-count second-count')))
        (is (true? (lib.js/same-clause? sum sum')))))
    (testing "a replaced clause is a different clause"
      (let [renamed (lib.js/with-expression-name sum "Total price")
            [_ _ sum'] (lib/aggregations (lib/replace-clause query -1 sum renamed))]
        (is (false? (lib.js/same-clause? sum sum')))))))

(deftest ^:parallel parameter-field-info-test
  (let [mp (lib.tu/merged-mock-metadata-provider
            meta/metadata-provider
            {:fields [{:id (meta/id :categories :id), :name-field (meta/id :categories :name)}]})]
    (testing "FK searched by name Field of its target"
      (is (= {:id                     (meta/id :venues :category-id)
              :displayName            "Category ID"
              :searchFieldDisplayName "Name"
              :isString               false
              :isBoolean              false
              :isDate                 false
              :isNumeric              true
              :settings               nil
              :hasFieldValues         "none"
              :hasRemappedValues      true}
             (js->clj (lib.js/parameter-field-info mp (lib.metadata/field mp (meta/id :venues :category-id)))
                      :keywordize-keys true))))
    (testing "column without Field"
      (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                      (lib/expression "double price" (lib/* (meta/field-metadata :venues :price) 2)))
            expr  (m/find-first #(= "double price" (:name %)) (lib/visible-columns query))]
        (is (nil? (lib.js/parameter-field-info query expr)))))))

(deftest ^:parallel picker-info-test
  (let [query (lib/query meta/metadata-provider (meta/table-metadata :orders))]
    (testing "table returns its ID"
      (is (= {:id (meta/id :orders)}
             (js->clj (lib.js/picker-info query (meta/table-metadata :orders)) :keywordize-keys true))))
    (testing "card returns its ID"
      (let [card (:orders (lib.tu/mock-cards))]
        (is (= {:id (:id card)}
               (js->clj (lib.js/picker-info query card) :keywordize-keys true)))))))

(deftest ^:parallel picker-info-column-test
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                  (lib/expression "double total" (lib/* (meta/field-metadata :orders :total) 2)))
        cols  (lib/visible-columns query)
        total (m/find-first #(= "TOTAL" (:name %)) cols)
        expr  (m/find-first #(= "double total" (:name %)) cols)]
    (testing "column backed by Field returns its ID and table ID"
      (is (= {:id      (meta/id :orders :total)
              :tableId (meta/id :orders)}
             (js->clj (lib.js/picker-info query total) :keywordize-keys true))))
    (testing "expression column returns nil IDs"
      (is (= {:id nil, :tableId nil}
             (js->clj (lib.js/picker-info query expr) :keywordize-keys true))))))

(defn- metric-dataset-request
  "A `POST /api/metric/dataset` request body, as a plain JS object."
  ([source-uuid projection-uuid]
   (metric-dataset-request source-uuid projection-uuid source-uuid))

  ([source-uuid projection-uuid projection-source-uuid]
   (clj->js {"definition" {"expression"  ["metric" {"lib/uuid" source-uuid} 42]
                           "projections" [{"type"       "metric"
                                           "id"         42
                                           "lib/uuid"   projection-source-uuid
                                           "projection" [["dimension"
                                                          {"lib/uuid" projection-uuid, "temporal-unit" "month"}
                                                          "created-at"]]}]}})))

(defn- canonicalize-lib-uuids [x]
  (js->clj (lib.js/canonicalize-lib-uuids x)))

(deftest ^:parallel canonicalize-lib-uuids-test
  (testing "equivalent metric definitions with regenerated UUIDs get the same value"
    (is (= {"definition" {"expression"  ["metric" {"lib/uuid" "uuid-0"} 42]
                          "projections" [{"type"       "metric"
                                          "id"         42
                                          "lib/uuid"   "uuid-0"
                                          "projection" [["dimension"
                                                         {"lib/uuid" "uuid-1", "temporal-unit" "month"}
                                                         "created-at"]]}]}}
           (canonicalize-lib-uuids (metric-dataset-request "a" "b"))
           (canonicalize-lib-uuids (metric-dataset-request "c" "d")))))
  (testing "UUID relationships that identify source instances are preserved"
    (is (not= (canonicalize-lib-uuids (metric-dataset-request "a" "b"))
              (canonicalize-lib-uuids (metric-dataset-request "a" "b" "other-source")))))
  (testing "the result does not depend on key order"
    (is (= {"first"  {"lib/uuid" "uuid-0"}
            "second" {"lib/uuid" "uuid-1"}}
           (canonicalize-lib-uuids #js {"first"  #js {"lib/uuid" "a"}
                                        "second" #js {"lib/uuid" "b"}})
           (canonicalize-lib-uuids #js {"second" #js {"lib/uuid" "d"}
                                        "first"  #js {"lib/uuid" "c"}}))))
  (testing "args without UUIDs stay as they are"
    (let [request {"type" "internal", "fn" "audit", "args" [], "limit" nil, "cached" false}]
      (is (= request
             (canonicalize-lib-uuids (clj->js request)))))))

(deftest ^:parallel canonicalize-lib-uuids-query-test
  (letfn [(ordered-query [order-by-index]
            (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                            (lib/aggregate (lib/count))
                            (lib/aggregate (lib/sum (meta/field-metadata :orders :total))))]
              (-> query
                  (lib/order-by (nth (lib/orderable-columns query) order-by-index))
                  lib.js/to-js-query)))]
    (testing "a rebuilt query gets the same value"
      (let [query-1 (ordered-query 0)
            query-2 (ordered-query 0)]
        (is (not= (js->clj query-1)
                  (js->clj query-2)))
        (is (= (canonicalize-lib-uuids query-1)
               (canonicalize-lib-uuids query-2)))))
    (testing "queries whose references point at different clauses get different values"
      (is (not= (canonicalize-lib-uuids (ordered-query 0))
                (canonicalize-lib-uuids (ordered-query 1)))))))

(deftest ^:parallel canonicalize-lib-uuids-cache-test
  (let [request   (metric-dataset-request "a" "b")
        canonical (lib.js/canonicalize-lib-uuids request)]
    (testing "the args are left unchanged"
      (is (= (js->clj (metric-dataset-request "a" "b"))
             (js->clj request))))
    (testing "the same args object returns the same value"
      (is (identical? canonical
                      (lib.js/canonicalize-lib-uuids request))))))
