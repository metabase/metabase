(ns metabase.metabot.skills-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.skills :as skills]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest ^:parallel skill-loadable?-capability-gate-test
  (testing "load_skill applies the same capability gate as the catalog, so a capability-gated
           skill hidden from the manifest is not loadable by id either"
    (let [gated {:id :x :title "x" :description "x" :body "x"
                 :capabilities [:permission-write-sql-queries]}]
      (testing "loadable when the request carries the capability"
        (binding [scope/*current-user-capabilities* ["permission:write_sql_queries"]]
          (is (skills/skill-loadable? gated))))
      (testing "not loadable when the request lacks it"
        (binding [scope/*current-user-capabilities* #{}]
          (is (not (skills/skill-loadable? gated)))))))
  (testing "an ungated skill is loadable regardless of capabilities"
    (binding [scope/*current-user-capabilities* #{}]
      (is (skills/skill-loadable? {:id :y :title "y" :description "y" :body "y"})))))

(deftest ^:parallel skill-loadable?-manifest-gate-test
  (testing "when a request manifest has been tracked, load_skill is limited to ids from that manifest"
    (let [allowed-skill (skills/get-skill :construct-notebook-query-core)
          hidden-skill  (skills/get-skill :read-resource)]
      (binding [scope/*current-skill-modes* (atom {:construct-notebook-query-core :on-demand})]
        (is (skills/skill-loadable? allowed-skill))
        (is (not (skills/skill-loadable? hidden-skill)))))))

(deftest ^:parallel registry-populated-test
  (testing "markdown skills and dialect skills are registered at load"
    (let [ids (set (map :id (skills/all-skills)))]
      (is (contains? ids :construct-notebook-query-core))
      (is (contains? ids :read-resource))
      (is (contains? ids :sql-dialect-postgresql)))
    (testing "the notebook query text is split into four skills"
      (is (= #{:construct-notebook-query-core
               :construct-notebook-query-joins
               :construct-notebook-query-metrics
               :construct-notebook-query-operators}
             (into #{}
                   (filter #(str/starts-with? (name %) "construct-notebook-query"))
                   (map :id (skills/all-skills))))))))

(deftest ^:parallel get-skill-by-id-string-test
  (testing "resolves a known skill by its string id"
    (is (= :construct-notebook-query-core
           (:id (skills/get-skill-by-id-string "construct-notebook-query-core")))))
  (testing "an unknown id returns nil without interning a keyword"
    (let [unseen "load-skill-never-seen-id-xyz"]
      (is (nil? (find-keyword unseen)) "precondition: id is not yet interned")
      (is (nil? (skills/get-skill-by-id-string unseen)))
      (is (nil? (find-keyword unseen)) "lookup must not have interned the id"))))

(deftest ^:parallel skill-shape-test
  (testing "a parsed markdown skill has frontmatter + body"
    (let [s (skills/get-skill :construct-notebook-query-core)]
      (is (= "construct-notebook-query-core" (name (:id s))))
      (is (string? (:title s)))
      (is (str/includes? (:description s) "load before your first query"))
      (is (= ["construct_notebook_query" "document_construct_model_chart"] (:tools s)))
      (is (str/includes? (:body s) "Universal clause shape"))
      ;; the YAML frontmatter delimiter must not leak into the body
      (is (not (str/starts-with? (:body s) "---"))))))

(deftest ^:parallel skills-for-tool-test
  (testing "all four construct skills associate with the construct tool"
    (is (= #{:construct-notebook-query-core
             :construct-notebook-query-joins
             :construct-notebook-query-metrics
             :construct-notebook-query-operators}
           (set (map :id (skills/skills-for-tool "construct_notebook_query"))))))
  (testing "dialect skills are never returned by tool association"
    (is (empty? (filter :dialect (skills/skills-for-tool "construct_notebook_query"))))))

(deftest ^:parallel skills-for-profile-test
  (let [profile {:name :internal}]
    (testing "tool-associated skills surface for active tools"
      (let [ids (set (map :id (skills/skills-for-profile profile ["construct_notebook_query"])))]
        (is (contains? ids :construct-notebook-query-core))
        (is (not (contains? ids :read-resource)))))
    (testing "no skills for tools the profile is not using"
      (is (empty? (skills/skills-for-profile profile []))))
    (testing "dialect skills are excluded even though they have no tools"
      (is (empty? (filter :dialect (skills/skills-for-profile profile ["construct_notebook_query"])))))))

(defn- do-with-restored-registry
  "Call `thunk`, then put the skill registry back as it was before."
  [thunk]
  (let [registry @@#'skills/*skills]
    (try
      (thunk)
      (finally
        (reset! @#'skills/*skills registry)))))

(deftest register-profile-skills-test
  (do-with-restored-registry
   (fn []
     (skills/register-profile-skills! :scratch (skills/profile-skills :scratch "metabot/profile_skills/own"))
     (testing "a profile's own skill is restricted to that profile"
       (is (= [:scratch] (:profiles (skills/get-skill :scratch-profile-skill)))))
     (testing "the profile gets its own skill when the skill's tool is active"
       (is (contains? (set (map :id (skills/skills-for-profile {:name :scratch} ["read_resource"])))
                      :scratch-profile-skill)))
     (testing "another profile with the same active tool does not get it"
       (is (not (contains? (set (map :id (skills/skills-for-profile {:name :internal} ["read_resource"])))
                           :scratch-profile-skill))))
     (testing "a refresh of the shared skills keeps the profile's own skills"
       (skills/load-skills!)
       (is (some? (skills/get-skill :scratch-profile-skill)))))))

(deftest register-profile-skills-rejects-bad-skills-test
  (do-with-restored-registry
   (fn []
     (testing "a skill id that a shared skill already has is refused, and the registry does not change"
       (let [before @@#'skills/*skills]
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate skill ids"
                               (skills/register-profile-skills!
                                :scratch (skills/profile-skills :scratch "metabot/profile_skills/duplicate"))))
         (is (= before @@#'skills/*skills))))
     (testing "a skill that names another profile is refused"
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"names other profiles"
                             (skills/profile-skills :scratch "metabot/profile_skills/other_profile"))))
     (testing "a directory that does not exist is refused"
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Skill directory not found"
                             (skills/profile-skills :scratch "metabot/profile_skills/missing")))))))

(deftest ^:parallel profiles-frontmatter-limits-a-tool-less-skill-test
  (testing "read-resource is tied to the :sql profile, not to the read_resource tool"
    (is (=? {:profiles [:sql] :tools []} (skills/get-skill :read-resource))))
  (testing "the :sql profile gets it even without tools"
    (is (contains? (set (map :id (skills/skills-for-profile {:name :sql} []))) :read-resource)))
  (testing "another profile with read_resource does not get it"
    (is (not (contains? (set (map :id (skills/skills-for-profile {:name :internal} ["read_resource"])))
                        :read-resource)))))

(deftest ^:parallel build-skill-manifest-test
  ;; :internal declares no :always-on-skills, so every relevant skill is on-demand (catalog).
  (let [profile  {:name :internal}
        manifest (skills/build-skill-manifest
                  profile
                  ["construct_notebook_query" "read_resource"]
                  [])]
    (testing "catalog lists available on-demand skills with string ids"
      (let [ids (map :id (:catalog manifest))]
        (is (every? string? ids))
        (is (= #{"construct-notebook-query-core"
                 "construct-notebook-query-joins"
                 "construct-notebook-query-metrics"
                 "construct-notebook-query-operators"}
               (set ids))
            "without :always-on-skills, each matching skill is on-demand for this profile")))
    (testing "catalog entries are display-only (id/title/description), no body"
      (is (every? #(= #{:id :title :description} (set (keys %))) (:catalog manifest))))
    (testing "catalog is sorted by descending priority then id"
      ;; core has priority 60, the rest 50, operators 40 -> core first, operators last
      (is (= "construct-notebook-query-core" (:id (first (:catalog manifest))))))
    (testing "no always-on skills when the profile declares none"
      (is (empty? (:always-on manifest))))))

(deftest ^:parallel build-skill-manifest-always-on-is-per-profile-test
  (testing "a skill listed in the profile's :always-on-skills is inlined (body) and removed from
           the catalog, while the same skill is on-demand for a profile that doesn't list it"
    (let [tools     ["construct_notebook_query"]
          inlined   (skills/build-skill-manifest
                     {:name :x :always-on-skills [:construct-notebook-query-core]} tools [])
          on-demand (skills/build-skill-manifest
                     {:name :internal} tools [])]
      (testing "profile that opts in -> always-on with body, absent from catalog"
        (is (= ["construct-notebook-query-core"] (map (comp name :id) (:always-on inlined))))
        (is (every? :body (:always-on inlined)))
        (is (not (some #{"construct-notebook-query-core"} (map :id (:catalog inlined))))))
      (testing "profile that opts out -> on-demand in catalog, not always-on"
        (is (empty? (:always-on on-demand)))
        (is (some #{"construct-notebook-query-core"} (map :id (:catalog on-demand))))))))

(deftest ^:parallel build-skill-manifest-skills?-false-test
  (testing "`:skills? false` empties the manifest even when tools would match skills"
    (binding [scope/*current-skill-modes* (atom {:construct-notebook-query-core :on-demand})]
      (let [manifest (skills/build-skill-manifest
                      {:name :explorations :skills? false}
                      ["construct_notebook_query" "search"]
                      [])]
        (is (empty? (:catalog manifest)))
        (is (empty? (:always-on manifest)))
        (is (empty? @scope/*current-skill-modes*)
            "skill modes are cleared so guessed load_skill ids cannot resolve"))))
  (testing "absent or true `:skills?` leaves normal matching intact"
    (doseq [profile [{:name :internal}
                     {:name :internal :skills? true}]]
      (is (some #{"construct-notebook-query-core"}
                (map :id (:catalog (skills/build-skill-manifest profile ["construct_notebook_query"] []))))))))

(deftest ^:parallel always-on-skill-body-is-in-system-prompt-test
  ;; A "marker" line lifted verbatim from the read-resource skill body. If the skill is inlined,
  ;; this text appears in the rendered system prompt; if it is on-demand, only its one-line catalog
  ;; description appears (which does not contain this phrase).
  (let [marker     "Drill, don't re-search"
        tools      {"read_resource" nil}
        render     (fn [profile]
                     (binding [scope/*current-user-metabot-permissions*
                               {:permission/metabot-sql-generation :yes
                                :permission/metabot-nlq            :no
                                :permission/metabot-other-tools    :no}]
                       (prompts/build-system-message-content
                        (assoc profile :prompt-template "sql-querying-only.selmer")
                        {:current_time "2026-06-19T12:00:00Z"}
                        tools
                        [])))]
    (testing "read-resource body IS present when the profile marks it always-on"
      (let [rendered (render {:name :sql :always-on-skills [:read-resource]})]
        (is (str/includes? rendered marker)
            "always-on skill body must be inlined into the system prompt")
        (is (str/includes? rendered (:body (skills/get-skill :read-resource)))
            "the full skill body is inlined, not just a fragment")
        (is (not (str/includes? rendered "# Available skills"))
            "an empty catalog must NOT render the load_skill header (would invite pointless loads)")))
    (testing "read-resource body is ABSENT when the profile leaves it on-demand"
      (let [rendered (render {:name :sql})]
        (is (not (str/includes? rendered marker))
            "an on-demand skill's body must not leak into the prompt prefix")
        (is (str/includes? rendered "# Available skills")
            "a non-empty catalog renders the load_skill header")
        (is (str/includes? rendered "read-resource")
            "the on-demand skill still appears as a one-line catalog entry")))))

(deftest ^:parallel build-skill-manifest-records-skill-modes-test
  (testing "building the manifest records the mode of each skill the request can see"
    (binding [scope/*current-skill-modes* (atom {})]
      (skills/build-skill-manifest {:name :internal} ["construct_notebook_query"] [])
      (is (contains? @scope/*current-skill-modes* :construct-notebook-query-core))
      (is (not (contains? @scope/*current-skill-modes* :read-resource)))))
  (testing "a profile's always-on skills are inlined, not loadable"
    (binding [scope/*current-skill-modes* (atom {})]
      (skills/build-skill-manifest
       {:name :sql :always-on-skills [:read-resource]} ["read_resource"] [])
      (is (skills/skill-inlined? (skills/get-skill :read-resource)))
      (is (not (skills/skill-loadable? (skills/get-skill :read-resource)))
          "skill-loadable? rejects an always-on skill once a manifest is tracked"))))

(deftest ^:parallel dialect-preload-parts-test
  (testing "resolves a synthetic load_skill pair when the dialect is known"
    (let [parts (skills/dialect-preload-parts "postgresql")]
      (is (= 2 (count parts)))
      (is (= :tool-input (:type (first parts))))
      (is (= "load_skill" (:function (first parts))))
      (is (= ["sql-dialect-postgresql"] (get-in (first parts) [:arguments :ids])))
      (is (= :tool-output (:type (second parts))))
      (is (str/includes? (get-in (second parts) [:result :output]) "PostgreSQL"))
      (testing "the tool-input and tool-output share an id"
        (is (= (:id (first parts)) (:id (second parts)))))))
  (testing "resolves a raw driver name through driver/llm-sql-dialect-resource"
    ;; the FE sends the driver name (`postgres`), not the dialect file's name (`postgresql`)
    (let [parts (skills/dialect-preload-parts "postgres")]
      (is (= ["sql-dialect-postgresql"] (get-in (first parts) [:arguments :ids])))))
  (testing "the result opens with a note that names the dialect and the engine as given, then the dialect body"
    (let [output (get-in (skills/dialect-preload-parts "postgres") [1 :result :output])
          body   (:body (skills/dialect-skill "postgres"))]
      (is (str/starts-with? output "SQL rules for the **postgresql** SQL dialect, which the **postgres** engine uses."))
      (is (str/includes? output "a database whose engine uses this dialect"))
      (is (str/ends-with? output body))
      (testing "the note does not say where the user is: later turns replay it wherever the user is then"
        (is (not (str/includes? output "is in the SQL editor"))))))
  (testing "an engine that shares another engine's dialect file gets a note that names both"
    ;; `:sparksql` resolves to databricks.md (modules/drivers/sparksql/src/metabase/driver/sparksql.clj). The
    ;; sparksql driver is not on the test classpath, so stub its resolution.
    (mt/with-dynamic-fn-redefs [skills/engine->dialect (fn [engine] (get {"sparksql" "databricks"} engine))]
      (let [[input output] (skills/dialect-preload-parts "sparksql")]
        (is (= ["sql-dialect-databricks"] (get-in input [:arguments :ids])))
        (is (str/starts-with? (get-in output [:result :output])
                              "SQL rules for the **databricks** SQL dialect, which the **sparksql** engine uses.")))))
  (testing "a bare dialect name resolves from the registry without touching the driver system"
    (mt/with-dynamic-fn-redefs [skills/engine->dialect
                                (fn [engine]
                                  (throw (ex-info "driver lookup should not run" {:engine engine})))]
      (is (= ["sql-dialect-postgresql"]
             (get-in (first (skills/dialect-preload-parts "postgresql")) [:arguments :ids])))))
  (testing "returns empty when no dialect is given"
    (is (= [] (skills/dialect-preload-parts nil))))
  (testing "returns empty when the dialect has no registered skill"
    (is (= [] (skills/dialect-preload-parts "nonexistent-engine")))))

(defn- section-between
  "Return the text of `s` from the first occurrence of `start` up to but excluding `end`."
  [s start end]
  (let [from (str/index-of s start)
        to   (some->> from (str/index-of s end))]
    (when (and from to)
      (subs s from to))))

(deftest ^:parallel construct-notebook-query-filter-guidance-in-sync-test
  (testing (str "the `construct_notebook_query` tool prompt and construct-notebook-query skills\n"
                "give identical filter guidance")
    (let [tool-prompt (slurp (io/resource "metabot/prompts/tools/construct_notebook_query.md"))
          core        (:body (skills/get-skill :construct-notebook-query-core))
          operators   (:body (skills/get-skill :construct-notebook-query-operators))]
      (doseq [[start end] [["Use one entry per filter condition." "Aggregation (on a field, plus `count`):"]
                           ["Editing an existing query" "Anti-hallucination:"]]
              :let [section (section-between tool-prompt start end)]]
        (testing start
          (is (some? section))
          (is (= section (section-between core start end)))))
      (testing "`and` operator entry"
        (let [line (first (filter #(str/starts-with? % "- `[\"and\"") (str/split-lines tool-prompt)))]
          (is (some? line))
          (is (str/includes? operators line)))))))

(deftest ^:parallel construct-skill-split-keeps-the-rules-test
  (let [body (fn [skill-id] (str (:body (skills/get-skill skill-id))))
        core (body :construct-notebook-query-core)]
    (testing "core says to look for a defined metric or measure directly after the ratio example"
      (let [after-ratio (section-between core "- `[\"/\", " "A field of a related table")]
        (is (some? after-ratio))
        (is (str/includes? (str after-ratio) "look for a metric or measure that defines it"))))
    (testing "core says how the column of `distinct` is named"
      (is (str/includes? core "the number of different values. Its column is named `count`.")))
    (testing "core does not explain the arguments of the Slack and document tools"
      (is (not (re-find #"(?i)slack" core)))
      (is (not (str/includes? core "document_construct_model_chart"))))
    (doseq [[skill-id headings] {:construct-notebook-query-joins   ["## Expressions"
                                                                    "## Joins (explicit)"
                                                                    "## Implicit joins"
                                                                    "## Multi-stage queries"
                                                                    "## Rates and ratios (numerator ÷ denominator)"]
                                 :construct-notebook-query-metrics ["## Saved questions and models (`source-card`)"
                                                                    "## Metrics"
                                                                    "## Using measures and segments"]}]
      (testing skill-id
        (is (= headings
               (filter #(str/starts-with? % "## ") (str/split-lines (body skill-id)))))))))
