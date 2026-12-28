(ns metabase.metabot.self.openai-compatible-test
  (:require
   [clj-http.client :as http]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.llm.settings :as llm.settings]
   [metabase.metabot.self.core :as self.core]
   [metabase.metabot.self.debug :as debug]
   [metabase.metabot.self.openai-compatible :as openai-compatible]
   [metabase.metabot.self.vllm :as vllm]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.test :as mt]
   [metabase.util.json :as json])
  (:import
   (java.net ConnectException)))

(set! *warn-on-reflection* true)

(def ^:private credentials
  {:base-url "https://inference.internal/v1" :api-key "sk-test" :model-id "gpt-oss-120b"})

(def ^:private tool-call
  {:message       {:content    ""
                   :tool_calls [{:id       "call-1"
                                 :type     "function"
                                 :function {:name "record_table_name" :arguments "{\"table_name\": \"orders\"}"}}]}
   :finish_reason "tool_calls"})

(defn- as-if-auto
  "Answers a request as a model does when nothing forces the tool call: only the prompt that asks for it gets one."
  [{[{:keys [content]}] :messages}]
  (if (re-find #"table name" content)
    tool-call
    {:message {:content "Hello!" :tool_calls []} :finish_reason "stop"}))

(defn- no-model-list []
  (throw (ex-info "clj-http: status 404" {:status 404 :body "Not Found"})))

(defn- connect!
  "Run the connect-time listing against a stubbed server, returning the listing and the models the checks named.

  The stub's `GET /models` answers `(models-response)`, and its chat completions answer `(choice request-body)`, with
  `fingerprint` as their `system_fingerprint`. A `choice` with a `:body` answers with that whole body instead."
  [models-response choice & {:keys [model fingerprint] :or {model "gpt-oss-120b"}}]
  (let [checked (atom [])]
    (mt/with-dynamic-fn-redefs [http/request (fn [{:keys [url body]}]
                                               (if (re-find #"/models$" (str url))
                                                 (models-response)
                                                 (let [request (json/decode+kw (str body))
                                                       reply   (choice request)]
                                                   (swap! checked conj (:model request))
                                                   {:status 200
                                                    :body   (or (:body reply)
                                                                {:choices            [reply]
                                                                 :system_fingerprint fingerprint})})))]
      {:listing (openai-compatible/list-models {:credentials (assoc credentials :model-id model)
                                                :model       model
                                                :probe?      true})
       :checked @checked})))

(deftest connect-checks-the-named-model-test
  (testing "the model the connection names is checked whether or not the server lists it"
    (doseq [[server-lists models-response] [["no models"         no-model-list]
                                            ["other models only" (constantly {:status 200 :body {:data [{:id "other"}]}})]]]
      (testing server-lists
        (is (= {:listing {:models          [{:id "gpt-oss-120b" :display_name "gpt-oss-120b"}]
                          :connection-info {vllm/reasoning-config-key "false"
                                            :forced-tool-calls        "true"}}
                :checked ["gpt-oss-120b" "gpt-oss-120b"]}
               (connect! models-response (constantly tool-call))))))))

(deftest connect-checks-a-listed-context-window-test
  (testing "a context window the server lists for the model is checked, under vLLM's name or OpenRouter's"
    (doseq [field [:max_model_len :context_length]]
      (testing field
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"gpt-oss-120b has a 4096 token context window, which is too small for Metabot"
             (connect! (constantly {:status 200 :body {:data [{:id "gpt-oss-120b" field 4096}]}})
                       (constantly tool-call))))))))

(deftest ^:parallel streams-reasoning-test
  (testing "a saved connection reports what its connect check saw"
    (is (true? (openai-compatible/streams-reasoning? {:credentials (assoc credentials :model-reasoning "true")})))
    (is (false? (openai-compatible/streams-reasoning? {:credentials (assoc credentials :model-reasoning "false")}))))
  (testing "one configured by environment variables never ran the check, so the chat shows any reasoning"
    (is (true? (openai-compatible/streams-reasoning? {:credentials credentials})))))

(deftest plain-listing-makes-no-request-test
  (mt/with-dynamic-fn-redefs [http/request (fn [_] (throw (ex-info "should never be called" {})))]
    (is (= {:models [{:id "gpt-oss-120b" :display_name "gpt-oss-120b"}]}
           (openai-compatible/list-models {:credentials credentials :model "gpt-oss-120b"})))))

(deftest connect-failures-say-what-to-check-test
  (testing "a model that answers with text instead of calling a tool"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"^gpt-oss-120b answered with text instead of calling a tool. Check that the server supports tool calling"
         (connect! no-model-list (constantly {:message {:content "Orders it is." :tool_calls []} :finish_reason "stop"})))))
  (testing "Ollama, which has a provider of its own"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"^This model runs on Ollama, which ignores a forced tool call\. Add an Ollama provider instead\.$"
         (connect! no-model-list as-if-auto :fingerprint "fp_ollama"))))
  (testing "a model ID the server doesn't serve keeps the server's own reason"
    (mt/with-dynamic-fn-redefs [http/request (fn [_]
                                               (throw (ex-info "clj-http: status 404"
                                                               {:status 404
                                                                :body   "{\"message\":\"The model `gpt-oss-12b` does not exist.\"}"})))]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"^The server has no Chat Completions endpoint at this base URL, or no model with this ID.*does not exist"
           (openai-compatible/list-models {:credentials credentials :model "gpt-oss-12b" :probe? true})))))
  (testing "a server that can't be reached is a client error naming the base URL"
    (mt/with-dynamic-fn-redefs [http/request (fn [_] (throw (ConnectException. "Connection refused")))]
      (let [e (try (openai-compatible/list-models {:credentials credentials :model "gpt-oss-120b" :probe? true})
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= "Could not reach the server at https://inference.internal/v1. Check that it is running and that the base URL is correct."
               (ex-message e)))
        (is (= 400 (:status-code (ex-data e))))))))

(defn- sent-chat-request
  "The HTTP request that `stream`, an adapter's stream fn, sends for a one-message chat turn on [[credentials]].
  `opts` are merged into the turn's options."
  [stream & {:as opts}]
  (let [captured (atom nil)]
    (mt/with-dynamic-fn-redefs [self.core/sse-reducible (fn [_] (reify clojure.lang.IReduceInit
                                                                  (reduce [_ _rf init] init)))
                                debug/capture-stream    (fn [r _] r)
                                http/request            (fn [req] (reset! captured req) {:body nil})]
      (into [] (stream (merge {:model       "gpt-oss-120b"
                               :input       [{:role :user, :content "hi"}]
                               :credentials credentials}
                              opts))))
    @captured))

(defn- sent-body
  "The decoded body of [[sent-chat-request]]."
  [stream & {:as opts}]
  (json/decode+kw (:body (sent-chat-request stream opts))))

(defn- connect-with-forced-call-rejected!
  "Connect `model` to a server that answers a forced tool call with the HTTP error `status`.
  Returns the `:connection-info`, and as `:sent` each `tool_choice` sent, or `:tool-result` for a tool result.
  `on-tool-result` answers a request that carries a tool result."
  [model status & {:keys [on-tool-result] :or {on-tool-result (constantly tool-call)}}]
  (let [sent              (atom #{})
        choice            (fn [{:keys [tool_choice messages]}]
                            (let [tool-result? (= "tool" (:role (last messages)))]
                              (swap! sent conj (if tool-result? :tool-result tool_choice))
                              (cond
                                (= "required" tool_choice) (throw (ex-info "rejected" {:status status, :body "refused"}))
                                tool-result?               (on-tool-result)
                                :else                      tool-call)))
        {:keys [listing]} (connect! no-model-list choice :model model)]
    {:connection-info (:connection-info listing)
     :sent            @sent}))

(deftest connect-to-a-model-that-rejects-forced-calls-test
  (let [unforced {vllm/reasoning-config-key "false", :forced-tool-calls "false"}]
    (testing "a Claude model known to reject forced calls is never sent one"
      (is (= {:connection-info unforced, :sent #{"auto" :tool-result}}
             (connect-with-forced-call-rejected! "anthropic/claude-opus-5-5" 400))))
    (testing "a model behind an alias connects once the server refuses the forced call, and the connection records it"
      (doseq [status [400 404 422]]
        (testing status
          (is (= {:connection-info unforced, :sent #{"auto" "required" :tool-result}}
                 (connect-with-forced-call-rejected! "prod-smart" status)))))))
  (testing "a model that also needs its reasoning back after a tool call, as DeepSeek's does, is refused"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"reasoning_content must be passed back"
         (connect-with-forced-call-rejected!
          "deepseek-v4-pro" 400
          :on-tool-result #(throw (ex-info "rejected" {:status 400, :body "reasoning_content must be passed back"}))))))
  (testing "a server error fails the connection"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"HTTP 500"
         (connect-with-forced-call-rejected! "prod-smart" 500)))))

(deftest connect-through-a-gateway-that-replaces-forced-calls-test
  (testing "a gateway that turns `required` into `auto`, as LiteLLM's drop_params does, connects without forced calls"
    (is (= {vllm/reasoning-config-key "false", :forced-tool-calls "false"}
           (get-in (connect! no-model-list as-if-auto :model "prod-smart") [:listing :connection-info]))))
  (testing "its model still has to accept a tool result"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"reasoning_content must be passed back"
         (connect! no-model-list
                   (fn [{:keys [messages] :as request}]
                     (if (= "tool" (:role (last messages)))
                       (throw (ex-info "rejected" {:status 400, :body "reasoning_content must be passed back"}))
                       (as-if-auto request))))))))

(defn- connect-with-reply!
  "Connect an alias to a gateway that turns `required` into `auto`, but answers the `on` request with `reply`.
  `on` is `:forced` or `:tool-result`. Returns the `:connection-info`."
  [on reply]
  (-> (connect! no-model-list
                (fn [{:keys [messages tool_choice] :as request}]
                  (if (case on
                        :forced      (= "required" tool_choice)
                        :tool-result (= "tool" (:role (last messages))))
                    reply
                    (as-if-auto request)))
                :model "prod-smart")
      :listing
      :connection-info))

(deftest connect-fails-on-an-error-inside-a-200-reply-test
  (testing "an error in a 200 reply is a failure, not a sign that the model rejects forced calls"
    (doseq [reply [{:body {:error {:message "Upstream is overloaded"}}}
                   {:body {:error {:message "Upstream is overloaded" :code 503}}}
                   {:body {:error "Upstream is overloaded"}}
                   {:error {:message "Upstream is overloaded" :code 502} :finish_reason "error"}]
            on    [:forced :tool-result]]
      (testing [on reply]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #" — Upstream is overloaded$"
                              (connect-with-reply! on reply))))))
  (testing "so is a reply that only says it stopped with an error"
    (doseq [on [:forced :tool-result]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #" — finish_reason: error$"
                            (connect-with-reply! on {:message {:content ""} :finish_reason "error"})))))
  (testing "one whose code says the forced call was refused counts as a refusal"
    (doseq [code [400 "400"]]
      (is (= "false" (:forced-tool-calls
                      (connect-with-reply! :forced {:body {:error {:message "tool_choice: not supported" :code code}}})))))))

(deftest connect-fails-on-an-empty-reply-test
  (testing "a forced call that gets no text and no tool call shows nothing about forced calls"
    (doseq [reply [{:body {:choices []}}
                   {:message {:content ""} :finish_reason "stop"}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^prod-smart gave an empty reply"
                            (connect-with-reply! :forced reply)))))
  (testing "a tool result has to get a message back"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^prod-smart can't continue a chat after a tool call"
                          (connect-with-reply! :tool-result {:body {:choices []}})))))

(deftest connect-accepts-any-message-after-a-tool-result-test
  (testing "the model went on after the tool result, even if it called another tool, ran out of tokens or had nothing to add"
    (doseq [reply [tool-call
                   {:message {:content nil :reasoning "Let me"} :finish_reason "length"}
                   ;; Claude can end its turn with nothing to add
                   {:message {:content ""} :finish_reason "stop"}]]
      (is (= "false" (:forced-tool-calls (connect-with-reply! :tool-result reply)))))))

(deftest connect-explains-a-refused-tool-result-test
  (testing "a refused tool result names the problem, then gives the server's reason"
    (doseq [status [400 404 422]]
      (testing status
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"^deepseek-v4-pro can't continue a chat after a tool call\..*reasoning_content must be passed back"
             (connect-with-forced-call-rejected!
              "deepseek-v4-pro" 400
              :on-tool-result #(throw (ex-info "rejected" {:status status
                                                           :body   "reasoning_content must be passed back"}))))))))
  (testing "a refusal with no body still names the problem"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"^deepseek-v4-pro can't continue a chat after a tool call"
         (connect-with-forced-call-rejected!
          "deepseek-v4-pro" 400
          :on-tool-result #(throw (ex-info "rejected" {:status 400, :body nil}))))))
  (testing "a rate limit keeps its own message"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"HTTP 429"
         (connect-with-forced-call-rejected!
          "deepseek-v4-pro" 400
          :on-tool-result #(throw (ex-info "rejected" {:status 429, :body "slow down"})))))))

(defn- sent-tool-choice [model & {:as opts}]
  (:tool_choice (sent-body openai-compatible/openai-compatible (assoc opts :model model))))

(def ^:private answer-schema
  {:type "object", :properties {:title {:type "string"}}})

(deftest forced-calls-by-model-id-test
  (testing "structured output forces the tool call, except on the Claude models that reject one"
    (doseq [[model tool-choice] {"claude-opus-5-5"                          "auto"
                                 "anthropic/claude-opus-5-5"                "auto"
                                 "Anthropic/Claude-Sonnet-5.5"              "auto"
                                 "openrouter/anthropic/claude-opus-5.6"     "auto"
                                 "bedrock/global.anthropic.claude-opus-5-5" "auto"
                                 "vertex_ai/claude-sonnet-5-5@20261005"     "auto"
                                 "claude-gateway/anthropic/claude-opus-5-5" "auto"
                                 "my-claude-gateway/claude-opus-5-5"        "auto"
                                 "databricks-claude-opus-5-5"               "auto"
                                 "anthropic/claude-opus-5"                  "required"
                                 "anthropic/claude-opus-5-20260801"         "required"
                                 "anthropic/claude-haiku-5-5"               "required"
                                 ;; another model, distilled from Claude
                                 "org/Qwen3-14B-Claude-Opus-5.5-Distill"    "required"
                                 "gpt-oss-120b"                             "required"}]
      (testing model
        (is (= tool-choice (sent-tool-choice model :schema answer-schema)))))))

(deftest forced-calls-by-connection-test
  (testing "structured output follows what the connection's check recorded about forced calls"
    (doseq [[recorded tool-choice] {"false" "auto"
                                    false   "auto"
                                    "true"  "required"
                                    true    "required"}]
      (testing recorded
        (is (= tool-choice
               (sent-tool-choice "prod-smart"
                                 :schema      answer-schema
                                 :credentials (assoc credentials :forced-tool-calls recorded))))))))

(deftest unforced-chat-turn-test
  (testing "on a model that rejects forced calls, a chat turn that requires a tool asks with auto, and `none` stays"
    (let [tools [(metabot.tu/get-time-tool)]]
      (is (= "auto" (sent-tool-choice "claude-opus-5-5" :tools tools :tool_choice "required")))
      (is (= "none" (sent-tool-choice "claude-opus-5-5" :tools tools :tool_choice "none")))
      (testing "and so does one on a connection that recorded it"
        (is (= "auto" (sent-tool-choice "prod-smart"
                                        :tools       tools
                                        :tool_choice "required"
                                        :credentials (assoc credentials :forced-tool-calls "false"))))))))

(deftest unforced-call-keeps-token-floor-test
  (testing "the model thinks before it calls the tool, so a small cap is raised as it is for a forced call"
    (doseq [opts [{:schema answer-schema}
                  {:tools [(metabot.tu/get-time-tool)], :tool_choice "required"}]]
      (is (= 2048
             (:max_tokens (sent-body openai-compatible/openai-compatible
                                     (assoc opts :model "claude-opus-5-5" :max-tokens 512))))))))

(deftest chat-token-cap-test
  (testing "a chat turn on a Claude model sends the cap that Anthropic's API requires, and others send none"
    (doseq [[model cap] {"claude-opus-5-5"                                   32000
                         "@anthropic-prod/claude-opus-4-1"                   32000
                         "bedrock/us.anthropic.claude-haiku-4-5-20251001-v1" 32000
                         "anthropic/claude-3-5-sonnet-20241022"              nil
                         "claude-sonnet-3.5"                                 nil
                         "claude-gateway-1/gpt-oss-120b"                     nil
                         "org/Qwen3-14B-Claude-Opus-5.5-Distill"             nil
                         "gpt-oss-120b"                                      nil}]
      (testing model
        (is (= cap (:max_tokens (sent-body openai-compatible/openai-compatible :model model)))))))
  (testing "a caller's own cap is kept"
    (is (= 4096 (:max_tokens (sent-body openai-compatible/openai-compatible :model "claude-opus-5-5" :max-tokens 4096))))))

(defn- long-chat-body
  "The body sent for a chat turn on `model` whose prompt is about `tokens` tokens long, at 4 characters each."
  [model tokens & {:as opts}]
  (sent-body openai-compatible/openai-compatible
             (assoc opts
                    :model model
                    :input [{:role :user, :content (str/join (repeat (* 4 tokens) "a"))}])))

(deftest long-chat-token-cap-test
  (testing "the default cap is left out when it does not fit the model's context window with the prompt"
    (doseq [[model tokens cap] [["anthropic/claude-haiku-4.5"                        150000 32000]
                                ["anthropic/claude-haiku-4.5"                        175000 nil]
                                ["bedrock/us.anthropic.claude-haiku-4-5-20251001-v1" 175000 nil]
                                ;; not in our list of models, so it counts as having the smallest window
                                ["anthropic/claude-opus-4.1"                         175000 nil]
                                ["anthropic/claude-opus-5"                           175000 32000]
                                ["anthropic/claude-sonnet-5.5"                       175000 32000]]]
      (testing [model tokens]
        (is (= cap (:max_tokens (long-chat-body model tokens)))))))
  (testing "tools count towards the prompt"
    (is (= 32000 (:max_tokens (long-chat-body "claude-haiku-4-5" 167950))))
    (is (nil? (:max_tokens (long-chat-body "claude-haiku-4-5" 167950 :tools [(metabot.tu/get-time-tool)])))))
  (testing "a caller's own cap is sent however long the prompt is"
    (is (= 4096 (:max_tokens (long-chat-body "claude-haiku-4-5" 199000 :max-tokens 4096))))))

(defn- caps-until-answered!
  "The `max_tokens` of each request that a chat turn on a Claude model sends to a server that refuses a request with
  the HTTP status and body that `(refusal cap)` returns, and answers when it returns nil. The last item is `:answered`,
  or the message of the error the turn fails with."
  [refusal & {:as opts}]
  (let [caps (atom [])]
    (mt/with-dynamic-fn-redefs [self.core/sse-reducible (fn [_] (reify clojure.lang.IReduceInit
                                                                  (reduce [_ _rf init] init)))
                                debug/capture-stream    (fn [r _] r)
                                http/request            (fn [{:keys [body]}]
                                                          (when body
                                                            (let [cap (:max_tokens (json/decode+kw body))]
                                                              (swap! caps conj cap)
                                                              (when-let [refused (refusal cap)]
                                                                (throw (ex-info "refused" refused)))))
                                                          {:body nil})]
      (let [outcome (try
                      (run! identity (openai-compatible/openai-compatible
                                      (merge {:model       "anthropic/claude-opus-5"
                                              :input       [{:role :user, :content "hi"}]
                                              :credentials credentials}
                                             opts)))
                      :answered
                      (catch clojure.lang.ExceptionInfo e
                        (ex-message e)))]
        (conj @caps outcome)))))

(deftest refused-default-cap-test
  (let [over-8192 (fn [status]
                    #(when (and % (> % 8192)) {:status status :body "max_tokens is too large"}))]
    (testing "a request refused with the default cap goes out once more without it"
      (doseq [status [400 422]]
        (is (= [32000 nil :answered] (caps-until-answered! (over-8192 status))))))
    (testing "but not after a failure that the cap can't cause"
      (is (=? [32000 #".*HTTP 503.*"] (caps-until-answered! (over-8192 503)))))
    (testing "nor when the caller chose the cap"
      (is (=? [9000 #".*max_tokens is too large"] (caps-until-answered! (over-8192 400) :max-tokens 9000)))))
  (testing "a rate limit on the second request is reported as one, so that the usual retry handles it"
    (is (=? [32000 nil #".*HTTP 429.*"]
            (caps-until-answered! #(if %
                                     {:status 400 :body "max_tokens is too large"}
                                     {:status 429 :body "slow down"})))))
  (testing "the first reason is kept when the server refuses both"
    (is (=? [32000 nil #".*prompt is too long"]
            (caps-until-answered! #(if %
                                     {:status 400 :body "prompt is too long"}
                                     {:status 400 :body "max_tokens: Field required"}))))))

(deftest chat-request-test
  (testing "a chat turn goes to the connection's server, with its key and vLLM's timeout"
    (let [request (sent-chat-request openai-compatible/openai-compatible)]
      (is (=? {:url            "https://inference.internal/v1/chat/completions"
               :headers        {"Authorization" "Bearer sk-test"}
               :socket-timeout (llm.settings/llm-vllm-request-timeout-ms)}
              request))
      (is (=? {:model "gpt-oss-120b"}
              (json/decode+kw (:body request)))))))

(deftest requests-carry-no-temperature-test
  (testing "a chat turn sends no temperature, where vLLM's sends one"
    (is (not (contains? (sent-body openai-compatible/openai-compatible) :temperature)))
    (is (contains? (sent-body vllm/vllm) :temperature)))
  (testing "nor do the two calls of the connect check"
    (let [requests (atom [])]
      (connect! no-model-list (fn [request]
                                (swap! requests conj request)
                                tool-call))
      (is (= 2 (count @requests)))
      (is (not-any? #(contains? % :temperature) @requests)))))

(deftest chat-usage-test
  (testing "a streamed reply counts its usage once, with reasoning tokens the server reports separately as output"
    (let [chunks [{:id      "chatcmpl-1"
                   :model   "grok-4.3"
                   :choices [{:index 0 :delta {:role "assistant" :content "Hi"}}]
                   :usage   {:prompt_tokens 32 :completion_tokens 1 :total_tokens 120}}
                  {:choices [{:index 0 :delta {} :finish_reason "stop"}]
                   :usage   {:prompt_tokens 32 :completion_tokens 9 :total_tokens 135}}]
          body   (str/join (map #(str "data: " (json/encode %) "\n\n") chunks))]
      (mt/with-dynamic-fn-redefs [debug/capture-stream (fn [r _] r)
                                  http/request         (fn [_]
                                                         {:body (java.io.ByteArrayInputStream.
                                                                 (.getBytes ^String body "UTF-8"))})]
        (is (=? [{:type :usage :usage {:promptTokens 32 :completionTokens 103}}]
                (filterv #(= :usage (:type %))
                         (into [] (openai-compatible/openai-compatible {:model       "grok-4.3"
                                                                        :input       [{:role :user :content "hi"}]
                                                                        :credentials credentials})))))))))
