(ns metabase.metabot.agent.internal-prompt-test
  "The `:internal` profile renders `internal.selmer`: the v2 text for a user with every capability, and the same text
  without the parts for a missing capability, plus the \"you cannot\" texts, for any other user."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.appearance.core :as appearance]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.skills :as skills]
   [metabase.test :as mt]
   [selmer.parser :as selmer]))

(set! *warn-on-reflection* true)

(def ^:private capabilities
  ["permission:write_sql_queries" "permission:save_questions"])

(defn- tools-and-skills
  "The tools of `profile-id` for a user with every Metabot permission changed by `perms`, less `removed-tools`, and
  the ids of the skills that the prompt lists for them."
  [{:keys [profile-id perms removed-tools] :or {profile-id :internal}}]
  (let [perms (merge scope/all-yes-permissions perms)]
    (binding [scope/*current-user-metabot-permissions* perms
              scope/*current-user-scope*               (scope/user-metabot-perms->scopes perms)
              scope/*current-user-capabilities*        capabilities]
      (let [profile (profiles/get-profile profile-id)
            tools   (apply dissoc (profiles/profile->tools profile capabilities) removed-tools)]
        {:tools  tools
         :skills (map :id (:catalog (skills/build-skill-manifest profile (keys tools) capabilities)))}))))

(defn- render!
  "The system prompt of `profile-id` (default `:internal`) for a user with every Metabot permission changed by
  `perms`, with the profile's tools less `removed-tools`, and with SQL execution on unless `sql-execution?` is false."
  ([] (render! {}))
  ([{:keys [profile-id perms sql-execution?] :or {profile-id :internal, sql-execution? true} :as class}]
   (mt/with-temporary-setting-values [metabot-sql-execution-enabled? sql-execution?]
     (let [perms (merge scope/all-yes-permissions perms)]
       (binding [scope/*current-user-metabot-permissions* perms
                 scope/*current-user-scope*               (scope/user-metabot-perms->scopes perms)
                 scope/*current-user-capabilities*        capabilities]
         (prompts/build-system-message-content (profiles/get-profile profile-id)
                                               {}
                                               (:tools (tools-and-skills class))
                                               capabilities))))))

(def ^:private skills-header-end
  "The last line of the fixed text of the \"# Available skills\" section."
  "Load with `load_skill`; one call can load several.\n")

(def ^:private full-skill-ids
  "The skills that a user with every capability gets, in their order."
  ["construct-notebook-query-core"
   "construct-notebook-query-advanced"
   "create-sql-query"
   "edit-sql-query"
   "replace-sql-query"
   "write-dashboard"
   "construct-notebook-query-operators"])

(deftest internal-prompt-full-capability-render-test
  (let [prompt (render!)
        end    (some-> (str/index-of prompt skills-header-end) (+ (count skills-header-end)))]
    (testing "the prompt up to the skills header is the expected text, byte for byte"
      (is (some? end))
      (when end
        (is (= (slurp (io/resource "metabot/internal-full-capability-prompt.txt"))
               (subs prompt 0 end)))))
    (testing "the skill list has the seven skills, in order, with no blank line between them"
      (let [skills (subs prompt (or (str/index-of prompt "# Available skills") 0))]
        (is (= full-skill-ids
               (map second (re-seq #"(?m)^- \*\*([a-z-]+)\*\* — " skills))))
        (is (not (str/includes? skills "\n\n- **")))))))

(deftest internal-prompt-has-v2-sections-test
  (let [prompt (render!)]
    (testing "the prompt has the v2 sections"
      (doseq [heading ["# Goal" "# How to work" "# Finding data" "# Off-topic requests"]]
        (is (str/includes? prompt heading) heading)))
    (testing "the prompt has none of the v1 sections"
      (doseq [heading ["# Principles" "# MBQL shape rules" "# Routing and capabilities"]]
        (is (not (str/includes? prompt heading)) heading)))))

(deftest internal-prompt-custom-instructions-once-test
  (testing "the custom instructions occur once, at the end of the prompt"
    (let [instructions "Always answer in French."]
      (mt/with-premium-features #{:ai-controls}
        (mt/with-temporary-setting-values [metabot-chat-system-prompt instructions]
          (let [prompt (render!)]
            (is (str/includes? prompt "# Off-topic requests"))
            (is (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote instructions)) prompt))))
            (is (str/ends-with? (str/trimr prompt) instructions))))))))

(defn- cross-database-snippet
  "The text of the shared cross-database snippet `file-name`, rendered with the application name of this instance."
  [file-name]
  (-> (io/resource (str "metabot/prompts/shared/prompt_snippets/" file-name))
      slurp
      (selmer/render {:application_name (appearance/application-name)})
      str/trim))

(def ^:private notebook-cross-database-snippet
  "The cross-database snippet for a user who can pass a new notebook query to `run_query`."
  "cross-database-query-per-database_notebook.selmer")

(deftest internal-prompt-runs-one-query-per-database-test
  (testing "the prompt holds the text of the shared cross-database snippet, as a bullet of # Running queries"
    (let [prompt (render!)]
      (is (str/includes? prompt (str "\n- " (cross-database-snippet notebook-cross-database-snippet) "\n")))
      (is (str/includes? prompt "don't combine data from two databases in Metabase"))
      (is (str/includes? prompt "(two different `database_id`s) in one query"))))
  (testing "the SQL-only profile, which can't pass a notebook query, gets the snippet that has none"
    (is (str/includes? (render! {:profile-id :internal-sql})
                       (str "\n- " (cross-database-snippet "cross-database-query-per-database.selmer") "\n"))))
  (testing "a whitelabel instance gets its own name in the rule"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [application-name "Betamase"]
        (let [prompt (render!)]
          (is (str/includes? prompt "don't combine data from two databases in Betamase"))
          (is (str/includes? prompt (str "\n- " (cross-database-snippet notebook-cross-database-snippet) "\n"))))))))

(deftest internal-prompt-clarifying-question-is-a-last-resort-test
  (let [prompt (render!)]
    (testing "the prompt holds the last-resort rule"
      (is (str/includes? prompt "**Attempt an answer before handing back to the user.**"))
      (is (str/includes? prompt "A clarifying question or an empty hand-back is a last resort"))
      (is (str/includes? prompt "**Commit to a reasonable interpretation.**"))
      (is (str/includes? prompt (str "When no ready-made metric or matching value exists, build the query from the "
                                     "columns that you found.")))
      (is (str/includes? prompt "Reserve clarifying questions for genuine structural forks")))
    (testing "the prompt has no bullet that the rule replaces"
      (is (not (str/includes? prompt "Ask only at a real fork")))
      (is (not (str/includes? prompt "**Resolve references yourself.**"))))))

(deftest internal-prompt-builds-rather-than-describes-test
  (let [prompt (render!)]
    (testing "the prompt builds a found metric with a found filter"
      (is (str/includes? prompt "**Build, don't describe.**"))
      (is (str/includes? prompt "build the visualization directly rather than describing how"))
      (is (str/includes? prompt (str "build the metric with that filter and run it, even if no ready-made metric holds "
                                     "the filter"))))
    (testing "the prompt does not tell the model to stop when the data has no such quantity"
      (is (not (str/includes? prompt "say that the data doesn't record it"))))
    (testing "the bullet comes after the last-resort bullet and before the interpretation bullet"
      (let [indexes (map #(str/index-of prompt %) ["build the query from the columns that you found."
                                                   "**Build, don't describe.**"
                                                   "**Commit to a reasonable interpretation.**"])]
        (is (every? some? indexes))
        (when (every? some? indexes)
          (is (apply < indexes)))))))

(deftest internal-prompt-is-short-test
  (testing "the prompt of a user with every capability is the short v2 text"
    (is (< 5000 (count (render!)) 16000))))

(def ^:private restricted-classes
  "Each restricted class of user, by the change to the full class that makes it."
  {"no SQL"                                  {:perms {:permission/metabot-sql-generation :no}}
   "no NLQ"                                  {:perms {:permission/metabot-nlq :no}}
   "no other tools"                          {:perms {:permission/metabot-other-tools :no}}
   "query execution off, or a shared chat"   {:removed-tools ["run_query" "run_dashboard_card"]}
   "SQL execution off"                       {:sql-execution? false}
   ":internal-sql"                           {:profile-id :internal-sql}
   "discovery only"                          {:perms {:permission/metabot-nlq            :no
                                                      :permission/metabot-sql-generation :no}}
   "discovery only, no other tools"          {:perms {:permission/metabot-nlq            :no
                                                      :permission/metabot-sql-generation :no
                                                      :permission/metabot-other-tools    :no}}})

(def ^:private classes-without-notebook-query
  "The names of the `restricted-classes` that cannot build a notebook query."
  #{"no NLQ" ":internal-sql" "discovery only" "discovery only, no other tools"})

(defn- missing-names
  "The tool names and skill ids that the full class has and `class` does not."
  [class]
  (let [full       (tools-and-skills {})
        restricted (tools-and-skills class)]
    (concat (remove (set (keys (:tools restricted))) (keys (:tools full)))
            (remove (set (:skills restricted)) (:skills full)))))

(deftest internal-prompt-names-only-offered-tools-test
  (doseq [[description class] restricted-classes
          :let [prompt (render! class)]]
    (testing description
      (testing "the prompt names no tool and no skill that the class lacks"
        (when-not (= "SQL execution off" description)
          (testing "the class lacks a tool or a skill, so the check below is not empty"
            (is (seq (missing-names class)))))
        (doseq [missing (missing-names class)]
          (is (not (str/includes? prompt missing)) missing)))
      (testing "the prompt has no heading with nothing under it"
        (is (not (re-find #"(?m)^#+ [^\n]*\n(#|\z)" prompt))))))
  (testing "without query execution there is no # Running queries heading, and the results are hidden"
    (let [prompt (render! (restricted-classes "query execution off, or a shared chat"))]
      (is (not (str/includes? prompt "# Running queries")))
      (is (not (str/includes? prompt "under Running queries")))
      (is (not (str/includes? prompt "with that filter and run it")))
      (is (str/includes? prompt "# Hard constraint: you cannot see query results"))
      (is (str/includes? prompt "tell the user that you can't combine it in one query"))))
  (testing "without SQL there is no text about SQL that the model writes or rewrites"
    (let [prompt (render! (restricted-classes "no SQL"))]
      (is (not (str/includes? prompt "SQL of theirs")))
      (is (not (str/includes? prompt "write SQL only for")))))
  (testing "the SQL-only profile reads a saved question or model with SQL"
    (is (str/includes? (render! (restricted-classes ":internal-sql"))
                       "To read a saved question or model, write SQL that reads it")))
  (testing "without query tools the identity line names no query, and the results text is absent"
    (let [prompt (render! (restricted-classes "discovery only"))]
      (is (str/includes? prompt "You answer analytical questions and you help users find existing content."))
      (is (str/includes? prompt "# Discovery only\n**You cannot build queries.**"))
      (is (not (str/includes? prompt "see Routing and capabilities")))
      (is (not (str/includes? prompt "# Hard constraint")))
      (is (not (str/includes? prompt "# Running queries")))))
  (testing "without NLQ the skill bullet names only the SQL skill"
    (is (str/includes? (render! (restricted-classes "no NLQ"))
                       "In your first turn, load `create-sql-query` when you'll write SQL.\n")))
  (testing "a user with notebook queries loads the other query skills only when core is not enough"
    (doseq [[description class] (assoc restricted-classes "full" {})]
      (is (= (not (contains? classes-without-notebook-query description))
             (str/includes? (render! class)
                            (str "load `construct-notebook-query-core` for a notebook query"
                                 (when-not (= "no SQL" description) ", and `create-sql-query` when you'll write SQL")
                                 ". Load another `construct-notebook-query-*` skill only when core and the sources you "
                                 "read don't show how to write the query.")))
          description)))
  (testing "with SQL execution off, run_query runs notebook queries only"
    (let [prompt (render! (restricted-classes "SQL execution off"))]
      (is (str/includes? prompt "`run_query` runs notebook queries only"))
      (is (not (str/includes? prompt "then `run_query`")))))
  (testing "with an empty skill list there is no skills header"
    (is (not (str/includes? (render! (restricted-classes "discovery only, no other tools")) "# Available skills")))))

(deftest internal-prompt-does-not-name-the-advanced-skill-test
  (doseq [[description class] (assoc restricted-classes "full" {})]
    (testing (str description ": only the skill catalog may name a query skill other than core")
      (is (not (str/includes? (first (str/split (render! class) #"# Available skills"))
                              "construct-notebook-query-advanced"))))))

(def ^:private value-clause
  "The part of the Final message rule that asks the model to state a value."
  "the value, when the question asks for one")

(deftest internal-prompt-asks-for-a-value-only-when-it-sees-results-test
  (testing "a user who can run queries is asked for the value"
    (is (str/includes? (render!) value-clause)))
  (doseq [description ["query execution off, or a shared chat" "discovery only"]]
    (testing (str description ": the prompt does not ask for a value that the model cannot see")
      (is (not (str/includes? (render! (restricted-classes description)) value-clause))))))

(deftest internal-prompt-hides-the-chart-of-a-value-question-test
  (doseq [[description no-chart chart]
          [["full" "without `chart` for lookups, checks" "with `chart`"]
           ["no SQL" "without `chart` for lookups, checks" "with `chart`"]
           ["SQL execution off" "without `chart` for lookups, checks" "with `chart`"]
           [":internal-sql" "Pass `show_chart: false` for lookups, checks, intermediate steps" "Pass `true`"]]]
    (testing (str description ": a question that asks only for a value gets the value and no chart")
      (let [prompt (render! (get restricted-classes description {}))]
        (is (str/includes? prompt (str no-chart " and questions that ask only for a value; state the value in your "
                                       "answer.")))
        (is (str/includes? prompt (str chart " when the user asked to see the data, a list or a chart")))
        (is (not (str/includes? prompt "Show the chart of the query that answers the question")))))))

(def ^:private one-call-texts
  "The texts that work only where `run_query` takes a new notebook query."
  ["build, or build and run in one call."
   "pass it to `run_query` as `query`"
   "or asked which ones or how many per month or per category"
   "get the values with `run_query`, or build the visualization directly"
   "pass one notebook `query` for each database"])

(deftest internal-prompt-reads-a-new-query-in-one-call-test
  (doseq [[description class] (assoc restricted-classes "full" {})
          :let [prompt    (render! class)
                one-call? (contains? #{"full" "no SQL" "no other tools" "SQL execution off"} description)]
          text one-call-texts]
    (testing (str description (if one-call? " has: " " does not have: ") text)
      (is (= one-call? (str/includes? prompt text)))))
  (testing "only a user who can run SQL is told how to read the values of SQL"
    (let [sql-read "When you write SQL only to read its values"]
      (is (str/includes? (render!) sql-read))
      (doseq [description ["no SQL" "SQL execution off"]]
        (is (not (str/includes? (render! (restricted-classes description)) sql-read)) description))))
  (testing "the SQL-only profile still builds a query, then runs it"
    (is (str/includes? (render! (restricted-classes ":internal-sql"))
                       "build; run, when the rules under Running queries call for it"))))

(deftest internal-prompt-shows-each-chart-that-the-user-asked-for-test
  (let [prompt (render!)]
    (testing "each requested chart is shown when it is built, in the order of the request"
      (is (str/includes? prompt (str "call `construct_notebook_query` with `show_chart: true` for each chart that the "
                                     "user asked for, in that order."))))
    (testing "the rule for hidden queries does not cover the first of several charts"
      (is (not (str/includes? prompt "intermediate steps")))))
  (doseq [[description class] (assoc restricted-classes "full" {})]
    (testing (str description ": to say that the chart is above does not replace its link")
      (is (str/includes? (render! class) "the link of every chart you showed (\"shown above\" is not a link);")))))

(def ^:private chart-link-rule
  "The sentence that asks for the link of a new chart. It is master's text, from communication.selmer."
  "When you build a chart, always include its link in your final message.")

(deftest internal-prompt-asks-for-the-chart-link-only-when-it-can-build-a-chart-test
  (doseq [[description class] (assoc restricted-classes "full" {})
          :let [prompt (render! class)]]
    (testing description
      (if (str/starts-with? description "discovery only")
        (is (not (str/includes? prompt chart-link-rule)))
        (is (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote chart-link-rule)) prompt))))))))

(defn- before-off-topic?
  "Whether `text` occurs in `prompt` before the \"# Off-topic requests\" heading."
  [prompt text]
  (let [text-index    (str/index-of prompt text)
        heading-index (str/index-of prompt "# Off-topic requests")]
    (boolean (and text-index heading-index (< text-index heading-index)))))

(deftest internal-prompt-dashboard-texts-precede-off-topic-test
  (testing "the dashboard texts of a restricted user are not part of the off-topic rule"
    (let [discovery (render! (restricted-classes "discovery only"))
          no-other  (render! (restricted-classes "no other tools"))]
      (is (before-off-topic? discovery "You can create, edit, trash and restore dashboards with `write_dashboard`."))
      (is (before-off-topic? no-other "**You cannot create dashboards or documents.**"))
      (is (before-off-topic? no-other "direct the user to the dashboard builder")))))

(def ^:private named-measure-clause
  "The part of the named-measures rule that works only in a notebook query."
  "reference it instead of rebuilding it from raw columns")

(deftest internal-prompt-references-named-measures-only-in-notebook-queries-test
  (testing "a user with notebook queries references a named measure"
    (is (str/includes? (render!) named-measure-clause))
    (is (str/includes? (render! (restricted-classes "no SQL")) named-measure-clause)))
  (doseq [description [":internal-sql" "no NLQ"]]
    (testing (str description ": SQL has no metric clause, so the prompt does not say to reference one")
      (let [prompt (render! (restricted-classes description))]
        (is (str/includes? prompt "Your first search and the table read will show it."))
        (is (not (str/includes? prompt named-measure-clause)))))))

(def ^:private library-metric-rule
  "The start of the rule that chooses between two metrics. It is master's text, from internal.selmer."
  (str "\n- When the user leaves the source open and two metrics could answer the question, prefer the one marked "
       "`is_in_library=\"true\"` if it covers the requested scope."))

(deftest internal-prompt-prefers-the-library-metric-only-when-it-can-query-test
  (doseq [[description class] (assoc restricted-classes "full" {})]
    (testing description
      (is (= (not (str/starts-with? description "discovery only"))
             (str/includes? (render! class) library-metric-rule))))))

(deftest internal-prompt-does-not-ask-to-report-a-missing-curated-source-test
  (doseq [[description class] (assoc restricted-classes "full" {})
          :let [prompt (render! class)]]
    (testing description
      (testing "an instance can have no curated content, so the prompt does not ask the model to report that"
        (is (not (str/includes? prompt "no curated source"))))
      (testing "the model still uses uncurated data, and still reports a more curated source that it did not use"
        (is (str/includes? prompt "If it finds nothing curated, fall back to the best uncurated candidate.\n"))
        (is (str/includes? prompt "a more curated source you didn't use"))))))

(deftest internal-prompt-adds-the-unique-id-only-for-people-and-companies-test
  (doseq [[description class] (assoc restricted-classes "full" {})
          :let [prompt (render! class)]]
    (testing description
      (testing "a user with notebook queries gets the ID rule for people and companies"
        (is (= (not (contains? classes-without-notebook-query description))
               (str/includes? prompt (str "When it ranks people or companies, such as customers, employees, users or "
                                          "accounts, break out on their unique ID as well if they have one")))))
      (testing "the rule is not for each entity whose name can repeat, such as a campaign"
        (is (not (str/includes? prompt "different entities can share a name")))))))

(def ^:private x-ray-limit
  "Use that tool only when the user explicitly asks for an X-ray or an automatic dashboard.")

(deftest internal-prompt-limits-x-ray-to-explicit-requests-test
  (testing "a discovery-only user with other tools may X-ray only when the user asks"
    (is (str/includes? (render! (restricted-classes "discovery only"))
                       (str "and analyze a chart the user is already viewing. " x-ray-limit))))
  (testing "users without the X-ray clause get no limit for it"
    (is (not (str/includes? (render! (restricted-classes "discovery only, no other tools")) x-ray-limit)))
    (is (not (str/includes? (render!) x-ray-limit)))))

(deftest internal-prompt-without-metabase-links-test
  (mt/with-premium-features #{:whitelabel}
    (mt/with-temporary-setting-values [show-metabase-links false]
      (let [prompt (render!)]
        (is (str/includes? prompt "instance. Say that you don't have the documentation.\n- **Personality:**"))
        (is (not (str/includes? prompt "metabase.com")))))))
