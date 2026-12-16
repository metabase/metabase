(ns metabase.metabot.tools.recoverable.pipeline-test
  "Guards the one gap `with-pipeline-errors` cannot close by itself.

  The converter maps a pipeline `:error` code onto a declaration by name. A code with no declaration
  is not converted, so it becomes `:internal` and the model never reads the pipeline's message. That
  happens silently, and only in production. This test reads the pipeline's own sources and fails
  while the gap is still cheap to close."
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.test-util :as lib.tu]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.recovery-hints :as v2-hints]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools.construct :as construct]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.metabot.tools.legacy :as tools.legacy]
   [metabase.metabot.tools.recoverable.pipeline :as pipeline]
   [metabase.metabot.tools.recovery-hints :as v1-hints]
   [metabase.metabot.tools.resources :as resources]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(def ^:private pipeline-sources
  "The namespaces that raise representations-pipeline errors, as classpath resource paths.

  Listed rather than globbed: a glob would quietly stop covering a file that moved, which is the
  exact failure this test exists to catch."
  ["metabase/agent_lib/representations.clj"
   "metabase/agent_lib/representations/repair.clj"
   "metabase/agent_lib/representations/resolve.clj"
   "metabase/metabot/tools/construct.clj"
   "metabase/serialization/protocol/mp.clj"
   "metabase/serialization/resolve.clj"])

(def ^:private error-code-pattern
  "Matches `:error :some-code` in ex-data, which is how the pipeline tags an error for its caller."
  #":error\s+:([a-z0-9][a-z0-9-]*)")

(defn- codes-in-source
  [path]
  (let [resource (io/resource path)]
    (is (some? resource) (str "pipeline source " path " is not on the classpath — has it moved?"))
    (when resource
      (into #{} (map (comp keyword second)) (re-seq error-code-pattern (slurp resource))))))

(defn- pipeline-codes
  []
  (into #{} (mapcat codes-in-source) pipeline-sources))

(def ^:private declaration-ns
  "Where the declarations live. A literal, and self-guarding: if the namespace is renamed without
  this following, [[declared-codes]] comes back empty and the first test below fails naming every
  code as missing."
  "metabase.metabot.tools.recoverable.pipeline")

(defn- declared-codes
  []
  (into #{}
        (comp (filter #(= declaration-ns (namespace %)))
              (map (comp keyword name)))
        (keys (tools.error/recoverables))))

(deftest every-pipeline-error-code-has-a-declaration-test
  (let [missing (set/difference (pipeline-codes) (declared-codes))]
    (is (empty? missing)
        (str "These representations-pipeline :error codes have no declaration in "
             "metabase.metabot.tools.recoverable.pipeline, so `tools.core/with-pipeline-errors` "
             "will not convert them, and the agent will read a fixed sentence instead of what went wrong: "
             (pr-str (sort missing))
             ". Add a `defpipeline-error` for each, or decide it really is unrecoverable and say so "
             "in a comment there."))))

(deftest no-stale-declarations-test
  (testing "a declaration for a code the pipeline no longer raises is dead text that nobody will
           notice has drifted"
    (let [stale (set/difference (declared-codes) (pipeline-codes))]
      (is (empty? stale)
          (str "These declarations in metabase.metabot.tools.recoverable.pipeline match no `:error` "
               "code in the pipeline sources: " (pr-str (sort stale))
               ". Remove them, or add the source file that raises them to `pipeline-sources`.")))))

(deftest the-scan-finds-something-test
  (testing "a regex that stopped matching would make both tests above pass vacuously"
    (is (< 20 (count (pipeline-codes))))
    (is (contains? (pipeline-codes) :unknown-table))))

(def ^:private pipeline-payloads
  "Payloads that reach every branch of the v1 recovery text.

  [[metabase.metabot.tools.recoverable.pipeline/uri-in-source-table!]] and the Agent API's hint for the same code
  pick their sentence by `:entity-type`. The card hints need `:source-card` and `:source-card-type`, and the
  structural hint reads `:paths` in Metabot and `:humanized` in the Agent API."
  (concat
   (for [entity-type [nil "metric" "question" "model" "card" "table"]]
     (cond-> {:message "Query failed."}
       entity-type (assoc :entity-type entity-type :entity-id 1)))
   (for [card-type ["model" "question"]]
     {:message "Query failed." :source-card 12 :source-card-type card-type})
   [{:message "Invalid query."
     :paths "stages[0].filters[0]: invalid type"
     :humanized {"stages" [{"filters" ["invalid type"]}]}}]))

(defn- v1-recovery-steps
  "Each Metabot recovery step paired with its pipeline error code."
  []
  (for [[code {:keys [build-fn]}] (tools.error/recoverables)
        :when   (= declaration-ns (namespace code))
        payload pipeline-payloads
        step    (:recovery (build-fn payload))]
    [code step]))

(defn- v1-recovery-texts
  "Every recovery sentence that Metabot or the Agent API can send for a pipeline error.

  Metabot's are the steps that its pipeline declarations build, and the Agent API's are the hints that it appends."
  []
  (concat
   (map (comp :text second) (v1-recovery-steps))
   (for [code    (pipeline-codes)
         payload pipeline-payloads
         :let    [hint (v1-hints/recovery-hint (assoc payload :error code))]
         :when   hint]
     hint)))

(defn- mcp-vocabulary
  "The part of `text` that only MCP v2's recovery text uses, or nil.

  That is the `browse_data` or `get_content` tool, or a sentence that mentions a numeric id with `source-table:` or
  `source-card:`. A `<numeric id>` placeholder inside a `metabase://` resource URI only names the resource to read,
  so it doesn't count."
  [text]
  (or (re-find #"browse_data|get_content" text)
      (some #(when (and (re-find #"(?i)\bnumeric\b" %) (re-find #"source-(table|card)" %)) %)
            (str/split (str/replace text #"metabase://[^\s`]*<numeric id>" "") #"(?<=\.)\s+"))))

(deftest ^:parallel v1-recovery-text-keeps-to-v1-vocabulary-test
  (testing "Metabot and the Agent API write portable FKs and entity_ids, so a recovery sentence that names
           `browse_data` or `get_content` or asks for a numeric id would send their agent the wrong way"
    (doseq [text (v1-recovery-texts)]
      (is (nil? (mcp-vocabulary text)) text))))

(deftest ^:parallel v1-recovery-steps-use-v1-tools-test
  (let [tool-names (into #{}
                         (map (comp :name tools.legacy/declaration-of))
                         (mapcat :tools (vals @@#'profiles/*profiles)))]
    (is (seq tool-names))
    (doseq [[code {:keys [uses]}] (distinct (v1-recovery-steps))]
      (is (set/subset? uses tool-names)
          (str code " uses tools unavailable to Metabot: " (pr-str (set/difference uses tool-names)))))))

(deftest ^:parallel payload-dependent-recovery-text-is-checked-test
  (testing "the payloads reach the card and structural branches on both surfaces, so the vocabulary check
           above reads their text"
    (doseq [[code fragments] {:column-not-returned           ["metabase://model/12" "metabase://question/12"]
                              :unexportable-fk               ["metabase://model/12" "metabase://question/12"]
                              :ambiguous-fk                  ["metabase://model/12" "metabase://question/12"]
                              :invalid-representations-query ["stages[0].filters"]}
            :let [{:keys [build-fn]} (get (tools.error/recoverables) (keyword declaration-ns (name code)))
                  metabot   (for [payload pipeline-payloads, step (:recovery (build-fn payload))] (:text step))
                  agent-api (keep #(v1-hints/recovery-hint (assoc % :error code)) pipeline-payloads)]
            [surface texts] {"Metabot" metabot, "the Agent API" agent-api}
            fragment fragments]
      (is (some #(str/includes? % fragment) texts)
          (str surface "'s text for " code " never mentions " fragment)))))

(deftest ^:parallel the-vocabulary-check-finds-only-mcp-advice-test
  (testing "MCP v2's own hints trip it, so the test above can't pass vacuously"
    (doseq [data (concat [{:error :ambiguous-fk} {:error :missing-source-in-first-stage}]
                         (for [code [:column-not-returned :unexportable-fk :ambiguous-fk]
                               card-type ["model" "question"]]
                           {:error code :source-card 12 :source-card-type card-type}))]
      (is (some? (mcp-vocabulary (message/render (v2-hints/recovery-hint data))))
          (pr-str data))))
  (testing "a numeric id placeholder outside a resource URI trips it"
    (doseq [text ["Put `<numeric id>` into `source-card:`."
                  "Use `<numeric id>` as `source-table:`."]]
      (is (some? (mcp-vocabulary text)) text)))
  (testing "a placeholder inside a resource URI and a call to `search` don't"
    (doseq [text ["Read `metabase://table/<numeric id>` and copy its portable FK into `source-table:`."
                  "Read `metabase://question/<numeric id>` and copy its entity_id into `source-card:`."
                  "Call `search` to find the portable FK for `source-table:`."]]
      (is (nil? (mcp-vocabulary text)) text))))

;;; ===== Recovery steps name the real table or database =====

(defn- construct-failure
  "Run `construct_notebook_query` on a one-stage test-data query that fails, and return the failure
  as a profile with `read_resource` reads it. `stage` is string-keyed, as the model writes it."
  [stage]
  (test-util/tool-failure construct/construct-notebook-query-tool
                          {:query       (walk/keywordize-keys
                                         {"lib/type" "mbql/query"
                                          "stages"   [(merge {"lib/type" "mbql.stage/mbql"} stage)]})
                           :title       "Orders"
                           :description "Orders by month."}
                          #{"read_resource"}))

(defn- recovery-uri
  "The `metabase://` URI that a recovery step tells the agent to read."
  [text]
  (second (re-find #"`(metabase://[^`]+)`" text)))

(defn- read-resource
  [uri]
  (test-util/call-tool resources/read-resource-tool {:uris [uri]} #{"read_resource"}))

(deftest recovery-steps-name-the-real-table-or-database-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [db            (:name (mt/db))
          tables-uri    (str "metabase://database/" (mt/id) "/tables")
          orders-uri    (str "metabase://table/" (mt/id :orders) "/fields")
          check-failure (fn [stage code uri]
                          (let [failure (construct-failure stage)]
                            (is (= code (:code failure)))
                            (is (= uri (recovery-uri (:text failure))))
                            (testing "and `read_resource` reads that URI"
                              (is (some? (:structured-output (read-resource uri)))))))]
      (testing "an unknown table names the query's database"
        (check-failure {"source-table" [db "PUBLIC" "ORDRS"]
                        "aggregation"  [["count" {}]]}
                       :metabase.metabot.tools.recoverable.pipeline/unknown-table
                       tables-uri))
      (testing "an ambiguous table names the query's database"
        ;; The app DB's unique keys forbid a duplicate table, so both tables exist only in the metadata provider
        (let [mp (lib.tu/mock-metadata-provider
                  (mt/metadata-provider)
                  {:tables [{:id 99999901 :db-id (mt/id) :schema "PUBLIC" :name "SHIPMENTS"}
                            {:id 99999902 :db-id (mt/id) :schema "PUBLIC" :name "SHIPMENTS"}]})]
          (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (constantly mp)]
            (check-failure {"source-table" [db "PUBLIC" "SHIPMENTS"]
                            "aggregation"  [["count" {}]]}
                           :metabase.metabot.tools.recoverable.pipeline/ambiguous-table
                           tables-uri))))
      (testing "an unknown column names its table"
        (check-failure {"source-table" [db "PUBLIC" "ORDERS"]
                        "aggregation"  [["count" {}]]
                        "breakout"     [["field" {} [db "PUBLIC" "ORDERS" "CREATD_AT"]]]}
                       :metabase.metabot.tools.recoverable.pipeline/unknown-field
                       orders-uri))
      (testing "an unknown column on another table names that table"
        (check-failure {"source-table" [db "PUBLIC" "ORDERS"]
                        "aggregation"  [["count" {}]]
                        "breakout"     [["field" {} [db "PUBLIC" "PRODUCTS" "CATEGRY"]]]}
                       :metabase.metabot.tools.recoverable.pipeline/unknown-field
                       (str "metabase://table/" (mt/id :products) "/fields")))
      (testing "an ambiguous foreign key names the source table"
        (mt/with-temp-vals-in-db :model/Field (mt/id :orders :user_id) {:fk_target_field_id (mt/id :products :id)}
          (check-failure {"source-table" [db "PUBLIC" "ORDERS"]
                          "aggregation"  [["count" {}]]
                          "breakout"     [["field" {} [db "PUBLIC" "PRODUCTS" "CATEGORY"]]]}
                         :metabase.metabot.tools.recoverable.pipeline/ambiguous-fk
                         orders-uri))))))

(deftest recovery-steps-name-the-database-only-when-the-user-can-read-it-test
  (let [stage {"source-table" [(:name (mt/db)) "PUBLIC" "ORDRS"]
               "aggregation"  [["count" {}]]}]
    (testing "the database is found by name before any permission check, so a user who cannot read it
             gets the placeholder instead of its id"
      (mt/with-no-data-perms-for-all-users!
        (mt/with-current-user (mt/user->id :rasta)
          (let [{:keys [code text]} (construct-failure stage)]
            (is (= :metabase.metabot.tools.recoverable.pipeline/unknown-table code))
            (is (= "metabase://database/<numeric id>/tables" (recovery-uri text)))))))
    (testing "a user who can read it gets its id"
      (mt/with-full-data-perms-for-all-users!
        (mt/with-current-user (mt/user->id :rasta)
          (let [{:keys [text]} (construct-failure stage)]
            (is (= (str "metabase://database/" (mt/id) "/tables") (recovery-uri text)))))))))

(deftest recovery-steps-do-not-name-a-routing-destination-test
  (testing "`read_resource` never opens a routing destination, so even an admin gets the placeholder"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Database {router-id :id}     {}
                     :model/Database {destination :name} {:router_database_id router-id}]
        (let [{:keys [code text]} (construct-failure {"source-table" [destination "PUBLIC" "ORDERS"]
                                                      "aggregation"  [["count" {}]]})]
          (is (= :metabase.metabot.tools.recoverable.pipeline/unknown-table code))
          (is (= "metabase://database/<numeric id>/tables" (recovery-uri text))))))))

(def ^:private cross-database-recovery
  (str "Don't combine data from two databases in Metabase (two different `database_id`s) in one query, in a notebook "
       "query or in SQL. If you can't read the results of a query on each database, tell the user that you can't "
       "combine data from these two databases, and say what you can do instead."))

(def ^:private query-per-database-recovery
  (str "Build one query for each database, run each one with `run_query` at its largest `row_limit`, and match the "
       "rows on a column that both results have. If a result is truncated, make that query coarser or filter it on "
       "the keys of the other result and run it again. A result that is still truncated, or filtered on the keys of a "
       "truncated result, is partial. Combine partial rows only when they answer the question, and say that the "
       "answer comes from partial data: this is the one case where you may count truncated rows, and the count is a "
       "lower bound, never the total. Otherwise tell the user that the data is too large to combine."))

(deftest table-in-another-database-recovery-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Database {other-db :name} {:name "Other Database"}]
      (let [db           (:name (mt/db))
            by-user-name (fn [users-db]
                           {"source-table" [db "PUBLIC" "ORDERS"]
                            "aggregation"  [["count" {}]]
                            "breakout"     [["field" {} [users-db "PUBLIC" "USERS" "NAME"]]]})]
        (testing "a column of a table in another database tells the agent that no query can combine the two"
          (is (= {:code ::pipeline/cross-database-table
                  :text (str "Portable table FK " (pr-str [other-db "PUBLIC" "USERS"]) " references database "
                             (pr-str other-db) ", but this query targets database " (pr-str db) ". "
                             "Cross-database queries are not supported.\n"
                             cross-database-recovery)}
                 (select-keys (construct-failure (by-user-name other-db)) [:code :text]))))
        (testing "a database name that names no database is an unknown table"
          (is (= ::pipeline/unknown-table (:code (construct-failure (by-user-name "Othr Database"))))))))))

(deftest both-surfaces-name-the-same-ids-test
  (testing "for every pipeline code, the Agent API hint names an id exactly when Metabot's payload carries it"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [data {:table-id 424242 :source-table 424242 :database-id (mt/id)}]
        (doseq [code  (pipeline-codes)
                :let  [{:keys [table-id database-id]} (pipeline/payload code (ex-info "" (assoc data :error code)))
                       hint (v1-hints/recovery-hint (assoc data :error code))]
                :when hint]
          (testing code
            (is (= (some? table-id) (str/includes? hint "metabase://table/424242/")))
            (is (= (some? database-id) (str/includes? hint (str "metabase://database/" (mt/id) "/"))))))))))

(deftest ^:parallel structural-paths-payload-test
  (doseq [[paths expected-class] [["stages[0].filters: invalid type" :recoverable]
                                  [nil :unrecoverable]
                                  [42 :unrecoverable]
                                  [{"stages" [{"filters" "invalid type"}]} :unrecoverable]]]
    (testing (pr-str paths)
      (let [error (try
                    (tools.error/throw-recoverable! ::pipeline/invalid-representations-query
                                                    {:message "Invalid query." :paths paths})
                    (catch Throwable e
                      (tools.error/classify e)))]
        (is (= expected-class (:class error)))))))

;;; ===== Can one declaration serve both surfaces? =====

;; The pipeline is shared by Metabot (portable FKs, `read_resource`) and MCP v2 (numeric ids,
;; `browse_data`), and each surface keeps its own hint table today — `tools/recovery_hints.clj` and
;; `mcp/v2/recovery_hints.clj`, the same error codes written twice. These tests establish what one
;; shared declaration could and could not replace, before anything is moved.

(tools.error/defrecoverable two-surface-error!
  "A stand-in for a pipeline error declared with both surfaces' recovery steps."
  {:payload [:map {:closed true} [:message :string]]}
  [{:keys [message]}]
  {:message  message
   :recovery [{:uses #{"read_resource"}
               :text (str "Call `read_resource` with `metabase://database/<numeric id>/tables`, then "
                          "retry with an exact portable FK.")}
              {:uses #{"browse_data"}
               :text (str "Call `browse_data` with action `list_tables`, then use a numeric table id "
                          "as `source-table`.")}
              {:uses #{}
               :text "`source-table:` takes a portable FK `[<db-name>, <schema>, <table>]`."}]})

(defn- text-for!
  "The text a caller holding `tool-names` reads for this error. Named with `!` because it goes
  through the throwing constructor, which is the point — it reads the real declaration."
  [tool-names]
  (-> (try (two-surface-error! {:message "No table found."}) (catch Throwable e e))
      tools.error/classify
      (tools.error/recoverable-text tool-names)))

(deftest ^:parallel one-declaration-can-carry-both-surfaces-vocabularies-test
  (testing "`:uses` selects the right surface's step, so a single declaration can replace the two
           per-surface hint tables for every step that names a tool"
    (let [metabot (text-for! #{"read_resource" "search"})
          mcp     (text-for! #{"browse_data" "search"})]
      (testing "the pipeline's own sentence reaches both"
        (is (str/includes? metabot "No table found."))
        (is (str/includes? mcp "No table found.")))
      (testing "each surface gets its own vocabulary and not the other's"
        (is (str/includes? metabot "portable FK"))
        (is (not (str/includes? metabot "browse_data")))
        (is (str/includes? mcp "numeric table id"))
        (is (not (str/includes? mcp "read_resource")))))))

(deftest ^:parallel a-step-naming-no-tool-cannot-be-told-apart-by-surface-test
  (testing "RECORDED, NOT SOLVED. `:uses` discriminates on which tools a caller has, which is not
           the same question as which dialect it writes. A step that names no tool survives into
           every surface — correct for advice about data the agent already holds, wrong for advice
           about argument format.

           Two of the declarations in this namespace have exactly that shape: `database-name-step`
           and `first-stage-source-step` both say `portable FK`, both name no tool, and would
           therefore reach an MCP v2 caller that writes numeric ids. Moving v2 onto these
           declarations needs those two steps keyed on something else — a `:dialect` on the step,
           or the dialect var the pipeline already binds."
    (is (str/includes? (text-for! #{"browse_data"}) "portable FK")
        "the dialect-specific, tool-free step reaches the numeric-id surface")))

(deftest ^:parallel shared-recovery-codes-have-hints-on-both-surfaces-test
  (testing "Metabot and MCP have hints for the shared recovery codes, which are also declared in the catalog"
    (let [codes [:uri-in-source-table :unknown-table :unknown-table-id :ambiguous-table
                 :unknown-field :unknown-field-id :ambiguous-field :ambiguous-fk :no-fk-path
                 :unknown-card :unknown-card-id :unknown-measure :unknown-measure-id
                 :unknown-segment :unknown-segment-id :unknown-database :ambiguous-database-name
                 :cross-database-card :cross-database-measure :cross-database-segment :cross-database-table
                 :missing-source-in-first-stage]]
      (doseq [code codes]
        (testing code
          (is (some? (v1-hints/recovery-hint {:error code :entity-type "table" :entity-id 1})))
          (is (some? (v2-hints/recovery-hint {:error code :entity-type "table" :entity-id 1})))))
      (testing "and so do the codes only a `source-card:` stage raises, given the card"
        (doseq [code [:column-not-returned :unexportable-fk]]
          (testing code
            (let [data {:error code :source-card 12 :source-card-type "model"}]
              (is (some? (v1-hints/recovery-hint data)))
              (is (some? (v2-hints/recovery-hint data)))))))
      (testing "and every one of them is declared here"
        (is (= #{} (set/difference (set codes) (declared-codes))))))))

(defn- pipeline-error-text!
  "The text that a profile with `tool-names` (default: none) reads for the pipeline error `error`."
  ([error]
   (pipeline-error-text! error #{}))
  ([error tool-names]
   (let [code (keyword declaration-ns (name error))
         e    (try
                (tools.error/throw-recoverable! code {:message "Query failed."})
                (catch clojure.lang.ExceptionInfo e e))]
     (tools.error/recoverable-text (tools.error/classify e) tool-names))))

(deftest ^:parallel ambiguous-field-recovery-test
  (is (= (str "Query failed.\n"
              "The field name matches more than one column in this table, so it cannot be referenced by name. "
              "Tell the user about the ambiguous column name.")
         (pipeline-error-text! :ambiguous-field))))

(deftest ^:parallel card-source-not-runnable-recovery-test
  (is (= (str "Query failed.\n"
              "Tell the user that they need access to the data and the saved questions under it. "
              "Do not retry with other columns or with another query on it.")
         (pipeline-error-text! :card-source-not-runnable))))

(deftest ^:parallel card-source-preprocessing-failed-recovery-test
  (is (= (str "Query failed.\n"
              "Tell the user that Metabase cannot run a query on it. "
              "Do not retry with other columns or with another query on it.")
         (pipeline-error-text! :card-source-preprocessing-failed))))

(deftest ^:parallel card-source-nested-queries-disabled-recovery-test
  (is (= (str "Query failed.\n"
              "Tell the user that nested queries are disabled, so no query on a saved question, model or metric "
              "can run. Do not retry with other columns or with another query on it.")
         (pipeline-error-text! :card-source-nested-queries-disabled))))

(deftest ^:parallel cross-database-recovery-test
  (doseq [error [:cross-database-card :cross-database-measure :cross-database-segment :cross-database-table]]
    (testing error
      (testing "a profile without `run_query` reads only the step that names no tool"
        (is (= (str "Query failed.\n" cross-database-recovery)
               (pipeline-error-text! error #{}))))
      (testing "a profile with `run_query` is also told to run one query per database"
        (is (= (str "Query failed.\n" cross-database-recovery "\n" query-per-database-recovery)
               (pipeline-error-text! error #{"run_query"})))))))

(deftest ^:parallel ambiguous-database-name-recovery-test
  (is (= "Query failed.\nAsk the user to rename one of the databases."
         (pipeline-error-text! :ambiguous-database-name))))
