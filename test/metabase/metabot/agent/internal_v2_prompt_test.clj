(ns metabase.metabot.agent.internal-v2-prompt-test
  "The `:internal` profile renders `internal_v2.selmer`. A user who has every capability that the v2 text names gets
  the v2 text. Any other user gets the text of `internal.selmer`."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.scope :as scope]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(def ^:private capabilities
  ["permission:write_sql_queries" "permission:save_questions"])

(defn- render
  "The system prompt of `profile` for a user with every Metabot permission, changed by `perms`, with the tools of
  the `:internal` profile less `removed-tools`, and with the unrestricted scope or `scope`."
  ([profile]
   (render profile {}))
  ([profile {:keys [perms removed-tools scope]}]
   (binding [scope/*current-user-metabot-permissions* (merge scope/all-yes-permissions perms)
             scope/*current-user-scope*               (or scope api-scope/unrestricted)
             scope/*current-user-capabilities*        capabilities]
     (let [tools (apply dissoc (profiles/profile->tools (profiles/get-profile :internal) capabilities) removed-tools)]
       (prompts/build-system-message-content profile {} tools capabilities)))))

(defn- internal-with-template
  "The `:internal` profile with the prompt template `template-name`."
  [template-name]
  (assoc (profiles/get-profile :internal) :prompt-template template-name))

(def ^:private v2-skill-ids
  "The skills of the v2 text, in its order."
  ["construct-notebook-query-core"
   "construct-notebook-query-advanced"
   "create-sql-query"
   "edit-chart"
   "edit-sql-query"
   "read-resource"
   "replace-sql-query"
   "write-dashboard"
   "construct-notebook-query-operators"])

(deftest internal-profile-renders-v2-for-a-full-permission-user-test
  (let [prompt (render (profiles/get-profile :internal))]
    (testing "the prompt has the v2 sections"
      (is (str/includes? prompt "# How to work"))
      (is (str/includes? prompt "# Off-topic requests")))
    (testing "the prompt has none of the internal.selmer sections, and no dialect line"
      (is (not (str/includes? prompt "# Routing and capabilities")))
      (is (not (str/includes? prompt "Dialect-specific")))
      (is (not (str/includes? prompt "postgres"))))
    (testing "the skill list has the nine skills of v2, in order, with no blank line between them"
      (let [skills (subs prompt (str/index-of prompt "# Available skills"))]
        (is (= v2-skill-ids
               (map second (re-seq #"(?m)^- \*\*([a-z-]+)\*\* — " skills))))
        (is (not (str/includes? skills "\n\n- **")))))))

(def ^:private scope-without-sql-run
  "The scope of a user with every Metabot permission except SQL generation, so it has no `agent:sql:run`."
  (scope/user-metabot-perms->scopes (assoc scope/all-yes-permissions :permission/metabot-sql-generation :no)))

(deftest internal-profile-renders-master-for-a-restricted-user-test
  (doseq [[description restriction]
          {"no run_query tool"                {:removed-tools ["run_query"]}
           "no construct_notebook_query tool" {:removed-tools ["construct_notebook_query"]}
           "no SQL generation permission"     {:perms {:permission/metabot-sql-generation :no}}
           "no NLQ permission"                {:perms {:permission/metabot-nlq :no}}
           "no write_dashboard tool"          {:removed-tools ["write_dashboard"]}
           "no other tools permission"        {:perms {:permission/metabot-other-tools :no}}
           "no run_dashboard_card tool"       {:removed-tools ["run_dashboard_card"]}
           "a scope without SQL run"          {:scope scope-without-sql-run}}]
    (testing description
      (is (= (render (internal-with-template "internal.selmer") restriction)
             (render (internal-with-template "internal_v2.selmer") restriction)))))
  (testing "SQL execution is off"
    (mt/with-temporary-setting-values [metabot-sql-execution-enabled? false]
      (is (= (render (internal-with-template "internal.selmer"))
             (render (internal-with-template "internal_v2.selmer")))))))

(deftest every-profile-template-exists-test
  (testing "the template of each profile exists, so that no profile gets the one-line fallback prompt"
    (doseq [[profile-id {:keys [prompt-template prompt-resource]}] @@#'profiles/*profiles]
      (testing profile-id
        (is (if prompt-resource
              (io/resource prompt-resource)
              (prompts/get-cached-system-prompt prompt-template))))))
  (testing "the :internal prompt of a full-permission user is the full text"
    (is (< 5000 (count (render (profiles/get-profile :internal)))))))

(deftest internal-v2-custom-instructions-once-test
  (testing "the custom instructions occur once, at the end of the v2 prompt"
    (let [instructions "Always answer in French."]
      (mt/with-premium-features #{:ai-controls}
        (mt/with-temporary-setting-values [metabot-chat-system-prompt instructions]
          (let [prompt (render (profiles/get-profile :internal))]
            (is (str/includes? prompt "# Off-topic requests"))
            (is (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote instructions)) prompt))))
            (is (str/ends-with? (str/trimr prompt) instructions))))))))
