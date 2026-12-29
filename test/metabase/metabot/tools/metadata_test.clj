(ns metabase.metabot.tools.metadata-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.metadata-perms :as metabot.perms]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tools :as metabot.tools]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.metabot.tools.field-stats :as field-stats]
   [metabase.metabot.tools.metadata :as metadata-tools]
   [metabase.metabot.tools.util :as tools.u]
   [metabase.permissions.core :as perms]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- invoke-metadata
  ([profile tool-name args]
   (invoke-metadata profile tool-name args nil))
  ([profile tool-name args metabot]
   (binding [scope/*current-user-scope* #{"*"}]
     (let [entries (metabot.tools/->entries (:tools (profiles/get-profile profile)) nil metabot profile)]
       ((get-in entries [tool-name :fn]) args)))))

(deftest metadata-id-limit-is-recoverable-test
  (doseq [profile [:document-generate-content :slackbot]
          kind [:table_ids :model_ids :metric_ids]]
    (testing (str profile " " kind)
      (is (= {:error {:class :recoverable :code ::metadata-tools/too-many-ids}
              :output (str "Too many " (name ({:table_ids :table :model_ids :model :metric_ids :metric} kind))
                           " IDs provided (6). Limit each source type to 5 IDs per call."
                           "\nSplit the IDs across multiple calls.")}
             (invoke-metadata profile "list_available_fields"
                              (assoc {:table_ids [] :model_ids [] :metric_ids []} kind [1 2 3 4 5 6])))))))

(deftest metadata-failures-keep-successful-ids-test
  (mt/as-admin
    (doseq [profile [:document-generate-content :slackbot]]
      (mt/with-dynamic-fn-redefs [entity-details/get-table-details
                                  (fn [{:keys [entity-id]}]
                                    (if (= entity-id (mt/id :orders))
                                      {:structured-output {:id entity-id :type :table :name "Orders" :fields []}}
                                      (throw (ex-info "clojure.lang.ExceptionInfo: private database text" {}))))]
        (let [{:keys [output error]} (invoke-metadata profile "list_available_fields"
                                                      {:table_ids [(mt/id :orders) (mt/id :products)]
                                                       :model_ids [] :metric_ids []})]
          (is (nil? error))
          (is (str/includes? output "Orders"))
          (is (str/includes? output (str "Could not load metadata for table " (mt/id :products) "."))))
        (is (=? {:error {:class :recoverable :code :metabase.metabot.tools.core/all-items-failed}
                 :output #(str/includes? % (str "Could not load metadata for table " (mt/id :products) "."))}
                (invoke-metadata profile "list_available_fields"
                                 {:table_ids [(mt/id :products)] :model_ids [] :metric_ids []})))))))

(deftest field-values-unknown-field-lists-valid-ids-test
  (mt/as-admin
    (doseq [profile [:document-generate-content :slackbot]]
      (let [{:keys [error output]} (invoke-metadata profile "get_field_values"
                                                    {:data_source "table" :source_id (mt/id :products)
                                                     :field_id "missing"})]
        (is (= {:class :recoverable :code ::field-stats/unknown-field} error))
        (is (str/includes? output (str "Field missing was not found in table " (mt/id :products)
                                       ". Valid field IDs:")))
        (is (str/includes? output (str (mt/id :products :category))))
        (is (str/includes? output "Retry with one of these field IDs."))))))

(deftest field-values-refusals-name-the-requested-entity-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-current-user (mt/user->id :rasta)
      (doseq [profile [:document-generate-content :slackbot]
              table-id [(mt/id :products) Integer/MAX_VALUE]]
        (is (= {:error {:class :recoverable :code :metabase.metabot.tools.recoverable.common/not-found}
                ;; both profiles offer `search`, so the step that names it stays
                :output (str "Table " table-id " was not found. It may not exist, or you may not have access to it."
                             "\nCall `search` to find the entity you want and use an id from the results.")}
               (invoke-metadata profile "get_field_values"
                                {:data_source "table" :source_id table-id :field_id 1})))))))

(deftest field-values-id-below-one-is-not-found-test
  (testing "a guessed source id below 1 is the recoverable not-found error, so the turn goes on"
    (mt/as-admin
      (doseq [profile [:document-generate-content :slackbot]
              [data-source kind] [["table" "Table"] ["model" "Model"] ["metric" "Metric"] ["question" "Question"]]
              source-id [0 -1]]
        (testing (str profile " " data-source " " source-id)
          (is (= {:error  {:class :recoverable :code :metabase.metabot.tools.recoverable.common/not-found}
                  :output (str kind " " source-id " was not found. It may not exist, or you may not have access to"
                               " it.\nCall `search` to find the entity you want and use an id from the results.")}
                 (invoke-metadata profile "get_field_values"
                                  {:data_source data-source :source_id source-id :field_id "status"}))))))))

(defn- turn-field-values-fn
  "The `get_field_values` function of one turn of `profile`: every call shares one memory atom."
  [profile]
  (binding [scope/*current-user-scope* #{"*"}]
    (get-in (metabot.tools/->entries (:tools (profiles/get-profile profile)) (atom {}) nil profile)
            ["get_field_values" :fn])))

(deftest repeated-identical-field-values-are-refused-test
  (mt/as-admin
    (doseq [profile [:document-generate-content :slackbot]]
      (testing profile
        (let [values-in-turn (turn-field-values-fn profile)
              table-id       (mt/id :products)
              category-id    (mt/id :products :category)
              args           {:data_source "table" :source_id table-id :field_id category-id}]
          (testing "the first and second identical calls return the values, with the field id as a number or a string"
            (doseq [field-id [category-id (str category-id)]]
              (let [{:keys [error output]} (values-in-turn (assoc args :field_id field-id))]
                (is (nil? error))
                (is (str/includes? output "Gizmo")))))
          (testing "a call for another field between them is not refused, and does not start the count again"
            (is (nil? (:error (values-in-turn (assoc args :field_id (mt/id :products :vendor)))))))
          (testing "the third identical call is a recoverable error that names the way out"
            (is (= {:error  {:class :recoverable :code ::metadata-tools/already-read-values}
                    :output (str "You already read the values of field " category-id " of table " table-id
                                 " in this turn, and they have not changed.\nUse the user's value in the spelling of"
                                 " the list that the call returned. The list is a sample: if it does not have the value,"
                                 " use the value in the same format, never another listed value. Then build the query"
                                 " or the answer now.")}
                   (values-in-turn args))))
          (testing "a new turn reads the values again"
            (is (nil? (:error ((turn-field-values-fn profile) args))))))))))

(deftest inaccessible-field-ids-use-accessible-suggestions-test
  (mt/as-admin
    (mt/with-dynamic-fn-redefs [metabot.perms/sandbox-restricted-fields
                                (fn [_] {(mt/id :products) #{(mt/id :products :id)}})]
      (doseq [profile [:document-generate-content :slackbot]
              field-id [(mt/id :products :category) Integer/MAX_VALUE]]
        (let [result (invoke-metadata profile "get_field_values"
                                      {:data_source "table" :source_id (mt/id :products) :field_id field-id})]
          (is (= {:error {:class :recoverable :code ::field-stats/unknown-field}
                  :output (str "Field " field-id " was not found in table " (mt/id :products)
                               ". Valid field IDs: [" (mt/id :products :id) "]."
                               "\nRetry with one of these field IDs.")}
                 result)))))))

(deftest field-values-accept-emitted-column-aliases-test
  (mt/as-admin
    (let [mp (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                    (lib/aggregate (lib/count)))
          col (first (lib/returned-columns query))
          field-id (:field_id (tools.u/->result-column query col))]
      (mt/with-temp [:model/Card {card-id :id} {:type :question :dataset_query query}]
        (doseq [profile [:document-generate-content :slackbot]
                data-source ["question" "report"]]
          (is (string? field-id))
          (is (=? {:structured-output {:field_id field-id :result-type :field-metadata}
                   :output #(str/includes? % "<field-metadata")}
                  (invoke-metadata profile "get_field_values"
                                   {:data_source data-source :source_id card-id :field_id field-id}))))))))

(deftest destination-database-field-values-are-not-found-test
  (mt/as-admin
    (mt/with-temp [:model/Database {router-id :id} {}
                   :model/Database {destination-id :id} {:router_database_id router-id}
                   :model/Card {card-id :id} {:type :question :database_id destination-id}]
      (let [table-id (t2/insert-returning-pk! (t2/table-name :model/Table)
                                              {:db_id destination-id :name "destination-table" :active true
                                               :created_at [:now] :updated_at [:now]})]
        (testing "destination databases cannot be addressed directly"
          (doseq [profile [:document-generate-content :slackbot]
                  [data-source source-id] [["table" table-id] ["model" card-id] ["metric" card-id]
                                           ["question" card-id] ["report" card-id]]]
            (is (=? {:error {:class :recoverable :code :metabase.metabot.tools.recoverable.common/not-found}}
                    (invoke-metadata profile "get_field_values"
                                     {:data_source data-source :source_id source-id :field_id 1}))))
          (doseq [profile [:document-generate-content :slackbot]]
            (let [{:keys [error output]} (invoke-metadata profile "list_available_fields"
                                                          {:table_ids [table-id]
                                                           :model_ids [card-id] :metric_ids [card-id]})]
              (is (= {:class :recoverable :code :metabase.metabot.tools.core/all-items-failed} error))
              (doseq [[kind id] [["Table" table-id] ["Model" card-id] ["Metric" card-id]]]
                (is (str/includes? output (str kind " " id " was not found.")))))))))))

(deftest field-values-validates-the-data-source-test
  (doseq [profile [:document-generate-content :slackbot]]
    (is (=? {:error {:class :validation :code :invalid-arguments}
             :output #(str/includes? % "data_source")}
            (invoke-metadata profile "get_field_values"
                             {:data_source "bogus" :source_id 1 :field_id 1})))))

(deftest metadata-accepts-fifteen-ids-test
  (mt/as-admin
    (mt/with-dynamic-fn-redefs [entity-details/get-table-details
                                (fn [{:keys [entity-id entity-type]}]
                                  {:structured-output {:id entity-id :type entity-type :name "Birds" :fields []}})
                                entity-details/get-metric-details
                                (fn [{:keys [metric-id]}] {:structured-output {:id metric-id :type :metric :name "Bird count"}})]
      (mt/with-temp [:model/Card {model-id :id} {:type :model}
                     :model/Card {metric-id :id} {:type :metric}]
        (doseq [profile [:document-generate-content :slackbot]]
          (let [result (invoke-metadata profile "list_available_fields"
                                        {:table_ids (repeat 5 (mt/id :orders))
                                         :model_ids (repeat 5 model-id) :metric_ids (repeat 5 metric-id)})]
            (is (nil? (:error result)))
            (is (= [5 5 5] (mapv #(count (get-in result [:structured-output %])) [:tables :models :metrics])))))))))

(deftest unknown-field-suggestions-respect-column-permissions-test
  (mt/as-admin
    (let [allowed-id (mt/id :products :id)]
      (mt/with-dynamic-fn-redefs [metabot.perms/sandbox-restricted-fields
                                  (fn [_] {(mt/id :products) #{allowed-id}})]
        (doseq [profile [:document-generate-content :slackbot]]
          (is (= (str "Field missing was not found in table " (mt/id :products)
                      ". Valid field IDs: [" allowed-id "]."
                      "\nRetry with one of these field IDs.")
                 (:output (invoke-metadata profile "get_field_values"
                                           {:data_source "table" :source_id (mt/id :products)
                                            :field_id "missing"})))))))))

(deftest metadata-failures-name-each-source-test
  (mt/as-admin
    (mt/with-temp [:model/Card {model-id :id} {:type :model}
                   :model/Card {metric-id :id} {:type :metric}]
      (doseq [profile [:document-generate-content :slackbot]
              failure [(fn [_] {:output "private driver text"})
                       (fn [_] (throw (ex-info "private parser text" {})))
                       (fn [_] (throw (AssertionError. "private failure")))]]
        (mt/with-dynamic-fn-redefs [entity-details/get-table-details failure
                                    entity-details/get-metric-details failure]
          (let [result (invoke-metadata profile "list_available_fields"
                                        {:table_ids [(mt/id :orders)] :model_ids [model-id] :metric_ids [metric-id]})]
            (is (= {:class :recoverable :code :metabase.metabot.tools.core/all-items-failed} (:error result)))
            (is (not (str/includes? (:output result) "private")))
            (doseq [[kind id] [["table" (mt/id :orders)] ["model" model-id] ["metric" metric-id]]]
              (is (str/includes? (:output result) (str "Could not load metadata for " kind " " id "."))))))))))

(deftest field-values-accept-numeric-strings-test
  (mt/as-admin
    (doseq [profile [:document-generate-content :slackbot]]
      (is (=? {:structured-output {:field_id (str (mt/id :products :category))}
               :output #(str/includes? % "<field-metadata")}
              (invoke-metadata profile "get_field_values"
                               {:data_source "table" :source_id (str (mt/id :products))
                                :field_id (str (mt/id :products :category))}))))))

(deftest get-field-values-holds-no-sample-advice-test
  (let [sample-rule (str "Field values and statistics come from a sample. Use them to plan a query (value format, "
                         "empty values), never to answer the question. Use the user's value even when the sample does "
                         "not have it, in the format that the sample shows, and say so in your answer.")]
    (testing "the result has the field and no advice on sample values"
      (mt/as-admin
        (doseq [profile [:document-generate-content :slackbot]]
          (let [{:keys [output]} (invoke-metadata profile "get_field_values"
                                                  {:data_source "table" :source_id (mt/id :products)
                                                   :field_id (mt/id :products :category)})]
            (is (str/includes? output "<field-metadata"))
            (is (not (str/includes? output "are sample data")))
            (is (not (str/includes? output sample-rule)))
            (is (not (str/includes? output "<instructions>")))))))
    (testing "the description states the rule once for every call"
      (is (str/includes? (:description (tools/declaration metadata-tools/get-field-values-tool)) sample-rule)))))

(deftest numeric-column-aliases-keep-their-identity-test
  (mt/with-test-user :crowberto
    (let [mp (mt/metadata-provider)
          query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
          physical-column (first (lib/returned-columns query))
          aggregate-query (lib/aggregate query (lib/count))
          alias-column (assoc (first (lib/returned-columns aggregate-query))
                              :lib/desired-column-alias (str (:id physical-column))
                              :fingerprint {:global {:distinct-count 17}})
          field-id (:field_id (tools.u/->result-column aggregate-query alias-column))]
      (mt/with-temp [:model/Card {card-id :id} {:type :question :dataset_query aggregate-query}]
        (mt/with-dynamic-fn-redefs [lib/returned-columns (constantly [alias-column])
                                    lib/visible-columns (constantly [physical-column])]
          (doseq [profile [:document-generate-content :slackbot]]
            (is (=? {:structured-output {:field_id field-id
                                         :value_metadata {:statistics {:distinct-count 17}}}}
                    (invoke-metadata profile "get_field_values"
                                     {:data_source "question" :source_id card-id :field_id field-id})))))))))

(deftest native-card-aliases-match-the-metadata-output-test
  (mt/as-admin
    (let [query (lib/native-query (mt/metadata-provider) "SELECT 17 AS \"bird_count\"")
          columns (-> query qp/process-query :data :results_metadata :columns)]
      (mt/with-temp [:model/Card {question-id :id} {:type :question :dataset_query query :result_metadata columns}
                     :model/Card {model-id :id} {:type :model :dataset_query query :result_metadata columns}]
        (doseq [[data-source source-id entity-type] [["question" question-id :question]
                                                     ["report" question-id :question]
                                                     ["model" model-id :model]]
                :let [metadata (entity-details/get-table-details
                                {:entity-type entity-type :entity-id source-id
                                 :with-fields? true :with-field-values? false
                                 :with-related-tables? false :with-metrics? false
                                 :with-measures? false :with-segments? false})
                      field-id (get-in metadata [:structured-output :fields 0 :field_id])]
                profile [:document-generate-content :slackbot]]
          (is (string? field-id))
          (is (=? {:structured-output {:field_id field-id :result-type :field-metadata}}
                  (invoke-metadata profile "get_field_values"
                                   {:data_source data-source :source_id source-id :field_id field-id}))))))))

(deftest metadata-cards-in-the-wrong-list-are-read-at-their-own-type-test
  (mt/as-admin
    (let [mp    (mt/metadata-provider)
          query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
      (mt/with-temp [:model/Card {model-id :id} {:type :model :dataset_query query}
                     :model/Card {metric-id :id} {:type :metric :dataset_query (lib/aggregate query (lib/count))}]
        (doseq [profile [:document-generate-content :slackbot]]
          (testing (str profile " list_available_fields")
            (let [{:keys [error structured-output]}
                  (invoke-metadata profile "list_available_fields"
                                   {:table_ids [] :model_ids [metric-id] :metric_ids [model-id]})]
              (is (nil? error))
              (is (=? {:models    [{:id model-id :type :model}]
                       :metrics   [{:id metric-id :type :metric}]
                       :questions []
                       :errors    []}
                      structured-output))))
          (testing (str profile " get_field_values with a model as a metric")
            (is (=? {:structured-output {:field_id (mt/id :orders :id) :result-type :field-metadata}}
                    (invoke-metadata profile "get_field_values"
                                     {:data_source "metric" :source_id model-id :field_id (mt/id :orders :id)})))))))))

(deftest question-passed-as-metric-or-model-is-returned-as-question-test
  (testing "A user can call a saved question a metric, and the field tools have no question ID argument (BOT-2545)"
    (mt/as-admin
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :quantity)) 5)))]
        (mt/with-temp [:model/Card {question-id :id} {:type :question :name "Big orders" :dataset_query query}]
          (doseq [profile [:document-generate-content :slackbot]
                  ids-key [:metric_ids :model_ids]]
            (testing (str profile " " ids-key)
              (let [{:keys [error output structured-output]}
                    (invoke-metadata profile "list_available_fields"
                                     (assoc {:table_ids [] :model_ids [] :metric_ids []} ids-key [question-id]))]
                (is (nil? error))
                (is (=? {:metrics   []
                         :models    []
                         :errors    []
                         :questions [{:id question-id :type :question :name "Big orders" :fields seq}]}
                        structured-output))
                (testing "the output names the card as a question and includes its saved query with the filter"
                  (is (str/includes? output (str "<metabase_question id=\"" question-id "\"")))
                  (is (str/includes? output "The cards in <questions> are saved questions, not metrics or models."))
                  (is (re-find #"(?s)<query>.*\"ORDERS\".*\"QUANTITY\".*</query>" output)))
                (testing "the output includes the question's fields"
                  (is (str/includes? output "### Fields"))
                  (is (str/includes? output (str "<field id=\"" (mt/id :orders :quantity) "\" name=\"QUANTITY\""))))))
            (doseq [data-source ["metric" "model"]]
              (testing (str profile " get_field_values with data_source " data-source)
                (is (=? {:structured-output {:field_id (mt/id :orders :quantity) :result-type :field-metadata}}
                        (invoke-metadata profile "get_field_values"
                                         {:data_source data-source
                                          :source_id   question-id
                                          :field_id    (mt/id :orders :quantity)})))))))))))

(deftest pivot-question-fields-round-trip-test
  (mt/as-admin
    (let [mp (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                    (lib/aggregate (lib/count))
                    (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total))))
                    (lib/breakout (lib/with-temporal-bucket
                                    (lib.metadata/field mp (mt/id :orders :created_at)) :month)))]
      (mt/with-temp [:model/Card {card-id :id} {:type :question :display :pivot :dataset_query query}]
        (let [fields (get-in (entity-details/get-table-details
                              {:entity-type :question :entity-id card-id
                               :with-fields? true :with-field-values? false :with-related-tables? false
                               :with-metrics? false :with-measures? false :with-segments? false})
                             [:structured-output :fields])]
          (is (= 3 (count fields)))
          (doseq [profile [:document-generate-content :slackbot]
                  {field-id :field_id} fields]
            (is (=? {:structured-output {:field_id field-id :result-type :field-metadata}}
                    (invoke-metadata profile "get_field_values"
                                     {:data_source "question" :source_id card-id :field_id field-id})))))))))

(deftest unknown-field-names-card-source-test
  (mt/as-admin
    (let [mp (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                    (lib/aggregate (lib/count)))]
      (doseq [card-type [:model :question :metric]]
        (mt/with-temp [:model/Card {card-id :id} {:type card-type :dataset_query query}]
          (doseq [profile [:document-generate-content :slackbot]
                  data-source (if (= card-type :question) ["question" "report"] [(name card-type)])]
            (is (=? {:error {:class :recoverable :code ::field-stats/unknown-field}
                     :output #(str/starts-with? % (str "Field missing was not found in " (name card-type)
                                                       " " card-id ". Valid field IDs:"))}
                    (invoke-metadata profile "get_field_values"
                                     {:data_source data-source :source_id card-id :field_id "missing"})))))))))

(deftest wide-table-field-suggestions-keep-recovery-test
  (mt/as-admin
    (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "WIDE_BIRDS" :active true}]
      (t2/insert! :model/Field (for [i (range 1300)]
                                 {:table_id table-id :name (str "BIRD_" i) :base_type :type/Integer
                                  :database_type "INTEGER" :active true}))
      (doseq [[profile tool-name args] [[:document-generate-content "get_field_values"
                                         {:data_source "table" :source_id table-id :field_id "missing"}]
                                        [:slackbot "get_field_values"
                                         {:data_source "table" :source_id table-id :field_id "missing"}]
                                        [:internal "read_resource"
                                         {:uris [(str "metabase://table/" table-id "/fields/missing")]}]]]
        (let [{:keys [error output]} (invoke-metadata profile tool-name args)
              ids (second (re-find #"Valid field IDs: \[([^\]]*)\]" output))]
          (is (= :recoverable (:class error)))
          (is (str/includes? output (str "Field missing was not found in table " table-id ".")))
          (is (= 100 (count (re-seq #"\d+" (or ids "")))))
          (is (str/includes? output "and 1200 more"))
          (is (str/includes? output "Retry with one of these field IDs."))
          (is (< (count output) 4000)))))))

(defn- invoke-field-detail
  [profile data-source source-id field-id]
  (if (= profile :internal)
    (invoke-metadata profile "read_resource"
                     {:uris [(str "metabase://" (if (= data-source "report") "question" data-source)
                                  "/" source-id (if (= data-source "metric") "/dimensions/" "/fields/") field-id)]})
    (invoke-metadata profile "get_field_values"
                     {:data_source data-source :source_id source-id :field_id field-id})))

(deftest field-details-check-every-card-type-test
  (mt/as-admin
    (let [mp (mt/metadata-provider)
          query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
      (mt/with-temp [:model/Card {model-id :id} {:type :model :dataset_query query}
                     :model/Card {question-id :id} {:type :question :dataset_query query}
                     :model/Card {metric-id :id} {:type :metric :dataset_query (lib/aggregate query (lib/count))}]
        (doseq [profile [:document-generate-content :slackbot :internal]
                [actual-type source-id] [["model" model-id] ["question" question-id] ["metric" metric-id]]
                data-source ["model" "question" "report" "metric"]
                :let [expected-type (if (= data-source "report") "question" data-source)]
                :when (not= actual-type expected-type)]
          (testing (str profile " " actual-type " as " data-source)
            (let [{:keys [error output] :as result} (invoke-field-detail profile data-source source-id (mt/id :orders :id))]
              (if (= profile :internal)
                (do
                  (is (= {:class :recoverable :code :metabase.metabot.tools.core/all-items-failed} error))
                  (is (str/includes? (or output "")
                                     (str "Card " source-id " is a " actual-type ", not a " expected-type "."
                                          "\nRead `metabase://" actual-type "/" source-id
                                          (if (= actual-type "metric") "/dimensions/" "/fields/")
                                          (mt/id :orders :id) "` instead."))))
                ;; `get_field_values` reads a card at its own type
                (is (=? {:structured-output {:field_id (mt/id :orders :id) :result-type :field-metadata}}
                        result))))))))))

(deftest question-field-details-use-returned-columns-test
  (mt/as-admin
    (let [mp (mt/metadata-provider)
          query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
      (doseq [[display card-query unreturned-id]
              [[:pivot (-> query (lib/aggregate (lib/count))
                           (lib/breakout (lib/with-temporal-bucket
                                           (lib.metadata/field mp (mt/id :orders :created_at)) :month)))
                (mt/id :orders :quantity)]
               [:table (lib/with-fields query [(lib.metadata/field mp (mt/id :orders :product_id))])
                (mt/id :products :category)]]]
        (mt/with-temp [:model/Card {card-id :id} {:type :question :display display :dataset_query card-query}]
          (let [fields (get-in (entity-details/get-table-details
                                {:entity-type :question :entity-id card-id
                                 :with-fields? true :with-field-values? false :with-related-tables? false
                                 :with-metrics? false :with-measures? false :with-segments? false})
                               [:structured-output :fields])
                valid-ids (mapv :field_id fields)
                message (str "Field " unreturned-id " was not found in question " card-id
                             ". Valid field IDs: " (pr-str valid-ids) ".\nRetry with one of these field IDs.")]
            (is (seq fields))
            (doseq [profile [:document-generate-content :slackbot :internal]
                    data-source ["question" "report"]]
              (let [{:keys [error output]} (invoke-field-detail profile data-source card-id unreturned-id)]
                (is (= :recoverable (:class error)))
                (is (str/includes? output message))))))))))

(deftest native-pivot-fields-use-saved-result-metadata-test
  (mt/with-test-user :crowberto
    (let [query (lib/native-query (mt/metadata-provider) "SELECT 17 AS \"bird_count\"")
          columns (-> query qp/process-query :data :results_metadata :columns)]
      (mt/with-temp [:model/Card {card-id :id} {:type :question :display :pivot :dataset_query query
                                                :result_metadata columns}]
        (let [listed (invoke-metadata :internal "read_resource"
                                      {:uris [(str "metabase://question/" card-id "/fields")]})]
          (is (= ["bird_count"] (mapv :field_id (get-in listed [:structured-output 0 :fields])))))
        (doseq [profile [:document-generate-content :slackbot :internal]
                data-source ["question" "report"]]
          (let [result (invoke-field-detail profile data-source card-id "bird_count")]
            (is (nil? (:error result)))
            (is (str/includes? (:output result) "bird_count"))))))))

(deftest empty-field-suggestions-offer-another-source-test
  (mt/as-admin
    (let [query (lib/native-query (mt/metadata-provider) "SELECT 17 AS \"bird_count\"")]
      (mt/with-temp [:model/Card {card-id :id} {:type :question :dataset_query query :result_metadata []}]
        (doseq [profile [:document-generate-content :slackbot :internal]]
          (let [{:keys [error output]} (invoke-field-detail profile "question" card-id "missing")]
            (is (= :recoverable (:class error)))
            (is (str/includes? output
                               (str "Field missing was not found in question " card-id "."
                                    " No accessible field IDs are available for this data source."
                                    "\nChoose another data source.")))))))))

(defn- check-unrestricted-statistics [card-id statistics]
  (doseq [profile [:document-generate-content :slackbot]]
    (let [responses (for [user [:crowberto :rasta]]
                      (mt/with-test-user user
                        (let [result (invoke-metadata profile "get_field_values"
                                                      {:data_source "question" :source_id card-id :field_id "bird_count"})]
                          (is (nil? (:error result)))
                          (is (= {:result-type :field-metadata :field_id "bird_count"
                                  :reference_name "bird_count"
                                  :value_metadata {:statistics statistics}}
                                 (:structured-output result)))
                          result)))]
      (is (apply = responses)))))

(deftest unrestricted-virtual-column-statistics-do-not-require-source-tables-test
  (let [mp (mt/metadata-provider)
        query (lib/native-query mp "SELECT 17 AS \"bird_count\"")
        required-query (lib/native-query mp "SELECT 17 AS \"bird_count\" WHERE 1 < {{max_id}}")
        columns (mt/as-admin (-> query qp/process-query :data :results_metadata :columns))
        statistics (merge {:distinct-count 1 :percent-null 0.0}
                          (get-in columns [0 :fingerprint :type :type/Number]))]
    (doseq [query [query
                   (lib/native-query mp "SELECT 17 AS \"bird_count\" FROM \"missing_statistics_source\"")
                   (lib/with-template-tags required-query
                     (mapv #(assoc % :type :number :required true) (lib/template-tags required-query)))]]
      (mt/with-temp [:model/Card {card-id :id} {:type :question :dataset_query query :result_metadata columns}]
        (check-unrestricted-statistics card-id statistics)))
    (mt/with-temp [:model/Card {card-id :id} {:type :question :dataset_query query :result_metadata columns}]
      (with-redefs [driver.u/trusted-for-table-permissions? #{}]
        (check-unrestricted-statistics card-id statistics)))
    (mt/with-temp [:model/Card {inner-id :id} {:type :question :dataset_query query :result_metadata columns}
                   :model/Card {outer-id :id} {:type :question
                                               :dataset_query (lib/query mp (lib.metadata/card mp inner-id))
                                               :result_metadata columns}]
      (t2/delete! :model/Card :id inner-id)
      (check-unrestricted-statistics outer-id statistics))))

(deftest virtual-column-statistics-respect-blocked-source-tables-test
  (testing "A question that reads a blocked table, directly or through a join, gets no statistics from
            `get_field_values`; a question on an allowed table gets the same result as an admin"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/view-data :unrestricted)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/create-queries :query-builder)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/view-data :blocked)
          (perms/set-table-permission! (perms/all-users-group) (mt/id :categories) :perms/create-queries :no)
          (let [mp           (mt/metadata-provider)
                categories   (lib.metadata/table mp (mt/id :categories))
                venues-query (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                joined-query (lib/join venues-query
                                       (lib/join-clause categories
                                                        [(lib/= (lib.metadata/field mp (mt/id :venues :category_id))
                                                                (lib.metadata/field mp (mt/id :categories :id)))]))]
            (doseq [[label query blocked?] [["a blocked table" (lib/query mp categories) true]
                                            ["a join to a blocked table" joined-query true]
                                            ["an allowed table" venues-query false]]]
              (testing label
                (let [query   (lib/aggregate query (lib/count))
                      columns (mt/as-admin (-> query qp/process-query :data :results_metadata :columns))]
                  (mt/with-temp [:model/Card {card-id :id} {:type :question :database_id (mt/id)
                                                            :dataset_query query :result_metadata columns}]
                    (mt/user-http-request :rasta :post (if blocked? 403 202) (str "card/" card-id "/query"))
                    (doseq [profile [:document-generate-content :slackbot]]
                      (testing profile
                        (let [args         {:data_source "question" :source_id card-id :field_id "count"}
                              unrestricted (mt/with-test-user :rasta
                                             (mt/as-admin (invoke-metadata profile "get_field_values" args)))
                              result       (mt/with-test-user :rasta (invoke-metadata profile "get_field_values" args))]
                          (is (some? (get-in unrestricted [:structured-output :value_metadata :statistics])))
                          (if blocked?
                            (is (= {:result-type :field-metadata :field_id "count" :reference_name "count"
                                    :value_metadata nil}
                                   (:structured-output result)))
                            (is (= unrestricted result))))))))))))))))

(deftest joined-metric-dimensions-round-trip-test
  (mt/as-admin
    (let [mp (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                    (lib/join (lib/join-clause
                               (lib.metadata/table mp (mt/id :reviews))
                               [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                                       (lib.metadata/field mp (mt/id :reviews :product_id)))]))
                    (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Card {metric-id :id} {:type :metric :dataset_query query}]
        (let [dimensions (->> (entity-details/get-metric-details
                               {:metric-id metric-id :with-field-values? false})
                              :structured-output :join-required-dimensions (mapcat :dimensions))
              valid-ids (mapv :field_id dimensions)]
          (is (some #{(mt/id :reviews :rating)} valid-ids))
          (doseq [profile [:document-generate-content :slackbot :internal]]
            (doseq [field-id valid-ids]
              (let [{:keys [error structured-output]} (invoke-field-detail profile "metric" metric-id field-id)]
                (is (nil? error))
                (is (=? {:field_id (if (= profile :internal) (str field-id) field-id)}
                        (if (= profile :internal) (first structured-output) structured-output)))))
            (let [{:keys [output]} (invoke-field-detail profile "metric" metric-id "missing")]
              (is (str/includes? output (str "Field missing was not found in metric " metric-id ".")))
              (doseq [field-id valid-ids]
                (is (str/includes? output (str field-id)))))))))))

(deftest card-resource-types-name-the-real-kind-test
  (mt/as-admin
    (let [mp (mt/metadata-provider)
          query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
      (doseq [actual-type [:model :question :metric]]
        (mt/with-temp [:model/Card {card-id :id} {:type actual-type
                                                  :dataset_query (if (= actual-type :metric)
                                                                   (lib/aggregate query (lib/count)) query)}]
          (doseq [expected-type [:model :question :metric]
                  :when (not= expected-type actual-type)
                  path (if (= expected-type :metric) ["" "/dimensions"] ["" "/fields" "/sources"])]
            (let [{:keys [error output]} (invoke-metadata :internal "read_resource"
                                                          {:uris [(str "metabase://" (name expected-type)
                                                                       "/" card-id path)]})]
              (is (= :recoverable (:class error)))
              (is (str/includes? output (str "Card " card-id " is a " (name actual-type)
                                             ", not a " (name expected-type) ".")))
              (is (str/includes? output (str "metabase://" (name actual-type) "/" card-id))))))))))
