(ns metabase.explorations.runner-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.api.common :as api]
   [metabase.contextual-interestingness.core :as contextual-interestingness]
   [metabase.explorations.interestingness :as explorations.interestingness]
   [metabase.explorations.models.exploration-query-result :as eqr]
   [metabase.explorations.query-plan]
   [metabase.explorations.query-plan.context :as qp.context]
   [metabase.explorations.query-plan.variants :as qp.variants]
   [metabase.explorations.runner :as runner]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.scope]
   [metabase.metabot.self.claude]
   [metabase.metabot.usage]
   [metabase.permissions.core :as perms]
   [metabase.queries.core :as queries]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.users.models.user :as user]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime)))

(set! *warn-on-reflection* true)

(defn- temp-thread!
  ([user-id] (temp-thread! user-id nil))
  ([user-id prompt]
   (let [exploration (first (t2/insert-returning-instances! :model/Exploration
                                                            {:name "runner-test"
                                                             :creator_id user-id}))]
     (first (t2/insert-returning-instances! :model/ExplorationThread
                                            (cond-> {:exploration_id (:id exploration)
                                                     :position       0}
                                              prompt (assoc :prompt prompt)))))))

(defn- thread-page!
  "Create a minimal ExplorationBlock + ExplorationPage for `thread-id` and return the page id.
  Query rows require a non-null page_id (FK to exploration_page)."
  [thread-id card-id]
  (let [block-id (t2/insert-returning-pk! :model/ExplorationBlock
                                          {:exploration_thread_id thread-id})]
    (t2/insert-returning-pk! :model/ExplorationPage
                             {:exploration_block_id block-id
                              :card_id              card-id
                              :dimension_id         "d1"
                              :query_type           "default"})))

(defn- pending-query!
  [thread-id card-id mbql]
  (first (t2/insert-returning-instances! :model/ExplorationQuery
                                         {:exploration_thread_id thread-id
                                          :card_id               card-id
                                          :database_id           (mt/id)
                                          :page_id               (thread-page! thread-id card-id)
                                          :dimension_id          "d1"
                                          :dataset_query         mbql
                                          :status                "pending"
                                          :position              0})))

(defn- drain-until-terminal!
  "Run `row-id` the way its queue does: execute it, and if it throws, record the terminal `error`
  that `:queue/exploration-query`'s listener writes for a message that fails every attempt.
  Returns the final row."
  [row-id]
  (try
    (runner/run-query! row-id)
    (catch Throwable e
      (runner/fail-query! row-id e)))
  (t2/select-one :model/ExplorationQuery :id row-id))

(defn- stored-result-for
  "Fetch the stored_result row linked from the EQR for `eq-id`. Returns nil when nothing
  exists yet."
  [eq-id]
  (eqr/stored-results eq-id))

(defn- preprocess-count
  "Calls `thunk`, returning `[result number-of-preprocesses]`."
  [thunk]
  (let [calls (atom 0)
        orig  (dynamic-redefs/original-fn #'qp.preprocess/preprocess)]
    (dynamic-redefs/with-dynamic-fn-redefs [qp.preprocess/preprocess (fn [& args] (swap! calls inc) (apply orig args))]
      [(thunk) @calls])))

(defn- venues-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn- checkins-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :checkins)))))

(defn- venues-count-query []
  (-> (venues-query)
      (lib/aggregate (lib/count))))

(defn- checkins-count-query []
  (-> (checkins-query)
      (lib/aggregate (lib/count))))

(defn- venues-count-query-with-breakout-on-category-id []
  (-> (venues-count-query)
      (as-> $query (lib/breakout $query (lib.metadata/field $query (mt/id :venues :category_id))))))

(deftest run-one-iteration-happy-path-test
  (testing "A pending row gets executed, the linked stored_result holds result_data, and status flips to done"
    (mt/with-model-cleanup [:model/User]
      (let [[u] (user/create-users! [{:email "happy@example.com"}])]
        (mt/with-temp [:model/Card card {:type :metric
                                         :creator_id (:id u)
                                         :dataset_query (venues-count-query)}]
          (let [thread (temp-thread! (:id u))
                row    (pending-query! (:id thread) (:id card)
                                       (venues-count-query))
                final  (drain-until-terminal! (:id row))
                result (t2/select-one :model/ExplorationQueryResult
                                      :exploration_query_id (:id row))
                sr     (stored-result-for (:id row))]
            (is (= "done" (:status final)))
            (is (some? (:started_at final)))
            (is (some? (:finished_at final)))
            (is (nil? (:error_message final)))
            (is (some? result))
            (is (some? (:stored_result_id result)))
            (is (some? sr))
            (is (pos? (count (:result_data sr))))
            (is (= 1 (:row_count sr))
                "the QP's top-level :row_count (1 row for an unbucketed count) is persisted on the snapshot")))))))

(deftest run-one-iteration-stores-resolved-source-ids-on-the-stored-result-test
  (mt/with-temp [:model/User u {:email "sr-resolved-source-ids@example.com"}
                 :model/Card card {:type :metric :creator_id (:id u) :dataset_query (venues-count-query)}]
    (let [thread (temp-thread! (:id u))
          row    (pending-query! (:id thread) (:id card) (venues-count-query))
          _      (drain-until-terminal! (:id row))
          sr     (stored-result-for (:id row))]
      (testing "the stored result carries the resolved source ids its token was computed over"
        (is (= {:table-ids #{(mt/id :venues)} :table-query-ids #{(mt/id :venues)}}
               (dissoc (:resolved_source_ids sr) :query-digest))))
      (testing "the cached-result gate uses them rather than preprocessing the stored query"
        (is (= [true 0]
               (request/with-current-user (mt/user->id :rasta)
                 (preprocess-count #(first (queries/cached-result-view-answers [sr]))))))))))

(deftest run-one-iteration-records-stored-result-use-test
  (testing "Running a query records a stored_result_use row tying the snapshot to the exploration"
    (mt/with-temp [:model/User u {:email "sruse@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread  (temp-thread! (:id u))
            expl-id (t2/select-one-fn :exploration_id :model/ExplorationThread :id (:id thread))
            row     (pending-query! (:id thread) (:id card)
                                    (venues-count-query))
            _       (drain-until-terminal! (:id row))
            sr-id   (:stored_result_id (t2/select-one :model/ExplorationQueryResult
                                                      :exploration_query_id (:id row)))
            use-row (t2/select-one :model/StoredResultUse :stored_result_id sr-id)]
        (is (some? use-row))
        (is (= expl-id (:exploration_id use-row)))
        (is (nil? (:card_id use-row)))))))

(deftest run-one-iteration-writes-interestingness-score-test
  (testing "A 2-column result gets scored and the score lands on the result row"
    (mt/with-model-cleanup [:model/User]
      (let [[u] (user/create-users! [{:email "score@example.com"}])]
        (mt/with-temp [:model/Card card {:type :metric
                                         :creator_id (:id u)
                                         :dataset_query (venues-count-query)}]
          (let [thread (temp-thread! (:id u))
                row    (pending-query! (:id thread) (:id card)
                                       (venues-count-query-with-breakout-on-category-id))
                _      (drain-until-terminal! (:id row))
                result (t2/select-one :model/ExplorationQueryResult
                                      :exploration_query_id (:id row))
                score  (:interestingness_score result)]
            (is (some? result))
            (is (double? score))
            (is (<= 0.0 score 1.0))))))))

(deftest run-one-iteration-survives-scoring-failure-test
  (testing "A scoring exception leaves the row done with a nil score; the result blob is still written"
    (mt/with-temp [:model/User u {:email "scorefail@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query-with-breakout-on-category-id))]
        (mt/with-dynamic-fn-redefs [explorations.interestingness/qp-result->chart-config
                                    (fn [& _] (throw (ex-info "boom" {})))]
          (let [final  (drain-until-terminal! (:id row))
                result (t2/select-one :model/ExplorationQueryResult
                                      :exploration_query_id (:id row))
                sr     (stored-result-for (:id row))]
            (is (= "done" (:status final)))
            (is (some? result))
            (is (some? sr))
            (is (pos? (count (:result_data sr))))
            (is (nil? (:interestingness_score result)))))))))

(deftest run-one-iteration-writes-contextual-score-test
  (testing "When the thread has a prompt and the lego returns a score, it lands on the result row"
    (mt/with-model-cleanup [:model/User]
      (let [[u] (user/create-users! [{:email "ctx-score@example.com"}])]
        (mt/with-temp [:model/Card card {:type :metric
                                         :creator_id (:id u)
                                         :dataset_query (venues-count-query)}]
          (let [thread (temp-thread! (:id u) "Why are venue counts dropping in this region?")
                row    (pending-query! (:id thread) (:id card)
                                       (venues-count-query-with-breakout-on-category-id))]
            (mt/with-dynamic-fn-redefs [contextual-interestingness/score-and-describe-chart
                                        (fn [_inputs] {:score 0.73})]
              (drain-until-terminal! (:id row))
              (let [result (t2/select-one :model/ExplorationQueryResult
                                          :exploration_query_id (:id row))]
                (is (= 0.73 (:contextual_interestingness_score result)))))))))))

(deftest run-one-iteration-hands-computed-stats-to-the-scorer-test
  (testing "The deep stats the runner already computed are handed to the contextual scorer, not recomputed"
    (mt/with-model-cleanup [:model/User]
      (let [[u] (user/create-users! [{:email "ctx-stats@example.com"}])]
        (mt/with-temp [:model/Card card {:type :metric
                                         :creator_id (:id u)
                                         :dataset_query (venues-count-query)}]
          (let [thread (temp-thread! (:id u) "Why are venue counts dropping in this region?")
                row    (pending-query! (:id thread) (:id card)
                                       (venues-count-query-with-breakout-on-category-id))
                seen   (atom nil)]
            (mt/with-dynamic-fn-redefs [contextual-interestingness/score-and-describe-chart
                                        (fn [inputs] (reset! seen inputs) {:score 0.5})]
              (drain-until-terminal! (:id row))
              (let [result (t2/select-one :model/ExplorationQueryResult
                                          :exploration_query_id (:id row))]
                (is (some? (:stats @seen))
                    "the scorer receives the already-computed stats")
                (is (= (:chart_stats result) (:stats @seen))
                    "and they are the same deep stats persisted on the result row")))))))))

(deftest run-one-iteration-skips-contextual-when-prompt-blank-test
  (testing "Threads with no prompt → contextual_interestingness_score is nil and the lego is not called"
    (mt/with-temp [:model/User u {:email "ctx-noprompt@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query-with-breakout-on-category-id))
            calls  (atom 0)]
        (mt/with-dynamic-fn-redefs [contextual-interestingness/score-and-describe-chart
                                    (fn [_inputs] (swap! calls inc) {:score 0.99})]
          (drain-until-terminal! (:id row))
          (let [result (t2/select-one :model/ExplorationQueryResult
                                      :exploration_query_id (:id row))]
            (is (nil? (:contextual_interestingness_score result)))
            (is (zero? @calls) "lego must not be called when the thread has no prompt")))))))

(deftest run-one-iteration-survives-contextual-failure-test
  (testing "A throwing contextual scorer leaves the row done, heuristic still scored, contextual nil"
    (mt/with-model-cleanup [:model/User]
      (let [[u] (user/create-users! [{:email "ctx-throw@example.com"}])]
        (mt/with-temp [:model/Card card {:type :metric
                                         :creator_id (:id u)
                                         :dataset_query (venues-count-query)}]
          (let [thread (temp-thread! (:id u) "anything")
                row    (pending-query! (:id thread) (:id card)
                                       (venues-count-query-with-breakout-on-category-id))]
            (mt/with-dynamic-fn-redefs [contextual-interestingness/score-and-describe-chart
                                        (fn [& _] (throw (ex-info "boom" {})))]
              (let [final  (drain-until-terminal! (:id row))
                    result (t2/select-one :model/ExplorationQueryResult
                                          :exploration_query_id (:id row))
                    sr     (stored-result-for (:id row))]
                (is (= "done" (:status final)))
                (is (some? result))
                (is (some? sr))
                (is (pos? (count (:result_data sr))))
                (is (nil? (:contextual_interestingness_score result)))
                (is (double? (:interestingness_score result))
                    "heuristic score still computed when contextual fails")))))))))

(deftest run-one-iteration-skips-contextual-without-other-tools-permission-test
  (testing "When the exploration creator lacks :permission/metabot-other-tools, the
            AI feature gate refuses the call,
            score-and-describe-chart catches and returns nil, and the EQR row's
            contextual fields land nil (UXW-4126)"
    (mt/with-temp [:model/User u {:email "ctx-noperm@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u) "Some prompt about venues")
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query-with-breakout-on-category-id))
            llm-calls (atom 0)]
        (mt/with-dynamic-fn-redefs [metabase.metabot.scope/resolve-user-permissions
                                    (fn [_uid] {:permission/metabot                :yes
                                                :permission/metabot-sql-generation :yes
                                                :permission/metabot-nlq            :yes
                                                :permission/metabot-other-tools    :no})
                                    metabase.metabot.self.claude/claude
                                    (fn [& _] (swap! llm-calls inc) [])]
          (drain-until-terminal! (:id row))
          (let [result (t2/select-one :model/ExplorationQueryResult
                                      :exploration_query_id (:id row))]
            (is (zero? @llm-calls)
                "LLM must not be invoked when creator lacks :permission/metabot-other-tools")
            (is (nil? (:contextual_interestingness_score result)))
            (is (nil? (:metric_description result)))
            (is (nil? (:chart_description result)))))))))

(deftest run-one-iteration-skips-contextual-without-base-metabot-permission-test
  (testing "When the creator has metabot-other-tools but lacks the base :permission/metabot, scoring is still skipped"
    (mt/with-temp [:model/User u {:email "ctx-nobase@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u) "Some prompt")
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query-with-breakout-on-category-id))
            llm-calls (atom 0)]
        (mt/with-dynamic-fn-redefs [metabase.metabot.scope/resolve-user-permissions
                                    (fn [_uid] {:permission/metabot                :no
                                                :permission/metabot-sql-generation :yes
                                                :permission/metabot-nlq            :yes
                                                :permission/metabot-other-tools    :yes})
                                    metabase.metabot.self.claude/claude
                                    (fn [& _] (swap! llm-calls inc) [])]
          (drain-until-terminal! (:id row))
          (is (zero? @llm-calls)
              "LLM must not be invoked when creator lacks base :permission/metabot"))))))

(deftest run-one-iteration-skips-contextual-when-usage-limit-reached-test
  (testing "When check-usage-limits! returns a limit message, the usage check inside
            AI feature gate refuses the call and the contextual fields
            land nil (UXW-4126)"
    (mt/with-temp [:model/User u {:email "ctx-limit@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u) "Some prompt about venues")
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query-with-breakout-on-category-id))
            llm-calls (atom 0)]
        (mt/with-dynamic-fn-redefs [metabase.metabot.usage/check-usage-limits!
                                    (fn [& _] "you've hit your AI usage limit")
                                    metabase.metabot.self.claude/claude
                                    (fn [& _] (swap! llm-calls inc) [])]
          (drain-until-terminal! (:id row))
          (let [result (t2/select-one :model/ExplorationQueryResult
                                      :exploration_query_id (:id row))]
            (is (zero? @llm-calls)
                "LLM must not be invoked when usage limit is reached")
            (is (nil? (:contextual_interestingness_score result)))))))))

(deftest run-one-iteration-error-path-test
  (testing "A row whose query blows up is marked error, no result row is written"
    (mt/with-temp [:model/User u {:email "err@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (pending-query! (:id thread) (:id card)
                                   {:database 999999 :type :query
                                    :query {:source-table 1 :aggregation [[:count]]}})
            final  (drain-until-terminal! (:id row))]
        (is (= "error" (:status final)))
        (is (some? (:error_message final)))
        (is (some? (:finished_at final)))
        (is (zero? (t2/count :model/ExplorationQueryResult
                             :exploration_query_id (:id row))))))))

(deftest token-computation-failure-fails-the-query-test
  (testing "a snapshot is NEVER persisted without a data_access_token: when capturing the creator's
            lens throws (unexpected — the QP itself just ran under the same lens), the failure
            propagates and the queue marks the query `error`, rather than degrading to a snapshot
            the read gate can't adjudicate"
    (mt/with-temp [:model/User u {:email "token-fail@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query))
            final  (dynamic-redefs/with-dynamic-fn-redefs
                     [perms/data-access-token (fn [_] (throw (ex-info "lens capture failed" {})))]
                     (drain-until-terminal! (:id row)))]
        (is (= "error" (:status final)))
        (is (some? (:error_message final)))
        (is (zero? (t2/count :model/ExplorationQueryResult :exploration_query_id (:id row)))
            "no result row — and therefore no snapshot — was written")))))

(defn- deferred-query!
  "A pending row whose `dataset_query` the planner deferred to execution time (the shape
  `top-n-other` / `per-value-time-series` rows arrive in). `finalize-row!` resolves the MBQL —
  running top-K discovery against the warehouse — before the row is executed."
  [thread-id card-id]
  (first (t2/insert-returning-instances! :model/ExplorationQuery
                                         {:exploration_thread_id thread-id
                                          :card_id               card-id
                                          :database_id           (mt/id)
                                          :page_id               (thread-page! thread-id card-id)
                                          :dimension_id          "d1"
                                          :query_type            "top-n-other"
                                          :dataset_query         nil
                                          :status                "pending"
                                          :position              0})))

(deftest finalize-row-resolves-deferred-mbql-as-the-creator-test
  (testing "resolving a deferred row's MBQL runs top-K discovery queries against the warehouse, so it
            must happen under the exploration creator's context — otherwise the QP skips permission
            checks entirely and the sandboxing/impersonation/routing middleware have no user to apply,
            and discovery silently returns values from outside the creator's lens"
    (mt/with-temp [:model/User u {:email "deferred@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (deferred-query! (:id thread) (:id card))
            seen   (atom ::never-called)]
        (with-redefs [qp.context/build-row-context (constantly {::stub true})
                      qp.variants/dataset-query    (fn [_variant _ctx]
                                                     (reset! seen api/*current-user-id*)
                                                     (venues-count-query))
                      qp.variants/query-name       (constantly "stub name")]
          (runner/run-query! (:id row)))
        (is (= (:id u) @seen)
            "discovery must run as the exploration's creator, not with no user bound")))))

(defn- orders-count-query []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/aggregate (lib/count)))))

(defn- quantity-page!
  "Create a block and a page that break the metric `card-id` on orders out by Quantity. Returns the page id."
  [thread-id card-id query-type]
  (let [mapping  {:dimension-id "d1"
                  :table-id     (mt/id :orders)
                  :target       ["field" {} (mt/id :orders :quantity)]}
        block-id (t2/insert-returning-pk! :model/ExplorationBlock
                                          {:exploration_thread_id thread-id
                                           :metrics    [{:card_id card-id, :dimension_mappings [mapping]}]
                                           :dimensions [{:dimension-id   "d1"
                                                         :display-name   "Quantity"
                                                         :effective-type "type/Integer"}]})]
    (t2/insert-returning-pk! :model/ExplorationPage
                             {:exploration_block_id block-id
                              :card_id              card-id
                              :dimension_id         "d1"
                              :query_type           query-type})))

(defn- run-orders-by-quantity!
  "Run a new deferred row of `query-type` that breaks the metric `card-id` on orders out by Quantity. Returns the final
  row."
  [user-id card-id query-type params]
  (let [thread-id (:id (temp-thread! user-id))]
    (drain-until-terminal!
     (t2/insert-returning-pk! :model/ExplorationQuery
                              {:exploration_thread_id thread-id
                               :card_id               card-id
                               :database_id           (mt/id)
                               :page_id               (quantity-page! thread-id card-id query-type)
                               :dimension_id          "d1"
                               :query_type            query-type
                               :params                params
                               :dataset_query         nil
                               :status                "pending"
                               :position              0}))))

(defn- first-stage-filters [row]
  (lib/filters (lib/query (mt/metadata-provider) (:dataset_query row)) 0))

(deftest exploration-query-gets-the-required-filter-default-test
  (mt/with-temp [:model/User {user-id :id} {:is_superuser true}
                 :model/Card {card-id :id} {:type :metric, :dataset_query (orders-count-query)}]
    (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                             {:required_filter_field_id (mt/id :orders :created_at)
                              :required_filter_default  {:type "filter", :operator "time-interval", :args [-30 "year"]}
                              :required_filter_set_at   (t/offset-date-time)}
      (doseq [[query-type params] [["default" {}]
                                   ["top-n-other" {:k 2}]]]
        (testing (str "a " query-type " query of a metric with no filter gets the default filter and returns rows")
          (let [warehouse-queries (atom [])
                preprocess        (mt/original-fn #'qp.preprocess/preprocess)
                capture           (fn [query]
                                    (swap! warehouse-queries conj query)
                                    (preprocess query))
                row               (mt/with-dynamic-fn-redefs [qp.preprocess/preprocess capture]
                                    (run-orders-by-quantity! user-id card-id query-type params))]
            (is (=? {:status "done", :error_message nil} row))
            (is (=? [[:time-interval {} [:field {} (mt/id :orders :created_at)] -30 :year]]
                    (first-stage-filters row)))
            (testing "and keeps its own params"
              (is (= params (dissoc (:params row) :default_filter))))
            (is (pos? (:row_count (stored-result-for (:id row)))))
            (testing "and so does every other query it runs"
              (is (seq @warehouse-queries))
              (is (every? #(= 1 (count (lib/filters % 0))) @warehouse-queries)))))))))

(deftest exploration-query-with-no-required-filter-default-test
  (testing "a query of a metric with no filter fails with the rule's message when the rule has no default value"
    (mt/with-temp [:model/User {user-id :id} {:is_superuser true}
                   :model/Card {card-id :id} {:type :metric, :dataset_query (orders-count-query)}]
      (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                               {:required_filter_field_id (mt/id :orders :created_at)
                                :required_filter_set_at   (t/offset-date-time)}
        (is (=? {:status        "error"
                 :error_message "Queries on Orders need a filter on Created At."}
                (run-orders-by-quantity! user-id card-id "default" {})))))))

(deftest exploration-query-keeps-its-own-required-filter-test
  (testing "a query of a metric that filters on the required field gets no second filter"
    (let [query (orders-count-query)
          query (lib/filter query (lib/> (lib.metadata/field query (mt/id :orders :created_at)) "2019-01-01"))]
      (mt/with-temp [:model/User {user-id :id} {:is_superuser true}
                     :model/Card {card-id :id} {:type :metric, :dataset_query query}]
        (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                                 {:required_filter_field_id (mt/id :orders :created_at)
                                  :required_filter_default  {:type "filter", :operator "time-interval", :args [-30 "year"]}
                                  :required_filter_set_at   (t/offset-date-time)}
          (let [row (run-orders-by-quantity! user-id card-id "default" {})]
            (is (=? {:status "done"} row))
            (is (=? [[:> {} [:field {} (mt/id :orders :created_at)] "2019-01-01"]]
                    (first-stage-filters row)))))))))

;; sequential because it changes the rule of the shared orders Table while it runs
(deftest ^:synchronized exploration-api-names-the-added-default-filter-test
  (let [query        (orders-count-query)
        created-at   (lib.metadata/field query (mt/id :orders :created_at))
        own-filter   (lib/filter query (lib/> created-at "2019-01-01"))
        rule         {:required_filter_field_id (mt/id :orders :created_at)
                      :required_filter_default  {:type "filter", :operator "time-interval", :args [-30 "day"]}
                      :required_filter_set_at   (t/offset-date-time)}
        filter-names (fn [user-id row]
                       (let [exploration-id (t2/select-one-fn :exploration_id :model/ExplorationThread
                                                              :id (:exploration_thread_id row))]
                         (->> (mt/user-http-request user-id :get 200 (format "exploration/%d" exploration-id))
                              :threads
                              (mapcat :queries)
                              (map :default_filter_name))))]
    (mt/with-temp [:model/User {user-id :id} {:is_superuser true}
                   :model/Card {card-id :id} {:type :metric, :dataset_query query}
                   :model/Card {own-id :id}  {:type :metric, :dataset_query own-filter}]
      (testing "a query of a Table with no rule has no default filter name"
        (is (= [nil] (filter-names user-id (run-orders-by-quantity! user-id card-id "default" {})))))
      (testing "a query that already filters on the required field has no default filter name"
        (mt/with-temp-vals-in-db :model/Table (mt/id :orders) rule
          (is (= [nil] (filter-names user-id (run-orders-by-quantity! user-id own-id "default" {}))))))
      (testing "a query that got the default names it, also after the rule is removed"
        (let [row (mt/with-temp-vals-in-db :model/Table (mt/id :orders) rule
                    (run-orders-by-quantity! user-id card-id "default" {}))]
          (is (= ["Created At is in the previous 30 days"]
                 (filter-names user-id row)))))
      (testing "a default on a field that is not a date is named"
        (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                                 (assoc rule
                                        :required_filter_field_id (mt/id :orders :total)
                                        :required_filter_default  {:type "filter", :operator "between", :args [20 100]})
          (is (= ["Total is between 20 and 100"]
                 (filter-names user-id (run-orders-by-quantity! user-id card-id "default" {})))))))))

(deftest finalize-row-stores-the-resolved-source-ids-test
  (testing "finalizing a deferred row stores the resolved source ids its lens stamp was computed over beside the stamp"
    (mt/with-temp [:model/User u {:email "resolved-source-ids@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (deferred-query! (:id thread) (:id card))]
        (with-redefs [qp.context/build-row-context (constantly {::stub true})
                      qp.variants/dataset-query    (fn [_variant _ctx]
                                                     (checkins-count-query))
                      qp.variants/query-name       (constantly "stub name")]
          (runner/run-query! (:id row)))
        (is (= {:table-ids       #{(mt/id :checkins)}
                :table-query-ids #{(mt/id :checkins)}}
               (-> (t2/select-one-fn :resolved_source_ids :model/ExplorationQuery :id (:id row))
                   (dissoc :query-digest))))))))

(deftest stored-resolved-source-ids-stand-in-only-for-their-own-query-test
  (mt/with-temp [:model/User u {:email "resolved-source-ids-digest@example.com"}
                 :model/Card card {:type :metric
                                   :creator_id (:id u)
                                   :dataset_query (venues-count-query)}]
    (let [thread (temp-thread! (:id u))
          row    (deferred-query! (:id thread) (:id card))
          stored {:table-ids #{(mt/id :checkins)} :table-query-ids #{(mt/id :checkins)}}
          resolve-reloaded (fn []
                             (let [reloaded (t2/select-one :model/ExplorationQuery :id (:id row))]
                               (preprocess-count
                                #(query-perms/query->resolved-source-ids (:dataset_query reloaded)
                                                                         (:resolved_source_ids reloaded)))))]
      (with-redefs [qp.context/build-row-context (constantly {::stub true})
                    qp.variants/dataset-query    (fn [_variant _ctx]
                                                   (checkins-count-query))
                    qp.variants/query-name       (constantly "stub name")]
        (runner/run-query! (:id row)))
      (testing "the stored value is used for the query it was stamped from, as it reads back from the app DB"
        (is (= [stored 0] (resolve-reloaded))))
      (testing "once the row's query changes, the query is resolved live"
        (t2/update! :model/ExplorationQuery :id (:id row)
                    {:dataset_query (venues-count-query)})
        (let [[resolved preprocesses] (resolve-reloaded)]
          (is (= #{(mt/id :venues)} (:table-ids resolved)))
          (is (pos? preprocesses))))
      (testing "a stored value without a digest is not used"
        (t2/update! :model/ExplorationQuery :id (:id row) {:resolved_source_ids stored})
        (is (= #{(mt/id :venues)} (:table-ids (first (resolve-reloaded)))))))))

(defn- store-fake-result!
  [query-id qp-result]
  (let [bytes (qp/do-with-serialization
               (fn [in result-fn]
                 (in qp-result)
                 (result-fn)))
        sr-id (first
               (t2/insert-returning-pks!
                :model/StoredResult
                {:result_data   bytes
                 :database_id   (mt/id)
                 :dataset_query (venues-query)}))]
    (t2/insert! :model/ExplorationQueryResult
                {:exploration_query_id query-id
                 :stored_result_id     sr-id})))

(defn- done-query-with-fake-result!
  [thread-id card-id]
  (let [q (first (t2/insert-returning-instances!
                  :model/ExplorationQuery
                  {:exploration_thread_id thread-id
                   :card_id               card-id
                   :database_id           (mt/id)
                   :page_id               (thread-page! thread-id card-id)
                   :dimension_id          "d1"
                   :dataset_query         (venues-count-query)
                   :status                "done"
                   :position              0}))]
    (store-fake-result! (:id q) {:status :completed
                                 :data   {:cols [{:name "x"} {:name "y"}]
                                          :rows [["a" 1] ["b" 2]]}})
    q))

;; ---------------------------- Cancellation guards ----------------------------

(def ^:private claim-analysis-if-ready! #'runner/claim-analysis-if-ready!)
(def ^:private canceled-mid-plan-cleanup! #'runner/canceled-mid-plan-cleanup!)

(defn- cancel-thread!
  "Stamp `canceled_at` + `completed_at` directly on the thread, the way the cancel endpoint does.
  Bypasses the API to keep these tests focused on the runner-side guards."
  [thread-id]
  (let [now (OffsetDateTime/now)]
    (t2/update! :model/ExplorationThread :id thread-id
                {:canceled_at now :completed_at now})))

(deftest run-query-skips-canceled-thread-test
  (testing "A delivered query whose thread was canceled after the message was published is a no-op:
            it must not run, and the row is left for the cancel flip rather than being executed"
    (mt/with-temp [:model/User u {:email "cancel-claim@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query))]
        (cancel-thread! (:id thread))
        (is (nil? (runner/run-query! (:id row)))
            "run-query! must not execute a query on a canceled thread")
        (is (zero? (t2/count :model/ExplorationQueryResult :exploration_query_id (:id row)))
            "no result was written")))))

(deftest run-query-is-idempotent-under-redelivery-test
  (testing "at-least-once: re-delivering a query that already ran does not run it twice or write a
            second exploration_query_result (which is 1:1 with the query). It still returns the
            thread id, though — a prior delivery may have persisted the query but then failed to
            publish its timeline pairs, and the redelivery is what re-runs that follow-up"
    (mt/with-temp [:model/User u {:email "redeliver@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query))]
        (is (= (:id thread) (runner/run-query! (:id row))) "first delivery runs it")
        (is (= (:id thread) (runner/run-query! (:id row)))
            "a redelivery of an already-done query returns its thread id, so the caller re-runs the
             timeline-pair publish that may have failed after the query was persisted")
        (is (= (:id thread) (runner/run-query! (:id row))))
        (is (= "done" (:status (t2/select-one :model/ExplorationQuery :id (:id row)))))
        (is (= 1 (t2/count :model/ExplorationQueryResult :exploration_query_id (:id row)))
            "exactly one result row, despite three deliveries")))))

(deftest run-query-returns-thread-id-for-a-terminally-errored-query-test
  (testing "a redelivery (or duplicate) of a query a prior delivery already marked `error` returns
            the thread id — not nil — so the caller re-runs the completion check the prior delivery's
            failed attempt may have skipped. Matching only `done` here strands an error row's thread."
    (mt/with-temp [:model/User u {:email "err-fallback@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query))]
        (runner/fail-query! (:id row) (ex-info "boom" {}))
        (is (= "error" (:status (t2/select-one :model/ExplorationQuery :id (:id row)))))
        (is (= (:id thread) (runner/run-query! (:id row)))
            "run-query! returns the thread id for an already-terminal (error) query so completion re-runs")))))

(deftest overlapping-runs-persist-exactly-one-result-test
  (testing "when two deliveries overlap, both run the warehouse query but only one persists: the
            loser is a benign no-op (same answer, wasted warehouse time), not an error, and no
            second exploration_query_result is written"
    (mt/with-temp [:model/User u {:email "overlap@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query))
            ;; both deliveries got past the `pending` gate and each ran the query
            computed-a (#'runner/compute-query-result row (:id u))
            computed-b (#'runner/compute-query-result row (:id u))
            now        (OffsetDateTime/now)]
        (is (true? (#'runner/persist-query-result! row now computed-a))
            "the first writer persists")
        (is (false? (#'runner/persist-query-result! row now computed-b))
            "the second writer finds the query already completed and discards its duplicate")
        (is (= 1 (t2/count :model/ExplorationQueryResult :exploration_query_id (:id row)))
            "exactly one result row")
        (is (= "done" (:status (t2/select-one :model/ExplorationQuery :id (:id row)))))))))

(deftest plan-thread-skips-canceled-test
  (testing "A started thread that was canceled before its plan message was delivered is not planned"
    (mt/with-temp [:model/User u {:email "cancel-plan@example.com"}]
      (let [thread (temp-thread! (:id u))
            called (atom 0)]
        (t2/update! :model/ExplorationThread :id (:id thread) {:started_at (OffsetDateTime/now)})
        (cancel-thread! (:id thread))
        (mt/with-dynamic-fn-redefs [metabase.explorations.query-plan/generate-query-plan!
                                    (fn [_] (swap! called inc) :ok)]
          (is (false? (runner/plan-thread! (:id thread)))))
        (is (zero? @called) "the planner (and its LLM call) must not run for a canceled thread")))))

(deftest claim-analysis-skips-canceled-test
  (testing "claim-analysis-if-ready! refuses to CAS analysis_started_at on a canceled thread,
            even when every query is terminal and every timeline pair is scored"
    (mt/with-temp [:model/User u {:email "cancel-analysis@example.com"}]
      (let [thread (temp-thread! (:id u))]
        ;; Set started_at so the thread is past the draft phase. No EQs and no timeline pairs
        ;; means the two NOT-EXISTS predicates trivially hold — without canceled_at IS NULL, the
        ;; CAS would fire.
        (t2/update! :model/ExplorationThread :id (:id thread)
                    {:started_at (OffsetDateTime/now)})
        (cancel-thread! (:id thread))
        (is (false? (claim-analysis-if-ready! (:id thread)))
            "CAS must not fire on a canceled thread")
        (is (nil? (:analysis_started_at (t2/select-one :model/ExplorationThread :id (:id thread))))
            "analysis_started_at must remain NULL")))))

(deftest claim-analysis-stamps-completed-at-atomically-test
  (testing "claiming the analysis run stamps completed_at in the SAME update as analysis_started_at.
            A crash between a separate claim and a follow-up completed_at write used to leave the
            thread with analysis_started_at set — so the claim CAS never fired again — but
            completed_at nil, stranding the client on a spinner forever."
    (mt/with-temp [:model/User u {:email "atomic-complete@example.com"}]
      (let [thread (temp-thread! (:id u))]
        (t2/update! :model/ExplorationThread :id (:id thread) {:started_at (OffsetDateTime/now)})
        ;; no pending queries → the claim fires
        (is (true? (claim-analysis-if-ready! (:id thread))))
        (let [after (t2/select-one :model/ExplorationThread :id (:id thread))]
          (is (some? (:analysis_started_at after)))
          (is (some? (:completed_at after))
              "completed_at is stamped atomically with the claim, closing the crash window"))))))

(deftest maybe-complete-thread-completes-synchronously-test
  (testing "maybe-complete-thread! stamps completed_at inline (no fire-and-forget future), so the
            write cannot be lost to a crash after the claim commits"
    (mt/with-temp [:model/User u {:email "sync-complete@example.com"}]
      (let [thread (temp-thread! (:id u))]
        (t2/update! :model/ExplorationThread :id (:id thread) {:started_at (OffsetDateTime/now)})
        (runner/maybe-complete-thread! (:id thread))
        (is (some? (:completed_at (t2/select-one :model/ExplorationThread :id (:id thread))))
            "completed_at is set by the time maybe-complete-thread! returns")))))

(deftest canceled-mid-plan-cleanup-flips-pending-rows-test
  (testing "Planner-race repair: when the planner finishes for a thread the user canceled mid-plan,
            the cleanup helper flips the just-inserted pending rows to canceled"
    (mt/with-temp [:model/User u {:email "cancel-cleanup@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread     (temp-thread! (:id u))
            pending-eq (pending-query! (:id thread) (:id card)
                                       (venues-count-query))]
        (cancel-thread! (:id thread))
        (canceled-mid-plan-cleanup! (:id thread))
        (is (= "canceled" (:status (t2/select-one :model/ExplorationQuery :id (:id pending-eq))))
            "pending EQ on a canceled thread must be flipped to canceled")))))

(deftest canceled-mid-plan-cleanup-noop-on-uncanceled-test
  (testing "cleanup helper does nothing for threads that aren't canceled — common-case no-op"
    (mt/with-temp [:model/User u {:email "cancel-cleanup-noop@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread     (temp-thread! (:id u))
            pending-eq (pending-query! (:id thread) (:id card)
                                       (venues-count-query))]
        (canceled-mid-plan-cleanup! (:id thread))
        (is (= "pending" (:status (t2/select-one :model/ExplorationQuery :id (:id pending-eq))))
            "pending EQ on a live thread must be left alone")))))

;; ---------------------------- Planner idempotency & crash recovery ----------------------------

(deftest plan-thread-skips-an-already-planned-thread-test
  (testing "at-least-once: a redelivered plan message does not re-plan a thread that already has
            query rows — that check is the idempotency gate, and it replaces the old CAS claim"
    (mt/with-temp [:model/User u {:email "plan-idem@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            called (atom 0)]
        (t2/update! :model/ExplorationThread :id (:id thread) {:started_at (OffsetDateTime/now)})
        (pending-query! (:id thread) (:id card)
                        (venues-count-query))
        (mt/with-dynamic-fn-redefs [metabase.explorations.query-plan/generate-query-plan!
                                    (fn [_] (swap! called inc) :ok)]
          (is (false? (runner/plan-thread! (:id thread))))
          (is (false? (runner/plan-thread! (:id thread)))))
        (is (zero? @called)
            "the planner must not run again for a thread that already produced query rows")))))

(deftest plan-thread-replans-after-a-crashed-plan-test
  (testing "A thread whose planner crashed before producing any rows is simply planned again when
            the queue redelivers its message — no stale-claim window to wait out"
    (mt/with-temp [:model/User u {:email "plan-crash@example.com"}]
      (let [thread (temp-thread! (:id u))
            called (atom 0)]
        ;; a planner that claimed this thread long ago and died before inserting anything
        (t2/update! :model/ExplorationThread :id (:id thread)
                    {:started_at            (.minusMinutes (OffsetDateTime/now) 30)
                     :query_plan_started_at (.minusMinutes (OffsetDateTime/now) 30)})
        (mt/with-dynamic-fn-redefs [metabase.explorations.query-plan/generate-query-plan!
                                    (fn [_] (swap! called inc) :ok)]
          (is (true? (runner/plan-thread! (:id thread)))
              "the redelivered message re-plans it"))
        (is (= 1 @called))))))

(deftest plan-thread-skips-a-completed-thread-that-produced-no-queries-test
  (testing "at-least-once: a plan that produced no queries still completes its thread (the analysis
            claim fires on a thread with no pending queries). A redelivered plan message for such a
            thread must not re-run the planner and resurrect a completed exploration — the query-row
            check can't catch the zero-query case, so analysis_started_at is the gate that does"
    (mt/with-temp [:model/User u {:email "plan-zero-query@example.com"}]
      (let [thread (temp-thread! (:id u))
            called (atom 0)]
        ;; the thread planned, produced no queries, and its analysis was already claimed/completed
        (t2/update! :model/ExplorationThread :id (:id thread)
                    {:started_at          (OffsetDateTime/now)
                     :analysis_started_at (OffsetDateTime/now)})
        (mt/with-dynamic-fn-redefs [metabase.explorations.query-plan/generate-query-plan!
                                    (fn [_] (swap! called inc) :ok)]
          (is (false? (runner/plan-thread! (:id thread)))))
        (is (zero? @called)
            "the planner must not re-run for a thread whose analysis already completed")))))

(deftest fail-plan-records-the-terminal-planning-failure-test
  (testing "when the queue gives up on planning, fail-plan! writes the same terminal state the
            planner's own failure path does — transcript + terminal stamp — so the client stops
            polling and the failure is diagnosable"
    (mt/with-temp [:model/User u {:email "fail-plan@example.com"}]
      (let [thread (temp-thread! (:id u))]
        (t2/update! :model/ExplorationThread :id (:id thread) {:started_at (OffsetDateTime/now)})
        (runner/fail-plan! (:id thread) "the queue gave up")
        (let [after (t2/select-one :model/ExplorationThread :id (:id thread))]
          (is (some? (:completed_at after))
              "the thread is terminally stamped, so the client stops polling")
          (is (some? (:analysis_started_at after))
              "and the AI-summary machinery can't claim a thread that never planned")
          (is (= :error (:outcome (:query_plan_transcript after)))
              "the transcript records the terminal outcome")
          (is (= "the queue gave up" (:error (:query_plan_transcript after)))
              "with the error that exhausted the retries"))))))

(deftest fail-plan-leaves-a-planned-thread-alone-test
  (testing "a thread that already has query rows was successfully planned — a failing *duplicate*
            plan delivery must not stamp 'planning failed' over work that is genuinely in flight"
    (mt/with-temp [:model/User u {:email "fail-plan-dup@example.com"}
                   :model/Card card {:type :metric
                                     :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))]
        (t2/update! :model/ExplorationThread :id (:id thread) {:started_at (OffsetDateTime/now)})
        (pending-query! (:id thread) (:id card)
                        (venues-count-query))
        (runner/fail-plan! (:id thread) "a duplicate delivery ran out of retries")
        (let [after (t2/select-one :model/ExplorationThread :id (:id thread))]
          (is (nil? (:completed_at after))
              "the thread is not completed out from under its pending queries")
          (is (nil? (:analysis_started_at after)))
          (is (nil? (:query_plan_transcript after))
              "and no failure transcript is written — planning did not fail"))))))

;; ---------------------------- Queue metrics (fix #4) ----------------------------

(def ^:private pending-query-depth #'runner/pending-query-depth)
(def ^:private oldest-pending-age-seconds #'runner/oldest-pending-age-seconds)

(deftest pending-query-depth-counts-pending-rows-test
  (testing "Fix #4: pending-query-depth counts rows in 'pending' status (and a done row is excluded)."
    (mt/with-temp [:model/User u {:email "depth-metric@example.com"}
                   :model/Card card {:type :metric :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            before (pending-query-depth)
            _p1    (pending-query! (:id thread) (:id card)
                                   (venues-count-query))
            after  (pending-query-depth)]
        (is (= (inc before) after) "a new pending row increments the depth by exactly one")
        (done-query-with-fake-result! (:id thread) (:id card))
        (is (= after (pending-query-depth)) "a done row does not count toward pending depth")))))

(deftest oldest-pending-age-seconds-reflects-head-of-line-test
  (testing "Fix #4: oldest-pending-age-seconds is at least the age of the oldest pending row."
    (mt/with-temp [:model/User u {:email "age-metric@example.com"}
                   :model/Card card {:type :metric :creator_id (:id u)
                                     :dataset_query (venues-count-query)}]
      (let [thread (temp-thread! (:id u))
            row    (pending-query! (:id thread) (:id card)
                                   (venues-count-query))]
        ;; Backdate our pending row 100s; the global oldest-age must be at least that (MIN(created_at)
        ;; is no later than our row), regardless of other tests' pending rows.
        (t2/update! :model/ExplorationQuery :id (:id row)
                    {:created_at (.minusSeconds (OffsetDateTime/now) 100)})
        (is (>= (oldest-pending-age-seconds) 100)
            "oldest-pending-age is at least the age of our backdated pending row")))))

(defn- top-products!
  "Run a new `top-n-other` row that breaks the metric `card-id` on orders out by Product ID, as an exploration of
  `user-id`. Returns the rows of its chart."
  [user-id card-id k]
  (let [thread-id (:id (temp-thread! user-id))
        block-id  (t2/insert-returning-pk! :model/ExplorationBlock
                                           {:exploration_thread_id thread-id
                                            :metrics    [{:card_id card-id
                                                          :dimension_mappings
                                                          [{:dimension-id "d1"
                                                            :table-id     (mt/id :orders)
                                                            :target       ["field" {} (mt/id :orders :product_id)]}]}]
                                            :dimensions [{:dimension-id   "d1"
                                                          :display-name   "Product ID"
                                                          :effective-type "type/Integer"
                                                          :semantic-type  "type/FK"}]})
        page-id   (t2/insert-returning-pk! :model/ExplorationPage
                                           {:exploration_block_id block-id
                                            :card_id              card-id
                                            :dimension_id         "d1"
                                            :query_type           "top-n-other"})
        row       (drain-until-terminal!
                   (t2/insert-returning-pk! :model/ExplorationQuery
                                            {:exploration_thread_id thread-id
                                             :card_id               card-id
                                             :database_id           (mt/id)
                                             :page_id               page-id
                                             :dimension_id          "d1"
                                             :query_type            "top-n-other"
                                             :params                {:k k}
                                             :dataset_query         nil
                                             :status                "pending"
                                             :position              0}))]
    (is (=? {:status "done", :error_message nil} row))
    (-> (#'eqr/deserialize-stored-result (:result_data (stored-result-for (:id row)))) :data :rows)))

(deftest exploration-top-values-follow-the-required-filter-test
  (testing "a required filter set after a metric was explored also applies to the top values of its next exploration"
    (mt/with-temp [:model/User {user-id :id} {:is_superuser true}
                   :model/Card {explored-id :id} {:type :metric, :dataset_query (orders-count-query)}
                   :model/Card {new-id :id}      {:type :metric, :dataset_query (orders-count-query)}]
      ;; Over all years, product 165 has the most orders.
      (is (=? [["165" 120] ["(Other)" int?]]
              (top-products! user-id explored-id 1)))
      ;; The default covers 2020 to last year. The orders end in 2020, when product 59 has the most.
      (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                               {:required_filter_field_id (mt/id :orders :created_at)
                                :required_filter_default  {:type     "filter"
                                                           :operator "time-interval"
                                                           :args     [(- 2020 (t/as (t/local-date) :year)) "year"]}
                                :required_filter_set_at   (t/offset-date-time)}
        (testing "a metric that was not explored before the rule"
          (is (=? [["59" 20] ["(Other)" int?]]
                  (top-products! user-id new-id 1))))
        (testing "a metric that was explored before the rule"
          (is (=? [["59" 20] ["(Other)" int?]]
                  (top-products! user-id explored-id 1))))))))
