(ns metabase.metabot.agent.internal-v2-prompt-test
  "The `:internal` profile renders `internal_v2.selmer`. A user who has every capability that the v2 text names gets
  the v2 text. Any other user gets the text of `internal.selmer`."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.appearance.core :as appearance]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.scope :as scope]
   [metabase.test :as mt]
   [selmer.parser :as selmer]))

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

(defn- prompt-snippet
  "The text of the shared prompt snippet `file-name`, rendered with the application name of this instance."
  [file-name]
  (-> (io/resource (str "metabot/prompts/shared/prompt_snippets/" file-name))
      slurp
      (selmer/render {:application_name (appearance/application-name)})
      str/trim))

(defn- cross-database-snippet
  "The text of the shared cross-database snippet, rendered with the application name of this instance."
  []
  (prompt-snippet "cross-database-query-per-database.selmer"))

(deftest internal-v2-runs-one-query-per-database-test
  (testing "the v2 prompt holds the cross-database rule of internal.selmer"
    (let [prompt (render (profiles/get-profile :internal))]
      (is (str/includes? prompt (cross-database-snippet)))
      (is (str/includes? prompt "don't combine data from two databases in Metabase"))
      (is (str/includes? prompt "(two different `database_id`s) in one query"))))
  (testing "a whitelabel instance gets its own name in the rule"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [application-name "Betamase"]
        (let [prompt (render (profiles/get-profile :internal))]
          (is (str/includes? prompt "don't combine data from two databases in Betamase"))
          (is (str/includes? prompt "(two different `database_id`s) in one query"))
          (is (str/includes? prompt (cross-database-snippet))))))))

(deftest internal-v2-clarifying-question-is-a-last-resort-test
  (let [prompt (render (profiles/get-profile :internal))]
    (testing "the v2 prompt holds the last-resort rule of internal.selmer"
      (is (re-find #"A clarifying question or an empty hand-back is a last resort" prompt))
      (is (str/includes? prompt "**Commit to a reasonable interpretation.**"))
      (is (str/includes? prompt (str "When no ready-made metric or matching value exists, build the query from the "
                                     "columns that you found.")))
      (is (str/includes? prompt "Reserve clarifying questions for genuine structural forks")))
    (testing "the rule replaces the v2 bullet, and leaves out the bullet that v2 covers in other text"
      (is (not (str/includes? prompt "Ask only at a real fork")))
      (is (not (str/includes? prompt "**Resolve references yourself.**"))))))

(deftest internal-v2-builds-rather-than-describes-test
  (let [prompt (render (profiles/get-profile :internal))]
    (testing "the v2 prompt holds the build rule of internal.selmer"
      (is (str/includes? prompt "build the visualization directly rather than describing how")))
    (testing "the v2 prompt builds a found metric with a found filter, and stops when the data has no such quantity"
      (is (str/includes? prompt "**Build, don't describe.**"))
      (is (str/includes? prompt (str "build the metric with that filter and run it, even if no ready-made metric holds "
                                     "the filter")))
      (is (str/includes? prompt "say that the data doesn't record it, and build nothing from a stand-in column")))
    (testing "each rule fires only in its state"
      (is (str/includes? prompt (str "When you found the metric the user names and a field whose values hold the filter "
                                     "they name, build the metric with that filter")))
      (is (str/includes? prompt (str "When no metric, measure or field that you read holds the quantity the user names, "
                                     "and no columns that you found compute it without a stand-in, "
                                     "say that the data doesn't record it")))
      (is (str/includes? prompt "one that records something other than what the user names")))
    (testing "the bullet comes after the last-resort bullet and before the interpretation bullet"
      (let [indexes (map #(str/index-of prompt %) ["build the query from the columns that you found."
                                                   "**Build, don't describe.**"
                                                   "**Commit to a reasonable interpretation.**"])]
        (is (every? some? indexes))
        (when (every? some? indexes)
          (is (apply < indexes)))))))

(deftest internal-v2-restored-rules-are-not-in-the-restricted-prompt-test
  (testing "a user without run_query gets internal.selmer: no text that only v2 holds, and the cross-database refusal"
    (let [prompt (render (profiles/get-profile :internal) {:removed-tools ["run_query"]})]
      (is (not (str/includes? prompt "When no ready-made metric or matching value exists")))
      (is (not (str/includes? prompt "build one query for each database")))
      (is (not (str/includes? prompt "build the metric with that filter and run it")))
      (is (not (str/includes? prompt "build nothing from a stand-in column")))
      (is (str/includes? prompt (prompt-snippet "cross-database-refusal.selmer"))))))
