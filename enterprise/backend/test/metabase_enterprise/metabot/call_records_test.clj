(ns metabase-enterprise.metabot.call-records-test
  "The LLM call and tool call records of a turn: one test per way a call ends."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.metabot.call-records]
   [metabase.metabot.call-records :as call-records]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.persistence :as metabot.persistence]
   [metabase.metabot.self :as self]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.test-util :as test-util]
   [metabase.premium-features.defenterprise :as defenterprise]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.tracing.test-util :as tracing.tu]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(set! *warn-on-reflection* true)

(def ^:private model "openrouter/test-model")

(def ^:private usage-part
  {:type              :usage
   :usage             {:promptTokens 10 :completionTokens 5 :cacheCreationTokens 2 :cacheReadTokens 3}
   :finish-reason     "stop"
   :raw-finish-reason "end_turn"})

(def ^:private get-time-call
  {:type :tool-input :id "call-1" :function "get-time" :arguments {:tz "UTC"}})

(defn- do-with-turn!
  "Call `f` with the tracking opts of a turn of a new conversation: its assistant message, its conversation and a new
  request id. Deletes the conversation after, and with it the turn's records."
  [f]
  (let [conversation-id (str (random-uuid))
        request-id      (str (random-uuid))]
    (mt/with-temporary-setting-values [llm-openrouter-api-key "sk-or-v1-test-key"]
      (mt/with-test-user :rasta
        (try
          (let [{:keys [assistant-msg-id]} (metabot.persistence/start-turn!
                                            conversation-id "internal" {:role "user" :content "hi"})]
            (f {:tag        "agent"
                :source     "metabot_agent"
                :profile-id :internal
                :iteration  1
                :session-id conversation-id
                :message-id assistant-msg-id
                :request-id request-id}))
          (finally
            ;; the calls also log their usage, which the usage limit tests count
            (t2/delete! :model/AiUsageLog :request_id request-id)
            (t2/delete! :model/MetabotConversation :id conversation-id)))))))

(defn- llm-calls [{:keys [request-id]}]
  (t2/select :model/MetabotLlmCall :request_id request-id {:order-by [[:id :asc]]}))

(defn- tool-calls [{:keys [message-id]}]
  (t2/select :model/MetabotToolCall :message_id message-id {:order-by [[:id :asc]]}))

(defn- usage-log
  "The AiUsageLog that the MetabotLlmCall `llm-call` names."
  [llm-call]
  (t2/select-one :model/AiUsageLog :id (:usage_log_id llm-call)))

(defn- call-llm!
  "Run one streaming LLM call whose provider answers with `response`, a function of no arguments that returns the
  reducible of an attempt. Returns the call's parts."
  [response tools tracking-opts]
  (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (response))]
    (into [] (self/call-llm model nil [{:role :user :content "hi"}] tools tracking-opts))))

(deftest successful-turn-test
  (do-with-turn!
   (fn [{:keys [message-id session-id request-id] :as tracking-opts}]
     (call-llm! #(test-util/mock-llm-response [{:type :start :id "m1"}
                                               {:type :text :id "t1" :text "The time:"}
                                               get-time-call
                                               usage-part])
                (select-keys test-util/TOOLS ["get-time"])
                tracking-opts)
     (let [[llm-call :as all-llm-calls]   (llm-calls tracking-opts)
           [tool-call :as all-tool-calls] (tool-calls tracking-opts)]
       (testing "the attempt has one row, with its end and the provider's finish reason"
         (is (= 1 (count all-llm-calls)))
         (is (=? {:message_id      message-id
                  :conversation_id session-id
                  :user_id         (mt/user->id :rasta)
                  :request_id      request-id
                  :source          "metabot_agent"
                  :profile_id      "internal"
                  :provider        "openrouter"
                  :model           model
                  :iteration       1
                  :attempt         1
                  :started_at      some?
                  :finished_at     some?
                  :status          "ok"
                  :error_class     nil
                  :retry_delay_ms  nil
                  :finish_reason   "end_turn"
                  :usage_log_id    pos-int?}
                 llm-call)))
       (testing "the attempt names the usage row that holds its tokens"
         (is (= [(:usage_log_id llm-call)]
                (t2/select-pks-vec :model/AiUsageLog :request_id request-id)))
         (is (=? {:request_id            request-id
                  :prompt_tokens         10
                  :completion_tokens     5
                  :cache_creation_tokens 2
                  :cache_read_tokens     3}
                 (usage-log llm-call))))
       (testing "the tool call has one row, tied to the attempt, with its input and its output"
         (is (= 1 (count all-tool-calls)))
         (is (=? {:llm_call_id  (:id llm-call)
                  :message_id   message-id
                  :tool_call_id "call-1"
                  :tool_name    "get-time"
                  :created_at   some?
                  :started_at   some?
                  :finished_at  some?
                  :status       "ok"
                  :error_class  nil
                  :input        {:tz "UTC"}
                  :output       string?}
                 tool-call)))
       (testing "the end of the turn stamps the message and leaves the closed rows alone"
         (metabot.persistence/finalize-assistant-turn! message-id [])
         (is (some? (t2/select-one-fn :finished_at :model/MetabotMessage :id message-id)))
         (is (= ["ok"] (map :status (llm-calls tracking-opts))))
         (is (= ["ok"] (map :status (tool-calls tracking-opts)))))
       (testing "the delete of the usage row leaves the attempt, with no usage row to name"
         (t2/delete! :model/AiUsageLog :id (:usage_log_id llm-call))
         (is (=? [{:status "ok" :usage_log_id nil}] (llm-calls tracking-opts))))))))

(deftest trace-id-test
  (testing "with tracing on, the attempt and the tool call keep the id of the trace they ran in"
    (tracing.tu/with-span-exporter [_exporter]
      (do-with-turn!
       (fn [tracking-opts]
         (call-llm! #(test-util/mock-llm-response [{:type :start :id "m1"} get-time-call usage-part])
                    (select-keys test-util/TOOLS ["get-time"])
                    tracking-opts)
         (let [[llm-call]  (llm-calls tracking-opts)
               [tool-call] (tool-calls tracking-opts)
               trace-id?   (fn [s] (boolean (and (string? s) (re-matches (re-pattern "[0-9a-f]{32}") s))))]
           (is (trace-id? (:trace_id llm-call)))
           (is (trace-id? (:trace_id tool-call)))
           (testing "the tool call runs in the trace of the attempt that made it"
             (is (= (:trace_id llm-call) (:trace_id tool-call)))))))))
  (testing "with tracing off, neither has a trace id"
    (do-with-turn!
     (fn [tracking-opts]
       (call-llm! #(test-util/mock-llm-response [{:type :start :id "m1"} get-time-call usage-part])
                  (select-keys test-util/TOOLS ["get-time"])
                  tracking-opts)
       (is (=? [{:status "ok" :trace_id nil}] (llm-calls tracking-opts)))
       (is (=? [{:status "ok" :trace_id nil}] (tool-calls tracking-opts)))))))

(deftest retried-attempt-test
  (do-with-turn!
   (fn [tracking-opts]
     (let [attempts (atom 0)]
       (mt/with-dynamic-fn-redefs [self/retry-delay-ms (constantly 7)]
         (mt/with-log-level [metabase.metabot.self :fatal]
           (call-llm! #(if (= 1 (swap! attempts inc))
                         (throw (ex-info "rate limited" {:status 429}))
                         (test-util/mock-llm-response [{:type :text :id "t1" :text "Hello"} usage-part]))
                      {}
                      tracking-opts)))
       (let [[failed succeeded :as all-llm-calls] (llm-calls tracking-opts)]
         (is (=? [{:attempt 1 :status "error" :error_class "ExceptionInfo" :error_status 429 :retry_delay_ms 7
                   :finished_at some? :usage_log_id nil}
                  {:attempt 2 :status "ok" :error_class nil :error_status nil :retry_delay_ms nil
                   :finished_at some? :usage_log_id pos-int?}]
                 all-llm-calls))
         (testing "the attempt that reported no tokens has no usage row, and the one that did names its own"
           (is (nil? (:usage_log_id failed)))
           (is (=? {:prompt_tokens 10 :completion_tokens 5} (usage-log succeeded)))
           (is (= 1 (t2/count :model/AiUsageLog :request_id (:request-id tracking-opts))))))))))

(deftest failed-attempt-test
  (do-with-turn!
   (fn [tracking-opts]
     (testing "an attempt that throws"
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"bad request"
                             (call-llm! #(throw (ex-info "bad request" {:status 400})) {} tracking-opts)))
       (is (=? [{:attempt 1 :status "error" :error_class "ExceptionInfo" :error_status 400 :retry_delay_ms nil
                 :finished_at some?}]
               (llm-calls tracking-opts))))))
  (do-with-turn!
   (fn [tracking-opts]
     (testing "an attempt whose stream holds an error"
       (mt/with-log-level [metabase.metabot.self :fatal]
         (call-llm! #(test-util/mock-llm-response [{:type :error :error {:message "overloaded" :code 529}}])
                    {}
                    tracking-opts))
       (is (=? [{:attempt 1 :status "error" :error_class "llm-sse-error" :error_status 529 :finished_at some?}]
               (llm-calls tracking-opts)))))))

(deftest tool-error-test
  (do-with-turn!
   (fn [tracking-opts]
     (let [failing (assoc (get test-util/TOOLS "get-time")
                          :fn (fn [_] {:output "No such timezone." :error {:class :recoverable :code :no-timezone}}))]
       (call-llm! #(test-util/mock-llm-response [get-time-call usage-part]) {"get-time" failing} tracking-opts)
       (is (=? [{:status "ok"}] (llm-calls tracking-opts)))
       (testing "the row keeps the error text that the tool part of the message stores"
         (is (=? [{:status      "error"
                   :error_class "recoverable"
                   :output      {:output "No such timezone."}
                   :started_at  some?
                   :finished_at some?}]
                 (tool-calls tracking-opts))))))))

(deftest llm-call-end-excludes-tool-time-test
  (testing "an LLM call ends when the provider's stream ends, before the tools it called end"
    (do-with-turn!
     (fn [tracking-opts]
       (let [slow (assoc (get test-util/TOOLS "get-time")
                         :fn (fn [_] (Thread/sleep 300) {:output "12:00"}))]
         (call-llm! #(test-util/mock-llm-response [get-time-call usage-part]) {"get-time" slow} tracking-opts)
         (let [[llm-call]  (llm-calls tracking-opts)
               [tool-call] (tool-calls tracking-opts)]
           (is (= "ok" (:status llm-call) (:status tool-call)))
           (is (t/before? (:finished_at llm-call) (:finished_at tool-call)))))))))

(deftest skipped-tool-test
  (testing "a call that waits for the call before it when the stream errors does not run, and is recorded as skipped"
    (do-with-turn!
     (fn [tracking-opts]
       (let [release (promise)
             started (promise)
             ran     (atom [])
             tool    (fn [tool-name]
                       (assoc (get test-util/TOOLS "get-time")
                              :tool-name   tool-name
                              :runs-alone? true
                              :fn          (fn [_]
                                             (deliver started true)
                                             (deref release 5000 nil)
                                             (swap! ran conj tool-name)
                                             "12:00")))
             chunks  (test-util/parts->aisdk-chunks
                      [(assoc get-time-call :id "call-1" :function "first")
                       (assoc get-time-call :id "call-2" :function "second")
                       {:type :error :error {:message "stream broke"}}])]
         (mt/with-log-level [metabase.metabot.self :fatal]
           (call-llm! #(reify clojure.lang.IReduceInit
                         (reduce [_ rf init]
                           ;; The first call starts before the error and runs until the error is through, so the
                           ;; second starts after it.
                           (let [result (reduce (fn [acc chunk]
                                                  (when (= :error (:type chunk))
                                                    (deref started 5000 nil))
                                                  (rf acc chunk))
                                                init
                                                chunks)]
                             (deliver release true)
                             result)))
                      {"first" (tool "first") "second" (tool "second")}
                      tracking-opts))
         (is (= ["first"] @ran))
         (is (=? [{:tool_name "first" :status "ok" :started_at some? :finished_at some?}
                  {:tool_name "second" :status "skipped" :started_at nil :finished_at some? :output nil}]
                 (tool-calls tracking-opts))))))))

(deftest client-abort-test
  (testing "a consumer that stops reading ends the attempt as aborted"
    (do-with-turn!
     (fn [tracking-opts]
       (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                           (test-util/mock-llm-response
                                                            [{:type :text :id "t1" :text "Hello, world"}
                                                             {:type :text :id "t2" :text "More"}]))]
         (into [] (take 1) (self/call-llm model nil [{:role :user :content "hi"}] {} tracking-opts)))
       (is (=? [{:status "aborted" :finished_at some?}] (llm-calls tracking-opts))))))
  (testing "the end of the turn sets the rows that are still open to aborted"
    (do-with-turn!
     (fn [{:keys [message-id] :as tracking-opts}]
       (let [llm-call-id  (call-records/record-llm-call-start! (assoc tracking-opts :model model) 1)
             tool-call-id (call-records/record-tool-call-submit! {:llm-call-id  llm-call-id
                                                                  :message-id   message-id
                                                                  :tool-call-id "call-1"
                                                                  :tool-name    "get-time"
                                                                  :input        (delay {:tz "UTC"})})]
         (is (=? [{:status "running" :finished_at nil}] (llm-calls tracking-opts)))
         (is (=? [{:status "running" :finished_at nil}] (tool-calls tracking-opts)))
         (metabot.persistence/finalize-assistant-turn! message-id [] :finished? false)
         (let [finished-at (t2/select-one-fn :finished_at :model/MetabotMessage :id message-id)]
           (is (some? finished-at))
           (is (=? [{:status "aborted" :finished_at finished-at}] (llm-calls tracking-opts)))
           (is (=? [{:status "aborted" :finished_at finished-at}] (tool-calls tracking-opts))))
         (testing "a tool that ends after the turn writes its own end over aborted"
           (call-records/record-tool-call-end! tool-call-id {:result "12:00"})
           (is (=? [{:status "ok" :output "12:00"}] (tool-calls tracking-opts)))))))))

(defn- run-turn-with-every-record!
  "Run the turn of `tracking-opts` to its end, so that it has a record of every kind: an attempt that ended and the tool
  call it made, an attempt that failed with no time from the provider's stream, and an attempt and a tool call that
  the end of the turn aborted."
  [{:keys [message-id] :as tracking-opts}]
  (call-llm! #(test-util/mock-llm-response [get-time-call usage-part])
             (select-keys test-util/TOOLS ["get-time"])
             tracking-opts)
  ;; an attempt that ends with no time from the provider's stream
  (call-records/record-llm-call-end!
   (call-records/record-llm-call-start! (assoc tracking-opts :model model) 2) {:status "error"})
  ;; an attempt and a tool call that the end of the turn closes
  (let [open-llm-call-id (call-records/record-llm-call-start! (assoc tracking-opts :model model) 3)]
    (call-records/record-tool-call-submit! {:llm-call-id  open-llm-call-id
                                            :message-id   message-id
                                            :tool-call-id "call-2"
                                            :tool-name    "get-time"
                                            :input        (delay {:tz "UTC"})}))
  (metabot.persistence/finalize-assistant-turn! message-id [] :finished? false))

(defn- record-times
  "The times of each LLM call and tool call record of a turn: one sequence per record, in the order of the record's
  events, with no entry for a time that the record does not have."
  [tracking-opts]
  (concat (map #(remove nil? ((juxt :started_at :finished_at) %)) (llm-calls tracking-opts))
          (map #(remove nil? ((juxt :created_at :started_at :finished_at) %)) (tool-calls tracking-opts))))

(deftest times-of-the-app-database-clock-test
  (testing "every time of a turn's rows is the app database's time, so the rows are in order when the clock of this
            server differs from it"
    (do-with-turn!
     (fn [{:keys [message-id] :as tracking-opts}]
       ;; an app database whose clock is two days behind this server's: more than the difference between any two
       ;; zones, so no zone setting can hide it
       (let [app-db-now (mt/original-fn #'metabot.db/app-db-now)
             created-at (t/minus (t2/select-one-fn :created_at :model/MetabotMessage :id message-id) (t/days 2))]
         (t2/update! :model/MetabotMessage :id message-id {:created_at created-at})
         (mt/with-dynamic-fn-redefs [metabot.db/app-db-now #(t/minus (app-db-now) (t/days 2))]
           (run-turn-with-every-record! tracking-opts))
         (let [{:keys [created_at finished_at]} (t2/select-one :model/MetabotMessage :id message-id)
               times (apply concat (record-times tracking-opts))]
           (is (= [["ok" "error" "aborted"] ["ok" "aborted"]]
                  [(map :status (llm-calls tracking-opts)) (map :status (tool-calls tracking-opts))]))
           ;; the tool call that never ran has no start
           (is (= 11 (count times)))
           (is (some? finished_at))
           (doseq [time times]
             (is (not (t/before? time created_at))
                 "no time of a record is before the start of the turn")
             (is (not (t/after? time finished_at))
                 "no time of a record is after the end of the turn"))))))))

(deftest times-in-one-millisecond-keep-their-order-test
  (testing "times that the app database gave within one millisecond are stored in the order of their reads"
    (do-with-turn!
     (fn [{:keys [message-id] :as tracking-opts}]
       ;; an app database that gives each read a time 1 microsecond after the last one, from the start of the turn
       (let [start (t/truncate-to (metabot.db/app-db-now) :millis)
             reads (atom 0)]
         (t2/update! :model/MetabotMessage :id message-id {:created_at start})
         (mt/with-dynamic-fn-redefs [metabot.db/app-db-now #(t/plus start (t/micros (swap! reads inc)))]
           (run-turn-with-every-record! tracking-opts))
         (let [{:keys [created_at finished_at]} (t2/select-one :model/MetabotMessage :id message-id)
               records (record-times tracking-opts)]
           (is (= 11 (count (apply concat records))))
           (is (t/before? created_at finished_at (t/plus created_at (t/millis 1)))
               "premise: the turn ends in the millisecond it starts in")
           (doseq [times records]
             (is (= times (sort times))
                 "no record has a time before an earlier event of its own")
             (is (t/after? (first times) created_at)
                 "no time of a record is before the start of the turn")
             (is (not (t/after? (last times) finished_at))
                 "no time of a record is after the end of the turn"))))))))

(deftest source-with-no-message-test
  (testing "a structured call outside a conversation gets a row with no message and no conversation"
    (let [request-id (str (random-uuid))]
      (mt/with-temporary-setting-values [llm-openrouter-api-key "sk-or-v1-test-key"]
        (mt/with-test-user :rasta
          (try
            (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                                (test-util/mock-llm-response
                                                                 [{:type :tool-input :id "c1" :function "json"
                                                                   :arguments {:title "A title"}}
                                                                  usage-part]))]
              (is (= {:title "A title"}
                     (self/call-llm-structured model
                                               [{:role "user" :content "Name it"}]
                                               {:type "object" :properties {:title {:type "string"}}}
                                               0.3 100
                                               {:tag                 "conversation_title"
                                                :request-id          request-id
                                                :required-permission :permission/metabot}))))
            (is (=? [{:message_id      nil
                      :conversation_id nil
                      :source          "conversation_title"
                      :iteration       nil
                      :attempt         1
                      :status          "ok"
                      :finished_at     some?
                      :usage_log_id    pos-int?}]
                    (llm-calls {:request-id request-id})))
            (is (=? {:prompt_tokens 10 :completion_tokens 5}
                    (usage-log (first (llm-calls {:request-id request-id})))))
            (finally
              (t2/delete! :model/MetabotLlmCall :request_id request-id)
              (t2/delete! :model/AiUsageLog :request_id request-id)))))))
  (testing "a structured call that fails after its usage part keeps the usage row of each failed attempt"
    (let [request-id (str (random-uuid))]
      (mt/with-temporary-setting-values [llm-openrouter-api-key "sk-or-v1-test-key"]
        (mt/with-test-user :rasta
          (try
            (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (test-util/mock-llm-response [usage-part]))
                                        self/retry-delay-ms   (constantly 1)]
              (mt/with-log-level [metabase.metabot.self :fatal]
                (is (thrown? Exception
                             (self/call-llm-structured model
                                                       [{:role "user" :content "Name it"}]
                                                       {:type "object" :properties {:title {:type "string"}}}
                                                       0.3 100
                                                       {:tag                 "conversation_title"
                                                        :request-id          request-id
                                                        :required-permission :permission/metabot})))))
            (let [all-llm-calls (llm-calls {:request-id request-id})]
              (is (seq all-llm-calls))
              (is (every? #(= "error" (:status %)) all-llm-calls))
              (is (= (t2/select-pks-vec :model/AiUsageLog :request_id request-id {:order-by [[:id :asc]]})
                     (map :usage_log_id all-llm-calls))))
            (finally
              (t2/delete! :model/MetabotLlmCall :request_id request-id)
              (t2/delete! :model/AiUsageLog :request_id request-id))))))))

(def ^:private record-fns
  '[record-llm-call-start! record-llm-call-end! record-tool-call-submit! record-tool-call-end! abort-open-calls!])

(defn- do-with-oss-call-records
  "Call `f` with the OSS implementations of [[call-records]] in effect, as on an instance with no EE code."
  [f]
  (let [registry @#'defenterprise/registry
        ee-fns   (map #(symbol "metabase-enterprise.metabot.call-records" (name %)) record-fns)
        before   @registry]
    (try
      (swap! registry #(reduce (fn [m ee-fn] (update m ee-fn dissoc :ee)) % ee-fns))
      (f)
      (finally
        (reset! registry before)))))

(deftest oss-writes-no-rows-test
  (do-with-turn!
   (fn [{:keys [message-id] :as tracking-opts}]
     (do-with-oss-call-records
      (fn []
        (call-llm! #(test-util/mock-llm-response [get-time-call usage-part])
                   (select-keys test-util/TOOLS ["get-time"])
                   tracking-opts)
        (metabot.persistence/finalize-assistant-turn! message-id [])))
     (is (empty? (llm-calls tracking-opts)))
     (is (empty? (tool-calls tracking-opts)))
     (testing "the message still gets the time its turn ended"
       (is (some? (t2/select-one-fn :finished_at :model/MetabotMessage :id message-id)))))))
