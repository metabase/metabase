(ns ^:mb/driver-tests metabase.query-processor.card-test
  "There are more e2e tests in [[metabase.queries-rest.api.card-test]]."
  {:clj-kondo/config '{:linters
                       ;; allowing `with-temp` here for now since this tests the REST API which doesn't fully use
                       ;; metadata providers.
                       {:discouraged-var {metabase.test/with-temp           {:level :off}
                                          toucan2.tools.with-temp/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.card-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.queries.core :as queries]
   [metabase.query-processor.card :as qp.card]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.middleware.results-metadata :as qp.results-metadata]
   [metabase.query-processor.pivot :as qp.pivot]
   ;; asserts on the store's miscellaneous-value slot that the results-metadata middleware writes
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.query-processor.util :as qp.util]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn run-query-for-card
  "Run query for Card synchronously."
  [card]
  ;; TODO -- we shouldn't do the perms checks if there is no current User context. It seems like API-level perms check
  ;; stuff doesn't belong in the Dashboard QP namespace
  (mt/as-admin
    (qp.card/process-query-for-card
     card :api
     :make-run (constantly
                (fn [query info]
                  (qp/process-query (assoc query :info info)))))))

(deftest empty-query-card-is-handed-to-the-runner-test
  (testing "a Card without a query is handed to the `:make-run` runner instead of being rejected as not found"
    (mt/test-driver :h2
      (mt/with-temp [:model/Card card {}]
        (is (=? {:viz-settings {}
                 :middleware   {:js-int-to-string? true}}
                (mt/as-admin
                  (qp.card/process-query-for-card card :api :make-run (constantly (fn [query _info] query))))))))))

(defn field-filter-query
  "An MBQL 5 native query with a Field Filter (`:dimension`) parameter."
  []
  (-> (lib/native-query (mt/metadata-provider) "SELECT count(*)\nFROM CHECKINS\nWHERE {{date}}")
      (lib/with-template-tags {"date" {:id           "_DATE_"
                                       :name         "date"
                                       :display-name "Check-In Date"
                                       :type         :dimension
                                       :field-id     (mt/id :checkins :date)
                                       :widget-type  :date/all-options}})))

(defn field-filter-query-between
  "An MBQL 5 native query with a Field Filter 'between' parameter."
  []
  (-> (lib/native-query (mt/metadata-provider) "SELECT count(*)\nFROM ORDERS\n[[WHERE {{quantities}}]]")
      (lib/with-template-tags {"quantities" {:id           "_QUANTITIES_"
                                             :name         "quantities"
                                             :display-name "Quantity Range"
                                             :type         :dimension
                                             :field-id     (mt/id :orders :quantity)
                                             :widget-type  :number/between}})))

(defn non-field-filter-query
  "An MBQL 5 native query with a parameter that is not a Field Filter."
  []
  (-> (lib/native-query (mt/metadata-provider) "SELECT *\nFROM ORDERS\nWHERE id = {{id}}")
      (lib/with-template-tags {"id" {:id           "_ID_"
                                     :name         "id"
                                     :display-name "Order ID"
                                     :type         :number
                                     :required     true
                                     :default      "1"}})))

(defn non-parameter-template-tag-query
  "An MBQL 5 native query whose template tags include a source-card reference and a snippet (neither of which is a
  parameter)."
  []
  (-> (lib/native-query (mt/metadata-provider)
                        "SELECT *\nFROM ORDERS\nWHERE id = {{id}} AND {{#1234}} AND {{snippet: My Snippet}}")
      (lib/with-template-tags {"id" {:id           "_ID_"
                                     :name         "id"
                                     :display-name "Order ID"
                                     :type         :number
                                     :required     true
                                     :default      "1"}})))

(deftest ^:parallel card-template-tag-parameters-test
  (testing "Card with a Field filter parameter"
    (is (= {"date" :date/all-options}
           (#'qp.card/card-template-tag-parameters (field-filter-query))))))

(deftest ^:parallel card-template-tag-parameters-test-2
  (testing "Card with a non-Field-filter parameter"
    (is (= {"id" :number}
           (#'qp.card/card-template-tag-parameters (non-field-filter-query))))))

(deftest ^:parallel card-template-tag-parameters-test-3
  (testing "Should ignore native query snippets and source card IDs"
    (is (= {"id" :number}
           (#'qp.card/card-template-tag-parameters (non-parameter-template-tag-query))))))

(deftest ^:parallel infer-parameter-name-test
  (is (= "my_param"
         (#'qp.card/infer-parameter-name {:name "my_param", :target [:variable [:template-tag :category]]})))
  (is (= "category"
         (#'qp.card/infer-parameter-name {:target [:variable [:template-tag :category]]})))
  (is (= nil
         (#'qp.card/infer-parameter-name {:target [:field 1000 nil]}))))

(deftest ^:parallel validate-card-parameters-test
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query (field-filter-query)}]
    (testing "Should disallow parameters that aren't actually part of the Card"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Invalid parameter: Card [\d,]+ does not have a template tag named \"fake\""
           (#'qp.card/validate-card-parameters card-id (field-filter-query) [{:id    "_FAKE_"
                                                                              :name  "fake"
                                                                              :type  :date/single
                                                                              :value "2016-01-01"}]))))))

(deftest ^:parallel validate-card-parameters-test-2
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query (field-filter-query)}]
    (testing "Should disallow parameters that aren't actually part of the Card"
      (testing "As an API request"
        (is (=? {:message            #"Invalid parameter: Card [\d,]+ does not have a template tag named \"fake\".+"
                 :invalid-parameter  {:id "_FAKE_", :name "fake", :type "date/single", :value "2016-01-01"}
                 :allowed-parameters ["date"]}
                (mt/user-http-request :rasta :post (format "card/%d/query" card-id)
                                      {:parameters [{:id    "_FAKE_"
                                                     :name  "fake"
                                                     :type  :date/single
                                                     :value "2016-01-01"}]})))))))

(deftest ^:parallel validate-card-parameters-test-3
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query (field-filter-query)}]
    (testing "Should disallow parameters with types not allowed for the widget type"
      (letfn [(validate [param-type]
                (#'qp.card/validate-card-parameters card-id (field-filter-query) [{:id    "_DATE_"
                                                                                   :name  "date"
                                                                                   :type  param-type
                                                                                   :value "2016-01-01"}]))]
        (testing "allowed types"
          (doseq [allowed-type #{:date/all-options :date :date/single :date/range}]
            (testing allowed-type
              (is (= nil
                     (validate allowed-type))))))
        (testing "disallowed types"
          (doseq [disallowed-type #{:number/= :category :id :string/does-not-contain}]
            (testing disallowed-type
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"Invalid parameter value type :[^\s]+ for parameter \"date\".*/"
                   (validate disallowed-type)))
              (testing "should be ignored if `*allow-arbitrary-mbql-parameters*` is enabled"
                (binding [qp.card/*allow-arbitrary-mbql-parameters* true]
                  (is (= nil
                         (validate disallowed-type))))))))))))

(deftest ^:parallel validate-card-parameters-test-4
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query (field-filter-query)}]
    (testing "Happy path -- API request should succeed if parameter is valid"
      (is (= [6]
             (mt/first-row (mt/user-http-request :rasta :post (format "card/%d/query" card-id)
                                                 {:parameters [{:id    "_DATE_"
                                                                :name  "date"
                                                                :type  :date/single
                                                                :value "2014-05-07"}]})))))))

(deftest ^:parallel validate-card-parameters-test-5
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query (field-filter-query-between)}]
    (testing ":number/between filters should work (#65714)"
      (testing "if optional and the parameter is nil"
        (is (= [18760]
               (mt/first-row (mt/user-http-request :rasta :post (format "card/%d/query" card-id)
                                                   {:parameters [{:id    "_QUANTITIES_"
                                                                  :name  "quantities"
                                                                  :type  :number/between
                                                                  :value nil}]})))))
      (testing "if only the maximum is set"
        (is (= [15416]
               (mt/first-row (mt/user-http-request :rasta :post (format "card/%d/query" card-id)
                                                   {:parameters [{:id    "_QUANTITIES_"
                                                                  :name  "quantities"
                                                                  :type  :number/between
                                                                  :value [nil 5]}]})))))
      (testing "if only the minimum is set"
        (is (= [3344]
               (mt/first-row (mt/user-http-request :rasta :post (format "card/%d/query" card-id)
                                                   {:parameters [{:id    "_QUANTITIES_"
                                                                  :name  "quantities"
                                                                  :type  :number/between
                                                                  :value [6 nil]}]})))))
      (testing "if both ends are set"
        (is (= [7543]
               (mt/first-row (mt/user-http-request :rasta :post (format "card/%d/query" card-id)
                                                   {:parameters [{:id    "_QUANTITIES_"
                                                                  :name  "quantities"
                                                                  :type  :number/between
                                                                  :value [4 8]}]}))))
        (testing "to the same value"
          (is (= [2207]
                 (mt/first-row (mt/user-http-request :rasta :post (format "card/%d/query" card-id)
                                                     {:parameters [{:id    "_QUANTITIES_"
                                                                    :name  "quantities"
                                                                    :type  :number/between
                                                                    :value [5 5]}]})))))))))

(deftest ^:parallel bad-viz-settings-should-still-work-test
  (testing "We should still be able to run a query that has Card bad viz settings referencing a column not in the query (#34950)"
    (mt/with-temp [:model/Card card {:dataset_query
                                     (mt/mbql-query venues
                                       {:aggregation [[:count]]})

                                     :visualization_settings
                                     {:column_settings {(json/encode
                                                         [:ref [:field Integer/MAX_VALUE {:base-type :type/DateTime, :temporal-unit :month}]])
                                                        {:date_abbreviate true
                                                         :some_other_key  [:ref [:field Integer/MAX_VALUE {:base-type :type/DateTime, :temporal-unit :month}]]}}}}]
      (is (= [[100]]
             (mt/rows (run-query-for-card card)))))))

(deftest ^:parallel pivot-tables-should-not-override-the-run-function
  (testing "Pivot tables should not override the run function (#44160)"
    (mt/test-drivers (conj (mt/normal-drivers-with-feature :native-pivot-tables) :h2)
      (mt/with-temp [:model/Card card {:dataset_query
                                       (mt/mbql-query venues
                                         {:aggregation [[:count]]})
                                       :display :pivot}]
        (let [result (run-query-for-card card)]
          (is (=? {:status :completed}
                  result))
          (is (= [[100]] (mt/formatted-rows [int] result))))))))

(deftest pivot-card-records-average-execution-time-under-card-query-hash-test
  (testing "Running a pivot Card records its execution time under the hash the cache strategy looks up, so a TTL
           strategy gets a real `:avg-execution-ms` instead of 0"
    (mt/test-driver :h2
      (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query venues
                                                        {:aggregation [[:count]]
                                                         :breakout    [$category_id $price]})
                                       :display       :pivot}]
        (doseq [native? [false true]]
          (testing (str "use-native-pivot-tables = " native?)
            (mt/with-temporary-setting-values [use-native-pivot-tables native?]
              (mt/with-dynamic-fn-redefs [qp.card/cache-strategy (constantly {:type            :ttl
                                                                              :multiplier      10
                                                                              :min_duration_ms 0})]
                (let [card-query-hash (qp.util/query-hash
                                       (qp.card/query-for-card card nil (qp.constraints/default-query-constraints) nil))]
                  (t2/delete! :model/Query :query_hash card-query-hash)
                  (binding [qp.util/*execute-async?*     false
                            qp.pivot/*check-pivot-parity?* false]
                    (is (=? {:status :completed}
                            (mt/as-admin
                              (qp.card/process-query-for-card
                               card :api
                               :make-run (fn [qp _export-format]
                                           (fn [query info]
                                             (qp (update query :info merge info) nil))))))))
                  (is (some? (queries/average-execution-time-ms card-query-hash)))
                  (is (=? {:type :ttl, :avg-execution-ms (queries/average-execution-time-ms card-query-hash)}
                          (:cache-strategy
                           (qp.card/query-for-card card nil (qp.constraints/default-query-constraints) nil)))))))))))))

(deftest nested-query-permissions-test
  (testing "Reading a Card is not enough to run it when its source query is a Card we cannot read"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection allowed-collection    {}
                       :model/Collection disallowed-collection {}
                       :model/Card       parent-card           {:dataset_query {:database (mt/id)
                                                                                :type     :native
                                                                                :native   {:query "SELECT id FROM venues ORDER BY id ASC LIMIT 2;"}}
                                                                :database_id   (mt/id)
                                                                :collection_id (u/the-id disallowed-collection)}
                       :model/Card       child-card            {:dataset_query {:database (mt/id)
                                                                                :type     :query
                                                                                :query    {:source-table (format "card__%d" (u/the-id parent-card))}}
                                                                :collection_id (u/the-id allowed-collection)}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) allowed-collection)
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder-and-native)
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (mt/with-test-user :rasta
            (letfn [(process-query-for-card [card]
                      (qp.card/process-query-for-card
                       card :api
                       :make-run (constantly
                                  (fn [query info]
                                    (let [info (assoc info :query-hash (byte-array 0))]
                                      (qp/process-query (assoc query :info info)))))))]
              (testing "Should not be able to run the parent Card"
                (is (not (mi/can-read? (t2/hydrate disallowed-collection :can_read))))
                (is (not (mi/can-read? (t2/hydrate parent-card :can_read))))
                (is (thrown-with-msg?
                     clojure.lang.ExceptionInfo
                     #"\QYou don't have permissions to do that.\E"
                     (process-query-for-card parent-card))))
              (testing "Should not be able to run the child Card either, since it reads the parent"
                (is (not (mi/can-read? (t2/hydrate parent-card :can_read))))
                (is (mi/can-read? (t2/hydrate allowed-collection :can_read)))
                (is (mi/can-read? (t2/hydrate child-card :can_read)))
                (is (thrown-with-msg?
                     clojure.lang.ExceptionInfo
                     #"You do not have permissions to view Card"
                     (mt/rows (process-query-for-card child-card))))))))))))

(deftest ^:parallel archived-source-card-still-queryable-test
  (testing "a card whose source is an archived card can still be run (#52071)"
    (mt/with-temp [:model/Card {model-id :id} {:type          :model
                                               :archived      true
                                               :dataset_query (lib/query (mt/metadata-provider)
                                                                         (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}
                   :model/Card child-card {:dataset_query (let [mp (mt/metadata-provider)]
                                                            (lib/query mp (lib.metadata/card mp model-id)))}]
      (is (=? {:status :completed}
              (run-query-for-card child-card))))))

(deftest ^:parallel updates-metadata-provider
  (testing "should set the previous results metadata to the store"
    (let [entity-id (u/generate-nano-id)]
      (mt/with-temp [:model/Card card {:dataset_query   (mt/native-query {:query "SELECT * FROM VENUES"})
                                       :entity_id       entity-id
                                       :result_metadata [{:name         "NAME"
                                                          :display_name "Name"
                                                          :base_type    :type/Text}]}]
        (mt/with-metadata-provider (mt/id)
          (run-query-for-card card)
          (is (= [{:name         "NAME"
                   :display_name "Name"
                   :base_type    :type/Text}]
                 ;; existing usage -- don't use going forward
                 #_{:clj-kondo/ignore [:deprecated-var]}
                 (qp.store/miscellaneous-value [::qp.results-metadata/card-stored-metadata]))))))))

;;; adapted from [[metabase.queries-rest.api.card-test/model-card-test-2]]
(deftest ^:parallel preserve-model-metadata-test
  (testing "Cards preserve their edited metadata"
    (letfn [(base-type->semantic-type [base-type]
              (condp #(isa? %2 %1) base-type
                :type/Integer :type/Quantity
                :type/Float   :type/Cost
                :type/Text    :type/Name
                base-type))
            (add-user-edits [cols]
              (assert (seq cols))
              (for [col cols]
                (assoc col
                       :description   "user description"
                       :display_name  "user display name"
                       :semantic_type (base-type->semantic-type (:base_type col)))))]
      ;; use a MetadataProvider to build cards and populate metadata, but we have to use `with-temp` before
      ;; calling [[run-query-for-card]] since the Card QP code does not currently fully support metadata providers.
      (let [mp (as-> (mt/metadata-provider) mp
                 (qp.test-util/metadata-provider-with-cards-with-metadata-for-queries
                  mp
                  [{:database (mt/id)
                    :type     :query
                    :query    {:source-table (mt/id :venues)}}
                   {:database (mt/id)
                    :type     :query
                    :query    {:source-table "card__1"}}]))]
        (mt/with-temp [:model/Card card-1 (let [card-1 (lib.metadata/card mp 1)]
                                            {:dataset_query   (:dataset-query card-1)
                                             :type            :model
                                             :result_metadata (add-user-edits (:result-metadata card-1))})
                       :model/Card card-2 (let [card-2 (lib.metadata/card mp 2)
                                                mp     (mt/metadata-provider)]
                                            {:dataset_query (lib/query mp (lib.metadata/card mp (:id card-1)))
                                             :result_metadata (:result-metadata card-2)})]
          (doseq [[card-type card] {"model"                     card-1
                                    "card with model as source" card-2}]
            (testing card-type
              (is (=? [{:name "ID",          :description "user description", :display_name "user display name", :semantic_type :type/Quantity}
                       {:name "NAME",        :description "user description", :display_name "user display name", :semantic_type :type/Name}
                       {:name "CATEGORY_ID", :description "user description", :display_name "user display name", :semantic_type :type/Quantity}
                       {:name "LATITUDE",    :description "user description", :display_name "user display name", :semantic_type :type/Cost}
                       {:name "LONGITUDE",   :description "user description", :display_name "user display name", :semantic_type :type/Cost}
                       {:name "PRICE",       :description "user description", :display_name "user display name", :semantic_type :type/Quantity}]
                      (mt/cols (run-query-for-card card)))))))))))

(def card-download-filename-cases
  [["My Public Report" "my_public_report"]
   ["Sales Report!@#$%" "sales_report_____"]
   ["Vendas São Paulo" "vendas_sao_paulo"]
   ["Q1/Q2 Comparison" "q1_q2_comparison"]
   ["   Trimmed   " "trimmed"]
   ;; Long
   [(apply str (repeat 150 "a")) (apply str (repeat 150 "a"))]
   [(apply str (repeat 254 "a")) (apply str (repeat 200 "a"))]
   ;; Greek
   ["ναφρά Πωλήσεων" "%CE%BD%CE%B1%CF%86%CF%81%CE%B1_%CF%80%CF%89%CE%BB%CE%B7%CF%83%CE%B5%CF%89%CE%BD"]
   ;; Chinese
   ["销售报告" "%E9%94%80%E5%94%AE%E6%8A%A5%E5%91%8A"]
   ;; Japanese
   ["レポート分析" "%E3%83%AC%E3%83%9B%E3%82%9A%E3%83%BC%E3%83%88%E5%88%86%E6%9E%90"]
   ;; Emojis
   ["📊 Dashboard Metrics 📈" "%3F%3F_dashboard_metrics_%3F%3F"]
   ;; Cyrillic
   ["тчёт п пджм" "%D1%82%D1%87%D0%B5%D1%82_%D0%BF_%D0%BF%D0%B4%D0%B6%D0%BC"]
   ;; Arabic
   ["تقرير المبيعات" "%D8%AA%D9%82%D8%B1%D9%8A%D8%B1_%D8%A7%D9%84%D9%85%D8%A8%D9%8A%D8%B9%D8%A7%D8%AA"]
   ;; Mixed
   ["混合 Report αβγ" "%E6%B7%B7%E5%90%88_report_%CE%B1%CE%B2%CE%B3"]])

(deftest ^:parallel downloaded-card-filenames-test
  (testing "Card downloads generate correct filenames"
    (doseq [[card-name expected-slug] card-download-filename-cases]
      (testing (str "card name: " card-name)
        (mt/with-temp [:model/Card card {:name card-name
                                         :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
          (doseq [export-format [:csv :json :xlsx]]
            (testing (str "format: " export-format)
              ;; through `user-http-request-full-response`, not a raw cached token: that skips the retry in
              ;; `client-fn`, so a session that was rolled back with the scope that made it comes back here
              ;; as a bare 401
              (let [response (mt/user-http-request-full-response
                              :crowberto
                              :post 200
                              (format "card/%d/query/%s" (:id card) (name export-format))
                              {})]
                (is (str/includes?
                     (get-in response [:headers "Content-Disposition"])
                     (str expected-slug "_"))
                    (str "Expected filename to contain: " expected-slug))))))))))

(deftest combined-parameters-and-template-tags-preserves-parameter-order-test
  (testing "combined-parameters-and-template-tags should preserve the order of card.parameters (#62079)"
    ;; Use enough parameters (9) so that Clojure switches to PersistentHashMap.
    ;; PersistentArrayMap (used for <= 8 entries) preserves insertion order, but PersistentHashMap (>= 9) does not.
    (let [tag-names  ["zeta" "alpha" "mu" "beta" "omega" "gamma" "theta" "delta" "epsilon"]
          name->id   #(str "_" (u/upper-case-en %) "_")
          tags       (into {} (map (fn [n]
                                     [n {:id           (name->id n)
                                         :name         n
                                         :display-name (str n " param")
                                         :type         :text}]))
                           tag-names)
          params     (mapv (fn [n]
                             {:id     (name->id n)
                              :type   :string/=
                              :slug   n
                              :name   (str n " param")
                              :target [:variable [:template-tag n]]})
                           tag-names)
          placeholders (str/join " AND " (map #(str % " = {{" % "}}") tag-names))
          query      (str "SELECT * FROM t WHERE " placeholders)]
      (mt/with-temp [:model/Card card {:dataset_query {:database (mt/id)
                                                       :type     :native
                                                       :native   {:template-tags tags
                                                                  :query         query}}
                                       :parameters    params}]
        (let [result (qp.card/combined-parameters-and-template-tags card)]
          (is (= (mapv name->id tag-names)
                 (mapv :id result))
              "Parameters should be returned in the same order as card.parameters"))))))

(deftest must-apply-parameter-normalizes-cleanly-test
  (testing "a run-time parameter that carries `lib/must-apply?` normalizes without errors and keeps the flag"
    (mt/test-driver :h2
      (let [target [:variable [:template-tag "price"]]]
        (mt/with-temp [:model/Card card {:dataset_query (-> (lib/native-query (mt/metadata-provider)
                                                                              "SELECT COUNT(*) FROM VENUES WHERE PRICE = {{price}}")
                                                            (lib/with-template-tags
                                                              {"price" {:id           "p1"
                                                                        :name         "price"
                                                                        :display-name "Price"
                                                                        :type         :number}}))
                                         :parameters    [{:id "p1", :name "Price", :slug "price", :type :number/=, :target target}]}]
          (mt/with-log-messages-for-level [messages [metabase.lib.normalize :debug]]
            (is (=? {:parameters [{:id "p1", :lib/must-apply? true}]}
                    (mt/as-admin
                      (qp.card/process-query-for-card card :api
                                                      :parameters [{:id              "p1"
                                                                    :type            :number/=
                                                                    :target          target
                                                                    :value           [1]
                                                                    :lib/must-apply? true}]
                                                      :make-run (constantly (fn [query _info] query))))))
            (is (not-any? #(re-find #"Error normalizing" (str (:message %))) (messages)))))))))
