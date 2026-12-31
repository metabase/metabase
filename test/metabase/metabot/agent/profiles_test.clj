(ns metabase.metabot.agent.profiles-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.metabot.agent.messages :as messages]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.schema :as self.schema]
   [metabase.metabot.skills :as skills]
   [metabase.metabot.tools :as tools]
   [metabase.metabot.tools.legacy :as tools.legacy]
   [metabase.search.entity-retrieval.core :as entity-retrieval]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]))

(deftest get-profile-test
  ;; The declaration, not the var's metadata: a converted tool is a record and carries none.
  (letfn [(tool-names [profile]
            (set (map #(:name (tools.legacy/declaration-of %)) (:tools profile))))]
    (testing "retrieves embedding_next profile"
      (let [profile (profiles/get-profile :embedding_next)]
        (is (some? profile))
        (is (= :embedding_next (:name profile)))
        (is (= 20 (:max-iterations profile)))
        (is (vector? (:tools profile)))
        (is (contains? (tool-names profile) "construct_notebook_query"))
        (is (contains? (tool-names profile) "search"))
        (is (contains? (tool-names profile) "create_chart"))
        (is (contains? (tool-names profile) "edit_chart"))))
    (testing "retrieves internal profile"
      (let [profile (profiles/get-profile :internal)]
        (is (some? profile))
        (is (= :internal (:name profile)))
        (is (= 20 (:max-iterations profile)))
        (is (vector? (:tools profile)))
        ;; Should have more tools than embedding_next profile
        (is (> (count (:tools profile)) 5))
        (is (contains? (tool-names profile) "search"))
        (is (contains? (tool-names profile) "create_sql_query"))
        (is (contains? (tool-names profile) "create_chart"))))
    (testing "retrieves sql profile"
      (let [profile (profiles/get-profile :sql)]
        (is (=? {:name :sql
                 :max-iterations int?
                 :required-tool-call? true}
                profile))
        (is (contains? (tool-names profile) "search"))
        (is (contains? (tool-names profile) "create_sql_query"))))
    (testing "retrieves nlq profile"
      (let [profile (profiles/get-profile :nlq)]
        (is (some? profile))
        ;; the :name stays :nlq even when redirected to the fallback, so telemetry/recents are unaffected
        (is (= :nlq (:name profile)))
        (is (= 20 (:max-iterations profile)))
        ;; In tests the library index can't answer, so :nlq is transparently served the general-search
        ;; fallback; the curated/fallback swap by availability is covered by nlq-data-discovery-fallback-test.
        (is (contains? (tool-names profile) "search"))
        (is (not (contains? (tool-names profile) "retrieve_library_entities")))
        (is (contains? (tool-names profile) "construct_notebook_query"))))
    (testing "retrieves slackbot profile"
      (let [profile (profiles/get-profile :slackbot)]
        (is (some? profile))
        (is (= :slackbot (:name profile)))
        (is (= 20 (:max-iterations profile)))
        (is (vector? (:tools profile)))
        (is (contains? (tool-names profile) "search"))
        (is (contains? (tool-names profile) "construct_notebook_query"))
        (is (contains? (tool-names profile) "static_viz"))
        (is (contains? (tool-names profile) "create_alert"))
        (is (contains? (tool-names profile) "create_dashboard_subscription"))))
    (testing "returns nil for unknown profile"
      (is (nil? (profiles/get-profile :unknown-profile))))
    (testing "profile-registered? distinguishes registered profiles from unknown ones"
      (is (true? (profiles/profile-registered? :embedding_next)))
      (is (true? (profiles/profile-registered? :explorations)))
      (is (false? (profiles/profile-registered? :unknown-profile))))
    (testing "profile-available? also needs an eval instance for an eval-only profile"
      (is (= {:internal true, :internal-sql false, :unknown-profile false}
             (into {} (for [p [:internal :internal-sql :unknown-profile]] [p (boolean (profiles/profile-available? p))]))))
      (mt/with-temp-env-var-value! [mb-metabot-eval-profiles-enabled true]
        (is (true? (boolean (profiles/profile-available? :internal-sql))))))
    (testing "usage-logged-profile-ids leaves out the profiles with :usage-log? false"
      (let [ids (profiles/usage-logged-profile-ids)]
        (is (contains? ids :nlq))
        (is (not-any? ids [:internal-sql :nlq-fallback]))))
    (testing "all profiles have required keys"
      (doseq [profile-id [:embedding_next :internal :internal-sql :sql :nlq :slackbot]]
        (let [profile (profiles/get-profile profile-id)]
          (is (= profile-id (:name profile)))
          (is (contains? profile :model))
          (is (contains? profile :max-iterations))
          (is (contains? profile :tools))
          (is (every? var? (:tools profile))))))))

(deftest get-profile-respects-provider-setting-test
  (testing "model reflects llm-metabot-provider setting"
    (mt/with-temporary-setting-values [llm-metabot-provider "openai/gpt-4.1-mini"]
      (is (= "openai/gpt-4.1-mini" (:model (profiles/get-profile :internal)))))
    (mt/with-temporary-setting-values [llm-metabot-provider "openrouter/google/gemini-2.5-flash"]
      (is (= "openrouter/google/gemini-2.5-flash" (:model (profiles/get-profile :embedding_next)))))))

(deftest get-tools-for-profile-excludes-capability-gated-tools-test
  (binding [scope/*current-user-scope* api-scope/unrestricted]
    (testing "empty capabilities excludes capability-gated tools but includes ungated tools"
      (let [tools (profiles/get-tools-for-profile :internal [])]
        ;; Ungated tools should always be available
        (is (contains? tools "search"))
        (is (contains? tools "create_autogenerated_dashboard"))
        ;; Capability-gated tools should be excluded
        (is (not (contains? tools "create_sql_query")))))))

(deftest get-tools-for-profile-includes-capability-gated-tools-test
  (binding [scope/*current-user-scope* api-scope/unrestricted]
    (testing "providing a capability includes tools gated by that capability"
      (let [tools (profiles/get-tools-for-profile :internal [:permission-write-sql-queries])]
        (is (contains? tools "create_sql_query"))))))

(deftest get-tools-for-profile-string-capabilities-test
  (binding [scope/*current-user-scope* api-scope/unrestricted]
    (testing "capabilities as strings (as sent by the API / benchmark client)"
      (testing "NLQ-only capabilities should exclude SQL tools but include ungated tools"
        (let [;; This is what the NLQ benchmark actually sends via the API:
              nlq-capabilities ["permission:save_questions"]
              tools (profiles/get-tools-for-profile :internal nlq-capabilities)]
          (is (contains? tools "search") "search should always be available")
          (is (contains? tools "construct_notebook_query") "notebook queries should be available")
          (is (contains? tools "read_resource") "read_resource should always be available")
          (is (not (contains? tools "create_sql_query"))
              "create_sql_query should NOT be available without permission:write_sql_queries")
          (is (not (contains? tools "edit_sql_query"))
              "edit_sql_query should NOT be available without permission:write_sql_queries")
          (is (not (contains? tools "replace_sql_query"))
              "replace_sql_query should NOT be available without permission:write_sql_queries")))
      (testing "full capabilities including SQL write permission should include SQL tools"
        (let [full-capabilities ["permission:save_questions"
                                 "permission:write_sql_queries"]
              tools (profiles/get-tools-for-profile :internal full-capabilities)]
          (is (contains? tools "search"))
          (is (contains? tools "construct_notebook_query"))
          (is (contains? tools "create_sql_query")
              "create_sql_query should be available with permission:write_sql_queries")
          (is (contains? tools "edit_sql_query")
              "edit_sql_query should be available with permission:write_sql_queries")
          (is (contains? tools "replace_sql_query")
              "replace_sql_query should be available with permission:write_sql_queries")))
      (testing "empty capabilities should exclude all capability-gated tools"
        (let [tools (profiles/get-tools-for-profile :internal [])]
          (is (contains? tools "search") "ungated tools should remain")
          (is (not (contains? tools "create_sql_query"))
              "SQL tools should be gated by permission:write_sql_queries"))))))

(deftest embedding-next-matches-nlq-tools-test
  (testing "NLQ profiles add run_query and write_dashboard to embedding_next's tools"
    (let [tool-names (fn [profile] (set (map #(:name (tools.legacy/declaration-of %)) (:tools profile))))
          embedding  (tool-names (profiles/get-profile :embedding_next))
          fallback   (tool-names (profiles/get-profile :nlq-fallback))
          ;; force the curated nlq (no redirect) — get-profile :nlq otherwise falls back when the index can't answer
          curated    (mt/with-dynamic-fn-redefs [entity-retrieval/entity-retrieval-available? (constantly true)]
                       (tool-names (profiles/get-profile :nlq)))]
      ;; the fallback profile is embedding_next's discovery surface (general `search`)
      (is (= fallback (conj embedding "run_query" "write_dashboard")))
      ;; the curated profile is the same set with retrieve_library_entities in place of `search`
      (is (= curated (-> embedding (disj "search") (conj "retrieve_library_entities" "run_query" "write_dashboard"))))))
  (binding [scope/*current-user-scope* api-scope/unrestricted]
    (testing "ungated tools are available with empty capabilities"
      (let [tools (profiles/get-tools-for-profile :embedding_next [])]
        (is (contains? tools "search"))
        (is (contains? tools "construct_notebook_query"))))))

(deftest run-query-offered-in-nlq-profiles-test
  (testing "with query execution on, an NLQ user gets run_query in both NLQ profiles and not in embedding"
    (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
      (binding [scope/*current-user-scope* (scope/user-metabot-perms->scopes {:permission/metabot     :yes
                                                                              :permission/metabot-nlq :yes})]
        (is (= {:nlq true, :nlq-fallback true, :embedding_next false}
               (into {}
                     (for [profile-id [:nlq :nlq-fallback :embedding_next]]
                       [profile-id (contains? (profiles/get-tools-for-profile profile-id []) "run_query")]))))))))

(deftest internal-sql-profile-test
  (let [tool-names (fn [profile] (set (map #(:name (tools.legacy/declaration-of %)) (:tools profile))))]
    (testing "internal-sql is internal without the notebook builder or the dashboard card runner"
      (let [internal     (profiles/get-profile :internal)
            internal-sql (profiles/get-profile :internal-sql)]
        (is (= :internal-sql (:name internal-sql)))
        (is (= "internal_v2.selmer" (:prompt-template internal)))
        (is (= "internal.selmer" (:prompt-template internal-sql)))
        (is (= (disj (tool-names internal) "construct_notebook_query" "run_dashboard_card")
               (tool-names internal-sql)))))
    (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
      (binding [scope/*current-user-scope* api-scope/unrestricted]
        (testing "with SQL write permission it offers SQL, run_query and load_skill, and no notebook builder"
          (let [tools (profiles/get-tools-for-profile :internal-sql ["permission:save_questions"
                                                                     "permission:write_sql_queries"])]
            (is (= #{"search" "read_resource" "load_skill" "create_sql_query" "run_query"}
                   (into #{} (filter #{"search" "read_resource" "load_skill" "create_sql_query" "run_query"
                                       "construct_notebook_query"})
                         (keys tools))))))
        (testing "without SQL write permission it offers no SQL tools either"
          (let [tools (profiles/get-tools-for-profile :internal-sql ["permission:save_questions"])]
            (is (not (contains? tools "create_sql_query")))
            (is (not (contains? tools "construct_notebook_query")))))))))

(deftest internal-sql-profile-needs-only-the-sql-permission-test
  (testing "a user with Metabot's SQL permission and no NLQ permission can write SQL and run it"
    (let [perms (assoc scope/perm-type-defaults
                       :permission/metabot                :yes
                       :permission/metabot-sql-generation :yes)]
      (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
        (binding [scope/*current-user-metabot-permissions* perms
                  scope/*current-user-scope*               (scope/user-metabot-perms->scopes perms)]
          (is (=? {"create_sql_query" some?, "run_query" some?}
                  (profiles/get-tools-for-profile :internal-sql ["permission:write_sql_queries"]))))))))

(deftest sql-profile-offers-snippet-tools-with-sql-generation-test
  (testing "the :sql profile offers the snippet tools only to a user with Metabot's SQL generation permission"
    (let [snippet-tools #{"list_snippets" "get_snippet_details"}
          offered       (fn [perms]
                          (binding [scope/*current-user-scope* (scope/user-metabot-perms->scopes perms)]
                            (into #{} (filter snippet-tools) (keys (profiles/get-tools-for-profile :sql [])))))]
      (is (= snippet-tools (offered scope/all-yes-permissions)))
      (is (= #{} (offered (assoc scope/all-yes-permissions :permission/metabot-sql-generation :no)))))))

(deftest nlq-data-discovery-fallback-test
  (testing "the :nlq profile always keeps a data-discovery tool, swapping by index availability"
    (binding [scope/*current-user-scope* api-scope/unrestricted]
      (testing "entity retrieval AVAILABLE -> curated library tool, no general-search fallback"
        (mt/with-dynamic-fn-redefs [entity-retrieval/entity-retrieval-available? (constantly true)]
          (let [tools (profiles/get-tools-for-profile :nlq [])]
            (is (contains? tools "retrieve_library_entities")
                "the curated library tool is offered when the index can serve queries")
            (is (not (contains? tools "search"))
                "the general-search fallback is filtered out when the library is available")
            (is (contains? tools "construct_notebook_query")))))
      (testing "entity retrieval UNAVAILABLE -> general-search fallback, no curated library tool"
        (mt/with-dynamic-fn-redefs [entity-retrieval/entity-retrieval-available? (constantly false)]
          (let [tools (profiles/get-tools-for-profile :nlq [])]
            (is (not (contains? tools "retrieve_library_entities"))
                "the curated library tool is gated out when the index can't serve queries")
            (is (contains? tools "search")
                "the general-search fallback keeps the agent from having zero discovery tools")
            (is (contains? tools "construct_notebook_query"))))))))

(deftest terminal-tools-test
  (testing "the :sql profile marks its SQL write tools AND clarification terminal"
    (is (= #{"create_sql_query" "edit_sql_query" "replace_sql_query" "ask_for_sql_clarification"}
           (:terminal-tools (profiles/get-profile :sql)))))
  (testing "the document profile ends the turn on a constructed chart, not on schema collection"
    (is (= #{"document_construct_model_chart" "document_construct_sql_chart"}
           (:terminal-tools (profiles/get-profile :document-generate-content)))))
  (testing "terminality is per-profile — profiles that share these tools don't inherit it"
    (is (nil? (:terminal-tools (profiles/get-profile :internal))))
    (is (nil? (:terminal-tools (profiles/get-profile :nlq))))))

(deftest register-profile-validation-test
  (let [base {:name            :scratch
              :prompt-template "internal.selmer"
              :max-iterations  10
              :tools           [#'tools/read-resource-tool]}]
    (testing "rejects :always-on-skills that don't resolve to a registered skill"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown always-on skill"
                            (#'profiles/register-profile!
                             (assoc base :always-on-skills [:no-such-skill])))))
    (testing "rejects :terminal-tools the profile does not expose"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"terminal tools it does not expose"
                            (#'profiles/register-profile!
                             (assoc base :terminal-tools #{"nonexistent_tool"})))))
    (testing "rejects :skills? false combined with :always-on-skills"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"disables skills but lists"
                            (#'profiles/register-profile!
                             (assoc base :skills? false :always-on-skills [:read-resource])))))
    (testing "rejects :skills? false combined with a :skill-dir"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"disables skills but has a :skill-dir"
                            (#'profiles/register-profile!
                             (assoc base :skills? false :skill-dir "metabot/profile_skills/own")))))
    (testing "a profile that fails a check does not change the skill registry"
      (let [registry @@#'skills/*skills]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"terminal tools it does not expose"
                              (#'profiles/register-profile!
                               (assoc base
                                      :skill-dir      "metabot/profile_skills/own"
                                      :terminal-tools #{"nonexistent_tool"}))))
        (is (= registry @@#'skills/*skills))
        (is (nil? (skills/get-skill :scratch-profile-skill)))))
    (testing "a profile can inline one of its own skills"
      (let [skill-registry   @@#'skills/*skills
            profile-registry @@#'profiles/*profiles]
        (try
          (#'profiles/register-profile! (assoc base
                                               :skill-dir        "metabot/profile_skills/own"
                                               :always-on-skills [:scratch-profile-skill]))
          (is (= [:scratch] (:profiles (skills/get-skill :scratch-profile-skill))))
          (finally
            (reset! @#'skills/*skills skill-registry)
            (reset! @#'profiles/*profiles profile-registry)))))
    (testing "needs exactly one of :prompt-template and :prompt-resource"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exactly one of :prompt-template and :prompt-resource"
                            (#'profiles/register-profile!
                             (assoc base :prompt-resource "metabot/prompts/system/internal.selmer"))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exactly one of :prompt-template and :prompt-resource"
                            (#'profiles/register-profile! (dissoc base :prompt-template)))))))

(deftest register-profile-rejects-skills-false-with-sql-tools-test
  (testing "a profile that can send the SQL dialect preload cannot opt out of load_skill"
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"disables skills but has SQL-writing tools"
                            (#'profiles/register-profile!
                             {:name            :scratch-sql-no-skills
                              :prompt-template "internal.selmer"
                              :max-iterations  10
                              :skills?         false
                              :tools           [#'tools/create-sql-query-tool]})))
      (finally
        ;; Without the check the profile registers; keep it out of the shared registry.
        (swap! @#'profiles/*profiles dissoc :scratch-sql-no-skills)))))

(deftest load-skill-declared-whenever-a-dialect-can-be-sent-test
  (let [profile      {:name            :t
                      :prompt-template "internal.selmer"
                      :max-iterations  1
                      :tools           [#'tools/create-sql-query-tool]}
        capabilities ["permission:write_sql_queries"]
        context      {:user_is_viewing [{:type       "adhoc"
                                         :sql_engine "postgres"
                                         :query      {:type "native" :database 1 :native {:query "SELECT 1"}}}]}]
    (binding [scope/*current-user-scope* api-scope/unrestricted]
      (mt/with-dynamic-fn-redefs [skills/build-skill-manifest (constantly {:always-on [] :catalog []})]
        (testing "a SQL-writing tool declares load_skill even when no skill is left to list"
          (let [tools (profiles/profile->tools profile capabilities)]
            (is (contains? tools "load_skill"))
            (is (seq (messages/dialect-preload context tools nil))
                "premise: these tools send the dialect preload, a synthetic load_skill call")))
        (testing "`:skills? false` still never gets load_skill"
          (is (not (contains? (profiles/profile->tools (assoc profile :skills? false) capabilities)
                              "load_skill"))))))))

(deftest internal-sql-only-user-keeps-load-skill-and-dialect-test
  (testing "a user with only Metabot's SQL permission keeps load_skill for the dialect preload"
    (let [perms   (assoc scope/perm-type-defaults
                         :permission/metabot-sql-generation :yes)
          context {:user_is_viewing [{:type       "adhoc"
                                      :sql_engine "postgres"
                                      :query      {:type "native" :database 1 :native {:query "SELECT 1"}}}]}]
      (binding [scope/*current-user-metabot-permissions* perms
                scope/*current-user-scope*               (scope/user-metabot-perms->scopes perms)]
        (let [tools (profiles/get-tools-for-profile :internal ["permission:write_sql_queries"])]
          (is (contains? tools "create_sql_query") "premise: the user can write SQL")
          (is (contains? tools "load_skill"))
          (is (seq (messages/dialect-preload context tools nil))))))))

(deftest base-permission-user-has-no-load-skill-test
  (testing "with only the always-granted scopes, no skill is left, so load_skill is not declared"
    (binding [scope/*current-user-scope* scope/always-granted-scopes]
      (doseq [profile-id [:internal :embedding_next]]
        (testing profile-id
          (let [tools (profiles/get-tools-for-profile profile-id [])]
            (is (contains? tools "read_resource"))
            (is (contains? tools "search"))
            (is (not (contains? tools "load_skill")))))))))

(deftest embedded-user-without-nlq-has-no-load-skill-test
  (testing "An embedded user without the notebook query permission can edit a chart and has no `load_skill`."
    (let [perms (assoc scope/perm-type-defaults
                       :permission/metabot             :yes
                       :permission/metabot-other-tools :yes)]
      (binding [scope/*current-user-metabot-permissions* perms
                scope/*current-user-scope*               (scope/user-metabot-perms->scopes perms)]
        (let [tools (profiles/get-tools-for-profile :embedding_next [])]
          (is (contains? tools "edit_chart"))
          (is (not (contains? tools "load_skill"))))))))

(defn- skill-texts
  "What the model of a user with every Metabot permission reads in `profile`.

  `:texts` holds the system prompt and the tool declarations, without `load_skill`. `:skill-ids` holds the IDs of the
  skills that the prompt lists or includes."
  [profile]
  (let [capabilities ["frontend:navigate_user_v1" "permission:save_questions" "permission:write_sql_queries"]]
    (binding [scope/*current-user-scope*               api-scope/unrestricted
              scope/*current-user-metabot-permissions* (update-vals scope/perm-type-defaults (constantly :yes))
              scope/*current-user-capabilities*        capabilities]
      (let [profile-tools               (profiles/profile->tools profile capabilities)
            entries                     (tools/->entries (vals profile-tools) (atom nil) nil (:name profile))
            {:keys [always-on catalog]} (skills/build-skill-manifest profile (keys profile-tools) capabilities)]
        {:texts     {:system-prompt (:content (messages/build-system-message {} profile profile-tools))
                     ;; `load_skill` is left out: its argument description has a skill ID only as an example.
                     ;; JSON writes a line break as `\n`. Without the replacement, `names-skill?` reads its `n` as a
                     ;; part of the next word. The same applies to `\r` and `\t`.
                     :tools         (-> (map self.schema/tool-function (vals (dissoc entries "load_skill")))
                                        json/encode
                                        (str/replace #"\\[nrt]" " "))}
         :skill-ids (into #{} (map (comp name :id)) (concat always-on catalog))}))))

(defn- names-skill?
  "Whether `text` has the whole `skill-id`, and not only as a part of a longer name."
  [text skill-id]
  (boolean (re-find (re-pattern (str "(?<![\\w-])" skill-id "(?![\\w-])")) text)))

(deftest edit-chart-skill-is-gone-test
  (testing "The skill `edit-chart` does not exist."
    (is (nil? (skills/get-skill :edit-chart))))
  (testing "No profile names the skill `edit-chart`."
    ;; The registry, and not `get-profile`, because `get-profile` can serve `:nlq` with the prompt of `:nlq-fallback`.
    (doseq [[profile-id profile] @@#'profiles/*profiles
            [part text]          (:texts (skill-texts profile))]
      (testing [profile-id part]
        (is (not (names-skill? text "edit-chart")))))))

(deftest texts-name-only-skills-of-the-profile-test
  (testing "The prompt and the tools of a profile name only skills that the profile lists or includes."
    ;; Only registered skills. A text that names a deleted skill needs its own check, as in
    ;; `edit-chart-skill-is-gone-test`.
    (let [all-ids (map (comp name :id) (skills/all-skills))]
      (doseq [[profile-id profile] @@#'profiles/*profiles
              :let                 [{:keys [texts skill-ids]} (skill-texts profile)]
              [part text]          texts]
        (testing [profile-id part]
          (is (= []
                 (filterv #(and (names-skill? text %) (not (skill-ids %))) all-ids))))))))

(deftest explorations-profile-disables-skills-test
  (binding [scope/*current-user-scope* api-scope/unrestricted]
    (testing "explorations opts out of skills, so load_skill is not injected"
      (let [profile (profiles/get-profile :explorations)
            tools   (profiles/profile->tools profile [])]
        (is (false? (:skills? profile)))
        (is (contains? tools "read_resource"))
        (is (not (contains? tools "load_skill")))))
    (testing "with a tool that matches a skill, `:skills? false` still injects no load_skill"
      (let [profile (assoc (profiles/get-profile :explorations)
                           :tools [#'tools/read-resource-tool #'tools/construct-notebook-query-tool])
            tools   (profiles/profile->tools profile [])]
        (is (contains? tools "construct_notebook_query")
            "precondition: construct_notebook_query is active (would otherwise match a skill)")
        (is (not (contains? tools "load_skill")))))))

(deftest ^:parallel every-tool-is-in-a-profile-test
  (testing "every tool is in a profile"
    ;; `profile->tools` adds load_skill to every profile that has skills
    (let [offered (into #{#'tools/load-skill-tool} (mapcat :tools) (vals @@#'profiles/*profiles))]
      (is (= #{}
             (into #{}
                   (comp (filter #(mr/validate @#'profiles/tool-var-schema %))
                         (remove offered))
                   (vals (ns-publics 'metabase.metabot.tools))))))))

;;; ──────────────────────────────────────────────────────────────────
;;; Profile permission checks
;;; ──────────────────────────────────────────────────────────────────

(deftest check-profile-access-test
  (let [check! #(profiles/check-profile-access! %1 %2 nil)]
    (testing "base metabot permission"
      (testing "metabot :no blocks any profile"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :internal {:permission/metabot :no})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :sql {:permission/metabot :no})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :slackbot {:permission/metabot :no})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :embedding_next {:permission/metabot :no}))))
      (testing "the 403 has an error code, so the API sends it as JSON with its message"
        (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                                      (check! :slackbot {:permission/metabot :no})))]
          (is (= {:status-code 403 :type :metabot/permission-denied :error-code "permission_denied"} (ex-data e)))))
      (testing "metabot :yes allows non-gated profiles"
        (is (nil? (check! :internal {:permission/metabot :yes})))
        (is (nil? (check! :slackbot {:permission/metabot :yes})))
        (is (nil? (check! :embedding_next {:permission/metabot :yes})))))
    (testing "profile-specific permissions (with metabot :yes)"
      (testing "sql profile"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :sql {:permission/metabot :yes :permission/metabot-sql-generation :no})))
        (is (nil? (check! :sql {:permission/metabot :yes :permission/metabot-sql-generation :yes}))))
      (testing "nlq profile"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :nlq {:permission/metabot :yes :permission/metabot-nlq :no})))
        (is (nil? (check! :nlq {:permission/metabot :yes :permission/metabot-nlq :yes}))))
      (testing "document-generate-content profile"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :document-generate-content {:permission/metabot :yes :permission/metabot-other-tools :no})))
        (is (nil? (check! :document-generate-content {:permission/metabot :yes :permission/metabot-other-tools :yes}))))
      (testing "nlq-fallback profile (the same gate as nlq, for a request that names it)"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :nlq-fallback {:permission/metabot :yes :permission/metabot-nlq :no})))
        (is (nil? (check! :nlq-fallback {:permission/metabot :yes :permission/metabot-nlq :yes}))))
      (testing "explorations profile (gated on NLQ permission)"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :explorations {:permission/metabot :yes :permission/metabot-nlq :no})))
        (is (nil? (check! :explorations {:permission/metabot :yes :permission/metabot-nlq :yes})))))))

(deftest eval-only-profile-needs-an-eval-instance-test
  (let [check!  #(profiles/check-profile-access! %1 %2 nil)
        sql-yes {:permission/metabot :yes :permission/metabot-sql-generation :yes}]
    (testing "without the eval setting, internal-sql is refused as an unknown profile, even with every permission"
      (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Unknown profile$" (check! :internal-sql sql-yes)))]
        (is (= {:status-code 400 :profile-id :internal-sql} (ex-data e)))))
    (testing "on an eval instance it needs the SQL generation permission, as before"
      (mt/with-temp-env-var-value! [mb-metabot-eval-profiles-enabled true]
        (is (nil? (check! :internal-sql sql-yes)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"permission"
                              (check! :internal-sql {:permission/metabot :yes :permission/metabot-sql-generation :no})))))
    (testing "the setting changes nothing for a profile the product offers"
      (is (nil? (check! :internal {:permission/metabot :yes}))))))
