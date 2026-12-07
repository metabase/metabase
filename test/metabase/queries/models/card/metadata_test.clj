(ns metabase.queries.models.card.metadata-test
  (:require
   [clojure.test :refer :all]
   [metabase.api.common :as api]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card :as card]
   [metabase.queries.models.card.metadata :as card.metadata]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor :as qp]
   [metabase.query-processor.metadata :as qp.metadata]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest ^:parallel populate-result-metadata-normalize-output-test
  (testing "populate-result-metadata should normalize output"
    (let [card {:result_metadata [{:database_type             "BIGINT"
                                   :semantic_type             "type/PK"
                                   :table_id                  10806
                                   :lib/deduplicated-name     "ID"
                                   :lib/original-name         "ID"
                                   :name                      "ID"
                                   :lib/source-column-alias   "ID"
                                   :lib/original-display-name "ID"
                                   :source                    "fields"
                                   :field_ref                 ["field" 61327 nil]
                                   :effective_type            "type/BigInteger"
                                   :active                    true
                                   :id                        61327
                                   :lib/desired-column-alias  "ID"
                                   :position                  0
                                   :visibility_type           "normal"
                                   :display_name              "EDITED DISPLAY"
                                   :base_type                 "type/BigInteger"}]}]
      (is (=? {:result_metadata [{:database_type             "BIGINT"
                                  :semantic_type             :type/PK
                                  :table_id                  10806
                                  :lib/deduplicated-name     "ID"
                                  :lib/original-name         "ID"
                                  :name                      "ID"
                                  :lib/source-column-alias   "ID"
                                  :lib/original-display-name "ID"
                                  :source                    :fields
                                  :field_ref                 [:field 61327 nil]
                                  :effective_type            :type/BigInteger
                                  :active                    true
                                  :id                        61327
                                  :lib/desired-column-alias  "ID"
                                  :position                  0
                                  :visibility_type           :normal
                                  :display_name              "EDITED DISPLAY"
                                  :base_type                 :type/BigInteger}]}
              (card.metadata/populate-result-metadata (lib/normalize ::queries.schema/card card)))))))

(deftest infer-metadata-remaps-test
  (testing "infer-metadata returns the remapped columns of a run, which a query on the card leaves out (#67128)"
    (mt/with-temp [:model/Dimension _ {:field_id                (mt/id :orders :user_id)
                                       :name                    "User ID"
                                       :human_readable_field_id (mt/id :people :name)
                                       :type                    :external}
                   :model/Dimension _ {:field_id                (mt/id :orders :product_id)
                                       :name                    "Product ID"
                                       :human_readable_field_id (mt/id :products :title)
                                       :type                    :external}]
      (let [mp       (mt/metadata-provider)
            query    (lib/query mp (lib.metadata/table mp (mt/id :orders)))
            metadata (card.metadata/infer-metadata query)
            run      (get-in (qp/process-query query) [:data :results_metadata :columns])
            remap    (juxt :name :remapped_from :remapped_to)]
        (is (= (mapv remap run) (mapv remap metadata)))
        (is (= 2 (count (filter :remapped_from metadata))))
        (mt/with-temp [:model/Card {card-id :id} {:type :model :dataset_query query :result_metadata metadata}]
          (let [mp (mt/metadata-provider)]
            (is (= (mapv :name (lib/returned-columns query))
                   (mapv :name (lib/returned-columns (lib/query mp (lib.metadata/card mp card-id))))))))))))

(deftest infer-metadata-internal-remaps-test
  (testing "infer-metadata returns the column of an internal remap that a run adds"
    (mt/with-column-remappings [venues.category_id (values-of categories.name)]
      (let [mp    (mt/metadata-provider)
            query (lib/query mp (lib.metadata/table mp (mt/id :venues)))
            remap (juxt :name :display_name :remapped_from :remapped_to :base_type)]
        (is (= (mapv remap (get-in (qp/process-query query) [:data :results_metadata :columns]))
               (mapv remap (card.metadata/infer-metadata query))))))))

(deftest ^:parallel untyped-metadata?-test
  (testing "metadata is untyped when it has columns and none of them has a known base type (GHY-4213)"
    (are [expected metadata] (= expected (card.metadata/untyped-metadata? metadata))
      true  [{:name "A"} {:name "B" :base_type :type/*}]
      false [{:name "A" :base_type :type/*} {:name "B" :base_type :type/Integer}]
      false [{:name "A" :base_type :type/Text}]
      false []
      false nil)))

(defn- venues-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(deftest maybe-async-result-metadata-recompute-failure-preserves-original-test
  (testing "when the metadata recompute throws (missing required native parameter), preserve original-metadata (#83734)"
    (let [mp                (mt/metadata-provider)
          state-tag         {:id           "_STATE_"
                             :name         "state"
                             :display-name "State"
                             :type         :text
                             :required     true}
          original-metadata [{:name "ID"    :base_type :type/BigInteger :display_name "ID"
                              :field_ref [:field "ID" {:base-type :type/BigInteger}]}
                             {:name "NAME"  :base_type :type/Text       :display_name "Name"
                              :field_ref [:field "NAME" {:base-type :type/Text}]}
                             {:name "EMAIL" :base_type :type/Text       :display_name "Email"
                              :field_ref [:field "EMAIL" {:base-type :type/Text}]}]
          with-default      (-> (lib/native-query mp "SELECT ID, NAME, EMAIL FROM PEOPLE WHERE STATE = {{state}}")
                                (lib/with-template-tags {"state" (assoc state-tag :default "CA")}))
          without-default   (-> (lib/native-query
                                 mp
                                 "SELECT ID, NAME, EMAIL FROM PEOPLE WHERE STATE = {{state}}\n-- edited")
                                (lib/with-template-tags {"state" state-tag}))
          result            (card.metadata/maybe-async-result-metadata
                             {:original-query    with-default
                              :query             without-default
                              :original-metadata original-metadata
                              :model?            false})]
      (is (= (map :name original-metadata)
             (map :name (:metadata result)))
          "existing columns should be preserved when the recompute fails on missing required parameter"))))

(deftest backfill-untyped-model-metadata!-test
  (testing "backfill-untyped-model-metadata! infers the untyped metadata of the models on a database (GHY-4213)"
    (mt/with-temp [:model/Table {inactive-table-id :id} {:db_id (mt/id) :name "GHY_4213_NOT_SYNCED" :active false}
                   :model/Card {untyped-id :id} {:type            :model
                                                 :dataset_query   (venues-query)
                                                 :result_metadata [{:name "NAME" :display_name "Venue Name" :base_type :type/*}]}
                   :model/Card {typed-id :id} {:type            :model
                                               :dataset_query   (venues-query)
                                               :result_metadata [{:name "NAME" :display_name "Typed" :base_type :type/Text}]}
                   :model/Card {unresolvable-id :id} {:type            :model
                                                      :dataset_query   {:database (mt/id)
                                                                        :type     :query
                                                                        :query    {:source-table inactive-table-id}}
                                                      :result_metadata [{:name "NAME" :base_type :type/*}]}]
      (let [metadata (fn [card-id]
                       (:result_metadata (t2/select-one [:model/Card :result_metadata :card_schema] :id card-id)))
            typed        (metadata typed-id)
            unresolvable (metadata unresolvable-id)]
        (card/backfill-untyped-model-metadata! (mt/id))
        (testing "an untyped model gets its inferred types and field ids, keeping its overrides"
          (is (=? [{:name "ID"}
                   {:name "NAME" :base_type :type/Text :id (mt/id :venues :name) :display_name "Venue Name"}
                   {:name "CATEGORY_ID"}
                   {:name "LATITUDE"}
                   {:name "LONGITUDE"}
                   {:name "PRICE" :base_type :type/Integer :id (mt/id :venues :price)}]
                  (metadata untyped-id))))
        (testing "a model whose metadata is typed is not changed"
          (is (= typed (metadata typed-id))))
        (testing "a model whose metadata still cannot be inferred is not changed"
          (is (= unresolvable (metadata unresolvable-id))))))))

(deftest missing-required-parameter-is-not-an-error-test
  (testing "a native query whose required parameter has no value is expected to fail metadata calculation (GHY-4954)"
    (let [mp    (mt/metadata-provider)
          query (fn [sql template-tags]
                  (lib/query mp (mt/native-query {:query sql, :template-tags template-tags})))
          logs  (fn [query]
                  (mt/with-log-messages-for-level [messages [metabase.queries.models.card.metadata :debug]]
                    (is (= ::card.metadata/recompute-failed @(#'card.metadata/legacy-result-metadata-future query)))
                    (into #{} (map :level) (messages))))]
      (testing "logs at debug"
        (is (= #{:debug}
               (logs (query "SELECT * FROM venues WHERE id = {{id}}"
                            {"id" {:name "id", :display-name "ID", :type :number, :required true, :id "1"}})))))
      (testing "other failures still log at error"
        (is (= #{:error}
               (logs (query "SELECT * FROM no_such_table" {}))))))))

(deftest model-metadata-supplied-by-writer-is-kept-test
  (testing "a model written with column metadata keeps that metadata whoever writes it"
    (let [mp        (mt/metadata-provider)
          native    (fn [sql] (lib/native-query mp sql))
          metadata  [{:name "ONE" :display_name "Mine" :base_type :type/Integer :semantic_type :type/Quantity}]
          stored    #(:result_metadata (t2/select-one [:model/Card :result_metadata :card_schema] :id %))
          summarize #(mapv (juxt :name :display_name :base_type :semantic_type) %)]
      (mt/with-temp [:model/Card {card-id :id} {:type            :model
                                                :dataset_query   (native "SELECT 1 AS ONE")
                                                :result_metadata metadata}]
        (testing "on insert"
          (is (= (summarize metadata) (summarize (stored card-id)))))
        (testing "on an update of the query and the metadata together"
          (let [edited [{:name "TWO" :display_name "Edited" :base_type :type/Integer :semantic_type :type/Score}]]
            (t2/update! :model/Card :id card-id {:dataset_query   (native "SELECT 2 AS TWO")
                                                 :result_metadata edited})
            (is (= (summarize edited) (summarize (stored card-id)))))))
      (testing "an MBQL model whose supplied metadata has no field ids"
        (let [query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
          (mt/with-temp [:model/Card {card-id :id} {:type            :model
                                                    :dataset_query   query
                                                    :result_metadata [{:name "NAME" :display_name "Venue Name" :base_type :type/Text}]}]
            (is (= [["NAME" "Venue Name" :type/Text]]
                   (mapv (juxt :name :display_name :base_type) (stored card-id))))))))))

(deftest async-metadata-of-card-created-in-transaction-test
  (testing "Result metadata that is not ready until a surrounding transaction has committed is still saved"
    ;; The metadata is computed on another thread, on the caller's transaction. The test holds it until the
    ;; transaction has committed and closed that connection, so it must be computed again on a connection of its own.
    (let [orig (mt/original-fn #'qp.metadata/result-metadata*)
          gate (promise)]
      (mt/with-dynamic-fn-redefs [qp.metadata/result-metadata* (fn [query user-id]
                                                                 @gate
                                                                 (orig query user-id))]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-model-cleanup [:model/Card]
            (try
              (let [row     (card/new-card-row {:name                   (mt/random-name)
                                                :display                :table
                                                :dataset_query          (lib/native-query (mt/metadata-provider)
                                                                                          "SELECT 1 AS x, 2 AS y")
                                                :visualization_settings {}}
                                               (mt/user->id :crowberto))
                    ;; an endpoint has loaded the user for its permission checks before it opens the transaction
                    _       @api/*current-user*
                    created (t2/with-transaction [_conn]
                              (first (card/create-cards! [row])))
                    stored  #(t2/select-one-fn :result_metadata :model/Card :id (:id created))]
                (is (empty? (:result_metadata created)))
                (deliver gate true)
                (is (= ["X" "Y"]
                       (map :name (u/poll {:thunk stored, :done? seq, :timeout-ms 10000, :interval-ms 50})))))
              (finally
                (deliver gate true)))))))))

(deftest cancelled-metadata-computation-is-not-retried-test
  (testing "Cancelling the metadata computation after its transaction has ended does not start another one"
    (let [calls   (atom 0)
          started (promise)
          retried (promise)]
      (mt/with-dynamic-fn-redefs [qp.metadata/result-metadata* (fn [_query _user-id]
                                                                 (when (= 2 (swap! calls inc))
                                                                   (deliver retried true))
                                                                 (deliver started true)
                                                                 ;; block until interrupted
                                                                 @(promise))]
        (let [metadata (t2/with-transaction [_conn]
                         (#'card.metadata/legacy-result-metadata-future
                          (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")))]
          (is (true? (deref started 10000 false)))
          (future-cancel metadata)
          (is (= ::not-retried (deref retried 1000 ::not-retried))))))))

(deftest swallowed-closed-connection-is-retried-test
  (testing "An empty result from a computation whose inherited connection closed under it is computed again"
    (let [orig  (mt/original-fn #'qp.metadata/result-metadata*)
          calls (atom 0)
          gate  (promise)]
      (mt/with-dynamic-fn-redefs [qp.metadata/result-metadata* (fn [query user-id]
                                                                 (if (= 1 (swap! calls inc))
                                                                   (do @gate [])
                                                                   (orig query user-id)))]
        (try
          (let [metadata (t2/with-transaction [_conn]
                           (#'card.metadata/legacy-result-metadata-future
                            (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")))]
            (deliver gate true)
            (is (= ["X"] (map :name (deref metadata 10000 ::timed-out)))))
          (finally
            (deliver gate true)))))))

(deftest failure-after-transaction-ended-is-not-retried-test
  (testing "A computation that fails for its own reason after its transaction has ended is not run again"
    (let [calls (atom 0)
          gate  (promise)]
      (mt/with-dynamic-fn-redefs [qp.metadata/result-metadata* (fn [_query _user-id]
                                                                 (swap! calls inc)
                                                                 @gate
                                                                 (throw (ex-info "Warehouse error" {})))]
        (try
          (let [metadata (t2/with-transaction [_conn]
                           (#'card.metadata/legacy-result-metadata-future
                            (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")))]
            (deliver gate true)
            (is (= ::card.metadata/recompute-failed (deref metadata 10000 ::timed-out)))
            (is (= 1 @calls)))
          (finally
            (deliver gate true)))))))
