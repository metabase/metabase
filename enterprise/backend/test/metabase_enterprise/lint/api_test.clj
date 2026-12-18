(ns metabase-enterprise.lint.api-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [malli.core :as mc]
   [metabase-enterprise.data-testing.core :as data-testing]
   [metabase-enterprise.data-testing.test-util :as data-testing.tu]
   [metabase-enterprise.dependencies.analysis-finding :as deps.analysis-finding]
   [metabase-enterprise.dependencies.calculation :as deps.calculation]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.findings :as deps.findings]
   [metabase-enterprise.dependencies.models.analysis-finding :as models.analysis-finding]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.lint.api :as lint.api]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.config.core :as config]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.validate :as lib.schema.validate]
   [metabase.queries.models.card :as card]
   [metabase.test :as mt]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(def ^:private cleanup-models
  [:model/Card :model/Dependency :model/DependencyStatus
   :model/AnalysisFinding :model/AnalysisFindingError :model/AnalysisFindingStatus])

(defn- create-card!
  [user card-name card-type query]
  (first (card/create-cards! [(assoc {:name                   card-name
                                      :database_id            (mt/id)
                                      :display                :table
                                      :query_type             :query
                                      :type                   card-type
                                      :dataset_query          query
                                      :visualization_settings {}} :creator_id (:id user))])))

(defn- create-card-filtering-total!
  "A question on `source-card` that filters on its TOTAL column, which only the orders table has."
  [user source-card card-name]
  (let [query (deps.test/card-query (:id source-card))
        total (first (filter #(= (:id %) (mt/id :orders :total)) (lib/filterable-columns query)))]
    (create-card! user card-name :question (lib/filter query (lib/> total 100)))))

(defn- update-card-query!
  [card query]
  (lib-be/with-metadata-provider-cache
    (card/update-cards! [{:id (:id card) :dataset_query query}])))

(defn- do-with-broken-model!
  "Call `f` with a model of the orders table and what `create-dependents!` builds on it, once the model is pointed at
  the products table, which has no TOTAL column."
  [create-dependents! f]
  (mt/with-premium-features #{:dependencies}
    (mt/with-temp [:model/User user {:email "lint@test.com"}]
      (mt/with-model-cleanup cleanup-models
        (let [[model-card dependents]
              (lib-be/with-metadata-provider-cache
                (let [model-card (create-card! user "Lint model" :model (deps.test/table-query :orders))]
                  [model-card (create-dependents! user model-card)]))]
          (update-card-query! model-card (deps.test/table-query :products))
          (f model-card dependents))))))

(defn- do-with-native-card!
  "Call `f` with a card whose native SQL is `sql`."
  [sql f]
  (mt/with-premium-features #{:dependencies}
    (mt/with-model-cleanup cleanup-models
      (mt/with-temp [:model/Card native-card {:name          "Lint native"
                                              :dataset_query (lib/native-query (mt/metadata-provider) sql)}]
        (f native-card)))))

(defn- do-with-broken-native-card!
  "Call `f` with a card whose native SQL reads a table that does not exist."
  [f]
  (do-with-native-card! "SELECT * FROM orderz" f))

(defn- do-with-plain-native-card!
  "Call `f` with a card whose native SQL is fine."
  [f]
  (do-with-native-card! "SELECT 1" f))

(defn- lint-report
  "The lint report as Crowberto, which drains the analysis jobs first."
  ([]
   (mt/user-http-request :crowberto :post 200 "ee/lint"))
  ([body]
   (mt/user-http-request :crowberto :post 200 "ee/lint" body)))

(defn- card-results
  [report card]
  (filterv #(= (:entity_id card) (:entity_id %)) (:results report)))

(deftest rules-cover-every-analysis-error-type-test
  (is (= (conj (set (mc/children (mr/resolve-schema ::lib.schema.validate/validate-error-type))) :no-tests)
         (set (keys @#'lint.api/rules)))))

(deftest every-analysis-error-type-has-a-message-test
  (doseq [error-type (mc/children (mr/resolve-schema ::lib.schema.validate/validate-error-type))
          detail     [nil "DETAIL"]
          cause      [nil
                      {:type :card, :id 1, :entity_id "cardcardcardcardcardc", :name "Cause"}
                      {:type :card, :id 1, :entity_id nil, :name nil}]]
    (testing (pr-str error-type detail cause)
      (is (string? (#'lint.api/message {:type error-type, :detail detail, :cause cause}))))))

(def ^:private untested-transform
  {:type :transform :id 1 :entity_id "untested-transform-id" :name "Untested" :kind "transform" :collection_id nil})

(defn- status-and-summary
  "The status and summary of the report of `failed` and `untested` entities. The endpoint's cover the whole app DB,
  where other namespaces may leave failing entities."
  ([failed]
   (status-and-summary failed []))
  ([failed untested]
   (select-keys (#'lint.api/report failed untested) [:status :summary])))

(deftest ^:synchronized report-status-and-summary-test
  (testing "the report passes with zero counts when no entity failed"
    (is (= {:status :passed :summary {:errors 0 :warnings 0 :entities 0}}
           (status-and-summary []))))
  (testing "the report fails and counts one error on one entity for one broken card"
    (do-with-broken-native-card!
     (fn [native-card]
       (deps.findings/drain-pending! {})
       (is (= {:status :failed :summary {:errors 1 :warnings 0 :entities 1}}
              (status-and-summary (filterv #(= (:entity_id native-card) (:entity_id %))
                                           (deps.findings/failed-entities {}))))))))
  (testing "a warning leaves the report passing"
    (is (= {:status :passed :summary {:errors 0 :warnings 1 :entities 1}}
           (status-and-summary [] [untested-transform]))))
  (testing "an entity with both an error and a warning counts once"
    (let [failed (-> untested-transform
                     (dissoc :kind)
                     (assoc :errors [{:type :syntax-error :detail nil :cause nil}]))
          report (#'lint.api/report [failed] [untested-transform])]
      (is (= {:status :failed :summary {:errors 1 :warnings 1 :entities 1}}
             (select-keys report [:status :summary])))
      (is (= [:syntax-error :no-tests] (map :rule_id (:results report)))))))

(deftest requires-superuser-test
  (mt/with-premium-features #{:dependencies}
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :post 403 "ee/lint")))))

(deftest ^:synchronized broken-card-with-cause-test
  (testing "POST /api/ee/lint reports an entity broken by another, with that entity as the cause"
    (do-with-broken-model!
     #(create-card-filtering-total! %1 %2 "Lint dependent")
     (fn [model-card dependent-card]
       ;; No job runs in between: the endpoint drains the pending analysis itself.
       (let [report (lint-report)]
         (is (= "failed" (:status report)))
         (is (= {:id   (:id dependent-card)
                 :type "card"
                 :data {:name "Lint dependent" :collection_id nil}}
                (get-in report [:entities (keyword (:entity_id dependent-card))])))
         (is (= [{:rule_id   "missing-column"
                  :entity_id (:entity_id dependent-card)
                  :detail    "TOTAL"
                  :message   "Column TOTAL is not on card \"Lint model\""
                  :cause     {:type      "card"
                              :id        (:id model-card)
                              :entity_id (:entity_id model-card)
                              :name      "Lint model"}}]
                (card-results report dependent-card)))
         (is (= {:severity "error" :description "A query reads a column its source does not have."}
                (get-in report [:rules :missing-column]))))))))

(deftest ^:synchronized broken-native-sql-without-cause-test
  (testing "POST /api/ee/lint reports native SQL reading an unknown table, with no cause to trace it to"
    (do-with-broken-native-card!
     (fn [native-card]
       ;; The detail is the identifier as the test database's parser resolves it: H2 upper-cases it.
       (is (= [{:rule_id   "missing-table-alias"
                :entity_id (:entity_id native-card)
                :detail    "ORDERZ"
                :message   "Native SQL reads ORDERZ, which no known table matches"
                :cause     nil}]
              (card-results (lint-report) native-card)))))))

(deftest ^:synchronized archived-and-internal-content-left-out-test
  (testing "POST /api/ee/lint leaves out archived entities and internal content"
    (do-with-broken-model!
     (fn [user model-card]
       [(create-card-filtering-total! user model-card "Lint archived")
        (create-card-filtering-total! user model-card "Lint internal")])
     (fn [_model-card [archived-card internal-card]]
       (card/update-cards! [{:id (:id archived-card) :archived true}])
       (t2/update! :model/Card :id (:id internal-card) {:creator_id config/internal-mb-user-id})
       (let [analyzed?       #(t2/exists? :model/AnalysisFinding :entity_type "card" :entity_id (:id %))
             metadata-status #(t2/select-one
                               [:model/ResultMetadataStatus :stale :fail_count :terminal :analysis_version]
                               :entity_type "card" :entity_id (:id archived-card))
             status-before   (metadata-status)
             report          (lint-report)]
         (doseq [card [archived-card internal-card]]
           (is (= [] (card-results report card)))
           (is (not (contains? (:entities report) (keyword (:entity_id card)))))
           (is (not (analyzed? card))))
         (testing "and doesn't try to re-derive the result metadata of an archived card nothing depends on"
           (is (= status-before (metadata-status))))
         (testing "and leaves their analysis to the scheduled job"
           (deps.analysis-finding/analyze-batch! 1000 {})
           (is (= [true true] (map analyzed? [archived-card internal-card])))))))))

(deftest ^:synchronized archived-segment-left-out-test
  (testing "POST /api/ee/lint leaves the analysis of an archived segment to the scheduled job"
    (mt/with-premium-features #{:dependencies}
      (mt/with-model-cleanup cleanup-models
        (let [mp         (mt/metadata-provider)
              definition (lib/query mp (lib.metadata/table mp (mt/id :products)))
              analyzed?  #(t2/exists? :model/AnalysisFinding :entity_type "segment" :entity_id %)]
          (mt/with-temp [:model/Segment {live-id :id}     {:table_id (mt/id :products) :definition definition}
                         :model/Segment {archived-id :id} {:table_id   (mt/id :products)
                                                           :definition definition
                                                           :archived   true}]
            (lint-report)
            (is (= [true false] (map analyzed? [live-id archived-id])))))))))

(deftest ^:synchronized result-metadata-re-derived-for-analysis-only-test
  (testing (str "POST /api/ee/lint re-derives the result metadata of a card that an analyzed entity reads, also "
                "through a snippet, and not that of a card only a dashboard depends on")
    (mt/with-premium-features #{:dependencies}
      (mt/with-temp [:model/User user {:email "lint@test.com"}]
        (mt/with-model-cleanup cleanup-models
          (let [[on-dashboard in-snippet] (lib-be/with-metadata-provider-cache
                                            (mapv #(create-card! user % :question (deps.test/table-query :orders))
                                                  ["Lint on dashboard" "Lint in snippet"]))
                tag                       (str "#" (:id in-snippet))
                snippet                   {:name          "lint_card_snippet"
                                           :content       (format "SELECT * FROM {{%s}}" tag)
                                           :template_tags {tag {:id           (str (random-uuid))
                                                                :name         tag
                                                                :display-name tag
                                                                :type         :card
                                                                :card-id      (:id in-snippet)}}}
                depends-on?               (fn [from-type from-id card]
                                            (t2/exists? :model/Dependency
                                                        :from_entity_type from-type :from_entity_id from-id
                                                        :to_entity_type :card :to_entity_id (:id card)))]
            (mt/with-temp [:model/Dashboard          {dashboard-id :id} {}
                           :model/DashboardCard      _ {:dashboard_id dashboard-id :card_id (:id on-dashboard)}
                           :model/NativeQuerySnippet {snippet-id :id} snippet]
              (lint-report)
              (is (depends-on? :dashboard dashboard-id on-dashboard))
              (is (depends-on? :snippet snippet-id in-snippet))
              (is (= {"Lint on dashboard" nil "Lint in snippet" 0}
                     (into {}
                           (map (juxt :name #(t2/select-one-fn :stale :model/ResultMetadataStatus
                                                               :entity_type "card" :entity_id (:id %))))
                           [on-dashboard in-snippet]))))))))))

(deftest synced-only-requires-remote-sync-test
  (mt/with-premium-features #{:dependencies}
    (is (= "synced_only requires remote sync to be enabled."
           (mt/user-http-request :crowberto :post 400 "ee/lint" {:synced_only true})))))

(deftest ^:synchronized synced-only-test
  (testing "POST /api/ee/lint with synced_only reports only synced entities"
    (mt/with-temp [:model/Collection synced {:name "Lint synced" :is_remote_synced true :location "/"}]
      (do-with-broken-model!
       (fn [user model-card]
         (let [unsynced-card (create-card-filtering-total! user model-card "Lint unsynced")]
           [(create-card-filtering-total! user model-card "Lint synced")
            unsynced-card
            (create-card! user "Lint unsynced dependent" :question (deps.test/card-query (:id unsynced-card)))]))
       (fn [model-card [synced-card unsynced-card _unsynced-dependent]]
         (remote-sync.tu/with-remote-sync ["https://github.com/test/repo.git" :read-write]
           (card/update-cards! [{:id (:id model-card) :collection_id (:id synced)}
                                {:id (:id synced-card) :collection_id (:id synced)}])
           (let [unsynced {:card #{(:id unsynced-card)}}
                 stale    (fn [status-model]
                            (t2/select-one-fn :stale status-model :entity_type "card" :entity_id (:id unsynced-card)))
                 report   (lint-report {:synced_only true})]
             (is (= ["missing-column"] (map :rule_id (card-results report synced-card))))
             (is (= [] (card-results report unsynced-card)))
             (testing "and leaves unsynced entities to the scheduled jobs"
               (is (not (t2/exists? :model/AnalysisFinding :entity_type "card" :entity_id (:id unsynced-card))))
               (is (not= 0 (stale :model/DependencyStatus))))
             (testing "and reports the unsynced entity without synced_only"
               (is (= ["missing-column"] (map :rule_id (card-results (lint-report) unsynced-card))))
               (is (= [0 0 0]
                      (map stale [:model/DependencyStatus :model/ResultMetadataStatus :model/AnalysisFindingStatus]))))
             (testing "and with synced_only leaves out an unsynced entity's stored finding and its pending work"
               (dependencies.db/mark-result-metadata-statuses-stale! unsynced)
               (dependencies.db/mark-analysis-finding-statuses-stale! unsynced)
               (let [report (lint-report {:synced_only true})]
                 (is (= ["missing-column"] (map :rule_id (card-results report synced-card))))
                 (is (= [] (card-results report unsynced-card)))
                 (is (not (contains? (:entities report) (keyword (:entity_id unsynced-card)))))
                 (is (= [1 1] (map stale [:model/ResultMetadataStatus :model/AnalysisFindingStatus]))))))))))))

(deftest ^:synchronized fixed-entity-no-longer-reported-test
  (testing "POST /api/ee/lint stops reporting an entity once it is fixed"
    (do-with-broken-model!
     #(create-card-filtering-total! %1 %2 "Lint dependent")
     (fn [model-card dependent-card]
       (is (= 1 (count (card-results (lint-report) dependent-card))))
       (update-card-query! (t2/select-one :model/Card :id (:id model-card)) (:dataset_query model-card))
       (is (= [] (card-results (lint-report) dependent-card)))))))

(deftest ^:synchronized broken-through-intermediate-card-test
  (testing "POST /api/ee/lint reports an entity broken through a card whose result metadata has to be re-derived first"
    (do-with-broken-model!
     (fn [user model-card]
       (let [intermediate-card (create-card! user "Lint intermediate" :model (deps.test/card-query (:id model-card)))]
         [intermediate-card (create-card-filtering-total! user intermediate-card "Lint dependent")]))
     (fn [_model-card [intermediate-card dependent-card]]
       (is (= ["missing-column"] (map :rule_id (card-results (lint-report) dependent-card))))
       (testing "without re-deriving the result metadata of the dependent, which nothing depends on"
         (is (= {"Lint intermediate" 0 "Lint dependent" nil}
                (into {}
                      (map (juxt :name #(t2/select-one-fn :stale :model/ResultMetadataStatus
                                                          :entity_type "card" :entity_id (:id %))))
                      [intermediate-card dependent-card]))))))))

(deftest ^:synchronized broken-through-archived-intermediate-card-test
  (testing "POST /api/ee/lint reports an entity broken through an archived card it depends on"
    (do-with-broken-model!
     (fn [user model-card]
       (let [intermediate-card (create-card! user "Lint intermediate" :model (deps.test/card-query (:id model-card)))]
         [intermediate-card (create-card-filtering-total! user intermediate-card "Lint dependent")]))
     (fn [_model-card [intermediate-card dependent-card]]
       (card/update-cards! [{:id (:id intermediate-card) :archived true}])
       (is (= ["missing-column"] (map :rule_id (card-results (lint-report) dependent-card))))))))

(deftest ^:synchronized source-read-before-drain-test
  (testing "POST /api/ee/lint reports an entity broken through a card the request read before re-deriving it"
    (do-with-broken-model!
     (fn [user model-card]
       (let [intermediate-card (create-card! user "Lint intermediate" :model (deps.test/card-query (:id model-card)))]
         [intermediate-card (create-card-filtering-total! user intermediate-card "Lint dependent")]))
     (fn [_model-card [intermediate-card dependent-card]]
       (let [drain-pending! (mt/original-fn #'deps.findings/drain-pending!)]
         (mt/with-dynamic-fn-redefs [deps.findings/drain-pending!
                                     (fn [opts]
                                       (lib.metadata/card (lib-be/application-database-metadata-provider (mt/id))
                                                          (:id intermediate-card))
                                       (drain-pending! opts))]
           (is (= ["missing-column"] (map :rule_id (card-results (lint-report) dependent-card))))))))))

(deftest ^:synchronized fails-when-analysis-cannot-run-test
  (do-with-broken-native-card!
   (fn [native-card]
     (testing "POST /api/ee/lint fails rather than answer from stale findings when a job is disabled"
       (deps.findings/drain-pending! {})
       (dependencies.db/mark-dependency-statuses-stale! {:card #{(:id native-card)}})
       (mt/with-temporary-setting-values [dependency-entity-check-batch-size 0]
         (is (= "The analysis cannot run while one of its jobs is disabled by its batch size."
                (mt/user-http-request :crowberto :post 503 "ee/lint"))))
       (testing "before the jobs ahead of the disabled one run"
         (is (pos? (t2/select-one-fn :stale :model/DependencyStatus :entity_type :card :entity_id (:id native-card))))))
     (testing "POST /api/ee/lint fails when the app DB is read-only"
       (mt/with-temporary-setting-values [read-only-mode true]
         (is (= "The analysis cannot run while Metabase is in read-only mode."
                (mt/user-http-request :crowberto :post 503 "ee/lint")))))
     (testing "POST /api/ee/lint runs the analysis once it can"
       (let [report (lint-report)]
         (is (= "failed" (:status report)))
         (is (= 1 (count (card-results report native-card)))))))))

(defn- do-with-uncomputable-dependencies!
  "Call `f` while computing the dependencies of `card` throws."
  [card f]
  (let [calculate-deps (mt/original-fn #'deps.calculation/calculate-deps)]
    (mt/with-dynamic-fn-redefs [deps.calculation/calculate-deps (fn [entity-type entity]
                                                                  (if (and (= :card entity-type) (= (:id card) (:id entity)))
                                                                    (throw (ex-info "Dependencies broke" {}))
                                                                    (calculate-deps entity-type entity)))]
      (f))))

(deftest ^:synchronized uncomputable-dependencies-fail-test
  (testing "POST /api/ee/lint reports an entity whose dependencies cannot be computed"
    (do-with-plain-native-card!
     (fn [card]
       (do-with-uncomputable-dependencies!
        card
        (fn []
          (let [report (lint-report)]
            (is (= "failed" (:status report)))
            (is (= [{:rule_id   "validation-exception-error"
                     :entity_id (:entity_id card)
                     :detail    "Dependencies broke"
                     :message   "Metabase could not check this entity: Dependencies broke"
                     :cause     nil}]
                   (card-results report card))))))))))

(deftest ^:synchronized recomputed-dependencies-clear-failure-test
  (testing "POST /api/ee/lint stops reporting an entity once its given-up dependencies compute again"
    (do-with-plain-native-card!
     (fn [card]
       (let [mark-stale! #(dependencies.db/mark-dependency-statuses-stale! {:card #{(:id card)}})]
         (is (= [] (card-results (lint-report) card)))
         (mark-stale!)
         (do-with-uncomputable-dependencies!
          card
          #(is (= ["validation-exception-error"] (map :rule_id (card-results (lint-report) card)))))
         (mark-stale!)
         (is (= [] (card-results (lint-report) card))))))))

(defn- give-up-on-dependencies!
  "Break `card`'s SQL and drain while its dependencies cannot be computed, so the dependency job gives up on it."
  [card]
  (do-with-uncomputable-dependencies!
   card
   (fn []
     (update-card-query! card (lib/native-query (mt/metadata-provider) "SELECT * FROM orderz"))
     (deps.findings/drain-pending! {})))
  (is (:terminal (t2/select-one :model/DependencyStatus :entity_type :card :entity_id (:id card)))))

(def ^:private given-up-results
  [{:rule_id "validation-exception-error"
    :detail  "Could not compute the dependencies of this entity."
    :message "Metabase could not check this entity: Could not compute the dependencies of this entity."
    :cause   nil}])

(deftest ^:synchronized entity-given-up-without-finding-fails-test
  (testing "POST /api/ee/lint fails on an entity given up on without a failed finding, as before findings were recorded"
    (do-with-plain-native-card!
     (fn [card]
       (is (= [] (card-results (lint-report) card)))
       (mt/with-dynamic-fn-redefs [deps.analysis-finding/record-failed-finding! (constantly nil)]
         (give-up-on-dependencies! card))
       (is (= given-up-results (map #(dissoc % :entity_id) (card-results (lint-report) card))))))))

(deftest ^:synchronized give-up-finding-write-failure-fails-test
  (testing "POST /api/ee/lint fails on an entity whose failed finding could not be written when it was given up on"
    (do-with-plain-native-card!
     (fn [card]
       (is (= [] (card-results (lint-report) card)))
       (let [upsert-analyses! (mt/original-fn #'models.analysis-finding/upsert-analyses!)]
         (mt/with-dynamic-fn-redefs [models.analysis-finding/upsert-analyses!
                                     (fn [entity-type id->analysis]
                                       (if (false? (get-in id->analysis [(:id card) :result]))
                                         (throw (ex-info "Finding write broke" {}))
                                         (upsert-analyses! entity-type id->analysis)))]
           (give-up-on-dependencies! card)))
       (is (= given-up-results (map #(dissoc % :entity_id) (card-results (lint-report) card))))))))

(deftest ^:synchronized failed-finding-without-errors-fails-test
  (testing "POST /api/ee/lint fails on an entity whose stored finding failed with no error recorded"
    (do-with-plain-native-card!
     (fn [card]
       (is (= [] (card-results (lint-report) card)))
       (t2/update! :model/AnalysisFinding :entity_type :card :entity_id (:id card) {:result false})
       (is (= [{:rule_id   "validation-exception-error"
                :entity_id (:entity_id card)
                :detail    "No error was recorded for this entity."
                :message   "Metabase could not check this entity: No error was recorded for this entity."
                :cause     nil}]
              (card-results (lint-report) card)))
       (is (= {:status :failed :summary {:errors 1 :warnings 0 :entities 1}}
              (status-and-summary (filterv #(= (:entity_id card) (:entity_id %))
                                           (deps.findings/failed-entities {})))))))))

(deftest ^:synchronized unknown-error-type-fails-test
  (testing "POST /api/ee/lint fails on a stored error of a type it does not know, and still reports other entities"
    (do-with-broken-native-card!
     (fn [broken-card]
       (do-with-plain-native-card!
        (fn [card]
          (is (= [] (card-results (lint-report) card)))
          (t2/update! :model/AnalysisFinding :entity_type :card :entity_id (:id card) {:result false})
          (t2/insert! (t2/table-name :model/AnalysisFindingError) {:analyzed_entity_type "card"
                                                                   :analyzed_entity_id   (:id card)
                                                                   :error_type           "validate-missing-column"
                                                                   :error_detail         "TOTAL"})
          (let [report (lint-report)]
            (is (= [{:rule_id   "validation-exception-error"
                     :entity_id (:entity_id card)
                     :detail    "Unknown error type validate-missing-column: TOTAL"
                     :message   "Metabase could not check this entity: Unknown error type validate-missing-column: TOTAL"
                     :cause     nil}]
                   (card-results report card)))
            (is (= ["missing-table-alias"] (map :rule_id (card-results report broken-card)))))))))))

(deftest ^:synchronized unreadable-entity-fails-test
  (testing "POST /api/ee/lint reports an entity whose stored row cannot be read, without failing the request"
    (do-with-plain-native-card!
     (fn [card]
       (t2/update! (t2/table-name :model/Card) :id (:id card) {:parameters "[5]"})
       (try
         (let [report (lint-report)]
           (is (= "failed" (:status report)))
           (is (= ["validation-exception-error"] (map :rule_id (card-results report card)))))
         (finally
           (t2/update! (t2/table-name :model/Card) :id (:id card) {:parameters "[]"})))))))

;;; ------------------------------------------- Content with no tests -------------------------------------------

(defn- warned-entity-ids
  [report]
  (into #{} (comp (filter #(= "no-tests" (:rule_id %))) (map :entity_id)) (:results report)))

(defn- metric-query []
  (lib/aggregate (deps.test/table-query :orders) (lib/count)))

(defn- do-with-testable-test-database
  "Calls `thunk` with `:transforms/testing` among the features of the test database, which H2 lacks."
  [thunk]
  (let [features (mt/original-fn #'driver.u/features)
        test-id  (mt/id)]
    (mt/with-dynamic-fn-redefs [driver.u/features (fn [driver database]
                                                    (cond-> (features driver database)
                                                      (= test-id (:id database)) (conj :transforms/testing)))]
      (thunk))))

(defmacro ^:private with-testing-features
  [& body]
  `(mt/with-premium-features #{:dependencies :transforms-testing}
     (do-with-testable-test-database
      (fn []
        (mt/with-model-cleanup cleanup-models
          ~@body)))))

(deftest ^:synchronized untested-content-warned-test
  (testing "POST /api/ee/lint warns on each testable entity with no saved test"
    (with-testing-features
      (mt/with-temp [:model/Transform transform (assoc (data-testing.tu/id-transform :orders) :name "Lint transform")
                     :model/Card      model     {:name          "Lint model"
                                                 :type          :model
                                                 :dataset_query (deps.test/table-query :orders)}
                     :model/Card      metric    {:name "Lint metric" :type :metric :dataset_query (metric-query)}
                     :model/Segment   segment   (data-testing.tu/segment-on (mt/id :people) "Lint segment")
                     :model/Measure   measure   (data-testing.tu/measure-on (mt/id :people) "Lint measure")]
        (let [report (lint-report)]
          (is (set/subset? (set (map :entity_id [transform model metric segment measure])) (warned-entity-ids report)))
          (is (= [{:rule_id   "no-tests"
                   :entity_id (:entity_id model)
                   :message   "The model has no tests"
                   :detail    nil
                   :cause     nil}]
                 (card-results report model)))
          (testing "naming each entity by its kind"
            (is (= ["The transform has no tests" "The metric has no tests" "The segment has no tests"
                    "The measure has no tests"]
                   (map #(:message (first (card-results report %))) [transform metric segment measure]))))
          (is (= {:id (:id segment) :type "segment" :data {:name "Lint segment" :collection_id nil}}
                 (get-in report [:entities (keyword (:entity_id segment))])))
          (is (= {:id (:id measure) :type "measure" :data {:name "Lint measure" :collection_id nil}}
                 (get-in report [:entities (keyword (:entity_id measure))])))
          (is (= {:severity "warning" :description "A transform, model, metric, segment or measure has no tests."}
                 (get-in report [:rules :no-tests]))))))))

(deftest ^:synchronized tested-and-untestable-content-not-warned-test
  (testing "POST /api/ee/lint doesn't warn on tested content, content no test can run, or archived or internal content"
    (with-testing-features
      (mt/with-temp [:model/Transform   tested-transform (data-testing.tu/id-transform :orders)
                     :model/TransformTest _              {:transform_id (:id tested-transform)
                                                          :inputs       []
                                                          :expectations []}
                     :model/Card        tested-model     {:type :model :dataset_query (deps.test/table-query :orders)}
                     :model/CardTest    _                {:card_id (:id tested-model)}
                     :model/Segment     tested-segment   (data-testing.tu/segment-on (mt/id :people) "Lint tested")
                     :model/SegmentTest _                {:segment_id (:id tested-segment)}
                     :model/Measure     tested-measure   (data-testing.tu/measure-on (mt/id :people) "Lint tested measure")
                     :model/MeasureTest _                {:measure_id (:id tested-measure)}
                     :model/Transform   python-transform {:name   "Lint python"
                                                          :source {:type            :python
                                                                   :source-database (mt/id)
                                                                   :source-tables   [{:alias       "orders"
                                                                                      :database_id (mt/id)
                                                                                      :schema      "PUBLIC"
                                                                                      :table       "ORDERS"
                                                                                      :table_id    (mt/id :orders)}]
                                                                   :body            (str "def transform(orders):\n"
                                                                                         "    return orders")}}
                     :model/Card        question         {:type          :question
                                                          :dataset_query (deps.test/table-query :orders)}
                     :model/Card        archived-model   {:type          :model
                                                          :archived      true
                                                          :dataset_query (deps.test/table-query :orders)}
                     :model/Card        internal-model   {:type          :model
                                                          :creator_id    config/internal-mb-user-id
                                                          :dataset_query (deps.test/table-query :orders)}
                     :model/Segment     archived-segment (assoc (data-testing.tu/segment-on (mt/id :people)
                                                                                            "Lint archived")
                                                                :archived true)
                     :model/Measure     archived-measure (assoc (data-testing.tu/measure-on (mt/id :people)
                                                                                            "Lint archived measure")
                                                                :archived true)
                     :model/Table       inactive-table   {:db_id (mt/id) :name "LINT_INACTIVE" :active false}
                     :model/Segment     inactive-segment (data-testing.tu/segment-on (mt/id :people) "Lint inactive")
                     :model/Card        empty-model      {:type :model :dataset_query (deps.test/table-query :orders)}
                     :model/Segment     empty-segment    (data-testing.tu/segment-on (mt/id :people) "Lint empty")]
        (t2/query-one {:update (t2/table-name :model/Segment)
                       :set    {:table_id (:id inactive-table)}
                       :where  [:= :id (:id inactive-segment)]})
        (t2/query-one {:update (t2/table-name :model/Card)
                       :set    {:dataset_query "{}"}
                       :where  [:= :id (:id empty-model)]})
        (data-testing.tu/empty-definition! :model/Segment (:id empty-segment))
        (let [warned (warned-entity-ids (lint-report))]
          (doseq [entity [tested-transform tested-model tested-segment tested-measure python-transform question
                          archived-model internal-model archived-segment archived-measure inactive-segment empty-model
                          empty-segment]]
            (testing (:name entity)
              (is (not (contains? warned (:entity_id entity)))))))))))

(deftest ^:synchronized untested-content-on-untestable-database-not-warned-test
  (testing "POST /api/ee/lint doesn't warn on content of a database whose driver can't run tests"
    (with-testing-features
      (mt/with-temp [:model/Database  testable  {:engine :h2}
                     :model/Transform transform (data-testing.tu/id-transform :orders)
                     :model/Card      model     {:type :model :dataset_query (deps.test/table-query :orders)}
                     :model/Segment   segment   (data-testing.tu/segment-on (mt/id :people) "Lint segment")]
        (let [features      (mt/original-fn #'driver.u/features)
              untestable-id (mt/id)]
          (mt/with-dynamic-fn-redefs [driver.u/features (fn [driver database]
                                                          (cond-> (features driver database)
                                                            (= (:id testable) (:id database))
                                                            (conj :transforms/testing)

                                                            (= untestable-id (:id database))
                                                            (disj :transforms/testing)))]
            (testing "while another database's driver can"
              (is (= [true false]
                     (map #(contains? (set (#'data-testing/testable-database-ids)) %)
                          [(:id testable) untestable-id]))))
            (is (= #{}
                   (set/intersection (warned-entity-ids (lint-report))
                                     (set (map :entity_id [transform model segment])))))))))))

(deftest ^:synchronized untested-content-needs-testing-feature-test
  (testing "POST /api/ee/lint warns on no untested content without the transforms testing feature"
    (mt/with-premium-features #{:dependencies}
      (mt/with-model-cleanup cleanup-models
        (mt/with-temp [:model/Card _ {:type :model :dataset_query (deps.test/table-query :orders)}]
          (is (= #{} (warned-entity-ids (lint-report)))))))))

(deftest ^:synchronized synced-only-untested-content-test
  (testing "POST /api/ee/lint with synced_only warns only on synced untested content"
    (with-testing-features
      (mt/with-temp [:model/Collection synced   {:name "Lint synced" :is_remote_synced true :location "/"}
                     :model/Card       synced-model   {:type          :model
                                                       :collection_id (:id synced)
                                                       :dataset_query (deps.test/table-query :orders)}
                     :model/Card       unsynced-model {:type :model :dataset_query (deps.test/table-query :orders)}]
        (remote-sync.tu/with-remote-sync ["https://github.com/test/repo.git" :read-write]
          (let [warned (warned-entity-ids (lint-report {:synced_only true}))]
            (is (contains? warned (:entity_id synced-model)))
            (is (not (contains? warned (:entity_id unsynced-model))))))))))

(deftest ^:synchronized untested-subjects-statement-count-test
  (testing "finding untested content runs the same number of statements however many entities there are"
    (with-testing-features
      (let [statements #(t2/with-call-count [call-count]
                          (data-testing/untested-subjects {:synced-only? false})
                          (call-count))]
        (mt/with-temp [:model/Card _ {:type :model :dataset_query (deps.test/table-query :orders)}]
          ;; the first call also runs whatever statements only a first read does
          (statements)
          (let [one (statements)]
            (mt/with-temp [:model/Card _ {:type :model :dataset_query (deps.test/table-query :orders)}
                           :model/Card _ {:type :model :dataset_query (deps.test/table-query :orders)}]
              (is (= one (statements))))))))))
