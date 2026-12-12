(ns metabase.metabot.application-name-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.metabot.agent.messages :as messages]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.ai :as metabot.ai]
   [metabase.metabot.conversation-title :as conversation-title]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.schema :as self.schema]
   [metabase.metabot.skills :as skills]
   [metabase.metabot.tools :as metabot.tools]
   [metabase.metabot.tools.construct :as construct]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.metabot.tools.recoverable.pipeline :as pipeline]
   [metabase.metabot.tools.resources :as resources]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.tools.skills :as tools.skills]
   [metabase.metabot.tools.sql :as tools.sql]
   [metabase.metabot.tools.sql.common :as sql.common]
   [metabase.metabot.tools.sql.validation :as sql.validation]
   [metabase.metabot.tools.static-viz :as static-viz]
   [metabase.metabot.tools.subscriptions :as subscriptions]
   [metabase.metabot.tools.write-dashboard :as write-dashboard]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private capabilities
  "Every capability a client can claim, so that each profile offers all of its tools."
  ["frontend:navigate_user_v1" "permission:save_questions" "permission:write_sql_queries"])

(def ^:private product-mention
  "The product's name or its website, with the text around it."
  #".{0,40}(?:\bMetabase\b|metabase\.com).{0,40}")

(defn- whitelabeled!
  "Call `thunk` on an instance named Betamase that hides links to Metabase."
  [thunk]
  (mt/with-premium-features #{:whitelabel}
    (mt/with-temporary-setting-values [application-name    "Betamase"
                                       show-metabase-links false]
      (thunk))))

(defn- model-facing-texts
  "The system prompt, the tool declarations and the skill bodies that `load_skill` returns, as profile `profile-id`
  gives them to the model of a user with every Metabot permission."
  [profile-id]
  (binding [scope/*current-user-scope*               api-scope/unrestricted
            scope/*current-user-metabot-permissions* (update-vals scope/perm-type-defaults (constantly :yes))
            scope/*current-user-capabilities*        capabilities]
    (let [profile (profiles/get-profile profile-id)
          tools   (profiles/profile->tools profile capabilities)
          entries (metabot.tools/->entries (vals tools) (atom nil) nil profile-id)
          catalog (:catalog (skills/build-skill-manifest profile (keys tools) capabilities))]
      {:system-prompt (:content (messages/build-system-message {} profile tools))
       :tools         (json/encode (map self.schema/tool-function (vals entries)))
       :skills        (str/join "\n" (for [{:keys [id]} catalog]
                                       (:output (tools.core/handle (tools.skills/->LoadSkillTool) {:id id} nil))))})))

(deftest whitelabeled-prompts-tools-and-skills-name-application-test
  (testing "by default the prompt, the tools and the skills of the internal profile name Metabase"
    (doseq [[part text] (model-facing-texts :internal)]
      (testing part
        (is (re-find product-mention text)))))
  (whitelabeled!
   (fn []
     (doseq [[profile-id {:keys [superusers-only?]}] @@#'profiles/*profiles
             ;; Whitelabeling hides Metabase from the users of an instance, not from its admins: `show-metabase-links`
             ;; keeps the Metabase links in the admin settings. So a profile for superusers only names Metabase.
             :when (not superusers-only?)
             :let [{:keys [system-prompt] :as texts} (model-facing-texts profile-id)]]
       (testing profile-id
         (is (str/includes? system-prompt "Betamase"))
         (doseq [[part text] texts]
           (testing part
             (is (nil? (re-seq product-mention text))))))))))

(deftest docs-links-follow-show-metabase-links-test
  (mt/with-premium-features #{:whitelabel}
    (doseq [[template link] {"internal.selmer"     "https://www.metabase.com/docs/latest/"
                             "explorations.selmer" "https://www.metabase.com/search?query=create+a+metric"}
            :let [prompt #(prompts/build-system-message-content {:prompt-template template} {} {} [])]]
      (testing template
        (testing "a renamed application keeps the links"
          (mt/with-temporary-setting-values [application-name "Betamase"]
            (is (str/includes? (prompt) link))))
        (testing "hidden links leave the name"
          (mt/with-temporary-setting-values [show-metabase-links false]
            (is (str/includes? (prompt) "Metabase"))
            (is (not (str/includes? (prompt) "metabase.com")))))))))

(defn- recoverable-text!
  "The text that a profile with no tools reads for the recoverable error `code` with `payload`."
  [code payload]
  (try
    (tools.error/throw-recoverable! code payload)
    (catch clojure.lang.ExceptionInfo e
      (tools.error/recoverable-text (tools.error/classify e) #{}))))

(deftest whitelabeled-tool-results-name-application-test
  (whitelabeled!
   (fn []
     (doseq [[result text]
             {"cross-database query"
              (recoverable-text! ::pipeline/cross-database-table {:message "Query failed."})

              "metric that does not expand"
              (#'construct/preprocessing-rejection-message (ex-info "Failed to replace metric" {}))

              "saved question that cannot be prepared"
              (try
                (#'construct/card-preprocessing-failed! {:name "Orders"} (ex-info "Inactive table" {}))
                (catch clojure.lang.ExceptionInfo e
                  (ex-message e)))

              "instruction for a saved question that cannot be prepared"
              (recoverable-text! ::pipeline/card-source-preprocessing-failed {:message "Query failed."})

              "malformed resource URI"
              (recoverable-text! ::resources/malformed-uri {:uri "orders"})

              "unknown Slack channel"
              (recoverable-text! ::subscriptions/unknown-slack-channel {:slack-channel "data team"})

              "invalid template syntax"
              (recoverable-text! ::sql.common/invalid-template-syntax {:error-message "Unclosed tag" :edit? false})

              "unsynced table"
              (#'sql.validation/table-warning "orders")

              "queued visualization"
              (#'static-viz/queued-output {:id 1 :name "Orders" :type :question})

              "archived subscriptions"
              (str/join "\n" (remove nil? (flatten (#'write-dashboard/archived-subscriptions-text
                                                    [{:readable?       true
                                                      :already-broken? false
                                                      :creator-name    "Test User"
                                                      :channels        [:email]
                                                      :recipient-count 1
                                                      :parameters      [{:id "category" :name "Category"}]}]))))

              "field without statistics"
              (llm-shape/field-values-metadata->xml {:statistics_unavailable true})

              "glossary"
              (llm-shape/user->xml {:id       1
                                    :name     "Test User"
                                    :email    "user@example.com"
                                    :glossary {"ARR" "Annual recurring revenue"}})}]
       (testing result
         (is (str/includes? text "Betamase"))
         (is (nil? (re-seq product-mention text))))))))

(deftest whitelabeled-audit-database-refusal-keeps-database-name-test
  (whitelabeled!
   (fn []
     (is (= "Betamase does not run SQL on the Internal Metabase Database, for any user."
            (recoverable-text! ::tools.sql/sql-on-audit-database-with-notebook-fallback {}))))))

(deftest whitelabeled-conversation-title-prompt-names-application-test
  (let [system-prompt (atom nil)]
    (mt/with-dynamic-fn-redefs [metabot.ai/call-llm! (fn [_feature-id {:keys [prompt]}]
                                                       (reset! system-prompt (:system prompt))
                                                       {:title "Orders by month"})]
      (whitelabeled! #(#'conversation-title/request-title "conversation-id"
                                                          {:audience :internal :profile-id :internal}
                                                          "What is this app?"))
      (is (str/includes? @system-prompt "Betamase"))
      (is (nil? (re-seq product-mention @system-prompt))))))
