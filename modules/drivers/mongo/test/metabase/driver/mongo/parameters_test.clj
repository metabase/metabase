(ns ^:mb/driver-tests metabase.driver.mongo.parameters-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.driver.mongo.parameters-test]}
                                                            metabase.test.data/query          {:namespaces [metabase.driver.mongo.parameters-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.mongo.parameters-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver.mongo.parameters :as mongo.params]
   [metabase.driver.mongo.query-processor :as mongo.qp]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (org.bson.types ObjectId)))

(set! *warn-on-reflection* true)

(deftest ^:parallel ->utc-instant-test
  (doseq [t [#t "2020-03-14"
             #t "2020-03-14T00:00:00"
             #t "2020-03-13T17:00:00-07:00"
             #t "2020-03-13T17:00:00-07:00[America/Los_Angeles]"]]
    (testing (format "%s %s" (class t) (pr-str t))
      (is (= (t/instant "2020-03-14T00:00:00Z")
             (#'mongo.params/->utc-instant t))))))

(mu/defn- optional :- :metabase.lib.parameters.parse.types/optional
  [& args :- [:* [:or :string :metabase.lib.parameters.parse.types/param
                  :metabase.lib.parameters.parse.types/optional]]]
  (lib/parsed-optional-param args))

(def ^:private FieldFilterValue
  [:or ms/FieldValue [:sequential ms/FieldValue]])

(def ^:private FieldFilterOptions
  [:maybe [:map {:closed true} [:case-sensitive {:optional true} :boolean]]])

(mu/defn- field-filter :- :metabase.lib.parameters.parse.types/field-filter
  ([field-name :- :string
    value-type :- :keyword
    value :- FieldFilterValue]
   (field-filter field-name nil value-type value))
  ([field-name :- :string
    base-type :- [:maybe :keyword]
    value-type :- :keyword
    value :- FieldFilterValue]
   (field-filter field-name base-type value-type value nil))
  ([field-name :- :string
    base-type :- [:maybe :keyword]
    value-type :- :keyword
    value :- FieldFilterValue
    options :- FieldFilterOptions]
   (lib/parsed-field-filter-param {:lib/type  :metadata/column
                                   :name      (name field-name)
                                   :base-type (or base-type :type/*)}
                                  (cond-> {:type value-type, :value value}
                                    (map? options) (assoc :options options)))))

(defn- substitute [param->value x]
  (#'mongo.params/substitute
   (lib/native-query meta/metadata-provider "[]")
   0
   param->value
   x))

(deftest ^:parallel substitute-test
  (testing "non-parameterized strings should not be substituted"
    (is (= "wow"
           (substitute nil ["wow"])))))

(deftest ^:parallel substitute-test-2
  (testing "non-optional-params"
    (testing "single param with no string before or after"
      (is (= "100"
             (substitute {"x" 100} [(lib/parsed-param "x")]))
          "\"{{x}}\" with x = 100 should be replaced with \"100\""))
    (testing "if a param is missing, an Exception should be thrown"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"missing required parameters: #\{\"x\"\}"
                            (substitute nil [(lib/parsed-param "x")]))))
    (testing "params preceded or followed by strings should get combined into a single string"
      (is (= "2100"
             (substitute {"x" 100} ["2" (lib/parsed-param "x")]))
          "\"2{{x}}\" with x = 100 should be replaced with string \"2100\""))
    (testing "temporal params"
      (is (= "ISODate(\"2019-12-06T17:01:00-08:00\")"
             (substitute {"written-at" #t "2019-12-06T17:01:00-08:00[America/Los_Angeles]"}
                         [(lib/parsed-param "written-at")]))))
    (testing "multiple params in one string"
      (is (= "2019-12-10"
             (substitute {"year" 2019, "month" 12, "day" 10} [(lib/parsed-param "year") "-" (lib/parsed-param "month") "-" (lib/parsed-param "day")]))
          "\"{{year}}-{{month}}-{{day}}\" should be replaced with \"2019-12-09\"")
      (testing "some params missing"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"missing required parameters: #\{\"day\"\}"
                              (substitute {"year" 2019, "month" 12} [(lib/parsed-param "year") "-" (lib/parsed-param "month") "-" (lib/parsed-param "day")])))))))

(deftest ^:parallel substitute-test-3
  (testing "optional params"
    (testing "single optional param"
      (is (= nil
             (substitute nil [(optional (lib/parsed-param "x"))]))
          "\"[[{{x}}]]\" with no value for x should be replaced with `nil`"))
    (testing "{{year}}[[-{{month}}[[-{{day}}]]]]"
      (let [params [(lib/parsed-param "year")
                    (optional "-" (lib/parsed-param "month") (optional "-" (lib/parsed-param "day")))]]
        (testing "with all params present"
          (is (= "2019-12-10"
                 (substitute {"year" 2019, "month" 12, "day" 10} params))))
        (testing "with :year & :month present but not :day"
          (is (= "2019-12"
                 (substitute {"year" 2019, "month" 12} params))))
        (testing "with :year present but not :month or :day"
          (is (= "2019"
                 (substitute {"year" 2019} params))))
        (testing "with no params present"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                #"missing required parameters"
                                (substitute nil params))))))))

(deftest ^:parallel substitute-test-4
  (testing "comma-separated numbers"
    (is (= "{$in: [1, 2, 3]}"
           (substitute {"id" [1 2 3]}
                       [(lib/parsed-param "id")])))))

(deftest ^:parallel substitute-test-5
  (testing "multiple-values single (#30136)"
    (is (= "\"33 Taps\""
           (substitute {"id" ["33 Taps"]}
                       [(lib/parsed-param "id")])))))

(deftest ^:parallel substitute-test-6
  (testing "multiple-values multi (#22486)"
    (is (= "{$in: [\"33 Taps\", \"Cha Cha Chicken\"]}"
           (substitute {"id" ["33 Taps" "Cha Cha Chicken"]}
                       [(lib/parsed-param "id")])))))

(defprotocol ^:private ToBSON
  (^:private to-bson [this]
    "Utility method for converting normal Clojure objects to string-serialized 'BSON'."))

(extend-protocol ToBSON
  nil
  (to-bson [_] "null")

  Object
  (to-bson [this] (pr-str this))

  clojure.lang.Keyword
  (to-bson [this] (name this))

  clojure.lang.Sequential
  (to-bson [this]
    (str "["
         (str/join ", " (map to-bson this))
         "]"))

  clojure.lang.IPersistentMap
  (to-bson [this]
    (str "{"
         (str/join ", " (for [[k v] this]
                          (str (to-bson k) ": " (to-bson v))))
         "}")))

(defn- bson-literal [s]
  (reify ToBSON
    (to-bson [_this]
      s)))

(defn- bson-fn-call [f & args]
  (reify ToBSON
    (to-bson [_]
      (format "%s(%s)" (name f) (str/join "," (map pr-str args))))))

(defn- ISODate [s]
  (bson-fn-call :ISODate s))

(defn- strip [s]
  (str/replace s #"\s" ""))

(deftest ^:parallel field-filter-test
  (testing "Date ranges"
    (mt/with-clock #t "2019-12-13T12:00:00.000Z[UTC]"
      (letfn [(substitute-date-range [s]
                (substitute {"date" (field-filter "date" :date/range s)}
                            ["[{$match: " (lib/parsed-param "date") "}]"]))]
        (is (= (to-bson [{:$match {:$and [{"date" {:$gte (ISODate "2019-12-08T00:00:00Z")}}
                                          {"date" {:$lt  (ISODate "2019-12-13T00:00:00Z")}}]}}])
               (substitute-date-range "past5days")))
        (testing "Make sure ranges like last[x]/this[x] include the full range (#11715)"
          (is (= (to-bson [{:$match {:$and [{"date" {:$gte (ISODate "2019-12-01T00:00:00Z")}}
                                            {"date" {:$lt  (ISODate "2020-01-01T00:00:00Z")}}]}}])
                 (substitute-date-range "thismonth")))
          (is (= (to-bson [{:$match {:$and [{"date" {:$gte (ISODate "2019-11-01T00:00:00Z")}}
                                            {"date" {:$lt  (ISODate "2019-12-01T00:00:00Z")}}]}}])
                 (substitute-date-range "lastmonth"))))))))

(deftest ^:parallel field-filter-test-2
  (testing "multiple values (numbers)"
    (is (= (to-bson [{:$match {"id" {:$in [1 2 3]}}}])
           (substitute {"id" (field-filter "id" :number [1 2 3])}
                       ["[{$match: " (lib/parsed-param "id") "}]"])))))

(deftest field-filter-test-3
  (mt/with-temporary-setting-values [report-timezone "UTC"]
    (testing "single date"
      (is (= (to-bson [{:$match {:$and [{"date" {:$gte (ISODate "2019-12-08")}}
                                        {"date" {:$lt (ISODate "2019-12-09")}}]}}])
             (substitute {"date" (field-filter "date" :date/single "2019-12-08")}
                         ["[{$match: " (lib/parsed-param "date") "}]"]))))))

(deftest ^:parallel field-filter-test-4
  (testing "parameter not supplied"
    (is (= (to-bson [{:$match {}}])
           (substitute {"date" (lib/parsed-field-filter-param
                                {:lib/type :metadata/column, :name "date", :base-type :type/Date}
                                lib/parsed-param-no-value-placeholder)}
                       ["[{$match: " (lib/parsed-param "date") "}]"])))))

(deftest ^:parallel field-filter-test-5
  (testing "operators"
    (testing "string"
      (doseq [[operator form input options]
              [[:string/starts-with
                {"$expr" {"$regexMatch" {"input" "$description" "regex" "^foo" "options" ""}}}
                ["foo"]]
               [:string/ends-with
                {"$expr" {"$regexMatch" {"input" "$description" "regex" "foo$" "options" ""}}}
                ["foo"]]
               [:string/ends-with
                {"$expr" {"$regexMatch" {"input" "$description" "regex" "foo$" "options" "i"}}}
                ["foo"]
                {:case-sensitive false}]
               [:string/contains
                {"$expr" {"$regexMatch" {"input" "$description" "regex" "foo" "options" ""}}}
                ["foo"]]
               [:string/does-not-contain
                {"$expr"
                 {"$not" {"$regexMatch" {"input" "$description" "regex" "foo" "options" ""}}}}
                ["foo"]]
               [:string/does-not-contain
                {"$expr"
                 {"$not" {"$regexMatch" {"input" "$description" "regex" "foo" "options" "i"}}}}
                ["foo"]
                {:case-sensitive false}]
               [:string/= {"description" "foo"} ["foo"]]]]
        (testing operator
          (is (= (strip (to-bson [{:$match form}]))
                 (strip
                  (substitute {"desc" (field-filter "description" :type/Text operator input options)}
                              ["[{$match: " (lib/parsed-param "desc") "}]"])))))))))

(deftest ^:parallel field-filter-test-6
  (testing "operators"
    (testing "numeric"
      (doseq [[operator form input] [[:number/<= {"price" {"$lte" 42}} [42]]
                                     [:number/>= {"price" {"$gte" 42}} [42]]
                                     [:number/!= {"price" {"$ne" 42}} [42]]
                                     [:number/= {"price" 42} [42]]
                                     [:number/between {"$and" [{"price" {"$gte" 42}}
                                                               {"price" {"$lte" 142}}]}
                                      [42 142]]]]
        (testing operator
          (is (= (strip (to-bson [{:$match form}]))
                 (strip
                  (substitute {"price" (field-filter "price" :type/Integer operator input)}
                              ["[{$match: " (lib/parsed-param "price") "}]"])))))))))

(deftest ^:parallel field-filter-test-7
  (testing "operators"
    (testing "variadic operators"
      (testing :string/=
        ;; this could be optimized to {:description {:in ["foo" "bar"}}?
        (is (= (strip (to-bson [{:$match {"$or" [{"description" "foo"}
                                                 {"description" "bar"}]}}]))
               (strip
                (substitute {"desc" (field-filter "description" :type/Text :string/= ["foo" "bar"])}
                            ["[{$match: " (lib/parsed-param "desc") "}]"])))))
      (testing :string/!=
        ;; this could be optimized to {:description {:in ["foo" "bar"}}?  one thing is that we pass it through the
        ;; desugar middleware that does this [:= 1 2] -> [:or [:= 1] [:= 2]] which makes for more complicated (or just
        ;; verbose?) query where. perhaps we can introduce some notion of what is sugar and what isn't. I bet the line
        ;; between what the desugar "optimizes" and what the query processors optimize might be a bit blurry
        (is (= (strip (to-bson [{:$match {"$and" [{"description" {"$ne" "foo"}}
                                                  {"description" {"$ne" "bar"}}]}}]))
               (strip
                (substitute {"desc" (field-filter "description" :type/Text :string/!= ["foo" "bar"])}
                            ["[{$match: " (lib/parsed-param "desc") "}]"])))))
      (testing :number/=
        (is (= (strip (to-bson [{:$match {"$or" [{"price" 1}
                                                 {"price" 2}]}}]))
               (strip
                (substitute {"price" (field-filter "price" :type/Integer :number/= [1 2])}
                            ["[{$match: " (lib/parsed-param "price") "}]"])))))
      (testing :number/!=
        (is (= (strip (to-bson [{:$match {"$and" [{"price" {"$ne" 1}}
                                                  {"price" {"$ne" 2}}]}}]))
               (strip
                (substitute {"price" (field-filter "price" :type/Integer :number/!= [1 2])}
                            ["[{$match: " (lib/parsed-param "price") "}]"]))))))))

(deftest ^:parallel field-filter-object-id-test
  (testing "ObjectId field filter values are substituted as ObjectIds (#38288)"
    (letfn [(match-value [value]
              (-> (substitute {"id" (field-filter "_id" :type/MongoBSONID :id value)}
                              ["[{$match: " (lib/parsed-param "id") "}]"])
                  mongo.qp/parse-query-string
                  first
                  (get "$match")
                  (get "_id")))]
      (is (= (ObjectId. "65b7a0aac98b5a9cbac6226e")
             (match-value "65b7a0aac98b5a9cbac6226e")))
      (is (= {"$in" [(ObjectId. "65b7a0aac98b5a9cbac6226e") (ObjectId. "65b7a0aac98b5a9cbac6226f")]}
             (match-value ["65b7a0aac98b5a9cbac6226e" "65b7a0aac98b5a9cbac6226f"]))))))

(deftest ^:parallel substitute-native-query-snippets-test
  (testing "Native query snippet substitution"
    (is (= (strip (to-bson [{:$match {"price" {:$gt 2}}}]))
           (strip (substitute
                   {"snippet: high price"
                    {:lib/type   :metabase.lib.parameters.parse.types/referenced-query-snippet
                     :snippet-id 123
                     :content    (to-bson {"price" {:$gt 2}})}}
                   ["[{$match: " (lib/parsed-param "snippet: high price") "}]"]))))))

(deftest ^:parallel substitute-native-parameters-test
  (let [mp    meta/metadata-provider
        query (lib/query mp {:database   (meta/id)
                             :type       :native
                             :native     {:query         (to-bson [{:$match (bson-literal "{{date}}")}
                                                                   {:$sort {:_id 1}}])
                                          :collection    "checkins"
                                          :template-tags {"date" {:name         "date"
                                                                  :display-name "Date"
                                                                  :type         :dimension
                                                                  :widget-type  :date/all-options
                                                                  :dimension    [:field (meta/id :checkins :date) nil]}}}
                             :parameters [{:type   :date/range
                                           :target [:dimension [:template-tag "date"]]
                                           :value  "2014-03-01~2014-03-02"}]})
        query (lib/update-query-stage query 0 assoc :parameters (:parameters query))]
    (is (=? {:native (to-bson
                      [{:$match {:$and [{"DATE" {:$gte (ISODate "2014-03-01T00:00:00Z")}}
                                        {"DATE" {:$lt (ISODate "2014-03-03T00:00:00Z")}}]}}
                       {:$sort {:_id 1}}])}
            (-> (mongo.params/substitute-native-parameters :mongo query 0)
                (lib/query-stage 0))))))

(deftest ^:parallel must-apply-param-not-substituted-fails-closed-test
  (let [query (fn [native-query]
                (as-> (lib/query meta/metadata-provider
                                 {:database   (meta/id)
                                  :type       :native
                                  :native     {:query         native-query
                                               :collection    "venues"
                                               :template-tags {"price" {:name "price", :display-name "Price", :type :number}
                                                               "name"  {:name "name", :display-name "Name", :type :text}}}
                                  :parameters [{:id              "p1"
                                                :type            :number/=
                                                :target          [:variable [:template-tag "price"]]
                                                :value           1
                                                :lib/must-apply? true}]}) $query
                  (lib/update-query-stage $query 0 assoc :parameters (:parameters $query))))]
    (testing "a must-apply parameter throws when its template tag is not substituted"
      (doseq [[description native-query] {"tag not in the query text"
                                          "[{$match: {}}]"
                                          "optional clause dropped because another tag in it has no value"
                                          "[{$match: {[[price: {{price}}, name: {{name}}]]}}]"}]
        (testing description
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Filter `p1` must be applied, but it could not be"
               (mongo.params/substitute-native-parameters :mongo (query native-query) 0))))))
    (testing "a must-apply parameter in a kept optional clause is substituted"
      (is (=? {:native "[{$match: {price: 1}}]"}
              (-> (mongo.params/substitute-native-parameters :mongo (query "[{$match: {[[price: {{price}}]]}}]") 0)
                  (lib/query-stage 0)))))))

(deftest ^:parallel variable-default-value-substitution-test
  (testing "previewing a Mongo native query substitutes a plain variable tag's :default when no runtime param is supplied (#47793)"
    (let [mp    (lib.tu/merged-mock-metadata-provider
                 meta/metadata-provider
                 {:database {:features (conj (:features (lib.metadata/database meta/metadata-provider))
                                             :native-requires-specified-collection)}})
          query (-> (lib/native-query mp (to-bson [{:$match {"quantity" (bson-literal "{{quantity}}")}}]))
                    (lib/with-native-extras {:collection "orders"})
                    (lib/with-template-tags {"quantity" {:name         "quantity"
                                                         :display-name "Quantity"
                                                         :type         :number
                                                         :default      "10"
                                                         :required     false}})
                    (as-> $query (lib/update-query-stage $query 0 assoc :parameters (or (:parameters $query) []))))]
      (is (=? {:native (to-bson [{:$match {"quantity" 10}}])}
              (-> (mongo.params/substitute-native-parameters :mongo query 0)
                  (lib/query-stage 0)))))))

(deftest e2e-field-filter-test
  (mt/test-driver :mongo
    (mt/with-temporary-setting-values [report-timezone "UTC"]
      (testing "date ranges"
        (is (= [[295 "2014-03-01T00:00:00Z" 7 97]
                [642 "2014-03-02T00:00:00Z" 8 9]
                [775 "2014-03-01T00:00:00Z" 4 13]]
               (mt/rows
                (qp/process-query
                 (mt/query checkins
                   {:type       :native
                    :native     {:query         (json/encode
                                                 [{:$match (json/raw-json-generator "{{date}}")}
                                                  {:$sort {:_id 1}}])
                                 :collection    "checkins"
                                 :template-tags {"date" {:name         "date"
                                                         :display-name "Date"
                                                         :type         :dimension
                                                         :widget-type  :date/all-options
                                                         :dimension    $date}}}
                    :parameters [{:type   :date/range
                                  :target [:dimension [:template-tag "date"]]
                                  :value  "2014-03-01~2014-03-02"}]})))))))))

(deftest ^:parallel e2e-field-filter-test-2
  (mt/test-driver :mongo
    (testing "multiple values"
      (is (= [[1 "African"]
              [2 "American"]
              [3 "Artisan"]]
             (mt/rows
              (qp/process-query
               (mt/query categories
                 {:type       :native
                  :native     {:query         (json/encode [{:$match (json/raw-json-generator "{{id}}")}
                                                            {:$sort {:_id 1}}])
                               :collection    "categories"
                               :template-tags {"id" {:name         "id"
                                                     :display-name "ID"
                                                     :type         :dimension
                                                     :widget-type  :number
                                                     :dimension    $id}}}
                  :parameters [{:type   :number
                                :target [:dimension [:template-tag "id"]]
                                :value  "1,2,3"}]}))))))))

(deftest e2e-field-filter-test-3
  (mt/test-driver :mongo
    (mt/with-temporary-setting-values [report-timezone "UTC"]
      (testing "param not supplied"
        (is (= [[1 "2014-04-07T00:00:00Z" 5 12]]
               (mt/rows
                (qp/process-query
                 (mt/query checkins
                   {:type   :native
                    :native {:query         (json/encode
                                             [{:$match (json/raw-json-generator "{{date}}")}
                                              {:$sort {:_id 1}}
                                              {:$limit 1}])
                             :collection    "checkins"
                             :template-tags {"date" {:name         "date"
                                                     :display-name "Date"
                                                     :type         :dimension
                                                     :widget-type  :date/all-options
                                                     :dimension    $date}}}})))))))))

(deftest ^:parallel e2e-field-filter-test-4
  (mt/test-driver :mongo
    (testing "text params"
      (testing "using nested fields as parameters (#11597)"
        (mt/dataset geographical-tips
          (is (= [["tupac" 5]]
                 (mt/rows
                  (qp/process-query
                   (mt/query tips
                     {:type       :native
                      :native     {:query         (json/encode
                                                   [{:$match (json/raw-json-generator "{{username}}")}
                                                    {:$sort {:_id 1}}
                                                    {:$project {"username" "$source.username"
                                                                "_id" 1}}
                                                    {:$limit 1}])
                                   :collection    "tips"
                                   :template-tags {"username" {:name         "username"
                                                               :display-name "Username"
                                                               :type         :dimension
                                                               :widget-type  :text
                                                               :dimension    $tips.source.username}}}
                      :parameters [{:type   :text
                                    :target [:dimension [:template-tag "username"]]
                                    :value  "tupac"}]}))))))))))

(deftest ^:parallel e2e-field-filter-test-5
  (mt/test-driver :mongo
    (testing "text params"
      (testing "operators"
        (testing "string"
          (doseq [[regex operator] [["tu" :string/starts-with]
                                    ["pac" :string/ends-with]
                                    ["tupac" :string/=]
                                    ["upa" :string/contains]]]
            (mt/dataset geographical-tips
              (is (= [[5 "tupac"]]
                     (mt/rows
                      (qp/process-query
                       (mt/query tips
                         {:type       :native
                          :native     {:query         (json/encode
                                                       [{:$match (json/raw-json-generator "{{username}}")}
                                                        {:$sort {:_id 1}}
                                                        {:$project {"username" "$source.username"}}
                                                        {:$limit 1}])
                                       :collection    "tips"
                                       :template-tags {"username" {:name         "username"
                                                                   :display-name "Username"
                                                                   :type         :dimension
                                                                   :widget-type  :text
                                                                   :dimension    $tips.source.username}}}
                          :parameters [{:type   operator
                                        :target [:dimension [:template-tag "username"]]
                                        :value  [regex]}]}))))))))))))

(deftest ^:parallel e2e-field-filter-test-6
  (mt/test-driver :mongo
    (testing "text params"
      (testing "operators"
        (testing "numeric"
          (doseq [[input operator pred] [[[1] :number/<= #(<= % 1)]
                                         [[2] :number/>= #(>= % 2)]
                                         [[2] :number/= #(= % 2)]
                                         [[2] :number/!= #(not= % 2)]
                                         [[1 3] :number/between #(<= 1 % 3)]]]
            (is (every? (comp pred second) ;; [id price]
                        (mt/rows
                         (qp/process-query
                          (mt/query venues
                            {:type       :native
                             :native     {:query         (json/encode
                                                          [{:$match (json/raw-json-generator "{{price}}")}
                                                           {:$project {"price" "$price"}}
                                                           {:$sort {:_id 1}}
                                                           {:$limit 10}])
                                          :collection    "venues"
                                          :template-tags {"price" {:name "price"
                                                                   :display-name "Price"
                                                                   :type         :dimension
                                                                   :widget-type  :number
                                                                   :dimension    $price}}}
                             :parameters [{:type   operator
                                           :target [:dimension [:template-tag "price"]]
                                           :value  input}]})))))))))))

(deftest ^:parallel e2e-field-filter-test-7
  (mt/test-driver :mongo
    (testing "text params"
      (testing "operators"
        (testing "variadic operators"
          (let [run-query (fn [operator]
                            (mt/dataset geographical-tips
                              (mt/rows
                               (qp/process-query
                                (mt/query tips
                                  {:type       :native
                                   :native     {:query         (json/encode
                                                                [{:$match (json/raw-json-generator "{{username}}")}
                                                                 {:$sort {:_id 1}}
                                                                 {:$project {"username" "$source.username"}}
                                                                 {:$limit 20}])
                                                :collection    "tips"
                                                :template-tags {"username" {:name         "username"
                                                                            :display-name "Username"
                                                                            :type         :dimension
                                                                            :widget-type  :text
                                                                            :dimension    $tips.source.username}}}
                                   :parameters [{:type   operator
                                                 :target [:dimension [:template-tag "username"]]
                                                 :value  ["bob" "tupac"]}]})))))]
            (is (= #{"bob" "tupac"}
                   (into #{} (map second)
                         (run-query :string/=))))
            (is (= #{}
                   (set/intersection
                    #{"bob" "tupac"}
                    ;; most of these are nil as most records don't have a username. not equal is a bit ambiguous in
                    ;; mongo. maybe they might want present but not equal semantics
                    (into #{} (map second)
                          (run-query :string/!=)))))))))))

(deftest e2e-snippet-test
  (mt/test-driver :mongo
    (mt/with-temp [:model/NativeQuerySnippet snippet {:name    "first 3 checkins"
                                                      :content (to-bson {:_id {:$in [1 2 3]}})}]
      (is (= [[1 "African"]
              [2 "American"]
              [3 "Artisan"]]
             (mt/rows
              (qp/process-query
               (mt/query categories
                 {:type       :native
                  :native     {:query         (json/encode [{:$match (json/raw-json-generator "{{snippet: first 3 checkins}}")}])
                               :collection    "categories"
                               :template-tags {"snippet: first 3 checkins" {:name         "snippet: first 3 checkins"
                                                                            :display-name "Snippet: First 3 checkins"
                                                                            :type         :snippet
                                                                            :snippet-name "first 3 checkins"
                                                                            :snippet-id   (:id snippet)}}}
                  :parameters []}))))))))

(deftest ^:parallel field-filter-variable-with-alias-test
  (testing "native query with field filter variable and a field alias works"
    (mt/test-driver :mongo
      (let [query (mt/native-query
                   {:collection "orders"
                    :query (json/encode
                            [{"$lookup" {"from" "products"
                                         "localField" "product_id"
                                         "foreignField" "_id"
                                         "as" "join_alias_Products"}}
                             {"$unwind" "$join_alias_Products"}
                             {"$match" (json/raw-json-generator "{{category_filter}}")}
                             {"$count" "count"}])
                    :template-tags {"category_filter" {:id "category_filter_id"
                                                       :name "category_filter"
                                                       :display-name "Category Filter"
                                                       :type :dimension
                                                       :dimension [:field (mt/id :products :category) nil]
                                                       :alias "join_alias_Products.category"
                                                       :widget-type :string/=
                                                       :default ["Gizmo"]}}})]
        (is (seq (-> query qp/process-query mt/rows)))))))

(deftest ^:parallel field-filter-date-range-with-alias-test
  (testing "native query with date range filter and a field alias works"
    (mt/test-driver :mongo
      (let [query (mt/native-query
                   {:collection "orders"
                    :query (json/encode
                            [{"$lookup" {"from" "products"
                                         "localField" "product_id"
                                         "foreignField" "_id"
                                         "as" "join_alias_Products"}}
                             {"$unwind" "$join_alias_Products"}
                             {"$match" (json/raw-json-generator "{{date_filter}}")}
                             {"$count" "count"}])
                    :template-tags {"date_filter" {:id "date_filter_id"
                                                   :name "date_filter"
                                                   :display-name "Date Filter"
                                                   :type :dimension
                                                   :dimension [:field (mt/id :products :created_at) nil]
                                                   :alias "join_alias_Products.created_at"
                                                   :widget-type :date/all-options
                                                   :default "past10years"}}})]
        (is (seq (-> query qp/process-query mt/rows)))))))

(deftest ^:parallel field-filter-single-date-with-alias-test
  (testing "native query with date field filter and a field alias works"
    (mt/test-driver :mongo
      (let [query (mt/native-query
                   {:collection "orders"
                    :query (json/encode
                            [{"$lookup" {"from" "products"
                                         "localField" "product_id"
                                         "foreignField" "_id"
                                         "as" "join_alias_Products"}}
                             {"$unwind" "$join_alias_Products"}
                             {"$match" (json/raw-json-generator "{{date_filter}}")}
                             {"$count" "count"}])
                    :template-tags {"date_filter" {:id "date_filter_id"
                                                   :name "date_filter"
                                                   :display-name "Date Filter"
                                                   :type :dimension
                                                   :dimension [:field (mt/id :products :created_at) nil]
                                                   :alias "join_alias_Products.created_at"
                                                   :widget-type :date/single
                                                   :default "2019-04-02"}}})]
        (is (seq (-> query qp/process-query mt/rows)))))))

(deftest ^:parallel field-filter-object-id-invalid-test
  (testing "text that is not an ObjectId is substituted as a string instead of throwing"
    (is (= "abc"
           (-> (substitute {"id" (field-filter "_id" :type/MongoBSONID :id "abc")}
                           ["[{$match: " (lib/parsed-param "id") "}]"])
               mongo.qp/parse-query-string
               first
               (get "$match")
               (get "_id"))))))
