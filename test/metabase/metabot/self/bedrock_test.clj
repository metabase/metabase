(ns metabase.metabot.self.bedrock-test
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [buddy.core.mac :as mac]
   [clj-http.client :as http]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.llm.settings :as llm.settings]
   [metabase.metabot.self.bedrock :as bedrock]
   [metabase.metabot.self.core :as self.core]
   [metabase.metabot.self.debug :as debug]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.premium-features.core :as premium-features]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json])
  (:import
   (java.io ByteArrayInputStream ByteArrayOutputStream SequenceInputStream)
   (java.util Collections)
   (software.amazon.awssdk.core.exception SdkClientException SdkException)
   (software.amazon.awssdk.identity.spi AwsSessionCredentialsIdentity)
   (software.amazon.eventstream HeaderValue Message)))

(set! *warn-on-reflection* true)

;;; ──────────────────────────────────────────────────────────────────
;;; Model listing
;;; ──────────────────────────────────────────────────────────────────

(def ^:private fake-catalog
  [{:id "qwen.qwen3-next-80b-a3b-instruct" :object "model" :status "available"}
   {:id "openai.gpt-5.5" :object "model" :status "available"}
   {:id "anthropic.claude-haiku-4-5" :object "model" :status "available"}
   {:id "openai.gpt-oss-120b" :object "model" :status "available"}
   {:id "deepseek.v3.2" :object "model" :status "available"}
   {:id "anthropic.claude-opus-4-8" :object "model" :status "available"}
   {:id "anthropic.claude-fable-5" :object "model" :status "available"}
   {:id "anthropic.claude-3-5-sonnet" :object "model" :status "available"}
   {:id "openai.gpt-5.4" :object "model" :status "available"}])

(def ^:private credentials
  "What a resolved Bedrock connection hands the adapter: adapters read credentials only, never settings."
  {:access-key-id     "AKIAIOSFODNN7EXAMPLE"
   :secret-access-key "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"
   :region            "us-east-1"})

(deftest ^:parallel supported-models-test
  (testing "whitelisted models are supported"
    (doseq [id ["anthropic.claude-fable-5" "anthropic.claude-opus-5-5" "anthropic.claude-opus-5"
                "anthropic.claude-opus-4-8" "anthropic.claude-sonnet-5-5" "anthropic.claude-sonnet-5"
                "anthropic.claude-haiku-5-5" "openai.gpt-5.5" "openai.gpt-6-astra" "openai.gpt-6.2-astra"
                "openai.gpt-6.2-sol"]]
      (is (contains? bedrock/supported-models id) id)))
  (testing "the GPT-6 family's input window leaves room for its 128,000 output tokens"
    (doseq [id ["openai.gpt-6-astra" "openai.gpt-6.2-astra" "openai.gpt-6.2-sol"]]
      (is (= 922000 (bedrock/context-window-tokens id)) id)))
  (testing "non-whitelisted models are not supported, even for supported vendors"
    (doseq [id ["anthropic.claude-3-5-sonnet" "openai.gpt-oss-120b"
                "qwen.qwen3-next-80b-a3b-instruct" "deepseek.v3.2"]]
      (is (not (contains? bedrock/supported-models id)) id))))

(deftest list-models-filters-to-whitelist-test
  (mt/with-dynamic-fn-redefs [http/request (fn [_] {:status 200 :body {:data fake-catalog}})]
    (testing "only whitelisted models survive sorted by id"
      (is (= {:models [{:id "anthropic.claude-fable-5" :display_name "Claude Fable 5"}
                       {:id "anthropic.claude-haiku-4-5" :display_name "Claude Haiku 4.5"}
                       {:id "anthropic.claude-opus-4-8" :display_name "Claude Opus 4.8"}
                       {:id "openai.gpt-5.4" :display_name "GPT-5.4"}
                       {:id "openai.gpt-5.5" :display_name "GPT-5.5"}]}
             (bedrock/list-models {:credentials credentials}))))))

(deftest list-models-filters-unavailable-models-test
  (mt/with-dynamic-fn-redefs
    [http/request
     (constantly
      {:status 200
       :body
       {:data
        [{:id             "anthropic.claude-fable-5"
          :object         "model"
          :status         "unavailable"
          :status_reason  "This model is not available under data retention mode 'default'."
          :data_retention {:allowed_modes ["provider_data_share"] :mode "default" :source "model_default"}}
         {:id             "anthropic.claude-sonnet-5"
          :object         "model"
          :status         "available"
          :data_retention {:allowed_modes ["default" "provider_data_share" "none"] :mode "default" :source "model_default"}}]}})]
    (testing "whitelisted models whose catalog status is not \"available\" are excluded"
      (is (= {:models [{:id "anthropic.claude-sonnet-5" :display_name "Claude Sonnet 5"}]}
             (bedrock/list-models {:credentials credentials}))))))

(deftest list-models-malformed-catalog-throws-test
  (testing "a 2xx whose body carries no model list throws instead of reporting an empty catalog"
    (mt/with-dynamic-fn-redefs [http/request (fn [_] {:status 200 :body {:object "list"}})]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"AWS Bedrock returned an unexpected model list response"
           (bedrock/list-models {:credentials credentials}))))))

(deftest list-models-missing-credentials-uses-default-chain-test
  (testing "a connection with no credentials signs with the AWS default chain rather than picking up the single-provider settings"
    (mt/with-temporary-setting-values [llm.settings/llm-bedrock-access-key-id     "AKIAIOSFODNN7EXAMPLE"
                                       llm.settings/llm-bedrock-secret-access-key "wJalrXUtnFEMI"]
      (let [captured (atom nil)]
        (mt/with-dynamic-fn-redefs [bedrock/chain-credentials
                                    (constantly (AwsSessionCredentialsIdentity/create
                                                 "AKIACHAINCHAINCHAIN1" "chain-secret" "chain-token"))]
          (with-redefs [http/request (fn [req] (reset! captured req) {:body {:data fake-catalog}})]
            (is (=? {:models [{:id "anthropic.claude-fable-5"}
                              {:id "anthropic.claude-haiku-4-5"}
                              {:id "anthropic.claude-opus-4-8"}
                              {:id "openai.gpt-5.4"}
                              {:id "openai.gpt-5.5"}]}
                    (bedrock/list-models)))
            (is (=? {:url     "https://bedrock-mantle.us-east-1.api.aws/v1/models"
                     :headers {"Authorization"        #".*Credential=AKIACHAINCHAINCHAIN1/.*"
                               "X-Amz-Security-Token" "chain-token"}}
                    @captured))))))))

(deftest list-models-empty-default-chain-test
  (testing "no configured credentials and nothing in the default chain surface a provider-friendly error"
    (mt/with-dynamic-fn-redefs [bedrock/chain-credentials
                                (fn [] (throw (SdkClientException/create "Unable to load credentials")))]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"got no credentials from the AWS default credentials chain"
           (bedrock/list-models))))))

(deftest list-models-chain-refresh-failure-test
  (testing "a refresh that throws on its own, rather than through the chain's own report, is not called a missing
            key pair, which would send an operator off to create long-lived keys"
    (mt/with-dynamic-fn-redefs [bedrock/chain-credentials
                                (fn [] (throw (-> (SdkException/builder)
                                                  (.message "User: arn:aws:sts::123456789012:assumed-role/x is not authorized")
                                                  (.build))))]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"could not refresh its AWS credentials"
           (bedrock/list-models)))
      (is (= :credentials-unavailable
             (try (bedrock/list-models)
                  (catch clojure.lang.ExceptionInfo e (:error-code (ex-data e)))))))))

(deftest list-models-session-token-without-pair-test
  (testing "a session token without its key pair throws instead of silently signing as the ambient identity"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"session token without its access key pair"
         (bedrock/list-models {:credentials {:session-token "FwoGZXIvYXdzEXAMPLE"}})))))

(deftest list-models-hosted-keyless-rejected-test
  (testing "a hosted deployment rejects a keyless connection before the credentials chain is touched"
    (mt/with-premium-features #{:hosting}
      (let [chain-calls (atom 0)
            requests    (atom 0)]
        (mt/with-dynamic-fn-redefs [bedrock/chain-credentials (fn [] (swap! chain-calls inc) nil)]
          (with-redefs [http/request (fn [_] (swap! requests inc) {:body {:data fake-catalog}})]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Metabase Cloud requires an access key pair"
                 (bedrock/list-models)))
            (is (zero? @chain-calls))
            (is (zero? @requests))))))))

(deftest list-models-unconfirmed-hosting-keyless-rejected-test
  (testing "a token status the token service could not confirm is treated as hosted, so a Cloud instance that
            cannot reach it does not fall back to the operator identity"
    (mt/with-dynamic-fn-redefs [premium-features/canonically-has-feature? (constantly nil)]
      (let [chain-calls (atom 0)
            requests    (atom 0)]
        (mt/with-dynamic-fn-redefs [bedrock/chain-credentials (fn [] (swap! chain-calls inc) nil)]
          (with-redefs [http/request (fn [_] (swap! requests inc) {:body {:data fake-catalog}})]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Metabase Cloud requires an access key pair"
                 (bedrock/list-models)))
            (is (zero? @chain-calls))
            (is (zero? @requests))))))))

(deftest list-models-hosted-explicit-pair-works-test
  (testing "a hosted deployment still signs with an explicit customer key pair"
    (mt/with-premium-features #{:hosting}
      (let [captured (atom nil)]
        (with-redefs [http/request (fn [req] (reset! captured req) {:body {:data fake-catalog}})]
          (is (=? {:models [{:id "anthropic.claude-fable-5"}
                            {:id "anthropic.claude-haiku-4-5"}
                            {:id "anthropic.claude-opus-4-8"}
                            {:id "openai.gpt-5.4"}
                            {:id "openai.gpt-5.5"}]}
                  (bedrock/list-models {:credentials {:access-key-id     "AKIAIOSFODNN7EXAMPLE"
                                                      :secret-access-key "wJalrXUtnFEMI"}})))
          (is (=? {:headers {"Authorization" #".*Credential=AKIAIOSFODNN7EXAMPLE/.*"}}
                  @captured)))))))

(deftest list-models-accepts-credentials-override-test
  (mt/with-temporary-setting-values [llm.settings/llm-bedrock-access-key-id     nil
                                     llm.settings/llm-bedrock-secret-access-key nil]
    (testing "credentials passed in opts are used without requiring saved settings"
      (let [captured (atom nil)]
        (with-redefs [http/request (fn [req] (reset! captured req) {:body {:data fake-catalog}})]
          (is (=? {:models [{:id "anthropic.claude-fable-5"}
                            {:id "anthropic.claude-haiku-4-5"}
                            {:id "anthropic.claude-opus-4-8"}
                            {:id "openai.gpt-5.4"}
                            {:id "openai.gpt-5.5"}]}
                  (bedrock/list-models {:credentials {:access-key-id     "AKIAOVERRIDEOVERRID1"
                                                      :secret-access-key "override-secret"
                                                      :session-token     "override-token"
                                                      :region            "eu-west-1"}})))
          (is (=? {:url     "https://bedrock-mantle.eu-west-1.api.aws/v1/models"
                   :headers {"Authorization"        #".*Credential=AKIAOVERRIDEOVERRID1/.*"
                             "X-Amz-Security-Token" "override-token"}}
                  @captured)))))))

(deftest list-models-credentials-override-must-be-complete-test
  (testing "an override missing the secret access key throws without falling back to saved settings or the chain"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"AWS Bedrock needs both an access key ID and a secret access key"
         (bedrock/list-models {:credentials {:access-key-id "AKIAOVERRIDEOVERRID1"}})))))

(deftest list-models-credentials-override-region-validated-test
  (testing "a bogus region in override credentials is rejected before the mantle URL is built"
    (with-redefs [http/request (fn [_] (throw (ex-info "should never be called" {})))]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Invalid AWS Bedrock region \"evil\.example/\?x=\""
           (bedrock/list-models {:credentials {:access-key-id     "AKIAOVERRIDEOVERRID1"
                                               :secret-access-key "override-secret"
                                               :region            "evil.example/?x="}}))))))

;;; ──────────────────────────────────────────────────────────────────
;;; AI proxy (unsupported)
;;; ──────────────────────────────────────────────────────────────────

(deftest list-models-ai-proxy-unsupported-test
  (testing "ai-proxy? throws before credentials are even consulted"
    (with-redefs [http/request (fn [_] (throw (ex-info "should never be called" {})))]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"AI proxy is not supported for AWS Bedrock"
           (bedrock/list-models {:ai-proxy? true}))))))

(deftest bedrock-raw-forwards-credentials-test
  (testing "credentials passed to bedrock-raw reach the request, without requiring saved settings"
    (with-redefs [http/request (fn [req]
                                 (is (= "https://bedrock-mantle.eu-west-1.api.aws/anthropic/v1/messages"
                                        (:url req)))
                                 (is (str/includes? (get-in req [:headers "Authorization"])
                                                    "AKIAOVERRIDEOVERRID1"))
                                 (throw (ex-info "stop" {::stop true})))]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"stop"
           (bedrock/bedrock-raw {:model       "anthropic.claude-haiku-4-5"
                                 :input       [{:role :user :content "hi"}]
                                 :credentials {:access-key-id     "AKIAOVERRIDEOVERRID1"
                                               :secret-access-key "override-secret"
                                               :region            "eu-west-1"}}))))))

(deftest bedrock-raw-ai-proxy-unsupported-test
  (testing "ai-proxy? throws before credentials are even consulted"
    (with-redefs [http/request (fn [_] (throw (ex-info "should never be called" {})))]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"AI proxy is not supported for AWS Bedrock"
           (bedrock/bedrock-raw {:model     "anthropic.claude-haiku-4-5"
                                 :input     [{:role :user :content "hi"}]
                                 :ai-proxy? true}))))))

;;; ──────────────────────────────────────────────────────────────────
;;; API family dispatch
;;; ──────────────────────────────────────────────────────────────────

(defn- captured-raw-request!
  "Run `bedrock-raw` with HTTP stubbed out and return the clj-http request map it would send."
  [opts]
  (with-redefs [self.core/sse-reducible             identity
                bedrock/runtime-events              identity
                self.core/reducible-with-api-errors (fn [r _ _] r)
                debug/capture-stream                (fn [r _] r)
                http/request                        (fn [req] {:body req})]
    (bedrock/bedrock-raw (merge {:credentials credentials} opts))))

(deftest anthropic-model-dispatches-to-messages-api-test
  (let [req  (captured-raw-request! {:model "anthropic.claude-haiku-4-5"
                                     :system "be brief"
                                     :input  [{:role :user :content "hi"}]})
        body (json/decode+kw (:body req))]
    (is (= "https://bedrock-mantle.us-east-1.api.aws/anthropic/v1/messages" (:url req)))
    (testing "the unsigned anthropic-version header is sent alongside the signed SigV4 headers"
      (is (=? {"anthropic-version"    "2023-06-01"
               "Host"                 "bedrock-mantle.us-east-1.api.aws"
               "Content-Type"         "application/json"
               "x-amz-content-sha256" #"^[0-9a-f]{64}$"
               "Authorization"        #"^AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/.*SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date.*"}
              (:headers req))))
    (testing "body is an Anthropic Messages request without the top-level cache_control"
      (is (=? {:model    "anthropic.claude-haiku-4-5"
               :stream   true
               :system   [{:type "text" :text "be brief" :cache_control {:type "ephemeral"}}]
               :messages [{:role "user" :content [{:type "text" :text "hi"}]}]}
              body))
      (is (not (contains? body :cache_control))))))

(deftest openai-model-dispatches-to-responses-api-test
  (let [req  (captured-raw-request! {:model      "openai.gpt-5.5"
                                     :system      "be brief"
                                     :input       [{:role :user :content "hi"}]
                                     :temperature 0.3
                                     :max-tokens  128})
        body (json/decode+kw (:body req))]
    (is (= "https://bedrock-mantle.us-east-1.api.aws/openai/v1/responses" (:url req)))
    (is (=? {:model             "openai.gpt-5.5"
             :stream            true
             :instructions      "be brief"
             :max_output_tokens 128
             :input             [{:role "user" :content "hi"}]}
            body))
    (testing "temperature is omitted for openai.-prefixed reasoning models"
      (is (not (contains? body :temperature))))))

(defn- captured-body!
  "The decoded request body `bedrock-raw` would send for `opts`, with a stock user message."
  [opts]
  (json/decode+kw (:body (captured-raw-request! (merge {:input [{:role :user :content "hi"}]} opts)))))

(deftest anthropic-model-max-tokens-test
  (testing "anthropic.* models get the default cap, and the caller's own cap wins"
    (are [opts tokens] (= tokens (:max_tokens (captured-body! opts)))
      {:model "anthropic.claude-opus-4-8"}                   32000
      {:model "anthropic.claude-opus-4-8" :max-tokens 128}     128))
  (testing "openai.* models get the default cap too, unlike on OpenAI direct"
    (is (= 32000 (:max_output_tokens (captured-body! {:model "openai.gpt-5.5"}))))))

(deftest reasoning-request-config-test
  (testing "anthropic models request adaptive summarized thinking, and only that"
    (let [body (captured-body! {:model "anthropic.claude-opus-4-8"})]
      (is (=? {:thinking {:type "adaptive" :display "summarized"}} body))
      (is (not (contains? body :reasoning)))
      (is (not (contains? body :include)))))
  (testing "openai models request reasoning summaries with encrypted-content replay, and only that"
    (let [body (captured-body! {:model "openai.gpt-5.5"})]
      (is (=? {:reasoning {:summary "auto"}
               :include   ["reasoning.encrypted_content"]}
              body))
      (is (not (contains? body :thinking)))))
  (testing "models that do not stream reasoning get no thinking config"
    (is (not (contains? (captured-body! {:model "anthropic.claude-haiku-4-5"}) :thinking))))
  (testing ":reasoning? false suppresses both families"
    (is (not (contains? (captured-body! {:model "anthropic.claude-opus-4-8" :reasoning? false}) :thinking)))
    (let [body (captured-body! {:model "openai.gpt-5.5" :reasoning? false})]
      (is (not (contains? body :reasoning)))
      (is (not (contains? body :include)))))
  (testing "structured output suppresses thinking for the anthropic family only"
    (is (not (contains? (captured-body! {:model  "anthropic.claude-opus-4-8"
                                         :schema {:type "object"}})
                        :thinking)))
    (is (=? {:reasoning {:summary "auto"}
             :include   ["reasoning.encrypted_content"]}
            (captured-body! {:model "openai.gpt-5.5" :schema {:type "object"}})))))

(deftest reasoning-replay-test
  (testing "signed reasoning parts replay as a thinking block merged into the assistant turn"
    (let [body (json/decode+kw
                (:body (captured-raw-request!
                        {:model "anthropic.claude-opus-4-8"
                         :input [{:type :reasoning :id "r1" :text "first "}
                                 {:type :reasoning :id "r1" :text "second"}
                                 {:type :reasoning :id "r1" :text ""
                                  :provider-metadata {:anthropic {:signature "abc"}}}
                                 {:type :tool-input :id "call-1" :function "search" :arguments {}}]})))]
      (is (=? [{:role    "assistant"
                :content [{:type "thinking" :thinking "first second" :signature "abc"}
                          {:type "tool_use" :id "call-1"}]}]
              (:messages body))))))

(defn- cache-marker-count
  "The number of maps anywhere in `body` that carry a `cache_control` key."
  [body]
  (count (filter #(and (map? %) (contains? % :cache_control))
                 (tree-seq coll? seq body))))

(defn- marked-message-blocks
  "The content blocks of `body`'s messages that carry a `cache_control` key."
  [body]
  (filter :cache_control (mapcat :content (:messages body))))

(deftest message-history-cache-breakpoint-test
  (doseq [model ["anthropic.claude-haiku-4-5"
                 "global.anthropic.claude-haiku-4-5-20251001-v1:0"]]
    (testing model
      (testing "the history marker moves from the top level to the last block of the last message"
        (let [body       (captured-body! {:model  model
                                          :system "be brief"
                                          :tools  [(metabot.tu/get-time-tool)]
                                          :input  [{:role :user :content "q1"}
                                                   {:type :tool-input :id "call-1" :function "get-time"
                                                    :arguments {:tz "UTC"}}
                                                   {:type :tool-output :id "call-1"
                                                    :result {:output "12:00"}}]})
              last-block (last (:content (last (:messages body))))]
          (is (=? {:cache_control (symbol "nil #_\"key is not present.\"")} body))
          (is (= "tool_result" (:type last-block)))
          (is (= {:type "ephemeral"} (:cache_control last-block)))
          (testing "no other message block has a marker"
            (is (= [last-block] (marked-message-blocks body))))
          (testing "tools, system and history: 3 markers, under Claude's limit of 4"
            (is (= 3 (cache-marker-count body))))))
      (testing "structured output gets the history marker too"
        (let [body (captured-body! {:model  model
                                    :system "be brief"
                                    :schema {:type "object"}})]
          (is (=? {:cache_control (symbol "nil #_\"key is not present.\"")} body))
          (is (= {:type "ephemeral"} (:cache_control (last (:content (last (:messages body)))))))
          (is (= 2 (cache-marker-count body))))))))

(deftest reasoning-gate-matches-request-config-test
  (doseq [model (keys @#'bedrock/supported-models)]
    (testing model
      (let [body (captured-body! {:model model})]
        (testing "the gate and the reasoning request agree"
          (is (= (bedrock/reasoning-model? model)
                 ;; `case` so a model of an unknown family fails loudly here
                 (contains? body (case (#'bedrock/model-family model)
                                   :anthropic :thinking
                                   :openai    :reasoning)))))))))

(deftest ^:parallel reasoning-model?-test
  (are [model expected] (= expected (bedrock/reasoning-model? model))
    "anthropic.claude-opus-4-8"  true
    "anthropic.claude-fable-5"   true
    "anthropic.claude-haiku-4-5" false
    "openai.gpt-5.5"             true
    "openai.gpt-5.4-2026-03-05"  true
    "deepseek.v3.2"              false
    nil                          false))

(deftest fast-mode-is-disabled-test
  (testing "a fast-mode request is stripped before the anthropic body is built"
    (let [body (json/decode+kw
                (:body (captured-raw-request! {:model "anthropic.claude-opus-4-8"
                                               :fast? true
                                               :input [{:role :user :content "hi"}]})))]
      (is (not (contains? body :speed))))))

(deftest unsupported-model-throws-test
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"Unsupported Bedrock model deepseek.v3.2. Only anthropic.\* and openai.\* models are supported."
       (captured-raw-request! {:model "deepseek.v3.2"
                               :input [{:role :user :content "hi"}]}))))

(deftest ^:parallel mantle-anthropic-body-test
  (testing "a body without messages loses the top-level cache_control and keeps content-block-level markers"
    (is (= {:model "anthropic.claude-haiku-4-5"
            :system [{:type "text" :text "s" :cache_control {:type "ephemeral"}}]}
           (bedrock/->mantle-anthropic-body
            {:model         "anthropic.claude-haiku-4-5"
             :cache_control {:type "ephemeral"}
             :system        [{:type "text" :text "s" :cache_control {:type "ephemeral"}}]})))))

(deftest ^:parallel mantle-openai-body-test
  (testing "adds the default max_output_tokens where the body has none"
    (is (= {:model "openai.gpt-5.5" :max_output_tokens 32000}
           (bedrock/->mantle-openai-body {:model "openai.gpt-5.5"}))))
  (testing "keeps a caller's own cap"
    (is (= {:model "openai.gpt-5.5" :max_output_tokens 512}
           (bedrock/->mantle-openai-body {:model "openai.gpt-5.5" :max_output_tokens 512})))))

;;; ──────────────────────────────────────────────────────────────────
;;; Stream translation (xf selection by model family)
;;; ──────────────────────────────────────────────────────────────────

(defn- sse-response-for
  "A stubbed clj-http response whose body is an SSE stream of `events`."
  [events]
  {:status 200
   :body   (java.io.ByteArrayInputStream.
            (.getBytes (str/join (map #(str "data: " (json/encode %) "\n\n") events)) "UTF-8"))})

(defn- aisdk-parts-for! [model events]
  (with-redefs [debug/capture-stream (fn [r _] r)
                http/request         (fn [_] (sse-response-for events))]
    (into [] (self.core/aisdk-xf)
          (bedrock/bedrock {:model       model
                            :input       [{:role :user :content "hi"}]
                            :credentials credentials}))))

(deftest anthropic-model-uses-claude-stream-translation-test
  (is (=? [{:type :start :id "msg_1"}
           {:type :text :text "pong"}
           {:type :usage :usage {:promptTokens 3 :completionTokens 2}}]
          (aisdk-parts-for!
           "anthropic.claude-haiku-4-5"
           [{:type "message_start" :message {:id "msg_1" :model "claude-haiku-4-5" :usage {:input_tokens 3}}}
            {:type "content_block_start" :index 0 :content_block {:type "text"}}
            {:type "content_block_delta" :index 0 :delta {:type "text_delta" :text "pong"}}
            {:type "content_block_stop" :index 0}
            {:type "message_delta" :delta {:stop_reason "end_turn"} :usage {:input_tokens 3 :output_tokens 2}}
            {:type "message_stop"}]))))

(deftest openai-model-uses-openai-stream-translation-test
  (is (=? [{:type :start :id "resp_1"}
           {:type :text :text "pong"}
           {:type :usage :usage {:promptTokens 3 :completionTokens 2}}]
          (aisdk-parts-for!
           "openai.gpt-5.5"
           [{:type "response.created" :response {:id "resp_1" :model "openai.gpt-5.5"}}
            {:type "response.output_item.added" :item {:type "message" :id "item_1"} :id "item_1"}
            {:type "response.output_text.delta" :delta "pong" :id "item_1"}
            {:type "response.output_item.done" :item {:type "message" :id "item_1"} :id "item_1"}
            {:type "response.completed"
             :response {:id "resp_1" :usage {:input_tokens 3 :output_tokens 2}}}]))))

(deftest anthropic-model-streams-reasoning-test
  (is (=? [{:type :start :id "msg_1"}
           {:type :reasoning :text "let me think" :provider-metadata {:anthropic {:signature "sig-1"}}}
           {:type :text :text "pong"}
           {:type :usage :usage {:promptTokens 3 :completionTokens 2}}]
          (aisdk-parts-for!
           "anthropic.claude-opus-4-8"
           [{:type "message_start" :message {:id "msg_1" :model "claude-opus-4-8" :usage {:input_tokens 3}}}
            {:type "content_block_start" :index 0 :content_block {:type "thinking"}}
            {:type "content_block_delta" :index 0 :delta {:type "thinking_delta" :thinking "let me think"}}
            {:type "content_block_delta" :index 0 :delta {:type "signature_delta" :signature "sig-1"}}
            {:type "content_block_stop" :index 0}
            {:type "content_block_start" :index 1 :content_block {:type "text"}}
            {:type "content_block_delta" :index 1 :delta {:type "text_delta" :text "pong"}}
            {:type "content_block_stop" :index 1}
            {:type "message_delta" :delta {:stop_reason "end_turn"} :usage {:input_tokens 3 :output_tokens 2}}
            {:type "message_stop"}]))))

(deftest openai-model-streams-reasoning-test
  (is (=? [{:type :start :id "resp_1"}
           {:type :reasoning :text "keeping it short"}
           {:type :text :text "pong"}
           {:type :usage :usage {:promptTokens 3 :completionTokens 2}}]
          (aisdk-parts-for!
           "openai.gpt-5.5"
           [{:type "response.created" :response {:id "resp_1" :model "openai.gpt-5.5"}}
            {:type "response.output_item.added" :item {:type "reasoning" :id "rs_1"}}
            {:type "response.reasoning_summary_part.added" :item_id "rs_1"}
            {:type "response.reasoning_summary_text.delta" :item_id "rs_1" :delta "keeping it short"}
            {:type "response.reasoning_summary_text.done"  :item_id "rs_1"}
            {:type "response.output_item.done" :item {:type "reasoning" :id "rs_1"}}
            {:type "response.output_item.added" :item {:type "message" :id "item_1"} :id "item_1"}
            {:type "response.output_text.delta" :delta "pong" :id "item_1"}
            {:type "response.output_item.done" :item {:type "message" :id "item_1"} :id "item_1"}
            {:type "response.completed"
             :response {:id "resp_1" :usage {:input_tokens 3 :output_tokens 2}}}]))))

;;; ──────────────────────────────────────────────────────────────────
;;; Region validation (host-injection backstop)
;;; ──────────────────────────────────────────────────────────────────

(deftest invalid-region-rejected-before-request-test
  (testing "a bogus region on the connection is rejected before the mantle URL is built"
    (with-redefs [http/request (fn [_] (throw (ex-info "should never be called" {})))]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Invalid AWS Bedrock region \"evil\.example/\?x=\""
           (bedrock/list-models {:credentials (assoc credentials :region "evil.example/?x=")}))))))

;;; ──────────────────────────────────────────────────────────────────
;;; Error translation
;;; ──────────────────────────────────────────────────────────────────

(defn- list-models-error-message!
  "The translated message `list-models` throws when the HTTP layer fails with `status`/`body`."
  [status body]
  (with-redefs [http/request (fn [_] (throw (ex-info "HTTP error" {:status  status
                                                                   :headers {"content-type" "application/json"}
                                                                   :body    body})))]
    (try
      (bedrock/list-models {:credentials credentials})
      (catch Exception e
        (ex-message e)))))

(deftest auth-error-is-translated-without-body-preview-test
  (testing "403s get the canonical message; the upstream body is withheld (may carry auth detail)"
    (is (= "AWS Bedrock credentials lack permission for this model or action"
           (list-models-error-message! 403 "{\"message\":\"secret account detail\"}")))))

(deftest not-found-error-is-translated-with-body-preview-test
  (is (= "AWS Bedrock model or endpoint is unavailable in the configured region — no such model"
         (list-models-error-message! 404 "{\"message\":\"no such model\"}"))))

;;; ──────────────────────────────────────────────────────────────────
;;; bedrock-runtime
;;; ──────────────────────────────────────────────────────────────────

(def ^:private profile-arn
  "arn:aws:bedrock:eu-central-1:123456789012:inference-profile/eu.anthropic.claude-sonnet-4-6")

(deftest runtime-endpoint-by-model-id-test
  (testing "a Claude inference profile ID or ARN, or a versioned model ID, goes to bedrock-runtime, a bare catalog ID to mantle"
    (are [model url] (= url (:url (captured-raw-request! {:model model :input [{:role :user :content "hi"}]})))
      "anthropic.claude-haiku-4-5"
      "https://bedrock-mantle.us-east-1.api.aws/anthropic/v1/messages"

      "eu.anthropic.claude-sonnet-4-6"
      "https://bedrock-runtime.us-east-1.amazonaws.com/model/eu.anthropic.claude-sonnet-4-6/invoke-with-response-stream"

      "global.anthropic.claude-haiku-4-5-20251001-v1:0"
      "https://bedrock-runtime.us-east-1.amazonaws.com/model/global.anthropic.claude-haiku-4-5-20251001-v1%3A0/invoke-with-response-stream"

      "anthropic.claude-haiku-4-5-20251001-v1:0"
      "https://bedrock-runtime.us-east-1.amazonaws.com/model/anthropic.claude-haiku-4-5-20251001-v1%3A0/invoke-with-response-stream"

      "anthropic.claude-opus-4-6-v1"
      "https://bedrock-runtime.us-east-1.amazonaws.com/model/anthropic.claude-opus-4-6-v1/invoke-with-response-stream"

      profile-arn
      (str "https://bedrock-runtime.us-east-1.amazonaws.com/model/"
           "arn%3Aaws%3Abedrock%3Aeu-central-1%3A123456789012%3Ainference-profile%2Feu.anthropic.claude-sonnet-4-6"
           "/invoke-with-response-stream"))))

(deftest runtime-request-body-test
  (let [body (captured-body! {:model "eu.anthropic.claude-opus-4-8" :system "be brief"})]
    (testing "the Claude body is built for the model the profile invokes"
      (is (=? {:anthropic_version "bedrock-2023-05-31"
               :system            [{:type "text" :text "be brief" :cache_control {:type "ephemeral"}}]
               :messages          [{:role "user" :content [{:type "text" :text "hi"}]}]
               :thinking          {:type "adaptive" :display "summarized"}}
              body)))
    (testing "the model goes in the URL, and there is no stream flag or top-level cache_control"
      (is (not-any? #(contains? body %) [:model :stream :cache_control]))))
  (testing "a model that doesn't stream reasoning gets no thinking config"
    (is (not (contains? (captured-body! {:model "global.anthropic.claude-haiku-4-5-20251001-v1:0"}) :thinking)))))

(deftest ^:parallel runtime-model-capabilities-test
  (are [model reasoning? context-window] (= [reasoning? context-window]
                                            [(bedrock/reasoning-model? model) (bedrock/context-window-tokens model)])
    "eu.anthropic.claude-sonnet-4-6"                  true  1000000
    "global.anthropic.claude-opus-5-6"                true  1000000
    "global.anthropic.claude-sonnet-5-6"              true  1000000
    "global.anthropic.claude-sonnet-5-5"              true  1000000
    "global.anthropic.claude-haiku-5-5"               true  1000000
    "global.anthropic.claude-haiku-4-5-20251001-v1:0" false 200000
    profile-arn                                       true  1000000
    "arn:aws:bedrock:us-east-1:123456789012:application-inference-profile/abcdef123456" false nil))

(defn- sigv4-signature
  "The SigV4 signature of `canonical-request`, worked out by hand:
  https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_sigv-create-signed-request.html"
  [date region canonical-request]
  (let [hmac  (fn [k s] (mac/hash s {:key k :alg :hmac+sha256}))
        scope [(subs date 0 8) region "bedrock" "aws4_request"]
        k     (reduce hmac (codecs/str->bytes (str "AWS4" (:secret-access-key credentials))) scope)]
    (codecs/bytes->hex (hmac k (str/join "\n" ["AWS4-HMAC-SHA256"
                                               date
                                               (str/join "/" scope)
                                               (codecs/bytes->hex (buddy-hash/sha256 canonical-request))])))))

(deftest runtime-request-signature-test
  (testing "an ARN is percent-encoded once in the URL and twice in the signed path, the way botocore signs it"
    (let [{:keys [body headers]} (captured-raw-request! {:model       profile-arn
                                                         :input       [{:role :user :content "hi"}]
                                                         :credentials (assoc credentials :region "eu-central-1")})
          date         (get headers "X-Amz-Date")
          payload-hash (codecs/bytes->hex (buddy-hash/sha256 body))
          signature    (sigv4-signature
                        date "eu-central-1"
                        (str/join "\n" ["POST"
                                        (str "/model/arn%253Aaws%253Abedrock%253Aeu-central-1%253A123456789012%253A"
                                             "inference-profile%252Feu.anthropic.claude-sonnet-4-6/invoke-with-response-stream")
                                        ""
                                        "content-type:application/json"
                                        "host:bedrock-runtime.eu-central-1.amazonaws.com"
                                        (str "x-amz-content-sha256:" payload-hash)
                                        (str "x-amz-date:" date)
                                        ""
                                        "content-type;host;x-amz-content-sha256;x-amz-date"
                                        payload-hash]))]
      (is (= {"Host"                 "bedrock-runtime.eu-central-1.amazonaws.com"
              "x-amz-content-sha256" payload-hash
              "Authorization"        (str "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/" (subs date 0 8)
                                          "/eu-central-1/bedrock/aws4_request, "
                                          "SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date, "
                                          "Signature=" signature)}
             (select-keys headers ["Host" "x-amz-content-sha256" "Authorization"]))))))

(defn- event-stream-message
  "One message of an AWS event stream, the framing bedrock-runtime streams in."
  ^bytes [headers ^String payload]
  (let [out (ByteArrayOutputStream.)]
    (.encode (Message. (update-vals headers #(HeaderValue/fromString %)) (.getBytes payload "UTF-8")) out)
    (.toByteArray out)))

(defn- chunk-message
  "An `InvokeModelWithResponseStream` chunk carrying one Anthropic streaming `event`."
  [event]
  (event-stream-message {":message-type" "event" ":event-type" "chunk" ":content-type" "application/json"}
                        (json/encode {:bytes (u/encode-base64 (json/encode event)) :p "abcdefgh"})))

(defn runtime-response-for
  "A stubbed clj-http response streaming `messages` in reads of a few bytes, so messages straddle them."
  [messages]
  {:status 200
   :body   (SequenceInputStream.
            (Collections/enumeration
             (map #(ByteArrayInputStream. (byte-array %)) (partition-all 7 (mapcat seq messages)))))})

(defn- runtime-chunks-for!
  [messages]
  (with-redefs [debug/capture-stream (fn [r _] r)
                http/request         (fn [_] (runtime-response-for messages))]
    (into [] (bedrock/bedrock {:model       "eu.anthropic.claude-sonnet-4-6"
                               :input       [{:role :user :content "hi"}]
                               :credentials credentials}))))

(def message-start
  (chunk-message {:type    "message_start"
                  :message {:id    "msg_bdrk_1"
                            :model "claude-sonnet-4-6"
                            :usage {:input_tokens 10 :cache_read_input_tokens 5 :output_tokens 1}}}))

(def one-token-completion
  [message-start
   (chunk-message {:type "content_block_start" :index 0 :content_block {:type "text" :text ""}})
   (chunk-message {:type "content_block_delta" :index 0 :delta {:type "text_delta" :text "Hello"}})
   (chunk-message {:type "content_block_stop" :index 0})
   (chunk-message {:type "message_delta" :delta {:stop_reason "max_tokens"} :usage {:output_tokens 1}})
   (chunk-message {:type "message_stop"})])

(def stream-error
  (event-stream-message {":message-type"   "exception"
                         ":exception-type" "modelStreamErrorException"
                         ":content-type"   "application/json"}
                        (json/encode {:message "Model stream error"})))

(deftest runtime-model-streams-claude-events-test
  (testing "chunks carry Claude's events, and message_start's input counts survive a message_delta with output only"
    (is (=? [{:type :start :id "msg_bdrk_1"}
             {:type :text :text "pong"}
             {:type :usage :usage {:promptTokens 15 :completionTokens 2 :cacheReadTokens 5}}]
            (into [] (self.core/aisdk-xf)
                  (runtime-chunks-for!
                   [message-start
                    (chunk-message {:type "content_block_start" :index 0 :content_block {:type "text" :text ""}})
                    (chunk-message {:type "content_block_delta" :index 0 :delta {:type "text_delta" :text "pong"}})
                    (chunk-message {:type "content_block_stop" :index 0})
                    (chunk-message {:type "message_delta" :delta {:stop_reason "end_turn"} :usage {:output_tokens 2}})
                    (chunk-message {:type                              "message_stop"
                                    :amazon-bedrock-invocationMetrics {:inputTokenCount 10 :outputTokenCount 2}})])))))
  (testing "an exception partway through becomes Claude's error chunk"
    (is (= [{:type      :error
             :errorText "Model stream error"
             :error     {:type "modelStreamErrorException" :message "Model stream error"}}]
           (filter (comp #{:error} :type)
                   (runtime-chunks-for! [message-start stream-error]))))))

(deftest list-models-runtime-model-test
  (let [opts {:credentials credentials :model "eu.anthropic.claude-sonnet-4-6"}]
    (testing "a model only bedrock-runtime serves is not in the mantle catalog, so nothing is listed or requested"
      (with-redefs [http/request (fn [_] (throw (ex-info "should never be called" {})))]
        (is (= {:models []} (bedrock/list-models opts)))))
    (testing "with :probe? it generates one token on bedrock-runtime"
      (let [captured (atom nil)]
        (with-redefs [http/request (fn [req] (reset! captured req) (runtime-response-for one-token-completion))]
          (is (= {:models []} (bedrock/list-models (assoc opts :probe? true))))
          (is (= (str "https://bedrock-runtime.us-east-1.amazonaws.com/model/eu.anthropic.claude-sonnet-4-6"
                      "/invoke-with-response-stream")
                 (:url @captured)))
          (is (=? {:max_tokens 1} (json/decode+kw (:body @captured)))))))
    (testing "a model bedrock-runtime refuses fails with its reason"
      (with-redefs [http/request (fn [_] (throw (ex-info "HTTP error"
                                                         {:status  400
                                                          :headers {"content-type" "application/json"}
                                                          :body    "{\"message\":\"The provided model identifier is invalid.\"}"})))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"The provided model identifier is invalid\."
             (bedrock/list-models (assoc opts :probe? true))))))
    (testing "the AI proxy is refused even though nothing is requested"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"AI proxy is not supported for AWS Bedrock"
           (bedrock/list-models (assoc opts :ai-proxy? true)))))))
