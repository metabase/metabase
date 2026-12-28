(ns metabase-enterprise.replacement.api-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.dependencies.events]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.replacement.execute :as replacement.execute]
   [metabase-enterprise.replacement.models.replacement-run :as replacement-run]
   [metabase-enterprise.replacement.protocols :as replacement.protocols]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.app-db.core :as mdb]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.transforms.core :as transforms]
   [metabase.transforms.test-util :refer [with-transform-cleanup!]]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- poll-run
  "Poll a run until it's no longer active or we hit the timeout.
   Returns the final run state."
  [run-id & {:keys [timeout-ms interval-ms]
             :or   {timeout-ms 10000 interval-ms 100}}]
  (let [deadline (u/deadline-in timeout-ms)]
    (loop []
      (let [run (mt/user-http-request :crowberto :get 200 (str "ee/replacement/runs/" run-id))]
        (if (or (not (:is_active run))
                (u/deadline-passed? deadline))
          run
          (do (Thread/sleep (long interval-ms))
              (recur)))))))

(defn- tracked-event-names!
  "Drain the fake Snowplow collector and return the set of `simple_event` names tracked during the run."
  []
  (into #{}
        (keep #(get (:data %) "event"))
        (snowplow-test/pop-event-data-and-user-id!)))

;;; ------------------------------------------------ POST /check-replace-source ------------------------------------------------

(deftest check-replace-source-success-test
  (testing "POST /check-replace-source — success with matching tables"
    (mt/with-premium-features #{:dependencies}
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Table {t1-id :id} {:db_id db-id}
                     :model/Table {t2-id :id} {:db_id db-id}
                     :model/Field _ {:table_id t1-id :name "id" :base_type :type/Integer
                                     :effective_type :type/Integer}
                     :model/Field _ {:table_id t2-id :name "id" :base_type :type/Integer
                                     :effective_type :type/Integer}]
        (let [result (mt/user-http-request :crowberto :post 200 "ee/replacement/check-replace-source"
                                           {:source_entity_id   t1-id
                                            :source_entity_type :table
                                            :target_entity_id   t2-id
                                            :target_entity_type :table})]
          (is (true? (:success result)))
          (is (seq (:column_mappings result))))))))

(deftest check-replace-source-failure-test
  (testing "POST /check-replace-source — failure when databases differ"
    (mt/with-premium-features #{:dependencies}
      (mt/with-temp [:model/Database {db1-id :id} {}
                     :model/Database {db2-id :id} {}
                     :model/Table {t1-id :id} {:db_id db1-id}
                     :model/Table {t2-id :id} {:db_id db2-id}
                     :model/Field _ {:table_id t1-id :name "id" :base_type :type/Integer}
                     :model/Field _ {:table_id t2-id :name "id" :base_type :type/Integer}]
        (let [result (mt/user-http-request :crowberto :post 200 "ee/replacement/check-replace-source"
                                           {:source_entity_id   t1-id
                                            :source_entity_type :table
                                            :target_entity_id   t2-id
                                            :target_entity_type :table})]
          (is (false? (:success result)))
          (is (= ["database-mismatch"] (:errors result))))))))

;;; ------------------------------------------------ POST /replace-source ------------------------------------------------

(deftest replace-model-acceptance-test
  (testing "Full replacement: MBQL children, native children, grandchildren, transforms, dashboards"
    (mt/with-premium-features #{:dependencies}
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card      {old-id :id :as old-model}
                       {:database_id   (mt/id)
                        :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        :type          :model
                        :name          "Old Model"}

                       :model/Card      {new-id :id}
                       {:database_id   (mt/id)
                        :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        :type          :model
                        :name          "New Model"}

                       :model/Card      {mbql-child-1-id :id :as mbql-child-1}
                       {:database_id   (mt/id)
                        :dataset_query (lib/query mp (lib.metadata/card mp old-id))
                        :type          :question
                        :name          "MBQL Child 1"}

                       :model/Card      {mbql-child-2-id :id :as mbql-child-2}
                       {:database_id   (mt/id)
                        :dataset_query (lib/query mp (lib.metadata/card mp old-id))
                        :type          :question
                        :name          "MBQL Child 2"}

                       :model/Card      {native-child-id :id :as native-child}
                       {:database_id   (mt/id)
                        :dataset_query (lib/native-query mp (str "SELECT * FROM {{#" old-id "}}"))
                        :type          :question
                        :name          "Native Child"}

                       :model/Card      {grandchild-id :id :as grandchild}
                       {:database_id   (mt/id)
                        :dataset_query (lib/query mp (lib.metadata/card mp mbql-child-1-id))
                        :type          :question
                        :name          "Grandchild"}

                       :model/Card      {grandchild-native-id :id :as grandchild-native}
                       {:database_id   (mt/id)
                        :dataset_query (lib/query mp (lib.metadata/card mp native-child-id))
                        :type          :question
                        :name          "Grandchild via Native"}

                       :model/Transform {transform-id :id}
                       {:source {:type  :query
                                 :query (lib/query mp (lib.metadata/card mp old-id))}
                        :name   "acceptance_transform"
                        :target {:database (mt/id) :type "table" :name "acceptance_transform"}}

                       :model/Dashboard     {dashboard-id :id}
                       {:name "Acceptance Dashboard"}

                       :model/DashboardCard _
                       {:dashboard_id dashboard-id :card_id old-id}

                       :model/DashboardCard _
                       {:dashboard_id dashboard-id :card_id mbql-child-1-id}]
          (mt/with-model-cleanup [:model/ReplacementRun :model/Dependency]
            ;; Populate dependencies via events
            (doseq [card [old-model mbql-child-1 mbql-child-2 native-child grandchild grandchild-native]]
              (events/publish-event! :event/card-create {:changes [{:object card}] :user-id (mt/user->id :crowberto)}))
            (deps.test/synchronously-run-dependency-job!)
            (let [response (mt/user-http-request :crowberto :post 202 "ee/replacement/replace-source"
                                                 {:source_entity_id   old-id
                                                  :source_entity_type :card
                                                  :target_entity_id   new-id
                                                  :target_entity_type :card})
                  run-id   (:run_id response)
                  final    (poll-run run-id)]
              (is (= "succeeded" (:status final)))
              (testing "MBQL children have updated source-card"
                (doseq [[label card-id] [["MBQL Child 1" mbql-child-1-id]
                                         ["MBQL Child 2" mbql-child-2-id]]]
                  (testing label
                    (let [q (t2/select-one-fn :dataset_query :model/Card :id card-id)]
                      (is (= new-id (lib/primary-source-card-id q)))))))
              (testing "Native child references new model in SQL"
                (let [q   (t2/select-one-fn :dataset_query :model/Card :id native-child-id)
                      sql (get-in q [:stages 0 :native])]
                  (is (re-find (re-pattern (str "\\{\\{#" new-id "[^0-9]")) sql))
                  (is (not (re-find (re-pattern (str "\\{\\{#" old-id "[^0-9]")) sql)))))
              (testing "Grandchild still references its direct parent"
                (let [q (t2/select-one-fn :dataset_query :model/Card :id grandchild-id)]
                  (is (= mbql-child-1-id (lib/primary-source-card-id q)))))
              (testing "Grandchild via native still references native child"
                (let [q (t2/select-one-fn :dataset_query :model/Card :id grandchild-native-id)]
                  (is (= native-child-id (lib/primary-source-card-id q)))))
              (testing "Transform's source query references new model"
                (let [src (t2/select-one-fn :source :model/Transform :id transform-id)]
                  (is (= new-id (lib/primary-source-card-id (:query src))))))
              (testing "Dependencies point to new model"
                (deps.test/synchronously-run-dependency-job!)
                (let [edges-to (fn [card-id]
                                 (t2/select-fn-set (juxt :from_entity_type :from_entity_id)
                                                   :model/Dependency
                                                   :to_entity_type :card
                                                   :to_entity_id   card-id))]
                  (is (= #{[:dashboard dashboard-id]}
                         (edges-to old-id)))
                  (is (= #{[:card mbql-child-1-id]
                           [:card mbql-child-2-id]
                           [:card native-child-id]
                           [:transform transform-id]}
                         (edges-to new-id))))))))))))

(deftest concurrent-run-returns-409-test
  (testing "POST /replace-source — returns 409 when another run is already active"
    (mt/with-premium-features #{:dependencies}
      (mt/with-temp [:model/Card {old-id :id} {:database_id   (mt/id)
                                               :dataset_query (let [mp (mt/metadata-provider)]
                                                                (lib/query mp (lib.metadata/table mp (mt/id :products))))
                                               :type          :model
                                               :name          "Old source"}
                     :model/Card {new-id :id} {:database_id   (mt/id)
                                               :dataset_query (let [mp (mt/metadata-provider)]
                                                                (lib/query mp (lib.metadata/table mp (mt/id :products))))
                                               :type          :model
                                               :name          "New source"}
                     :model/Card child-card {:database_id   (mt/id)
                                             :dataset_query (let [mp (mt/metadata-provider)]
                                                              (lib/query mp (lib.metadata/card mp old-id)))
                                             :type          :question
                                             :name          "Child card"}]
        (mt/with-model-cleanup [:model/ReplacementRun :model/Dependency]
          (events/publish-event! :event/card-create {:changes [{:object child-card}] :user-id (mt/user->id :crowberto)})
          (deps.test/synchronously-run-dependency-job!)
          ;; Insert a fake active run to simulate one already running
          (let [run (replacement-run/create-run! :card old-id :card new-id (mt/user->id :crowberto))]
            (replacement-run/start-run! (:id run)))
          (mt/user-http-request :crowberto :post 409 "ee/replacement/replace-source"
                                {:source_entity_id   old-id
                                 :source_entity_type :card
                                 :target_entity_id   new-id
                                 :target_entity_type :card}))))))

;;; ------------------------------------------------ GET /runs/:id ------------------------------------------------

(deftest replace-source-swaps-child-card-test
  (testing "POST /replace-source — swaps source reference in child card"
    (mt/with-premium-features #{:dependencies}
      (mt/with-temp [:model/Card {old-id :id} {:database_id   (mt/id)
                                               :dataset_query (let [mp (mt/metadata-provider)]
                                                                (lib/query mp (lib.metadata/table mp (mt/id :orders))))
                                               :type          :model
                                               :name          "Old Orders"}
                     :model/Card {new-id :id} {:database_id   (mt/id)
                                               :dataset_query (let [mp (mt/metadata-provider)]
                                                                (lib/query mp (lib.metadata/table mp (mt/id :orders))))
                                               :type          :model
                                               :name          "New Orders"}
                     :model/Card child-card {:database_id   (mt/id)
                                             :dataset_query (let [mp (mt/metadata-provider)]
                                                              (lib/query mp (lib.metadata/card mp old-id)))
                                             :type          :question
                                             :name          "Child Card"}]
        (mt/with-model-cleanup [:model/ReplacementRun :model/Dependency]
          (events/publish-event! :event/card-create {:changes [{:object child-card}] :user-id (mt/user->id :crowberto)})
          (deps.test/synchronously-run-dependency-job!)
          (let [response (mt/user-http-request :crowberto :post 202 "ee/replacement/replace-source"
                                               {:source_entity_id   old-id
                                                :source_entity_type :card
                                                :target_entity_id   new-id
                                                :target_entity_type :card})
                run-id   (:run_id response)
                final    (poll-run run-id)]
            (is (= "succeeded" (:status final)))
            (let [child-query (t2/select-one-fn :dataset_query :model/Card :id (:id child-card))]
              (is (= new-id (get-in child-query [:stages 0 :source-card]))
                  "Child card should now reference the new source card"))))))))

(deftest replace-source-poll-until-complete-test
  (testing "POST replace-source then GET /runs/:id — run reaches 'succeeded' status"
    (mt/with-premium-features #{:dependencies}
      (mt/with-temp [:model/Card {old-id :id} {:database_id   (mt/id)
                                               :dataset_query (let [mp (mt/metadata-provider)]
                                                                (lib/query mp (lib.metadata/table mp (mt/id :products))))
                                               :type          :model
                                               :name          "Old source"}
                     :model/Card {new-id :id} {:database_id   (mt/id)
                                               :dataset_query (let [mp (mt/metadata-provider)]
                                                                (lib/query mp (lib.metadata/table mp (mt/id :products))))
                                               :type          :model
                                               :name          "New source"}
                     :model/Card child-card {:database_id   (mt/id)
                                             :dataset_query (let [mp (mt/metadata-provider)]
                                                              (lib/query mp (lib.metadata/card mp old-id)))
                                             :type          :question
                                             :name          "Child card"}]
        (mt/with-model-cleanup [:model/ReplacementRun :model/Dependency]
          (events/publish-event! :event/card-create {:changes [{:object child-card}] :user-id (mt/user->id :crowberto)})
          (deps.test/synchronously-run-dependency-job!)
          (snowplow-test/with-fake-snowplow-collector
            (let [response  (mt/user-http-request :crowberto :post 202 "ee/replacement/replace-source"
                                                  {:source_entity_id   old-id
                                                   :source_entity_type :card
                                                   :target_entity_id   new-id
                                                   :target_entity_type :card})
                  run-id    (:run_id response)
                  final-run (poll-run run-id)]
              (is (= "succeeded" (:status final-run))
                  "Run should reach 'succeeded' status")
              (is (= 1.0 (:progress final-run))
                  "Progress should be 1.0 when done")
              (is (nil? (:is_active final-run))
                  "is_active should be nil when run is complete")
              (is (some? (:end_time final-run))
                  "end_time should be set")
              (testing "tracks the replace_data_source started and succeeded analytics events, not failed"
                (let [events (tracked-event-names!)]
                  (is (contains? events "replace_data_source_started"))
                  (is (contains? events "replace_data_source_succeeded"))
                  (is (not (contains? events "replace_data_source_failed"))))))))))))

(deftest get-run-not-found-test
  (testing "GET /runs/:id — returns 404 for non-existent run"
    (mt/with-premium-features #{:dependencies}
      (mt/user-http-request :crowberto :get 404 "ee/replacement/runs/999999"))))

(deftest execute-async-progress-tracking-test
  (testing "execute-async! invokes the protocol methods correctly"
    (mt/with-premium-features #{:dependencies}
      (let [state        (atom {:total 0 :so-far 0 :status :pending})
            done?        (promise)
            progress     (reify replacement.protocols/IRunnerProgress
                           (set-total! [_ total] (swap! state assoc :total total))
                           (advance! [_] (swap! state update :so-far inc))
                           (advance! [_ n] (swap! state update :so-far + n))
                           (canceled? [_] false)
                           (start-run! [_]
                             (swap! state assoc :status :running))
                           (succeed-run! [_]
                             (swap! state assoc :status :succeeded)
                             (deliver done? true))
                           (fail-run! [_ throwable]
                             (swap! state assoc :status :failed :message (ex-message throwable))
                             (deliver done? true)))
            work-fn      (fn [progress]
                           (replacement.protocols/set-total! progress 3)
                           (is (false? (replacement.protocols/canceled? progress)))
                           (dotimes [_ 3]
                             (replacement.protocols/advance! progress)))]
        ;; Poll until done
        (replacement.execute/execute-async! work-fn progress)
        (u/deref-with-timeout done? 2000)
        (is (=? {:total 3 :so-far 3 :status :succeeded}
                @state))))))

;;; ------------------------------------------------ POST /runs/:id/cancel ------------------------------------------------

(deftest cancel-run-test
  (testing "POST /runs/:id/cancel — cancels an active run"
    (mt/dataset test-data
      (mt/with-premium-features #{:dependencies}
        (mt/with-model-cleanup [:model/ReplacementRun]
          ;; Insert a run directly so we can cancel it without racing the async completion
          (let [run (replacement-run/create-run! :card 1 :card 2 (mt/user->id :crowberto))
                _   (replacement-run/start-run! (:id run))
                response (mt/user-http-request :crowberto :post 200
                                               (str "ee/replacement/runs/" (:id run) "/cancel"))]
            (is (true? (:success response)))
            (let [updated (t2/select-one :model/ReplacementRun :id (:id run))]
              (is (= :canceled (:status updated)))
              (is (nil? (:is_active updated))))))))))

(deftest cancel-inactive-run-returns-409-test
  (testing "POST /runs/:id/cancel — returns 409 for already-completed run"
    (mt/dataset test-data
      (mt/with-premium-features #{:dependencies}
        (mt/with-model-cleanup [:model/ReplacementRun]
          (let [run (replacement-run/create-run! :card 1 :card 2 (mt/user->id :crowberto))]
            (replacement-run/start-run! (:id run))
            (replacement-run/succeed-run! (:id run))
            (mt/user-http-request :crowberto :post 409
                                  (str "ee/replacement/runs/" (:id run) "/cancel"))))))))

(deftest cancel-not-found-run-returns-404-test
  (testing "POST /runs/:id/cancel — returns 404 for non-existent run"
    (mt/with-premium-features #{:dependencies}
      (mt/user-http-request :crowberto :post 404 "ee/replacement/runs/999999/cancel"))))

;;; ---------------------------------------- POST /replace-model-with-transform ----------------------------------------

(deftest ^:mb/driver-tests replace-model-with-transform-test
  (testing "POST /replace-model-with-transform — creates transform, executes it, swaps child, converts model to question"
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-premium-features #{:dependencies}
          (let [mp     (mt/metadata-provider)
                schema (t2/select-one-fn :schema :model/Table :id (mt/id :orders))]
            (with-transform-cleanup! [target {:type   "table"
                                              :schema schema
                                              :name   "model_transform"}]
              (mt/with-temp [:model/Card {model-id :id :as model-card}
                             {:database_id   (mt/id)
                              :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                              :type          :model
                              :name          "Model"}

                             :model/Card {question-id-id :id :as question-card}
                             {:database_id   (mt/id)
                              :dataset_query (lib/query mp (lib.metadata/card mp model-id))
                              :type          :question
                              :name          "Question"}]
                (mt/with-model-cleanup [:model/ReplacementRun]
                  ;; Populate dependencies via events
                  (doseq [card [model-card question-card]]
                    (events/publish-event! :event/card-create {:changes [{:object card}] :user-id (mt/user->id :crowberto)}))
                  (deps.test/synchronously-run-dependency-job!)
                  (snowplow-test/with-fake-snowplow-collector
                    (let [response (mt/user-http-request :crowberto :post 202
                                                         "ee/replacement/replace-model-with-transform"
                                                         {:card_id              model-id
                                                          :transform_name       "Orders Transform"
                                                          :transform_target     {:type     "table"
                                                                                 :schema   schema
                                                                                 :name     (:name target)
                                                                                 :database (mt/id)}
                                                          :target_collection_id nil})
                          run-id   (:run_id response)
                          final    (poll-run run-id :timeout-ms 30000)]
                      (is (= "succeeded" (:status final)))
                      (testing "model is converted to a saved question"
                        (is (= :question (t2/select-one-fn :type :model/Card :id model-id))))
                      (testing "dependent question now references the output table"
                        (let [question-query (t2/select-one-fn :dataset_query :model/Card :id question-id-id)
                              transform      (t2/select-one :model/Transform :name "Orders Transform")
                              output-table   (transforms/output-table transform)]
                          (is (some? output-table)
                              "transforms/output-table should return the output table")
                          (is (= (:id output-table)
                                 (lib/primary-source-table-id question-query)))))
                      (testing "tracks the migration started and success analytics events, not failure"
                        (let [events (tracked-event-names!)]
                          (is (contains? events "model_to_transforms_migration_started"))
                          (is (contains? events "model_to_transforms_migration_success"))
                          (is (not (contains? events "model_to_transforms_migration_failure"))))))))))))))))

(deftest ^:mb/driver-tests replace-model-with-transform-failure-test
  (testing "POST /replace-model-with-transform — transform execution failure leaves model unchanged"
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-premium-features #{:dependencies}
          (let [mp     (mt/metadata-provider)
                schema (t2/select-one-fn :schema :model/Table :id (mt/id :orders))]
            (mt/with-temp [:model/Card {model-id :id}
                           {:database_id   (mt/id)
                            :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                            :type          :model
                            :name          "Model"}]
              (mt/with-model-cleanup [:model/ReplacementRun :model/Transform]
                (mt/with-dynamic-fn-redefs [transforms/execute! (fn [_ _] (throw (ex-info "Simulated transform failure" {})))]
                  (snowplow-test/with-fake-snowplow-collector
                    (let [response (mt/user-http-request :crowberto :post 202
                                                         "ee/replacement/replace-model-with-transform"
                                                         {:card_id          model-id
                                                          :transform_name   "Failing Transform"
                                                          :transform_target {:type     "table"
                                                                             :schema   schema
                                                                             :name     "fail_transform"
                                                                             :database (mt/id)}})
                          run-id   (:run_id response)
                          final    (poll-run run-id)]
                      (testing "run reaches failed status"
                        (is (= "failed" (:status final))))
                      (testing "error message is captured"
                        (is (some? (:message final))))
                      (testing "model is NOT converted to a question"
                        (is (= :model (t2/select-one-fn :type :model/Card :id model-id))))
                      (testing "tracks the migration started and failure analytics events, not success"
                        (let [events (tracked-event-names!)]
                          (is (contains? events "model_to_transforms_migration_started"))
                          (is (contains? events "model_to_transforms_migration_failure"))
                          (is (not (contains? events "model_to_transforms_migration_success"))))))))))))))))

(deftest ^:mb/driver-tests replace-model-with-transform-dependent-shapes-test
  (testing "POST /replace-model-with-transform correctly handles every dependent shape"
    ;; one of the dependent shapes is a question that joins the model (rather than sourcing from it), so drivers
    ;; also need :left-join support
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table :left-join)
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-premium-features #{:dependencies}
          (let [mp     (mt/metadata-provider)
                schema (t2/select-one-fn :schema :model/Table :id (mt/id :orders))]
            (with-transform-cleanup! [target {:type   "table"
                                              :schema schema
                                              :name   "model_transform_shapes"}]
              (mt/with-temp [:model/Card {model-id :id :as model-card}
                             {:database_id   (mt/id)
                              :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                              :type          :model
                              :name          "Model"}

                             :model/Card {direct-id :id :as direct-card}
                             {:database_id   (mt/id)
                              :dataset_query (lib/query mp (lib.metadata/card mp model-id))
                              :type          :question
                              :name          "Direct Child"}

                             :model/Card {nested-id :id :as nested-card}
                             {:database_id   (mt/id)
                              :dataset_query (lib/query mp (lib.metadata/card mp direct-id))
                              :type          :question
                              :name          "Nested Grandchild"}

                             :model/Card {metric-id :id :as metric-card}
                             {:database_id   (mt/id)
                              :dataset_query (lib/aggregate (lib/query mp (lib.metadata/card mp model-id)) (lib/count))
                              :type          :metric
                              :name          "Row Count Metric"}

                             :model/Card {join-id :id :as join-card}
                             {:database_id   (mt/id)
                              :dataset_query (lib/join (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                                       (lib.metadata/card mp model-id))
                              :type          :question
                              :name          "Joins The Model"}

                             :model/Dashboard {dashboard-id :id}
                             {:name "Model Dashboard"}

                             :model/DashboardCard {dashcard-id :id}
                             {:dashboard_id       dashboard-id
                              :card_id            model-id
                              :parameter_mappings [{:parameter_id "model-id-param"
                                                    :card_id      model-id
                                                    :target       [:dimension
                                                                   (lib/->legacy-MBQL-ref
                                                                    (lib/ref (lib.metadata/field mp (mt/id :orders :id))))
                                                                   {:stage-number 0}]}]}]
                (mt/with-model-cleanup [:model/ReplacementRun]
                  (doseq [card [model-card direct-card nested-card metric-card join-card]]
                    (events/publish-event! :event/card-create {:changes [{:object card}] :user-id (mt/user->id :crowberto)}))
                  (deps.test/synchronously-run-dependency-job!)
                  (let [response (mt/user-http-request :crowberto :post 202
                                                       "ee/replacement/replace-model-with-transform"
                                                       {:card_id              model-id
                                                        :transform_name       "Shapes Transform"
                                                        :transform_target     {:type     "table"
                                                                               :schema   schema
                                                                               :name     (:name target)
                                                                               :database (mt/id)}
                                                        :target_collection_id nil})
                        run-id   (:run_id response)
                        final    (poll-run run-id :timeout-ms 30000)
                        transform (t2/select-one :model/Transform :name "Shapes Transform")
                        output-table (transforms/output-table transform)]
                    (is (= "succeeded" (:status final)))
                    (testing "direct dependent's source is swapped to the transform output table"
                      (let [q (t2/select-one-fn :dataset_query :model/Card :id direct-id)]
                        (is (= (:id output-table) (lib/primary-source-table-id q)))))
                    (testing "nested grandchild's own ref stays untouched (card__direct-id), yet still resolves transitively"
                      (let [q (t2/select-one-fn :dataset_query :model/Card :id nested-id)]
                        (is (= direct-id (lib/primary-source-card-id q)))
                        (is (=? {:status "completed"}
                                (mt/user-http-request :crowberto :post 202 (format "card/%d/query" nested-id))))))
                    (testing "metric aggregating the model is swapped and produces the same result"
                      (let [q (t2/select-one-fn :dataset_query :model/Card :id metric-id)
                            expected-count (->> (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                               (lib/count))
                                                qp/process-query
                                                (mt/formatted-rows [int])
                                                ffirst)
                            result (mt/user-http-request :crowberto :post 202 (format "card/%d/query" metric-id))]
                        (is (= (:id output-table) (lib/primary-source-table-id q)))
                        (is (=? {:status "completed" :row_count 1} result))
                        (is (= [[expected-count]] (mt/formatted-rows [int] result)))))
                    (testing "question joining (not sourcing from) the model has its join arm swapped"
                      (let [q     (t2/select-one-fn :dataset_query :model/Card :id join-id)
                            joins (lib/joins q)]
                        (is (= 1 (count joins)))
                        (is (= (:id output-table) (-> joins first :stages first :source-table)))
                        (is (=? {:status "completed"}
                                (mt/user-http-request :crowberto :post 202 (format "card/%d/query" join-id))))))
                    (testing "dashboard displaying the model directly keeps working (model's own query is untouched)"
                      (is (= model-id (t2/select-one-fn :card_id :model/DashboardCard :id dashcard-id)))
                      (is (=? {:status "completed"}
                              (mt/user-http-request :crowberto :post 202
                                                    (format "dashboard/%d/dashcard/%d/card/%d/query"
                                                            dashboard-id dashcard-id model-id)))))))))))))))

(deftest all-endpoints-require-superuser-test
  (testing "All /ee/replacement/ endpoints return 403 for non-admin users"
    (mt/with-premium-features #{:dependencies}
      (let [body {:source_entity_id   1
                  :source_entity_type :table
                  :target_entity_id   2
                  :target_entity_type :table}]
        (doseq [[method url params] [[:post "ee/replacement/check-replace-source" body]
                                     [:post "ee/replacement/replace-source" body]
                                     [:get  "ee/replacement/runs/1" nil]
                                     [:post "ee/replacement/runs/1/cancel" nil]]]
          (testing (str (name method) " " url)
            (is (= "You don't have permissions to do that."
                   (if params
                     (mt/user-http-request :rasta method 403 url params)
                     (mt/user-http-request :rasta method 403 url))))))))))

(deftest multiple-pending-runs-do-not-violate-unique-constraint-test
  (testing "Creating multiple pending runs does not violate the is_active unique constraint"
    (mt/with-model-cleanup [:model/ReplacementRun]
      (let [run-1 (replacement-run/create-run! :card 1 :table 2 (mt/user->id :crowberto))
            run-2 (replacement-run/create-run! :card 3 :table 4 (mt/user->id :crowberto))]
        (is (some? (:id run-1)))
        (is (some? (:id run-2)))
        (is (not= (:id run-1) (:id run-2)))
        (testing "both runs have nil is_active"
          (is (nil? (:is_active run-1)))
          (is (nil? (:is_active run-2))))))))

(deftest all-endpoints-require-dependencies-feature-test
  (testing "All /ee/replacement/ endpoints return 402 without the :dependencies feature flag"
    (mt/with-premium-features #{}
      (doseq [[method url] [[:post "ee/replacement/check-replace-source"]
                            [:post "ee/replacement/replace-source"]
                            [:get  "ee/replacement/runs/1"]
                            [:post "ee/replacement/runs/1/cancel"]]]
        (testing (str (name method) " " url)
          (mt/assert-has-premium-feature-error
           "Dependency Tracking"
           (mt/user-http-request :crowberto method 402 url)))))))

(deftest replace-model-with-transform-in-worktree-test
  (testing "POST /replace-model-with-transform — refused in a worktree"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-additional-premium-features #{:dependencies}
          (let [mp (mt/metadata-provider)]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Card {model-id :id} {:dataset_query (lib/query
                                                                         mp (lib.metadata/table mp (mt/id :orders)))
                                                         :type          :model}]
                (is (= "Converting a model to a transform is only possible in the default worktree."
                       (mt/user-http-request :crowberto :post 400 "ee/replacement/replace-model-with-transform"
                                             (worktree.tu/worktree-request-options worktree-id)
                                             {:card_id          model-id
                                              :transform_name   "Orders Transform"
                                              :transform_target {:type     "table"
                                                                 :schema   "PUBLIC"
                                                                 :name     "orders_transform"
                                                                 :database (mt/id)}})))))))))))

(deftest ^:mb/driver-tests replace-model-with-transform-in-worktree-creates-nothing-test
  (testing "POST /replace-model-with-transform — a request refused in a worktree creates nothing"
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (worktree.tu/with-worktree [worktree-id]
          (mt/with-additional-premium-features #{:dependencies}
            (let [mp     (mt/metadata-provider)
                  schema (t2/select-one-fn :schema :model/Table :id (mt/id :orders))]
              (mdb/with-worktree-scope worktree-id
                (with-transform-cleanup! [target {:type   "table"
                                                  :schema schema
                                                  :name   "orders_transform"}]
                  (mt/with-temp [:model/Card {model-id :id} {:dataset_query (lib/query
                                                                             mp (lib.metadata/table mp (mt/id :orders)))
                                                             :type          :model}]
                    (mt/with-model-cleanup [:model/ReplacementRun]
                      (testing "the request is refused because of the worktree, not because of the warehouse"
                        (is (= "Converting a model to a transform is only possible in the default worktree."
                               (mt/user-http-request :crowberto :post 400 "ee/replacement/replace-model-with-transform"
                                                     (worktree.tu/worktree-request-options worktree-id)
                                                     {:card_id          model-id
                                                      :transform_name   "Orders Transform"
                                                      :transform_target {:type     "table"
                                                                         :schema   schema
                                                                         :name     (:name target)
                                                                         :database (mt/id)}}))))
                      (testing "no transform exists in the worktree"
                        (is (not (t2/exists? :model/Transform :name "Orders Transform"))))
                      (testing "no replacement run exists for the model"
                        (is (not (t2/exists? :model/ReplacementRun :source_entity_id model-id)))))))))))))))

(deftest replace-model-with-transform-in-read-only-worktree-test
  (testing "POST /replace-model-with-transform — forbidden in a worktree while synced content is read-only"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"
                                           git-sync-url       "https://github.com/example/repo.git"
                                           git-sync-type      "read-only"]
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-additional-premium-features #{:dependencies}
          (let [mp (mt/metadata-provider)]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Card {model-id :id} {:dataset_query (lib/query
                                                                         mp (lib.metadata/table mp (mt/id :orders)))
                                                         :type          :model}]
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :crowberto :post 403 "ee/replacement/replace-model-with-transform"
                                             (worktree.tu/worktree-request-options worktree-id)
                                             {:card_id          model-id
                                              :transform_name   "Orders Transform"
                                              :transform_target {:type     "table"
                                                                 :schema   "PUBLIC"
                                                                 :name     "orders_transform"
                                                                 :database (mt/id)}})))
                (is (not (t2/exists? :model/Transform :name "Orders Transform")))))))))))
