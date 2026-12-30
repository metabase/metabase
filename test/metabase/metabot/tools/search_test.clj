(ns metabase.metabot.tools.search-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.common :as api]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.documents.models.document :as document]
   [metabase.global-system.mutable-component :as mc]
   [metabase.lib-be.metadata.jvm :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.metadata-perms :as metabot.perms]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools :as metabot.tools]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.search :as search]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.queries.models.card :as card]
   [metabase.query-processor.core :as qp]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.search.core :as search-core]
   [metabase.search.engine :as search.engine]
   [metabase.search.test-util :as search.tu]
   [metabase.segments.models.segment :as segment]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.test-util :as tracing.tu]
   [metabase.transforms.feature-gating :as transforms.gating]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent Semaphore TimeUnit)))

(set! *warn-on-reflection* true)

(defn- invoke-search
  "Call `search` from `tool-list`. When a tool in the list does not exist, fail an assertion and return nil."
  ([tool-list args] (invoke-search tool-list args nil nil))
  ([tool-list args metabot profile-id]
   (when (is (every? some? tool-list) "every tool in the list exists")
     (binding [scope/*current-user-scope* #{scope/agent-search}]
       ((get-in (metabot.tools/->entries tool-list (atom {}) metabot profile-id) ["search" :fn]) args)))))

(defn- document-profile-search-tool
  "The `search` tool that the document profile offers, or nil when it offers none. It is read from the profile at run
  time, so this namespace also loads where the tool does not exist."
  []
  (binding [scope/*current-user-scope* api-scope/unrestricted]
    (get (profiles/get-tools-for-profile :document-generate-content #{}) "search")))

(def ^:private missing-query-result
  {:error {:class :recoverable :code ::search/missing-query}
   :output (str "Provide at least one query. Every query must be non-blank.\n"
                "Remove blank entries from every query list, then call `search` again "
                "with non-blank queries in `keyword_queries`.")})

(defn- do-with-search-stub!
  "Call `thunk` with the engines set to `engines`, `ranked-results` answering each search string from
  `string->ranked`, and `search-results` paginating whatever ranking it is handed. A search string that
  `string->ranked` has no entry for throws the error of a missing search index."
  [engines string->ranked thunk]
  (mt/with-dynamic-fn-redefs [perms/impersonated-user?     (constantly false)
                              perms/sandboxed-user?        (constantly false)
                              search.engine/active-engines (constantly engines)
                              ;; Without a semantic engine every query goes to the default one, which must keep them
                              ;; apart whatever engine this test run is configured with.
                              search.engine/default-engine (constantly :search.engine/appdb)
                              search-core/ranked-results   (fn [{:keys [search-string]}]
                                                             (or (string->ranked search-string)
                                                                 (throw (ex-info "Search index unavailable"
                                                                                 {:search/index-not-found? true}))))
                              search-core/search-results   (fn [{:keys [limit-int]} _ ranked]
                                                             {:data  (vec (cond->> ranked limit-int (take limit-int)))
                                                              :total (count ranked)})]
    (thunk)))

(defn- result-notes
  "The lines a search output adds after its results, up to `</result>`."
  [output]
  (->> (str/split-lines output)
       (drop-while #(not= "</search-results>" %))
       rest
       (take-while #(not= "</result>" %))
       (remove str/blank?)))

(def ^:private failed-note
  (str "The search failed for \"broken\", so these results may be incomplete. "
       "If what you need isn't listed, tell the user the search was incomplete."))

(def ^:private retry-note
  (str "Retry once with shorter `keyword_queries`: one or two words each, with synonyms as separate entries. "
       "If that also finds nothing, tell the user instead of searching again."))

(deftest ^:parallel search-requires-query-test
  (mt/with-dynamic-fn-redefs [search/search (fn [_] (throw (ex-info "Search must not run" {})))]
    (doseq [[tool-var extra-args] [[#'search/search-tool {}]
                                   [#'search/sql-search-tool {:database_id 1}]
                                   [#'search/nlq-search-tool {}]]
            queries [{}
                     {:keyword_queries [] :semantic_queries []}
                     {:keyword_queries ["" "  "] :semantic_queries ["\n"]}
                     {:keyword_queries ["" "orders"] :semantic_queries []}
                     {:keyword_queries ["orders" "  "]}
                     {:keyword_queries ["orders"] :semantic_queries [""]}]]
      (is (= missing-query-result
             (invoke-search [tool-var] (merge extra-args queries)))))))

(deftest sql-search-checks-database-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-test-user :rasta
      (mt/with-dynamic-fn-redefs [search/search (fn [_] (throw (ex-info "Search must not run" {})))]
        (doseq [database-id [Integer/MAX_VALUE (mt/id) 0 -1]]
          (is (= {:error {:class :recoverable :code ::search/unavailable-database}
                  :output (str "Database " database-id
                               " was not found. It may not exist, or you may not have access to it.\n"
                               "Use the database currently selected in the SQL editor.\n"
                               "Call `read_resource` with `metabase://databases` to find an accessible database ID.")}
                 (invoke-search [#'search/sql-search-tool #'metabot.tools/read-resource-tool]
                                {:database_id database-id :keyword_queries ["orders"]}))))))))

(deftest sql-search-non-admin-database-access-test
  (search.tu/with-legacy-search
    (let [args {:database_id (mt/id) :keyword_queries ["orders"] :entity_types ["table"]}
          search-as-rasta (fn []
                            (mt/with-test-user :rasta
                              (is (false? api/*is-superuser?*))
                              (is (= (mt/user->id :rasta) api/*current-user-id*))
                              (invoke-search [#'search/sql-search-tool] args)))]
      (testing "a non-admin with database access can search"
        (let [result (search-as-rasta)]
          (is (nil? (:error result)))
          (is (= :search (get-in result [:structured-output :result-type])))
          (is (some #(= (mt/id :orders) (:id %)) (get-in result [:structured-output :data])))))
      (testing "the same non-admin is refused without database access"
        (mt/with-no-data-perms-for-all-users!
          (let [result (search-as-rasta)]
            (is (= {:class :recoverable :code ::search/unavailable-database} (:error result)))
            (is (= (str "Database " (mt/id)
                        " was not found. It may not exist, or you may not have access to it.\n"
                        "Use the database currently selected in the SQL editor.")
                   (:output result)))))))))

(deftest ^:parallel sql-search-database-recovery-follows-profile-test
  (mt/with-dynamic-fn-redefs [search/search (constantly [])]
    (is (= {:error {:class :recoverable :code ::search/unavailable-database}
            :output (str "Database " Integer/MAX_VALUE
                         " was not found. It may not exist, or you may not have access to it.\n"
                         "Use the database currently selected in the SQL editor.")}
           (invoke-search [#'search/sql-search-tool]
                          {:database_id Integer/MAX_VALUE :keyword_queries ["orders"]})))))

(deftest search-query-and-context-test
  (mt/with-test-user :crowberto
    (let [metabot {:entity_id "configured-search-bot" :collection_id 42 :use_verified_content true}]
      (doseq [[tool-var extra-args search-opts]
              [[#'search/search-tool {} {}]
               [#'search/sql-search-tool {:database_id (mt/id)} {:database-id (mt/id)}]
               [#'search/nlq-search-tool {} {:profile-id "nlq"}]
               [(document-profile-search-tool) {} {:profile-id "document-generate-content"}]]
              queries [{:keyword_queries ["orders"]}
                       {:semantic_queries ["order revenue"]}]]
        (let [captured (atom nil)]
          (mt/with-dynamic-fn-redefs [search/search (fn [opts] (reset! captured opts) [])]
            (is (=? {:structured-output {:result-type :search :data [] :total_count 0}
                     :data-parts [{:type :data :data-type "search_results"
                                   :data {:results [] :total_count 0}}]}
                    (invoke-search [tool-var] (merge extra-args queries) metabot "internal")))
            (is (=? (merge {:metabot metabot} search-opts) @captured))))))))

(deftest search-result-notes-test
  (mt/with-test-user :rasta
    (do-with-search-stub!
     [:search.engine/appdb]
     {"orders"  (for [id [1 2 3]] {:id id :model "card" :name (str "Orders " id)})
      "reports" (for [id (range 1 1001)] {:id id :model "card" :name (str "Report " id)})}
     (fn []
       (testing "pagination advice respects the maximum limit"
         (doseq [[limit hint] [[1 "Raise `limit` (max 50) to check more close candidates."]
                               [50 (str "More close candidates were retrieved. "
                                        "Use a more specific query to narrow the search.")]]]
           (is (= [(str "Results on this page: " limit) hint]
                  (result-notes (:output (invoke-search [#'search/search-tool]
                                                        {:keyword_queries ["reports"], :limit limit})))))))
       (testing "a page that holds every match gives the total"
         (is (= ["Total results: 3"]
                (result-notes (:output (invoke-search [#'search/search-tool] {:keyword_queries ["orders"]}))))))
       (testing "a query that fails is named, and the other query's results are kept"
         (let [result (invoke-search [#'search/search-tool] {:keyword_queries ["orders" "broken"]})]
           (is (nil? (:error result)))
           (is (= [1 2 3] (map :id (get-in result [:structured-output :data]))))
           (is (= ["Total results: 3" failed-note] (result-notes (:output result))))))
       (testing "a search whose every query fails is a search failure the agent can recover from"
         (is (= {:class :recoverable :code ::search/search-failed}
                (:error (invoke-search [#'search/search-tool] {:keyword_queries ["broken" "also broken"]})))))))))

(def ^:private weak-note
  (str "Results marked weak_match=\"true\" are only loosely related by meaning to the semantic queries. "
       "Check their names and descriptions before using one."))

(deftest weak-matches-follow-strong-ones-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-test-user :rasta
      (do-with-search-stub!
       [:search.engine/semantic]
       ;; Leads ranks above Pipeline, so only listing weak hits last puts Pipeline first.
       {"sales pipeline" [{:id 2 :model "card" :name "Leads" :weak_match true}
                          {:id 1 :model "card" :name "Pipeline"}
                          {:id 3 :model "card" :name "Opportunities" :weak_match true}]
        "opportunities"  [{:id 3 :model "card" :name "Opportunities"}]
        "far away"       [{:id 4 :model "card" :name "Holidays" :weak_match true}]}
       (fn []
         (testing "a hit a keyword search also found is not weak, and weak hits come last"
           (let [{:keys [output structured-output data-parts]}
                 (invoke-search [#'search/search-tool] {:semantic_queries ["sales pipeline"]
                                                        :keyword_queries  ["opportunities"]})]
             ;; Pipeline and Opportunities each lead one strong list, so they tie and either may come first.
             (is (= #{[3 nil] [1 nil]} (set (take 2 (map (juxt :id :weak_match) (:data structured-output))))))
             (is (= [2 true] ((juxt :id :weak_match) (last (:data structured-output)))))
             (let [items (get-in data-parts [0 :data :results])]
               (is (= 3 (count items)))
               (is (= [2] (mapv :id (filter :weak_match items)))))
             (is (str/includes? output "name=\"Leads\" weak_match=\"true\""))
             (is (not (str/includes? output "name=\"Pipeline\" weak_match")))
             (is (= ["Total results: 3" weak-note] (result-notes output)))))
         (testing "weak hits page with the others, but don't count towards the total that promises more results"
           (is (=? {:total 3 :strong-total 1}
                   (meta (search/search {:semantic-queries ["sales pipeline"] :limit 1})))))
         (testing "a truncated page gives the retrieved count when all remaining hits are weak"
           (doseq [limit [1 2]]
             (let [notes (result-notes (:output (invoke-search [#'search/search-tool]
                                                               {:semantic_queries ["sales pipeline"], :limit limit})))]
               (is (= (str "Showing " limit " of 3 retrieved results (1 close match).") (first notes))))))
         (testing "a page of only weak hits says that nothing is a close match"
           (let [notes (result-notes (:output (invoke-search [#'search/search-tool]
                                                             {:semantic_queries ["far away"]})))]
             (is (= ["Total results: 1" "<no-close-matches>"] (take 2 notes)))
             (is (= "</no-close-matches>" (last notes))))))))))

(deftest stale-document-page-count-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-test-user :rasta
      (let [deleted {:id Integer/MAX_VALUE, :model "document", :name "Deleted"}
            weak    {:id 1, :model "card", :name "Forecast", :weak_match true}]
        (do-with-search-stub!
         [:search.engine/semantic]
         {"mixed"      [deleted weak]
          "stale"      [deleted]
          "short page" [(dissoc weak :weak_match) deleted (assoc weak :id 2)]
          "truncated"  [deleted (dissoc weak :weak_match)]
          "stale tail" [(dissoc weak :weak_match) deleted (update deleted :id dec)]}
         (fn []
           (let [page (fn [query limit] (invoke-search [#'search/search-tool]
                                                       {:semantic_queries [query], :limit limit}))]
             (doseq [[query summary note] [["mixed" "Total results: 1" "<no-close-matches>"]
                                           ["stale" "Total results: 0" "<no-results>"]]]
               (let [notes (result-notes (:output (invoke-search [#'search/search-tool] {:semantic_queries [query]})))]
                 (is (= [summary note] (take 2 notes)))))
             (testing "a full first page can be followed entirely by stale candidates"
               (is (= ["Results on this page: 1" "Raise `limit` (max 50) to check more close candidates."]
                      (result-notes (:output (page "stale tail" 1)))))
               (is (= ["Forecast"] (mapv :name (get-in (page "stale tail" 3) [:structured-output :data])))))
             (testing "a larger page can recover a close hit after a stale first hit"
               (is (= ["Showing 0 of 2 retrieved candidates." "<no-results>"
                       "Raise `limit` (max 50) to check more close candidates." "</no-results>"]
                      (result-notes (:output (page "truncated" 1)))))
               (is (= ["Forecast"] (mapv :name (get-in (page "truncated" 2) [:structured-output :data])))))
             (testing "a shortened page distinguishes visible hits from retrieved candidates"
               (let [result (page "short page" 2)]
                 (is (= ["Showing 1 of 3 retrieved candidates."
                         "Raise `limit` (max 50) to check the remaining candidates."]
                        (result-notes (:output result))))))
             (testing "an empty first page can still have weak candidates beyond the limit"
               (let [result (page "mixed" 1)]
                 (let [results (search/search {:semantic-queries ["mixed"], :limit 1, :debug? true})]
                   (is (empty? results))
                   (is (=? {:candidates 2, :close_candidates 1, :page_candidates 1, :visible 0, :beyond_page 1}
                           (:search-debug (meta results)))))
                 (is (= ["Showing 0 of 2 retrieved candidates." "<no-results>"
                         "Raise `limit` (max 50) to check the remaining candidates." "</no-results>"]
                        (result-notes (:output result)))))))))))))

(deftest weak-hits-do-not-reorder-strong-ones-test
  (testing "a weak hit ranked above strong ones in a query's list leaves their fused order as it is without it"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-test-user :rasta
        (let [card       (fn [id] {:id id :model "card" :name (str "Card " id)})
              weak       (assoc (card 9) :weak_match true)
              ids        (fn [lists]
                           (do-with-search-stub!
                            [:search.engine/semantic]
                            lists
                            #(mapv :id (search/search {:semantic-queries ["first query" "second query"]}))))
              ;; Folding the weak hit into the first list's ranks would put card 2 ahead of card 3.
              lists      {"first query"  [(card 1) (card 2) weak (card 3)]
                          "second query" [(card 3) (card 2)]}
              strong-ids (ids (update lists "first query" #(vec (remove :weak_match %))))]
          (is (= [1 3 2] strong-ids))
          (is (= (conj strong-ids 9) (ids lists))))))))

(deftest strong-hits-take-no-place-in-the-weak-ranking-test
  (testing "a hit strong for one query and weak for others takes no rank among the weak hits"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-test-user :rasta
        (let [card  (fn [id] {:id id :model "card" :name (str "Card " id)})
              weak  (fn [id] (assoc (card id) :weak_match true))
              ;; Card 7 is strong for the last query. Ranked ahead of card 9 in two weak lists, it would leave card 9
              ;; second in each, behind card 8, which is first in one list and second in another.
              lists {"a" [(weak 7) (weak 9)]
                     "b" [(weak 7) (weak 9)]
                     "c" [(weak 8)]
                     "d" [(weak 10) (weak 8)]
                     "e" [(card 7)]}]
          (is (= [7 9 8 10]
                 (do-with-search-stub!
                  [:search.engine/semantic]
                  lists
                  #(mapv :id (search/search {:semantic-queries ["a" "b" "c" "d" "e"]}))))))))))

(deftest vector-selection-setting-reaches-the-search-context-test
  (mt/with-test-user :rasta
    (let [contexts (atom [])]
      (mt/with-dynamic-fn-redefs [perms/impersonated-user?     (constantly false)
                                  perms/sandboxed-user?        (constantly false)
                                  search.engine/active-engines (constantly [:search.engine/semantic])
                                  search-core/ranked-results   (fn [ctx] (swap! contexts conj ctx) [])]
        (testing "the default rule tops searches up to 10"
          (search/search {:semantic-queries ["orders"]})
          (is (=? [{:vector-selection :floor :vector-k 10}] @contexts)))
        (reset! contexts [])
        (testing "a changed vector count reaches the search context"
          (mt/with-temporary-setting-values [metabot-search-vector-k 20]
            (search/search {:semantic-queries ["orders"]})
            (is (=? [{:vector-selection :floor, :vector-k 20}] @contexts))))
        (reset! contexts [])
        (testing "the cutoff rule leaves the context as it was"
          (mt/with-temporary-setting-values [metabot-search-vector-selection :cutoff]
            (search/search {:semantic-queries ["orders"]})
            (is (not-any? :vector-selection @contexts))))))))

(deftest empty-search-explains-itself-test
  (let [explain (fn [tool-var args metabot]
                  (let [{:keys [output structured-output]} (invoke-search [tool-var] args metabot nil)]
                    {:empty_reason (:empty_reason structured-output)
                     :notes        (some-> output result-notes)}))]
    (mt/with-dynamic-fn-redefs [search/search (constantly [])]
      (testing "nothing narrowed the search"
        (is (= {:empty_reason "no_match"
                :notes        ["Total results: 0" "<no-results>" retry-note "</no-results>"]}
               (explain #'search/search-tool {:keyword_queries ["zzz"]} nil)))
        (is (= {:empty_reason "no_match"
                :notes        ["Total results: 0" "<no-results>" retry-note "</no-results>"]}
               (explain #'search/nlq-search-tool {:keyword_queries ["zzz"]
                                                  :entity_types    (vec @#'search/general-entity-types)}
                        nil))
            "every type the tool accepts narrows nothing, even beyond the tool's defaults"))
      (testing "the entity types the model picked, curated content only and a confined collection are named"
        (is (= {:empty_reason "restricted"
                :notes        ["Total results: 0"
                               "<no-results>"
                               "Only these entity types were searched: dashboard, metric. If other types could match, add them to `entity_types`."
                               "This Metabot searches only curated content."
                               "This Metabot searches only inside its own collection."
                               retry-note
                               "</no-results>"]}
               (explain #'search/nlq-search-tool
                        {:keyword_queries ["zzz"] :entity_types ["metric" "dashboard"]}
                        {:collection_id 7 :use_verified_content true})))
        (is (= {:empty_reason "restricted"
                :notes        ["Total results: 0"
                               "<no-results>"
                               (str "Only these entity types were searched: metric. If other types could match, "
                                    "add them to `entity_types`.")
                               "This Metabot searches only curated content."
                               "This Metabot searches only inside its own collection."
                               (str/replace retry-note
                                            "tell the user instead of searching again."
                                            @#'search/document-nothing-fits-step)
                               "</no-results>"]}
               (explain (document-profile-search-tool)
                        {:keyword_queries ["zzz"] :entity_types ["metric"]}
                        {:collection_id 7 :use_verified_content true}))
            "the document search is confined to the Metabot's collection")))
    (mt/with-dynamic-fn-redefs [search/search (constantly (with-meta [] {:total 0 :failed-queries ["broken"]}))]
      (testing "a failed query comes first among the reasons"
        (is (= {:empty_reason "incomplete"
                :notes        ["Total results: 0"
                               failed-note
                               "<no-results>"
                               "This Metabot searches only curated content."
                               retry-note
                               "</no-results>"]}
               (explain #'search/search-tool {:keyword_queries ["zzz" "broken"]} {:use_verified_content true})))))))

(deftest empty-search-has-no-instructions-test
  (mt/with-dynamic-fn-redefs [search/search (constantly [])]
    (let [output (:output (invoke-search [#'search/search-tool] {:keyword_queries ["brex cards"]}))]
      (is (str/includes? output "<no-results>"))
      (is (str/includes? output retry-note))
      (is (not (str/includes? output "<instructions>"))))))

(deftest search-result-has-no-instructions-test
  (mt/with-test-user :rasta
    (do-with-search-stub!
     [:search.engine/appdb]
     {"orders" (for [id [1 2 3]] {:id id :model "card" :name (str "Orders " id)})}
     (fn []
       (let [output (:output (invoke-search [#'search/search-tool] {:keyword_queries ["orders"]}))]
         (is (str/includes? output "Total results: 3"))
         (is (str/ends-with? output "</result>"))
         (is (not (str/includes? output "<instructions>"))))))))

(deftest ^:parallel search-descriptions-hold-the-result-rules-test
  (let [description #(:description (tools/declaration %))]
    (doseq [tool [search/search-tool search/nlq-search-tool]]
      (doseq [text ["ranked" "`can_write=true`" "fallback"]]
        (is (str/includes? (description tool) text) text)))
    (is (str/includes? (description search/sql-search-tool) "ranked"))
    (doseq [tool [search/search-tool search/nlq-search-tool search/sql-search-tool]]
      (is (not (str/includes? (description tool) "](metabase://"))))))

(deftest ^:parallel unsupported-search-entity-types-test
  (mt/with-dynamic-fn-redefs [search/search (fn [_] (throw (ex-info "Search must not run" {})))]
    (doseq [[tool-var extra-args entity-type]
            [[#'search/search-tool {} "database"]
             [#'search/sql-search-tool {:database_id 1} "metric"]
             [#'search/nlq-search-tool {} "transform"]]]
      (let [result (invoke-search [tool-var] (merge extra-args {:keyword_queries ["orders"]
                                                                :entity_types [entity-type]}))]
        (is (= {:class :validation :code :invalid-arguments} (:error result)))
        (is (str/includes? (:output result) "entity_types"))))))

(deftest ^:parallel search-display-test
  (testing "joins keyword and semantic queries into the search object (client owns the verb/tense)"
    (is (= "revenue, orders"
           (#'search/search-display {:keyword_queries ["revenue"] :semantic_queries ["orders"]}))))
  (testing "dedupes overlapping queries"
    (is (= "revenue"
           (#'search/search-display {:keyword_queries ["revenue"] :semantic_queries ["revenue"]}))))
  (testing "no queries -> nil"
    (is (nil? (#'search/search-display {}))))
  (testing "a malformed query argument is left untitled rather than rendered character by character"
    (is (nil? (#'search/search-display {:keyword_queries "metabot byok"})))
    (is (nil? (#'search/search-display {:semantic_queries "monthly revenue"})))
    (is (= "orders"
           (#'search/search-display {:keyword_queries ["orders"] :semantic_queries nil})))))

(deftest ^:parallel search-result->item-test
  (testing "trims a result to the fields the results card renders, nesting collection id+name"
    (is (= {:id 1 :type "table" :name "orders" :display_name "Orders"
            :database_id 2 :database_schema "PUBLIC" :database_name "Sample"
            :collection {:id 3 :name "Finance"}}
           (#'search/search-result->item
            {:id 1 :type "table" :name "orders" :display_name "Orders"
             :database_id 2 :database_schema "PUBLIC" :database_name "Sample"
             :collection {:id 3 :name "Finance" :authority_level nil}
             :score 0.99 :description "wide table"}))))
  (testing "no collection -> no collection key"
    (is (= {:id 5 :type "dashboard" :name "Revenue"}
           (#'search/search-result->item
            {:id 5 :type "dashboard" :name "Revenue" :collection nil}))))
  (testing "carries a question's display (as a string) + moderated_status for the exact icon"
    (is (= {:id 7 :type "question" :name "Revenue" :display "line"
            :moderated_status "verified"}
           (#'search/search-result->item
            {:id 7 :type "question" :name "Revenue" :display :line
             :moderated_status "verified"}))))
  (testing "carries the base table of a measure or segment, which the client needs to link to it"
    (is (= [{:id 8 :type "measure" :name "Revenue" :database_id 2 :table_id 10}
            {:id 9 :type "segment" :name "Big orders" :database_id 2 :table_id 10}]
           (map #'search/search-result->item
                [{:id 8 :type "measure" :name "Revenue" :database_id 2 :base_table_id 10}
                 {:id 9 :type "segment" :name "Big orders" :database_id 2 :base_table_id 10}])))))

(deftest ^:parallel reciprocal-rank-fusion-test
  (testing "Basic RRF with single list"
    (let [single-list [[{:id 1 :model "card" :name "Card 1"}
                        {:id 2 :model "dashboard" :name "Dashboard 1"}
                        {:id 3 :model "table" :name "Table 1"}]]
          result (#'search/reciprocal-rank-fusion single-list)]
      (is (= 3 (count result)))
      (is (= 1 (-> result first :id)))
      (is (= 2 (-> result second :id)))
      (is (= 3 (-> result last :id))))))

(deftest ^:parallel reciprocal-rank-fusion-test-2
  (testing "RRF with multiple lists - no overlap"
    (let [list1 [{:id 1 :model "card" :name "Card 1"}
                 {:id 2 :model "dashboard" :name "Dashboard 1"}]
          list2 [{:id 3 :model "table" :name "Table 1"}
                 {:id 4 :model "metric" :name "Metric 1"}]
          result (#'search/reciprocal-rank-fusion [list1 list2])]
      (is (= 4 (count result)))
      (is (every? #(contains? #{1 2 3 4} (:id %)) result)))))

(deftest ^:parallel reciprocal-rank-fusion-test-3
  (testing "RRF with overlapping results - should boost common items"
    (let [list1 [{:id 1 :model "card" :name "Revenue Report"}
                 {:id 2 :model "dashboard" :name "Sales Dashboard"}
                 {:id 3 :model "table" :name "Orders"}]
          list2 [{:id 2 :model "dashboard" :name "Sales Dashboard"}
                 {:id 1 :model "card" :name "Revenue Report"}
                 {:id 4 :model "metric" :name "Total Revenue"}]
          result (#'search/reciprocal-rank-fusion [list1 list2])]
      (is (= 4 (count result)))
      ;; Items appearing in both lists should rank higher
      (let [top-two-ids (set (map :id (take 2 result)))]
        (is (contains? top-two-ids 1))
        (is (contains? top-two-ids 2))))))

(deftest ^:parallel reciprocal-rank-fusion-test-4
  (testing "RRF with identical items at different positions"
    (let [list1 [{:id 1 :model "card" :name "First"}
                 {:id 2 :model "dashboard" :name "Second"}
                 {:id 3 :model "table" :name "Third"}]
          list2 [{:id 3 :model "table" :name "Third"}
                 {:id 2 :model "dashboard" :name "Second"}
                 {:id 1 :model "card" :name "First"}]
          list3 [{:id 2 :model "dashboard" :name "Second"}
                 {:id 3 :model "table" :name "Third"}
                 {:id 1 :model "card" :name "First"}]
          result (#'search/reciprocal-rank-fusion [list1 list2 list3])]
      (is (= 3 (count result)))
      ;; Item 2 appears first in list3, second in list1 and list2, so should rank highest
      (is (= 2 (-> result first :id))))))

(deftest ^:parallel reciprocal-rank-fusion-test-5
  (testing "RRF with empty lists"
    (let [list1 []
          list2 [{:id 1 :model "card" :name "Card 1"}]
          result (#'search/reciprocal-rank-fusion [list1 list2])]
      (is (= 1 (count result)))
      (is (= 1 (-> result first :id))))))

(deftest ^:parallel reciprocal-rank-fusion-test-6
  (testing "RRF with all empty lists"
    (let [result (#'search/reciprocal-rank-fusion [[] [] []])]
      (is (empty? result)))))

(deftest ^:parallel reciprocal-rank-fusion-test-7
  (testing "RRF score calculation correctness"
    ;; Test that the RRF formula 1/(k+r) where k=60 is correctly applied
    (let [list1 [{:id 1 :model "card" :name "Rank 1"}]  ; rank=1, score=1/61
          list2 [{:id 2 :model "dashboard" :name "Other"}
                 {:id 1 :model "card" :name "Rank 1"}]  ; rank=2, score=1/62
          result (#'search/reciprocal-rank-fusion [list1 list2])
          first-item (first result)
          second-item (second result)]
      ;; Item 1 appears at rank 1 in list1 (score=1/61) and rank 2 in list2 (score=1/62)
      ;; Total score = 1/61 + 1/62 ≈ 0.0164 + 0.0161 = 0.0325
      ;; Item 2 appears only at rank 1 in list2 (score=1/61 ≈ 0.0164)
      ;; So item 1 should rank higher than item 2
      (is (= 1 (:id first-item)))
      (is (= 2 (:id second-item))))))

(deftest ^:parallel reciprocal-rank-fusion-test-8
  (testing "RRF preserves item data"
    (let [complex-item {:id 42
                        :model "dataset"
                        :name "Complex Dataset"
                        :description "A detailed description"
                        :database_id 1
                        :created_at "2024-01-01"
                        :extra_field "preserved"}
          result (#'search/reciprocal-rank-fusion [[complex-item]])]
      (is (= 1 (count result)))
      (is (= complex-item (first result))))))

(deftest ^:parallel reciprocal-rank-fusion-test-9
  (testing "RRF with many lists"
    (let [lists (for [i (range 5)]
                  [{:id (inc i) :model "card" :name (str "Card " (inc i))}
                   {:id 99 :model "dashboard" :name "Common Dashboard"}
                   {:id (+ i 10) :model "table" :name (str "Table " (+ i 10))}])
          result (#'search/reciprocal-rank-fusion lists)]
      ;; Item 99 appears in all 5 lists at position 2, so should rank very high
      (is (= 99 (:id (first result)))))))

(defn- do-with-search-turns
  "Call `(thunk permits)` with Metabot's search turns bound to a fresh fair semaphore of `n` permits and `wait-ms`."
  [n wait-ms thunk]
  (let [permits (Semaphore. n true)]
    (mc/with-bindings* {@#'search/search-turns {:permits permits, :limit n, :wait-ms wait-ms}} thunk permits)))

(defn- term-search!
  "Start a keyword search for `queries` on another thread."
  [queries]
  (future (search/search {:term-queries queries :entity-types ["question"] :limit 10 :partial-results? true})))

(deftest search-concurrency-test
  (testing "searches run at most five at once across concurrent calls, and every query is still searched"
    (let [running  (atom 0)
          peak     (atom 0)
          release  (promise)
          searched (atom #{})
          queries  (fn [call] (mapv #(str "call " call " term " %) (range 6)))]
      (mt/with-test-user :rasta
        (do-with-search-turns
         5 10000
         (fn [^Semaphore permits]
           ;; No semantic engine, so each call sends all its queries to appdb.
           (do-with-search-stub!
            [:search.engine/appdb]
            (fn [query]
              (swap! peak max (swap! running inc))
              (swap! searched conj query)
              (deref release 10000 nil)
              (swap! running dec)
              [{:id 1 :model "card" :name query}])
            (fn []
              (let [calls [(term-search! (queries 1)) (term-search! (queries 2))]]
                ;; Hold the five until a sixth is waiting for a turn, so a missing limit would let it in first.
                (tu/poll-until 10000 (= 5 @running))
                (tu/poll-until 10000 (pos? (.getQueueLength permits)))
                (is (= 5 @running))
                (deliver release true)
                (run! deref calls)))))))
      (is (= 5 @peak))
      (is (= (set (concat (queries 1) (queries 2))) @searched)))))

(deftest search-turns-are-not-starved-test
  (testing "a later call's search takes the next free turn, ahead of an earlier call's backlog"
    (let [big      (mapv #(str "big " %) (range 10))
          releases (into {} (map (juxt identity (fn [_] (promise)))) big)
          entered  (atom [])]
      (mt/with-test-user :rasta
        (do-with-search-turns
         5 10000
         (fn [^Semaphore permits]
           (do-with-search-stub!
            [:search.engine/appdb]
            (fn [query]
              (swap! entered conj query)
              (some-> (releases query) (deref 10000 nil))
              [{:id 1 :model "card" :name query}])
            (fn []
              (let [big-call (term-search! big)]
                (tu/poll-until 10000 (= 5 (count @entered)))
                (let [small-call (term-search! ["small"])]
                  (tu/poll-until 10000 (pos? (.getQueueLength permits)))
                  (deliver (releases (first @entered)) true)
                  @small-call
                  (run! #(deliver % true) (vals releases))
                  @big-call)))))))
      (is (= "small" (nth @entered 5))))))

(deftest search-turn-timeout-test
  (testing "a search that gets no turn in time fails as its own query, and the call keeps the other's results"
    (let [entered (atom nil)]
      (mt/with-test-user :rasta
        (do-with-search-turns
         1 50
         (fn [^Semaphore permits]
           (do-with-search-stub!
            [:search.engine/appdb]
            (fn [query]
              (reset! entered query)
              ;; Keep the only turn until the other query has queued for it and given up.
              (tu/poll-until 10000 (pos? (.getQueueLength permits)))
              (tu/poll-until 10000 (zero? (.getQueueLength permits)))
              [{:id 1 :model "card" :name query}])
            (fn []
              (let [results @(term-search! ["first" "second"])]
                (is (= [@entered] (mapv :name results)))
                (is (= (vec (remove #{@entered} ["first" "second"]))
                       (:failed-queries (meta results)))))))))))))

(deftest filters-only-search-takes-a-turn-test
  (testing "a listing with no queries waits for a search turn like any other search"
    (mt/with-test-user :rasta
      (do-with-search-turns
       0 50
       (fn [_]
         (do-with-search-stub!
          [:search.engine/appdb]
          (constantly [{:id 1 :model "card" :name "listed"}])
          #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"Too many searches are running"
                                 (search/search {:entity-types ["question"] :limit 10 :filters-only? true})))))))))

(deftest multi-query-total-is-deduped-not-summed-test
  (testing "under multi-query fusion, :total is the size of the deduped fused set, not the sum of
            per-query counts — the real reciprocal-rank-fusion feeds search-results, so an item
            appearing in both queries is counted once"
    (mt/with-test-user :rasta
      (mt/with-dynamic-fn-redefs [perms/impersonated-user? (fn [] false)
                                  perms/sandboxed-user? (fn [] false)
                                  ;; default engine only, so both queries run through the same ranked-fn* branch
                                  search.engine/active-engines (constantly [:search.engine/appdb])
                                  search.engine/default-engine (constantly :search.engine/appdb)
                                  ;; two queries, overlapping on item 1 (in both) — union is {1 2 3}, sum is 4
                                  search-core/ranked-results (fn [context]
                                                               (if (= (:search-string context) "a")
                                                                 [{:id 1 :model "card" :name "Shared"}
                                                                  {:id 2 :model "card" :name "OnlyA"}]
                                                                 [{:id 1 :model "card" :name "Shared"}
                                                                  {:id 3 :model "card" :name "OnlyB"}]))
                                  ;; the real search-results is app-db-bound; stand in with a faithful passthrough
                                  ;; that reports total over the (already fused + deduped) ranking it is handed.
                                  search-core/search-results (fn [_ctx _model-set ranked]
                                                               {:data (vec ranked) :total (count ranked)})]
        (let [results (search/search {:term-queries ["a" "b"] :entity-types ["question"] :limit 10})]
          ;; three distinct items survive fusion; total counts them once, not 2+2=4
          (is (= 3 (:total (meta results))))
          (is (= #{1 2 3} (set (map :id results)))))))))

(deftest best-rank-fusion-test
  (testing "an entity matching every query lower stays below the one a single query found first"
    (mt/with-test-user :rasta
      (do-with-search-stub!
       [:search.engine/appdb]
       {"weekly active users" [{:id 1 :model "card" :name "Weekly active users"}
                               {:id 2 :model "card" :name "Long document"}]
        "internal usage"      [{:id 3 :model "card" :name "Internal usage"}
                               {:id 2 :model "card" :name "Long document"}]
        "product analytics"   [{:id 4 :model "card" :name "Product analytics"}
                               {:id 2 :model "card" :name "Long document"}]}
       (fn []
         ;; Summed, the long document's three second places would put it first.
         (is (= 2 (->> (search/search {:term-queries ["weekly active users" "internal usage" "product analytics"]
                                       :entity-types ["question"]
                                       :limit        10})
                       (map :id)
                       last))))))))

(deftest fusion-tie-break-test
  (testing "entities that tie in the fusion keep the order they first appeared in, so the earlier query's comes first"
    (mt/with-test-user :rasta
      ;; More than eight entities, so the fused map is a hash map and its own order is no help.
      (let [card    (fn [id] {:id id :model "card" :name (str "Card " id)})
            queries {"first"  (mapv card [907 512 33 64])
                     "second" (mapv card [11 740 288 5])
                     "third"  (mapv card [376 19 821 450])}]
        (do-with-search-stub!
         [:search.engine/appdb]
         queries
         (fn []
           (is (= [907 11 376 512 740 19 33 288 821 64 5 450]
                  (map :id (search/search {:term-queries ["first" "second" "third"]
                                           :entity-types ["question"]
                                           :limit        20}))))))))))

(deftest partial-results-test
  (mt/with-test-user :rasta
    (doseq [[engines queries] [[[:search.engine/appdb]
                                {:term-queries ["orders" "broken"]}]
                               [[:search.engine/semantic :search.engine/appdb]
                                {:term-queries ["orders"] :semantic-queries ["broken"]}]]]
      (testing (str "engines " engines)
        (do-with-search-stub!
         engines
         {"orders" [{:id 1 :model "card" :name "Orders"}]}
         (fn []
           (let [search* #(search/search (merge queries {:entity-types ["question"]} %))]
             (testing "partial-results? keeps the other queries' results, lists the failed ones and logs the failure"
               (mt/with-log-messages-for-level [logs [metabase.metabot.tools.search :error]]
                 (let [results (search* {:partial-results? true})]
                   (is (= [1] (map :id results)))
                   (is (= {:total 1 :strong-total 1 :failed-queries ["broken"]} (meta results)))
                   (is (=? [{:level :error :e #(= "Search index unavailable" (ex-message %))}] (logs))))))
             (testing "without partial-results?, any failure fails the search"
               (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Search index unavailable" (search* {}))))
             (testing "a search where every query fails still fails"
               (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Search index unavailable"
                                     (search* {:term-queries     ["broken" "also broken"]
                                               :semantic-queries []
                                               :partial-results? true})))))))))
    (testing "a failed search that an engine folded from several queries lists every one of them"
      (do-with-search-stub!
       [:search.engine/semantic :search.engine/appdb]
       {"orders" [{:id 1 :model "card" :name "Orders"}]}
       (fn []
         (with-redefs [search.engine/disjunction (fn [engine terms]
                                                   (if (= :search.engine/appdb engine)
                                                     [(str/join " OR " terms)]
                                                     terms))]
           (is (= {:total 1 :strong-total 1 :failed-queries ["a" "b"]}
                  (meta (search/search {:semantic-queries ["orders"]
                                        :term-queries     ["a" "b"]
                                        :entity-types     ["question"]
                                        :partial-results? true}))))))))))

(deftest semantic-and-keyword-groups-run-concurrently-test
  (mt/with-test-user :rasta
    (testing "the semantic and keyword searches overlap, and ties still put the semantic group's hit first"
      (let [started  {"meaning" (promise), "orders" (promise)}
            other    {"meaning" "orders", "orders" "meaning"}
            overlap? (atom {})]
        (do-with-search-stub!
         [:search.engine/semantic :search.engine/appdb]
         (fn [query]
           ;; If the groups ran one after the other, the first search would wait out its timeout.
           (deliver (started query) true)
           (swap! overlap? assoc query (deref (started (other query)) 5000 false))
           [{:id (if (= "meaning" query) 1 2), :model "card", :name query}])
         (fn []
           (let [results (search/search {:semantic-queries ["meaning"]
                                         :term-queries     ["orders"]
                                         :entity-types     ["question"]})]
             (is (= {"meaning" true, "orders" true} @overlap?))
             (is (= [1 2] (map :id results)))
             (is (= {:total 2, :strong-total 2, :failed-queries []} (meta results))))))))
    (testing "both groups together still hold at most the turns there are"
      (let [running (atom 0)
            peak    (atom 0)]
        (do-with-search-turns
         2 10000
         (fn [_]
           (do-with-search-stub!
            [:search.engine/semantic :search.engine/appdb]
            (fn [query]
              (swap! peak max (swap! running inc))
              (Thread/sleep 20)
              (swap! running dec)
              [{:id 1, :model "card", :name query}])
            (fn []
              (search/search {:semantic-queries ["a" "b" "c"]
                              :term-queries     ["d" "e" "f"]
                              :entity-types     ["question"]})))))
        (is (<= @peak 2))))))

(deftest repeated-queries-are-searched-once-test
  (testing "a repeated keyword or semantic query is searched once, so its ranking enters the fusion once"
    (let [searched (atom [])]
      (mt/with-test-user :rasta
        (do-with-search-stub!
         [:search.engine/semantic :search.engine/appdb]
         {}
         (fn []
           (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [{:keys [search-string]}]
                                                                    (swap! searched conj search-string)
                                                                    [{:id 1 :model "card" :name "Orders"}])]
             (search/search {:term-queries     ["orders" "orders"]
                             :semantic-queries ["monthly sales" "monthly sales"]
                             :entity-types     ["question"]})
             (is (= #{"orders" "monthly sales"} (set @searched)))
             (is (= 2 (count @searched))))))))))

(deftest ^:parallel queries-are-capped-test
  (testing "a search takes at most ten keyword and ten semantic queries, since each runs as its own search"
    (doseq [schema [@#'search/keyword-queries-schema @#'search/semantic-queries-schema]]
      (is (mr/validate schema (repeat 10 "orders")))
      (is (not (mr/validate schema (repeat 11 "orders"))))))
  (testing "a caller that skips the tool schema, such as the Agent API, is refused too"
    (let [eleven (map #(str "query " %) (range 11))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"at most 10 keyword queries"
                            (search/search {:term-queries eleven})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"at most 10 keyword queries and 10 semantic queries"
                            (search/search {:semantic-queries eleven}))))))

(deftest ^:parallel postprocess-search-result-test
  (testing "table result postprocessing"
    (let [result {:model "table"
                  :id 1
                  :table_name "orders"
                  :name "Orders"
                  :description "Order table"
                  :database_id 42
                  :table_schema "public"
                  :updated_at "2024-01-01"
                  :created_at "2024-01-01"}
          expected {:id 1
                    :type "table"
                    :name "orders"
                    :display_name "Orders"
                    :description "Order table"
                    :database_id 42
                    :database_schema "public"
                    :official false
                    :updated_at "2024-01-01"
                    :created_at "2024-01-01"}]
      (is (= expected (#'search/postprocess-search-result result))))))

(deftest ^:parallel postprocess-search-result-curation-signals-test
  (testing "non-null curation signals (curated, official collection, table data_layer) carried through"
    (is (=? {:type       "table"
             :curated    true
             :official   true
             :data_layer "final"}
            (#'search/postprocess-search-result
             {:model          "table"
              :id             9
              :table_name     "Gold"
              :name           "Gold"
              :database_id    1
              :table_schema   "public"
              :curated        true
              :data_layer     "final"
              :collection     {:id 3 :name "Official" :authority_level "official"}})))))

(deftest ^:parallel search-result-xml-renders-curation-signals-test
  (testing "the XML the LLM sees carries curated and data_layer for a table result, and no data_authority"
    (let [result (#'search/postprocess-search-result
                  {:model          "table"
                   :id             9
                   :table_name     "Gold"
                   :name           "Gold"
                   :database_id    1
                   :table_schema   "public"
                   :curated        true
                   :data_authority "authoritative"
                   :data_layer     "final"
                   :collection     {:id 3 :name "Official" :authority_level "official"}})
          xml    (llm-shape/search-result->xml result)]
      (is (str/includes? xml "is_curated=\"true\""))
      (is (str/includes? xml "is_official=\"true\""))
      (is (str/includes? xml "data_layer=\"final\""))
      (is (not (str/includes? xml "data_authority"))))))

(deftest ^:parallel postprocess-search-result-library-membership-test
  (let [metric {:model  "metric", :id 9, :name "Completed deliveries"
                :scores [{:name :official-collection, :score 0, :weight 1, :contribution 0}]}]
    (testing "Library membership comes from the type of the result's collection"
      (is (true? (:in_library (#'search/postprocess-search-result
                               (assoc metric :collection {:id 3 :name "Metrics" :type "library-metrics"})))))
      (is (false? (:in_library (#'search/postprocess-search-result
                                (assoc metric :collection {:id 4 :name "Other" :type nil}))))))
    (testing "A result from an engine without the official collection score leaves membership unspecified"
      (let [result (assoc metric :scores [{:name :text, :score 1}])]
        (is (not (contains? (#'search/postprocess-search-result result) :in_library)))))))

(deftest search-tool-library-membership-test
  (mt/with-test-user :crowberto
    (mt/with-premium-features #{:library :official-collections}
      (search.tu/with-appdb-search-if-available-without-fallback
        (mt/with-temp [:model/Collection {library-id :id}  {:type collection/library-metrics-collection-type}
                       :model/Collection {official-id :id} {:authority_level "official"}]
          (mt/with-model-cleanup [:model/Card]
            (let [mp (mt/metadata-provider)
                  metric {:type                   :metric
                          :creator_id             api/*current-user-id*
                          :database_id            (mt/id)
                          :display                :scalar
                          :visualization_settings {}
                          :dataset_query          (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                      (lib/aggregate (lib/count)))}
                  [library-metric official-metric]
                  (card/create-cards! [(assoc metric :name "MembershipScope Cedar" :collection_id library-id)
                                       (assoc metric :name "MembershipScope Maple" :collection_id official-id)])
                  result (invoke-search [#'search/search-tool] {:keyword_queries ["MembershipScope"]
                                                                :entity_types    ["metric"]})
                  data (get-in result [:structured-output :data])
                  flags-by-id (u/for-map [hit data]
                                [(:id hit) (select-keys hit [:in_library :curated :official])])]
              (is (= {(:id library-metric)  {:in_library true,  :curated true, :official false}
                      (:id official-metric) {:in_library false, :curated true, :official true}}
                     flags-by-id)))))))))

(deftest search-tool-document-library-membership-test
  (mt/with-test-user :crowberto
    (mt/with-premium-features #{:library}
      (search.tu/with-appdb-search-if-available-without-fallback
        (mt/with-temp [:model/Collection {library-id :id} {:type collection/library-dashboards-collection-type}
                       :model/Collection {plain-id :id}   {}
                       :model/Document {library-doc-id :id} {:name          "MembershipScope Birch"
                                                             :collection_id library-id
                                                             :document      "{\"type\":\"doc\"}"
                                                             :creator_id    (mt/user->id :crowberto)}
                       :model/Document {plain-doc-id :id} {:name          "MembershipScope Alder"
                                                           :collection_id plain-id
                                                           :document      "{\"type\":\"doc\"}"
                                                           :creator_id    (mt/user->id :crowberto)}]
          (search-core/reindex! {:async? false, :in-place? true})
          (let [result (invoke-search [#'search/search-tool] {:keyword_queries ["MembershipScope"]
                                                              :entity_types    ["document"]})]
            (is (= {library-doc-id {:in_library true,  :curated true}
                    plain-doc-id   {:in_library false, :curated false}}
                   (u/for-map [hit (get-in result [:structured-output :data])]
                     [(:id hit) (select-keys hit [:in_library :curated])])))))))))

(deftest search-tool-official-flag-follows-mark-official-test
  (mt/with-test-user :crowberto
    (mt/with-premium-features #{:official-collections :remote-sync :content-verification}
      (search.tu/with-appdb-search-if-available-without-fallback
        (mt/with-temp [:model/Collection {official-id :id} {:authority_level "official"}
                       :model/Collection {synced-id :id}   {:is_remote_synced true}
                       :model/Collection {plain-id :id}    {}]
          (mt/with-model-cleanup [:model/Card]
            (let [mp     (mt/metadata-provider)
                  metric {:type                   :metric
                          :creator_id             api/*current-user-id*
                          :database_id            (mt/id)
                          :display                :scalar
                          :visualization_settings {}
                          :dataset_query          (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                      (lib/aggregate (lib/count)))}
                  [official-metric synced-metric verified-metric]
                  (card/create-cards! [(assoc metric :name "OfficialFlag Cedar" :collection_id official-id)
                                       (assoc metric :name "OfficialFlag Maple" :collection_id synced-id)
                                       (assoc metric :name "OfficialFlag Birch" :collection_id plain-id)])
                  flags-by-id #(u/for-map [hit (get-in (invoke-search [#'search/search-tool]
                                                                      {:keyword_queries ["OfficialFlag"]
                                                                       :entity_types    ["metric"]})
                                                       [:structured-output :data])]
                                 [(:id hit) (assoc (select-keys hit [:official :verified :moderated_status])
                                                   :authority_level (get-in hit [:collection :authority_level]))])]
              (mt/with-verified! {:card [(:id verified-metric)]}
                (testing "while synced content is official, only synced content is official, and nothing is verified"
                  (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly true)]
                    (is (= {(:id official-metric) {:official false, :verified false, :authority_level nil}
                            (:id synced-metric)   {:official true, :verified false, :authority_level nil}
                            (:id verified-metric) {:official false, :verified false, :authority_level nil}}
                           (flags-by-id)))))
                (testing "while it isn't, content in Official collections is official, and verified content is verified"
                  (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly false)]
                    (is (= {(:id official-metric) {:official true, :verified false, :authority_level "official"}
                            (:id synced-metric)   {:official false, :verified false, :authority_level nil}
                            (:id verified-metric) {:official         false
                                                   :verified         true
                                                   :moderated_status "verified"
                                                   :authority_level  nil}}
                           (flags-by-id)))))))))))))

(deftest ^:parallel postprocess-search-result-test-2
  (testing "model (dataset) result postprocessing"
    (let [result {:model "dataset"
                  :id 2
                  :name "Sales Model"
                  :description "Model for sales"
                  :database_id 43
                  :verified true
                  :collection nil
                  :updated_at "2024-01-02"
                  :created_at "2024-01-02"}
          expected {:id 2
                    :type "model"
                    :name "Sales Model"
                    :description "Model for sales"
                    :database_id 43
                    :verified true
                    :official false
                    :collection {}
                    :updated_at "2024-01-02"
                    :created_at "2024-01-02"}]
      (is (= expected (#'search/postprocess-search-result result))))))

(deftest ^:parallel postprocess-search-result-test-3
  (testing "transform result postprocessing"
    (let [result {:model "transform"
                  :id 3
                  :name "User Transform"
                  :description "Transform for users"
                  :database_id 44
                  :updated_at "2024-01-03"
                  :created_at "2024-01-03"}
          expected {:id 3
                    :type "transform"
                    :name "User Transform"
                    :description "Transform for users"
                    :database_id 44
                    :updated_at "2024-01-03"
                    :created_at "2024-01-03"}]
      (is (= expected (#'search/postprocess-search-result result))))))

(deftest ^:parallel postprocess-search-result-test-4
  (testing "dashboard result postprocessing"
    (let [result {:model "dashboard"
                  :id 3
                  :name "Main Dashboard"
                  :description "Dashboard desc"
                  :verified false
                  :can_write false
                  :collection {:id 10 :name "Finance" :authority_level "official"}
                  :updated_at "2024-01-03"
                  :created_at "2024-01-03"}
          expected {:id 3
                    :type "dashboard"
                    :name "Main Dashboard"
                    :description "Dashboard desc"
                    :verified false
                    :can_write false
                    :official true
                    :collection {:id 10 :name "Finance" :authority_level "official"}
                    :updated_at "2024-01-03"
                    :created_at "2024-01-03"}]
      (is (= expected (#'search/postprocess-search-result result))))))

(deftest ^:parallel postprocess-document-search-result-test
  (testing "document result postprocessing"
    (let [result   {:model      "document"
                    :id         8
                    :name       "Quarterly plan"
                    :can_write  false
                    :collection {:id 10 :name "Finance" :authority_level "official"}
                    :updated_at "2024-01-03"
                    :created_at "2024-01-02"}
          expected {:id          8
                    :type        "document"
                    :name        "Quarterly plan"
                    :description nil
                    :can_write   false
                    :official    true
                    :collection  {:id 10 :name "Finance" :authority_level "official"}
                    :updated_at  "2024-01-03"
                    :created_at  "2024-01-02"}]
      (is (= expected (#'search/postprocess-search-result result))))))

(deftest ^:parallel postprocess-search-result-test-5
  (testing "question (card) result postprocessing with moderated_status"
    (let [result {:model "card"
                  :id 4
                  :name "Q1"
                  :description "Question desc"
                  :moderated_status "verified"
                  :collection {:id 11 :name "Analytics" :authority_level nil}
                  :updated_at "2024-01-04"
                  :created_at "2024-01-04"}
          expected {:id 4
                    :type "question"
                    :name "Q1"
                    :description "Question desc"
                    :database_id nil
                    :verified true
                    :official false
                    :moderated_status "verified"
                    :collection {:id 11 :name "Analytics" :authority_level nil}
                    :updated_at "2024-01-04"
                    :created_at "2024-01-04"}]
      (is (= expected (#'search/postprocess-search-result result))))))

(deftest ^:parallel postprocess-search-result-test-6
  (testing "metric result postprocessing"
    (let [result {:model "metric"
                  :id 5
                  :name "Revenue"
                  :description "Metric desc"
                  :verified nil
                  :updated_at "2024-01-05"
                  :created_at "2024-01-05"}
          expected {:id 5
                    :type "metric"
                    :name "Revenue"
                    :description "Metric desc"
                    :database_id nil
                    :verified false
                    :official false
                    :collection {}
                    :updated_at "2024-01-05"
                    :created_at "2024-01-05"}]
      (is (= expected (#'search/postprocess-search-result result))))))

(deftest ^:parallel postprocess-search-result-test-7
  (testing "database result postprocessing"
    (let [result {:model "database"
                  :id 6
                  :name "Production DB"
                  :description "Main database"
                  :updated_at "2024-01-06"
                  :created_at "2024-01-06"}
          expected {:id 6
                    :type "database"
                    :name "Production DB"
                    :description "Main database"
                    :updated_at "2024-01-06"
                    :created_at "2024-01-06"}]
      (is (= expected (#'search/postprocess-search-result result))))))

(deftest ^:parallel postprocess-search-result-measure-segment-test
  (testing "measure and segment results carry their base table from the index row, and no collection fields"
    (doseq [model ["measure" "segment"]]
      (is (= {:id                5
              :type              model
              :name              "Big Orders"
              :description       "desc"
              :updated_at        "2024-01-05"
              :created_at        "2024-01-05"
              :database_id       2
              :base_table_id     10
              :base_table_name   "ORDERS"
              :base_table_schema "PUBLIC"}
             (#'search/postprocess-search-result {:model        model
                                                  :id           5
                                                  :name         "Big Orders"
                                                  :description  "desc"
                                                  :updated_at   "2024-01-05"
                                                  :created_at   "2024-01-05"
                                                  :database_id  2
                                                  :table_id     10
                                                  :table_name   "ORDERS"
                                                  :table_schema "PUBLIC"}))))))

(deftest tool-default-entity-types-test
  (testing "tool variants restrict default entity types to their allowed set"
    (mt/with-test-user :rasta
      (with-redefs [perms/impersonated-user? (fn [] false)
                    perms/sandboxed-user? (fn [] false)
                    api/*current-user-id* 1]
        (testing "nlq-search-tool with no entity_types searches only the queryable types"
          (let [captured (atom nil)]
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [context]
                                                                     (reset! captured (:models context))
                                                                     [])]
              (invoke-search [#'search/nlq-search-tool] {:keyword_queries ["x"]}))
            (is (= #{"card"
                     "dataset"
                     "measure"
                     "metric"
                     "segment"
                     "table"}
                   @captured))
            (is (not (contains? @captured "dashboard")))
            (is (not (contains? @captured "transform")))
            (is (not (contains? @captured "database")))))
        (testing "sql-search-tool with no entity_types searches only table/model"
          (let [captured (atom nil)]
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [context]
                                                                     (reset! captured (:models context))
                                                                     [])]
              (invoke-search [#'search/sql-search-tool] {:keyword_queries ["x"] :database_id (mt/id)}))
            (is (= #{"table" "dataset"} @captured))))
        (testing "general search includes documents in its default entity types"
          (let [captured (atom nil)]
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [context]
                                                                     (reset! captured (:models context))
                                                                     [])]
              (invoke-search [#'search/search-tool] {:keyword_queries ["x"]}))
            (is (contains? @captured "document"))))
        (testing "agent-supplied entity_types narrow the default allowed set"
          (let [captured (atom nil)]
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [context]
                                                                     (reset! captured (:models context))
                                                                     [])]
              (invoke-search [#'search/nlq-search-tool] {:keyword_queries ["x"] :entity_types ["metric"]}))
            (is (= #{"metric"} @captured))))
        (testing "agent-supplied measure and segment types reach the engine unchanged"
          (let [captured (atom nil)]
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [context]
                                                                     (reset! captured (:models context))
                                                                     [])]
              (invoke-search [#'search/search-tool] {:keyword_queries ["x"] :entity_types ["measure" "segment"]}))
            (is (= #{"measure" "segment"} @captured))))
        (testing "NLQ search accepts document and dashboard destination types"
          (let [captured (atom nil)]
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [context]
                                                                     (reset! captured (:models context))
                                                                     [])]
              (invoke-search [#'search/nlq-search-tool] {:keyword_queries ["plan"]
                                                         :entity_types    ["document" "dashboard"]}))
            (is (= #{"document" "dashboard"} @captured))))))))

(deftest tool-limit-test
  (testing "tool variants apply the :limit arg with default 10 and cap 50"
    (mt/with-test-user :rasta
      (with-redefs [perms/impersonated-user? (fn [] false)
                    perms/sandboxed-user? (fn [] false)
                    api/*current-user-id* 1]
        (testing "default limit is 10 when not provided"
          (let [captured (atom nil)]
            ;; limit/offset moved out of the per-query ranked-results context into the single
            ;; paginate step, so the limit assertion now reads the search-results context.
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [_] [])
                                        search-core/search-results (fn [context _ _]
                                                                     (reset! captured (:limit-int context))
                                                                     {:data [] :total 0})]
              (invoke-search [#'search/search-tool] {:keyword_queries ["x"]}))
            (is (= 10 @captured))))
        (testing "explicit limit is honored"
          (let [captured (atom nil)]
            (mt/with-dynamic-fn-redefs [search-core/ranked-results (fn [_] [])
                                        search-core/search-results (fn [context _ _]
                                                                     (reset! captured (:limit-int context))
                                                                     {:data [] :total 0})]
              (invoke-search [#'search/search-tool] {:keyword_queries ["x"] :limit 25}))
            (is (= 25 @captured))))
        (testing "limits below 1 or above 50 are rejected by schema validation"
          (doseq [limit [0 75]]
            (is (=? {:error {:class :validation :code :invalid-arguments}}
                    (invoke-search [#'search/search-tool] {:keyword_queries ["x"] :limit limit})))))))))

(deftest ^:parallel search-failure-test
  (testing "a missing search index lets the agent browse what the search was limited to (BOT-2540)"
    (mt/with-test-user :crowberto
      (mt/with-dynamic-fn-redefs [search/search (fn [_] (throw (ex-info "Search Index not found."
                                                                        {:search/index-not-found? true})))]
        (let [instance-step (str "Find the data with `read_resource` instead: read `metabase://collections` for "
                                 "metrics, models, questions and dashboards, or `metabase://databases`, then "
                                 "`metabase://database/{id}/tables`, for tables.")
              no-retry-step (str "Do not call `search` again in this turn. If you cannot find the data another "
                                 "way, tell the user that search is unavailable right now.")
              confined      {:entity_id metabot.config/embedded-metabot-id :collection_id 42}]
          (doseq [[scope tool-var extra-args metabot profile-id step]
                  [["the instance" #'search/search-tool {} nil "internal" instance-step]
                   ["the instance" #'search/nlq-search-tool {} nil "nlq" instance-step]
                   ["one database" #'search/sql-search-tool {:database_id (mt/id)} nil "sql"
                    (str "Find the data with `read_resource` instead: read `metabase://database/" (mt/id)
                         "/tables` and `metabase://database/" (mt/id) "/models`.")]
                   ["a confined collection" #'search/search-tool {} confined "internal"
                    "Find the data with `read_resource` instead: read `metabase://collection/42/items`."]
                   ["a confined collection" #'search/nlq-search-tool {} {:collection_id 42} "nlq"
                    "Find the data with `read_resource` instead: read `metabase://collection/42/items`."]
                   ["a confined collection" (document-profile-search-tool) {} {:collection_id 42}
                    "document-generate-content"
                    "Find the data with `read_resource` instead: read `metabase://collection/42/items`."]
                   ["the instance" (document-profile-search-tool) {} nil "document-generate-content" instance-step]
                   ;; `read_resource` shows only verified content here too, so the browse step stays
                   ["verified content" #'search/search-tool {} {:use_verified_content true} "internal" instance-step]
                   ;; Profiles exempt from curation, where `read_resource` shows unverified content
                   ["verified content" #'search/nlq-search-tool {} {:use_verified_content true} "nlq-fallback" nil]
                   ["verified content" #'search/sql-search-tool {:database_id (mt/id)} {:use_verified_content true}
                    "sql" nil]
                   ["verified content" #'search/nlq-search-tool {} (assoc confined :use_verified_content true)
                    "nlq" nil]]]
            (testing (str tool-var " limited to " scope " under " profile-id)
              (is (= {:error  {:class :recoverable :code ::search/search-failed}
                      :output (str/join "\n" (remove nil? ["Search failed." step no-retry-step]))}
                     (invoke-search [tool-var #'metabot.tools/read-resource-tool]
                                    (merge extra-args {:keyword_queries ["orders"]})
                                    metabot
                                    profile-id)))))
          (testing "a profile without `read_resource`, like slackbot, is still told to stop searching"
            (is (= {:error  {:class :recoverable :code ::search/search-failed}
                    :output (str "Search failed.\n" no-retry-step)}
                   (invoke-search [#'search/search-tool] {:keyword_queries ["orders"]})))))))))

(deftest search-failure-is-recoverable-only-for-a-missing-index-test
  (mt/with-test-user :crowberto
    (doseq [[description ex expected-error]
            [["a missing index" (ex-info "Search Index not found." {:search/index-not-found? true})
              {:class :recoverable :code ::search/search-failed}]
             ["a missing index in the cause chain, as an engine that wraps its errors throws it"
              (ex-info "Error executing semantic search" {:type :semantic-search-error}
                       (ex-info "Search Index not found." {:search/index-not-found? true}))
              {:class :recoverable :code ::search/search-failed}]
             ["a failure nobody planned for" (ex-info "Boom" {})
              {:class :unrecoverable :code :internal}]]
            queries [["orders"] ["orders" "invoices"]]]
      ;; Several queries run in futures, so this also checks that the futures do not change the outcome.
      ;; Outside H2, appdb joins keyword queries into one query, so keep them separate.
      (testing (str description ", with " (count queries) " queries")
        (with-redefs [search.engine/disjunction  (fn [_ terms] terms)
                      search-core/ranked-results (fn [_] (throw ex))]
          (is (= expected-error
                 (:error (invoke-search [#'search/search-tool] {:keyword_queries queries})))))))))

(deftest ^:parallel scalar-search-args-test
  (testing "a scalar where an array is declared is rejected with guidance on how to repair the call"
    (doseq [[field value message]
            [[:keyword_queries  "metabot byok"
              "Invalid tool arguments: `keyword_queries` must be an array of at most 10 strings; received a string."]
             [:semantic_queries "monthly revenue"
              "Invalid tool arguments: `semantic_queries` must be an array of at most 10 strings; received a string."]
             [:entity_types     "table"
              "Invalid tool arguments: `entity_types` must be an array of supported entity type strings; received a string."]]]
      (testing (str "a scalar " field)
        (is (= message
               (test-util/tool-boundary-error "search" #'metabot.tools/search-tool {field value})))))))

(deftest ^:parallel repeated-bad-search-args-test
  (testing "one mistake repeated across a long list does not hide a later argument's error"
    (is (= (str "Invalid tool arguments: `entity_types[0]`, `[1]`, `[2]` and 197 more should be either "
                "\"dashboard\", \"document\", \"measure\", \"metric\", \"model\", \"question\", \"segment\" "
                "or \"table\"; received a number. `keyword_queries[1]` should be a string; received a number.")
           (test-util/tool-boundary-error "search" #'metabot.tools/search-tool
                                          {:entity_types    (vec (repeat 200 5))
                                           :keyword_queries ["orders" 5]})))))

(deftest ^:parallel scalar-search-args-every-variant-test
  (testing "every search tool variant rejects a scalar the same way"
    (doseq [[tool-var extra-args] [[#'metabot.tools/search-tool {}]
                                   [#'metabot.tools/sql-search-tool {:database_id 1}]
                                   [#'metabot.tools/nlq-search-tool {}]]]
      (testing (str tool-var)
        (is (= "Invalid tool arguments: `keyword_queries` must be an array of at most 10 strings; received a string."
               (test-util/tool-boundary-error "search" tool-var
                                              (assoc extra-args :keyword_queries "metabot byok"))))))))

(deftest other-user-collection-test
  (testing "excludes entities from other users' collections"
    (mt/with-test-user :crowberto
      (search.tu/with-temp-index-table
        (let [admins-coll-id (t2/select-one-pk :model/Collection :personal_owner_id api/*current-user-id*)
              others-coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :rasta))]
          (mt/with-model-cleanup [:model/Dashboard :model/Collection]
            (let [[{public-coll-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
                  [{dash-id-1 :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "Our Dashboard",  :collection_id public-coll-id})])
                  [{dash-id-2 :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "My Dashboard",   :collection_id admins-coll-id})])
                  [{dash-id-3 :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "Your Dashboard", :collection_id others-coll-id})])
                  test-dashboard-ids #{dash-id-1 dash-id-2 dash-id-3}]
              (is (= #{"Our Dashboard" "My Dashboard"}
                     (->> (search/search {:term-queries ["Dashboard"]})
                          (filter (fn [{:keys [id type]}] (and (= "dashboard" type) (contains? test-dashboard-ids id))))
                          (map :name)
                          (set)))))))))))

(deftest document-search-test
  (testing "search can discover documents by name"
    (mt/with-test-user :crowberto
      (search.tu/with-temp-index-table
        (mt/with-model-cleanup [:model/Document]
          (let [[{document-id :id}] (document/create-documents! [(merge (dissoc (mt/with-temp-defaults :model/Document) :created_at :updated_at) {:name "Quarterly planning sh1b0le#doc"})])
                result (->> (search/search {:term-queries ["sh1b0le#doc"]
                                            :entity-types ["document"]})
                            (filter #(= document-id (:id %)))
                            first)]
            (is (= "document" (:type result)))
            (is (= "Quarterly planning sh1b0le#doc" (:name result)))))))))

(deftest validate-and-enrich-documents-test
  (testing "stale document search hits are removed using the live model"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Document {document-id :id} {:name "Existing document"}]
        (let [results [{:id document-id :type "document" :name "Existing document"}
                       {:id Integer/MAX_VALUE :type "document" :name "Deleted document"}
                       {:id 1 :type "dashboard" :name "Unrelated dashboard"}]]
          (is (= [{:id document-id :type "document" :name "Existing document" :can_write true}
                  {:id 1 :type "dashboard" :name "Unrelated dashboard"}]
                 (#'search/validate-and-enrich-documents false results))))))))

(deftest document-search-respects-collection-permissions-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Document   {document-id :id}   {:collection_id collection-id}]
      (let [hit {:id document-id, :type "document"}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) collection-id)
        (mt/with-test-user :rasta
          (is (= [(assoc hit :can_write false)]
                 (#'search/validate-and-enrich-documents false [hit]))))
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
        (testing "a non-admin with write access gets can_write from the narrow rows"
          (mt/with-test-user :rasta
            (is (= [(assoc hit :can_write true)]
                   (#'search/validate-and-enrich-documents false [hit])))))
        (perms/revoke-collection-permissions! (perms-group/all-users) collection-id)
        (mt/with-test-user :rasta
          (is (empty? (#'search/validate-and-enrich-documents false [hit]))))))))

(deftest archived-document-hits-survive-an-archived-search-test
  (testing "GHY-4137: the staleness check must validate document hits against the archived set the
            search actually asked for. With a hardcoded `:archived false`, every archived document
            was dropped from the page while `:total` still counted it — an empty page no offset
            could ever reach."
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Document {archived-id :id} {:name "Archived doc" :archived true}
                     :model/Document {active-id :id} {:name "Active doc" :archived false}]
        (testing "an archived hit survives an archived search"
          (is (= [archived-id]
                 (map :id (#'search/validate-and-enrich-documents
                           true
                           [{:id archived-id :type "document" :name "Archived doc"}])))))
        (testing "an active hit is stale for an archived search"
          (is (= []
                 (#'search/validate-and-enrich-documents
                  true
                  [{:id active-id :type "document" :name "Active doc"}]))))
        (testing "the active search is unchanged: active survives, archived is stale"
          (is (= [active-id]
                 (map :id (#'search/validate-and-enrich-documents
                           false
                           [{:id active-id :type "document" :name "Active doc"}]))))
          (is (= []
                 (#'search/validate-and-enrich-documents
                  false
                  [{:id archived-id :type "document" :name "Archived doc"}]))))))))

(deftest enrich-with-collection-descriptions-test
  (mt/with-premium-features #{:content-verification}
    (mt/with-test-user :crowberto
      (search.tu/with-temp-index-table
        (mt/with-model-cleanup [:model/Dashboard :model/Collection]
          (let [[{finance-coll-id :id}] (collection/create-collections! [{:name "Finance Team"
                                                                          :description "Finance team collection"}])
                [{analytics-coll-id :id}] (collection/create-collections! [{:name "Analytics"
                                                                            :description "Analytics collection"}])
                [{no-desc-coll-id :id}] (collection/create-collections! [{:name "No Description"}])
                [{dash-1-id :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "Finance Dashboard"
                                                                                                                                                   :collection_id finance-coll-id})])
                [{dash-2-id :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "Analytics Dashboard"
                                                                                                                                                   :collection_id analytics-coll-id})])
                [{dash-3-id :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "No Desc Dashboard"
                                                                                                                                                   :collection_id no-desc-coll-id})])]
            (testing "search results include collection descriptions"
              (let [results (search/search {:term-queries ["Dashboard"]})
                    test-dashboard-ids #{dash-1-id dash-2-id dash-3-id}
                    test-results (->> results
                                      (filter (fn [{:keys [id type]}]
                                                (and (= "dashboard" type)
                                                     (contains? test-dashboard-ids id)))))]
                (testing "includes collection descriptions when present"
                  (let [finance-dash (u/seek #(= dash-1-id (:id %)) test-results)
                        analytics-dash (u/seek #(= dash-2-id (:id %)) test-results)]
                    (is (= "Finance team collection" (get-in finance-dash [:collection :description])))
                    (is (= "Analytics collection" (get-in analytics-dash [:collection :description])))))
                (testing "handles nil collection descriptions"
                  (let [no-desc-dash (u/seek #(= dash-3-id (:id %)) test-results)]
                    (is (nil? (get-in no-desc-dash [:collection :description])))
                    (is (= "No Description" (get-in no-desc-dash [:collection :name])))))))))))))

(deftest enrich-with-portable-entity-ids-test
  (testing "saved-question and model search results expose `portable_entity_id` (the card's NanoID)\nso the LLM can use it verbatim as `source-card:` without a follow-up read_resource call"
    (mt/with-test-user :crowberto
      (search.tu/with-temp-index-table
        (mt/with-model-cleanup [:model/Card]
          (let [mp (mt/metadata-provider)
                [{q-id :id q-eid :entity_id} {m-id :id m-eid :entity_id}]
                (card/create-cards! [{:name                   "PortableEID Sample Question"
                                      :type                   :question
                                      :creator_id             (mt/user->id :rasta)
                                      :database_id            (mt/id)
                                      :display                :table
                                      :visualization_settings {}
                                      :dataset_query          (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                  (lib/aggregate (lib/count)))}
                                     {:name                   "PortableEID Sample Model"
                                      :type                   :model
                                      :creator_id             (mt/user->id :rasta)
                                      :database_id            (mt/id)
                                      :display                :table
                                      :visualization_settings {}
                                      :dataset_query          (lib/query mp (lib.metadata/table mp (mt/id :orders)))}])]
            (mt/with-model-cleanup [:model/Dashboard]
              (let [[{dash-id :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "PortableEID Sample Dashboard"})])
                    results      (search/search {:term-queries ["PortableEID Sample"]})
                    by-id        (into {} (map (juxt (juxt :id :type) identity)) results)
                    question-res (get by-id [q-id "question"])
                    model-res    (get by-id [m-id "model"])
                    dash-res     (get by-id [dash-id "dashboard"])]
                (testing "question results carry :portable_entity_id copied from the card's entity_id"
                  (is (some? question-res) "expected the question to appear in search results")
                  (is (= q-eid (:portable_entity_id question-res))))
                (testing "model results carry :portable_entity_id too"
                  (is (some? model-res) "expected the model to appear in search results")
                  (is (= m-eid (:portable_entity_id model-res))))
                (testing "dashboard results do NOT get :portable_entity_id (source-card only accepts cards)"
                  (is (some? dash-res) "expected the dashboard to appear in search results")
                  (is (not (contains? dash-res :portable_entity_id))))))))))))

(deftest measure-segment-search-test
  (testing "measure and segment hits carry a portable entity id and their base table's portable FK, as metrics do"
    (mt/with-test-user :crowberto
      (search.tu/with-temp-index-table
        (mt/with-model-cleanup [:model/Segment :model/Measure]
          (let [[{measure-id :id measure-eid :entity_id}] (measure/create-measures! [(merge (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at) {:name       "MeasureSearch Sample Revenue"
                                                                                                                                                                     :definition (let [mp (mt/metadata-provider)]
                                                                                                                                                                                   (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                                                                                                                                       (lib/aggregate (lib/count))))})])
                [{segment-id :id segment-eid :entity_id}] (segment/create-segments! [(merge (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at) {:name       "MeasureSearch Sample Big Orders"
                                                                                                                                                                     :definition (let [mp (mt/metadata-provider)]
                                                                                                                                                                                   (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                                                                                                                                       (lib/filter (lib/= 1 1))))})])
                db-name (t2/select-one-fn :name :model/Database :id (mt/id))
                by-key  (into {} (map (juxt (juxt :type :id) identity))
                              (search/search {:term-queries ["MeasureSearch Sample"]}))]
            (is (=? {:type                   "measure"
                     :name                   "MeasureSearch Sample Revenue"
                     :database_id            (mt/id)
                     :database_name          db-name
                     :portable_entity_id     measure-eid
                     :base_table_id          (mt/id :orders)
                     :base_table_portable_fk [db-name "PUBLIC" "ORDERS"]}
                    (get by-key ["measure" measure-id])))
            (is (=? {:type                   "segment"
                     :name                   "MeasureSearch Sample Big Orders"
                     :database_id            (mt/id)
                     :database_name          db-name
                     :portable_entity_id     segment-eid
                     :base_table_id          (mt/id :orders)
                     :base_table_portable_fk [db-name "PUBLIC" "ORDERS"]}
                    (get by-key ["segment" segment-id])))
            (testing "the XML the agent sees carries a read_resource uri and the portable ids"
              (let [xml (llm-shape/search-results->xml (vals by-key))]
                (is (str/includes? xml (str "<measure id=\"" measure-id "\" uri=\"metabase://measure/" measure-id "\"")))
                (is (str/includes? xml (str "<segment id=\"" segment-id "\" uri=\"metabase://segment/" segment-id "\"")))
                (is (str/includes? xml (str "portable_entity_id=\"" measure-eid "\"")))
                (is (str/includes? xml "base_table_fully_qualified_name=\"PUBLIC.ORDERS\""))))))))))

(deftest entity-refs->search-results-test
  (testing "hydrates {:model :id} refs (as stored by the semantic layer) into enriched search records"
    (mt/with-test-user :crowberto
      (mt/with-temp [:model/Card {m-id :id m-eid :entity_id}
                     {:name "Hydrate Sample Model" :type :model
                      :database_id (mt/id) :table_id (mt/id :orders)
                      :dataset_query {:database (mt/id) :type :query
                                      :query {:source-table (mt/id :orders)}}}]
        (mt/with-temp [:model/Card {q-id :id} {:name "Hydrate Sample Question"
                                               :database_id (mt/id) :table_id (mt/id :orders)
                                               :dataset_query {:database (mt/id) :type :query
                                                               :query {:source-table (mt/id :orders)}}}]
          (let [results (search/entity-refs->search-results
                         [{:model "model" :id m-id}
                          {:model "table" :id (mt/id :orders)}
                          {:model "card" :id q-id}              ; normalized to "question"
                          {:model "model" :id Integer/MAX_VALUE}]) ; nonexistent → dropped
                by-id   (into {} (map (juxt (juxt :type :id) identity)) results)]
            (testing "model ref hydrates with type, name, and portable_entity_id"
              (is (=? {:type "model" :name "Hydrate Sample Model" :portable_entity_id m-eid
                       :database_id (mt/id)}
                      (get by-id ["model" m-id]))))
            (testing "table ref hydrates with type table and a database name"
              (is (=? {:type "table" :database_id (mt/id) :database_name string?}
                      (get by-id ["table" (mt/id :orders)]))))
            (testing "a card ref hydrates as the agent-facing type question"
              (is (=? {:type "question" :name "Hydrate Sample Question"}
                      (get by-id ["question" q-id]))))
            (testing "refs whose entity no longer exists are dropped"
              (is (= 3 (count results))))))))))

(deftest entity-refs->search-results-same-card-two-types-test
  (testing "a card referenced under two (possibly stale) type strings collapses to one record with its current type"
    (mt/with-test-user :crowberto
      (mt/with-temp [:model/Card {c-id :id} {:name "Dual Typed" :type :model
                                             :database_id (mt/id) :table_id (mt/id :orders)
                                             :dataset_query {:database (mt/id) :type :query
                                                             :query {:source-table (mt/id :orders)}}}]
        (let [results (search/entity-refs->search-results
                       [{:model "model" :id c-id} {:model "metric" :id c-id}])]
          (is (= [["model" c-id]] (map (juxt :type :id) results))
              "one record, carrying the card's current type"))))))

(deftest entity-refs->search-results-respects-read-perms-test
  (testing "hydration drops entities the current user can't read — a curated entry may point at a restricted one"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {coll-id :id} {}
                     :model/Card {restricted-id :id}
                     {:name "Secret Card" :collection_id coll-id
                      :database_id (mt/id) :table_id (mt/id :orders)
                      :dataset_query {:database (mt/id) :type :query
                                      :query {:source-table (mt/id :orders)}}}]
        (let [refs [{:model "card" :id restricted-id}]]
          (testing "a superuser can read it"
            (mt/with-test-user :crowberto
              (is (= [restricted-id] (map :id (search/entity-refs->search-results refs))))))
          (testing "a user without access to its collection does not see it"
            (mt/with-test-user :rasta
              (is (empty? (search/entity-refs->search-results refs))))))))))

(deftest entity-refs->search-results-verified-follows-mark-official-test
  (mt/with-test-user :crowberto
    (mt/with-temp [:model/Card {verified-id :id} {:type :model}
                   :model/Card {plain-id :id}    {:type :model}
                   :model/ModerationReview _     {:moderated_item_id   verified-id
                                                  :moderated_item_type "card"
                                                  :moderator_id        (mt/user->id :crowberto)
                                                  :status              "verified"
                                                  :most_recent         true}]
      (let [verified #(into #{}
                            (comp (filter :verified) (map :id))
                            (search/entity-refs->search-results [{:model "model" :id verified-id}
                                                                 {:model "model" :id plain-id}]))]
        (testing "while synced content is official, no model is verified"
          (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly true)]
            (is (= #{} (verified)))))
        (testing "while synced content isn't official, the model whose latest review is verified is verified"
          (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly false)]
            (is (= #{verified-id} (verified)))))))))

(def ^:private metric-source-keys
  "Every key [[metabase.metabot.tools.util/metric-source-fields]] can set, so `select-keys` over it asserts presence and
  absence in one comparison."
  [:base_table_id :base_table_name :base_table_schema :base_table_portable_fk
   :source_card_id :source_card_name :source_card_portable_entity_id
   :source_unavailable])

(deftest enrich-with-metric-sources-base-table-test
  (testing (str "Metric search results carry `base_table_*` fields so the LLM can write\n"
                "`source-table:` without a separate read_resource call. We look up\n"
                "`report_card.table_id` → `metabase_table.{schema,name}` and assemble the\n"
                "portable FK `[database_name, schema, table_name]`. This closes the failure\n"
                "mode where the LLM saw a metric in search, had its portable_entity_id, but\n"
                "hallucinated the base table (`[<db>, public, customers]`).")
    (mt/with-test-user :crowberto
      (search.tu/with-temp-index-table
        (mt/with-model-cleanup [:model/Card]
          (let [mp                (mt/metadata-provider)
                [{metric-id :id}] (card/create-cards! [{:name                   "BaseTable Sample Metric"
                                                        :type                   :metric
                                                        :creator_id             (mt/user->id :rasta)
                                                        :database_id            (mt/id)
                                                        :display                :table
                                                        :visualization_settings {}
                                                        :dataset_query          (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                                    (lib/aggregate (lib/count)))}])
                results           (search/search {:term-queries ["BaseTable Sample Metric"]})
                by-id             (into {} (map (juxt (juxt :id :type) identity)) results)
                metric-res        (get by-id [metric-id "metric"])
                db-name           (t2/select-one-fn :name :model/Database :id (mt/id))
                orders-t          (t2/select-one [:model/Table :schema :name] :id (mt/id :orders))]
            (is (some? metric-res) "metric should appear in search results")
            (testing "base_table_* fields are populated"
              (is (= (mt/id :orders) (:base_table_id metric-res)))
              (is (= (:name orders-t) (:base_table_name metric-res)))
              (is (= (:schema orders-t) (:base_table_schema metric-res))))
            (testing "base_table_portable_fk is `[database_name, schema, table_name]`"
              (is (= [db-name (:schema orders-t) (:name orders-t)]
                     (:base_table_portable_fk metric-res))))))))))

(deftest enrich-with-metric-sources-respects-table-permissions-test
  (testing "a readable metric does not reveal metadata for an unreadable base table"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-test-user :rasta
        (search.tu/with-temp-index-table
          (mt/with-model-cleanup [:model/Card]
            (let [mp                (mt/metadata-provider)
                  [{metric-id :id}] (card/create-cards! [{:name                   "Restricted Base Table Metric"
                                                          :type                   :metric
                                                          :creator_id             (mt/user->id :rasta)
                                                          :database_id            (mt/id)
                                                          :display                :table
                                                          :visualization_settings {}
                                                          :dataset_query          (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                                      (lib/aggregate (lib/count)))}])
                  results           (search/search {:term-queries ["Restricted Base Table Metric"]})
                  metric-res        (some #(when (= [metric-id "metric"] [(:id %) (:type %)]) %) results)]
              (is (some? metric-res) "collection access still makes the metric searchable")
              (is (not-any? #(contains? metric-res %)
                            [:base_table_id
                             :base_table_name
                             :base_table_schema
                             :base_table_portable_fk])))))))))

(deftest embedded-metabot-search-test
  (mt/with-test-user :crowberto
    (search.tu/with-temp-index-table
      (mt/with-model-cleanup [:model/Dashboard :model/Collection]
        (let [[{collection-id :id}] (collection/create-collections! [{:name "Embedded sources" :authority_level "official"}])
              [{elsewhere-id :id}] (collection/create-collections! [{:name "Other sources" :authority_level "official"}])
              [{drafts-id :id}] (collection/create-collections! [{:name "Embedded drafts"
                                                                  :location (collection/location-path collection-id)}])
              [{included-id :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "Embedded report" :collection_id collection-id})])
              [{draft-id :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "Embedded report draft" :collection_id drafts-id})])
              _ (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "Embedded report elsewhere" :collection_id elsewhere-id})])]
          (mt/with-temp-vals-in-db :model/Metabot
                                   (:id (metabot.config/resolve-metabot metabot.config/embedded-metabot-id))
                                   {:collection_id collection-id :use_verified_content true}
            (doseq [request-id [metabot.config/embedded-metabot-id "c61bf5f5-1025-47b6-9298-bf1827105bb6"]]
              (let [metabot (metabot.config/resolve-metabot request-id)
                    search-args {:term-queries ["Embedded report"]
                                 :entity-types ["dashboard"]
                                 :collection-id elsewhere-id
                                 :metabot metabot}]
                (is (= #{included-id draft-id}
                       (into #{} (map :id) (search/search (assoc-in search-args [:metabot :use_verified_content] false)))))
                (is (= [included-id]
                       (mapv :id (search/search search-args))))))))))))

(deftest confined-collection-is-not-overridable-test
  (testing "an embedded metabot (and the nlq profile) is confined to its own collection — that is a
            containment boundary, not a default. An explicit collection-id, which the v2 search tool
            passes from a caller-supplied filter, must not widen or relocate the search outside that
            collection."
    (mt/with-test-user :crowberto
      (mt/with-temp [:model/Collection {confined-id :id}  {:name "Bot's collection"}
                     :model/Collection {elsewhere-id :id} {:name "Somewhere else"}
                     :model/Metabot metabot {:name          "confined bot"
                                             :collection_id confined-id}]
        (let [collection-for (fn [search-args]
                               (let [captured (atom ::unset)]
                                 (mt/with-dynamic-fn-redefs [search-core/ranked-results
                                                             (fn [context]
                                                               (reset! captured
                                                                       (get-in context [:filters :collection-id]))
                                                               [])]
                                   (search/search (merge {:term-queries ["anything"]
                                                          :entity-types ["dashboard"]
                                                          :profile-id   "nlq"
                                                          :metabot      metabot}
                                                         search-args)))
                                 @captured))]
          (testing "with no collection-id, the metabot's own collection scopes the search"
            (is (= confined-id (collection-for {}))))
          (testing "an explicit collection-id elsewhere cannot escape the confinement"
            (is (= confined-id (collection-for {:collection-id elsewhere-id}))))
          (testing "the document profile cannot escape the confinement either"
            (is (= confined-id (collection-for {:collection-id elsewhere-id
                                                :profile-id    "document-generate-content"}))))
          (testing "an unconfined metabot still honours an explicit collection-id"
            (mt/with-temp [:model/Metabot open-metabot {:name "open bot" :collection_id nil}]
              (is (= elsewhere-id (collection-for {:metabot       open-metabot
                                                   :collection-id elsewhere-id}))))))))))

(deftest transform-visibility-is-superuser-only-test
  (testing "this pipeline dropped remove-unreadable-transforms and relies instead on the transform
            search spec's `:visibility :superuser`. Pin the narrowing: the engine is asked for
            transforms when the caller is a superuser, and never when they are not. If this goes red,
            the removed post-filter is load-bearing again.
            The visibility rule itself is covered by metabase.search.filter-test."
    ;; Two environment inputs are pinned rather than inherited, because leaving either to the ambient
    ;; environment is what made this test pass on H2 while failing on the MySQL/MariaDB EE shards —
    ;; there the positive control failed, so every assertion here was proving nothing.
    ;;
    ;; 1. The transform source types: the in-place engine drops transform for EVERYONE when
    ;;    `enabled-transform-source-types` is empty ((empty? enabled-types) (disj "transform") in
    ;;    search/in_place/filter.clj) — a gate the appdb path has no equivalent of. This is pinned by
    ;;    redefining `transforms.gating/enabled-source-types`, the single seam search/impl.clj reads it
    ;;    from, rather than by writing the `transforms-enabled` setting. Writing that setting would
    ;;    outlive this test: `with-temporary-setting-values` restores by writing back whatever
    ;;    `setting/get` returned at capture time, so a setting that was UNSET on entry comes back
    ;;    explicitly set, permanently defeating the `if-some` fallback in its getter for every later
    ;;    test in the JVM.
    ;; 2. The engine: appdb and in-place gate transforms by different code, and MySQL/MariaDB fall
    ;;    back to in-place because the app DB cannot hold the search index. Running both here means
    ;;    the shard's engine choice can no longer decide whether this test means anything.
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-dynamic-fn-redefs [transforms.gating/enabled-source-types (constantly #{"native" "mbql" "python"})]
        (search.tu/with-appdb-search-and-legacy-search
          ;; `api/*is-superuser?*` is bound explicitly rather than inferred from the test user, which
          ;; resolves it through a SELECT on the shared user row. Both engines read exactly this var
          ;; to gate transforms, and pinning it is what the assertion is about: that this pipeline
          ;; propagates the caller's superuser status, not where that status came from.
          (let [models-for (fn [superuser?]
                             (let [captured (atom nil)]
                               (mt/with-test-user :crowberto
                                 (binding [api/*is-superuser?* superuser?]
                                   (mt/with-dynamic-fn-redefs [search-core/ranked-results
                                                               (fn [context]
                                                                 (reset! captured (:models context))
                                                                 [])]
                                     (search/search {:term-queries ["anything"]
                                                     :entity-types ["transform" "dashboard"]}))))
                               @captured))]
            (testing "a superuser's search reaches the engine with transforms in scope"
              (let [models (models-for true)]
                (is (contains? models "transform"))
                (is (contains? models "dashboard")
                    "sanity: the positive control really did reach the engine")))
            (testing "a non-superuser's search never asks the engine for transforms"
              (let [models (models-for false)]
                (is (not (contains? models "transform")))
                (is (contains? models "dashboard")
                    "sanity: the other requested type is unaffected, so this isn't an empty-set pass")))))))))

(deftest enrich-with-metric-source-cards-test
  (testing "Search offers the source card required by a single-stage card metric"
    (mt/with-test-user :crowberto
      (search.tu/with-temp-index-table
        (mt/with-model-cleanup [:model/Card]
          (let [mp                (mt/metadata-provider)
                [{question-id :id, question-eid :entity_id}]
                (card/create-cards! [{:name                   "SourceCard Sample Question"
                                      :type                   :question
                                      :creator_id             (mt/user->id :rasta)
                                      :database_id            (mt/id)
                                      :display                :table
                                      :visualization_settings {}
                                      :dataset_query          (lib/query mp (lib.metadata/table mp (mt/id :orders)))}])
                [{metric-id :id}] (card/create-cards! [{:name                   "SourceCard Sample Metric"
                                                        :type                   :metric
                                                        :creator_id             (mt/user->id :rasta)
                                                        :database_id            (mt/id)
                                                        :display                :table
                                                        :visualization_settings {}
                                                        :dataset_query          (-> (lib/query mp (lib.metadata/card mp question-id))
                                                                                    (lib/aggregate (lib/count)))}])
                results           (search/search {:term-queries ["SourceCard Sample Metric"]})
                metric-res        (some #(when (= [metric-id "metric"] [(:id %) (:type %)]) %) results)]
            (is (= {:source_card_id                 question-id
                    :source_card_name               "SourceCard Sample Question"
                    :source_card_portable_entity_id question-eid}
                   (select-keys metric-res metric-source-keys))
                "the source card includes its entity ID and the base table is not offered")))))))

(deftest enrich-with-metric-source-cards-respects-card-permissions-test
  (testing "Search does not reveal an unreadable source card or offer its base table"
    (mt/with-test-user :rasta
      (search.tu/with-temp-index-table
        (mt/with-temp [:model/Collection {coll-id :id} {:name "Private SourceCard Collection"}]
          (mt/with-model-cleanup [:model/Card]
            (let [mp                  (mt/metadata-provider)
                  [{question-id :id}] (card/create-cards! [{:name                   "Restricted SourceCard Question"
                                                            :type                   :question
                                                            :collection_id          coll-id
                                                            :creator_id             (mt/user->id :rasta)
                                                            :database_id            (mt/id)
                                                            :display                :table
                                                            :visualization_settings {}
                                                            :dataset_query          (lib/query mp (lib.metadata/table mp (mt/id :orders)))}])
                  [{metric-id :id}]   (card/create-cards! [{:name                   "Restricted SourceCard Metric"
                                                            :type                   :metric
                                                            :creator_id             (mt/user->id :rasta)
                                                            :database_id            (mt/id)
                                                            :display                :table
                                                            :visualization_settings {}
                                                            :dataset_query          (-> (lib/query mp (lib.metadata/card mp question-id))
                                                                                        (lib/aggregate (lib/count)))}])]
              (perms/revoke-collection-permissions! (perms-group/all-users) coll-id)
              (let [results    (search/search {:term-queries ["Restricted SourceCard Metric"]})
                    metric-res (some #(when (= [metric-id "metric"] [(:id %) (:type %)]) %) results)]
                (is (some? metric-res) "collection access still makes the metric searchable")
                (is (= {:source_unavailable true}
                       (select-keys metric-res metric-source-keys))
                    "the source is marked unavailable, as it is in metric details")))))))))

(deftest remove-unreadable-transforms-test
  (testing "remove-unreadable-transforms correctly filters transforms based on source database access"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Database {db-id :id} {}]
        (let [mp (lib-be/application-database-metadata-provider db-id)]
          (mt/with-temp [:model/Transform {transform-id :id}
                         {:name   "Test Transform"
                          :source {:type  :query
                                   :query (lib/native-query mp "SELECT 1")}}]
            (let [mock-results [{:id transform-id :type "transform" :name "Test Transform"}
                                {:id 999 :type "dashboard" :name "Some Dashboard"}]]
              (testing "keeps transforms when user can query the source database"
                (mt/with-test-user :crowberto
                  (let [results (#'search/remove-unreadable-transforms mock-results)]
                    (is (= 2 (count results))))))
              (testing "filters out transforms when user cannot query the source database"
                (mt/with-user-in-groups [group {:name "No Query Access"}
                                         user [group]]
                  (mt/with-db-perm-for-group! (perms-group/all-users) db-id :perms/create-queries :no
                    (mt/with-db-perm-for-group! group db-id :perms/create-queries :no
                      (binding [api/*current-user-id* (:id user)]
                        (let [results (#'search/remove-unreadable-transforms mock-results)]
                          (is (= 1 (count results)))
                          (is (= "dashboard" (:type (first results)))))))))))))))))

(deftest weight-override-test
  (testing "weights can be overridden on a per-tool-call basis"
    (mt/with-test-user :crowberto
      (search.tu/with-temp-index-table
        (mt/with-model-cleanup [:model/Dashboard :model/Collection]
          (let [[{coll-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
                [{id-1 :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "Regular Dash (sh1b0le#h)",    :collection_id coll-id})])
                [{id-2 :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "Bookmarked Dash (sh1b0le#h)", :collection_id coll-id})])]
            (mt/with-temp [:model/DashboardBookmark _ {:dashboard_id id-2, :user_id api/*current-user-id*}]
              (let [base-query   {:term-queries ["sh1b0le#h"], :entity-types ["dashboard"]}
                    test-entity? (comp #{id-1 id-2} :id)
                    query        (fn [& [weights]]
                                   (->> (search/search (assoc base-query :weights weights))
                                        (filter test-entity?)
                                        (map (comp first #(str/split % #"\s") :name))))]
                (is (= ["Bookmarked" "Regular"] (query)))
                (is (= ["Regular" "Bookmarked"] (query {:bookmarked -1})))))))))))

(deftest card-ref-hydration-emits-current-string-type-test
  (testing "a card ref hydrates to the Card's CURRENT type as a string — not the stale ref type, not a keyword"
    ;; regression: a stale index hit across a metric<->model relabel must describe the entity by its current
    ;; shape, and the type must be the agent-facing string (a :model keyword breaks entity-class + enrichers).
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {card-id :id} {:type :model}]
        (let [[result] (search/entity-refs->search-results [{:model "metric" :id card-id}])]
          (is (= "model" (:type result)))
          (is (string? (:type result))))))))

(deftest enrich-with-metric-sources-mixed-results-test
  (testing "Search reports the source required by each metric in a mixed result set"
    (mt/with-test-user :crowberto
      (search.tu/with-temp-index-table
        (mt/with-model-cleanup [:model/Card]
          (let [mp       (mt/metadata-provider)
                orders-q (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                [{question-id :id, question-eid :entity_id}]
                (card/create-cards! [{:name                   "MixedSources Question"
                                      :type                   :question
                                      :creator_id             (mt/user->id :rasta)
                                      :database_id            (mt/id)
                                      :display                :table
                                      :visualization_settings {}
                                      :dataset_query          orders-q}])
                question-q (lib/query mp (lib.metadata/card mp question-id))
                [{card-metric-id :id} {table-metric-id :id} {multi-metric-id :id}]
                (card/create-cards! [{:name                   "MixedSources CardMetric"
                                      :type                   :metric
                                      :creator_id             (mt/user->id :rasta)
                                      :database_id            (mt/id)
                                      :display                :table
                                      :visualization_settings {}
                                      :dataset_query          (lib/aggregate question-q (lib/count))}
                                     {:name                   "MixedSources TableMetric"
                                      :type                   :metric
                                      :creator_id             (mt/user->id :rasta)
                                      :database_id            (mt/id)
                                      :display                :table
                                      :visualization_settings {}
                                      :dataset_query          (lib/aggregate orders-q (lib/count))}
                                     {:name                   "MixedSources MultiStageCardMetric"
                                      :type                   :metric
                                      :creator_id             (mt/user->id :rasta)
                                      :database_id            (mt/id)
                                      :display                :table
                                      :visualization_settings {}
                                      :dataset_query          (-> question-q lib/append-stage (lib/aggregate (lib/count)))}])
                results (search/search {:term-queries ["MixedSources"]})
                by-id   (into {} (map (juxt :id identity)) results)
                card-m  (get by-id card-metric-id)
                table-m (get by-id table-metric-id)
                multi-m (get by-id multi-metric-id)
                orders-fields {:base_table_id          (mt/id :orders)
                               :base_table_name        "ORDERS"
                               :base_table_schema      "PUBLIC"
                               :base_table_portable_fk [(:database_name table-m) "PUBLIC" "ORDERS"]}]
            (is (= {:card  {:source_card_id                 question-id
                            :source_card_name               "MixedSources Question"
                            :source_card_portable_entity_id question-eid}
                    :table orders-fields
                    ;; Its definition names a card in stage 0, but its last stage does not, so the QP only
                    ;; accepts the base table.
                    :multi orders-fields}
                   (update-vals {:card card-m, :table table-m, :multi multi-m}
                                #(select-keys % metric-source-keys)))
                "each metric carries only its own source's fields")))))))

(deftest enrich-with-metric-sources-marks-unreadable-base-table-unavailable-test
  (testing "A table metric with no queryable source is marked unavailable in search"
    (mt/with-no-data-perms-for-all-users!
      (mt/with-test-user :rasta
        (search.tu/with-temp-index-table
          (mt/with-model-cleanup [:model/Card]
            (let [mp                (mt/metadata-provider)
                  [{metric-id :id}] (card/create-cards! [{:name                   "Unreadable Base Table Metric"
                                                          :type                   :metric
                                                          :creator_id             (mt/user->id :rasta)
                                                          :database_id            (mt/id)
                                                          :display                :table
                                                          :visualization_settings {}
                                                          :dataset_query          (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                                      (lib/aggregate (lib/count)))}])
                  results           (search/search {:term-queries ["Unreadable Base Table Metric"]})
                  metric            (first (filter #(= metric-id (:id %)) results))]
              (is (some? metric) "the metric is still readable via its collection")
              (is (= {:source_unavailable true}
                     (select-keys metric metric-source-keys))
                  "the source is explicitly marked unavailable"))))))))

(deftest queue-timeout-metrics-test
  (mt/with-test-user :rasta
    (do-with-search-turns
     0 0
     (fn [_]
       (do-with-search-stub!
        [:search.engine/appdb] {}
        (fn []
          (let [counted (atom [])
                counts  (fn [metric] (filter #(= metric (first %)) @counted))]
            (mt/with-dynamic-fn-redefs [analytics/inc! (fn [& args] (swap! counted conj (vec args)))]
              ;; One search per path that takes a permit: a ranked query, as MCP runs, and a listing over the
              ;; filters. Each caller label comes from the test.
              (doseq [args [{:term-queries ["orders"], :telemetry-caller :mcp}
                            {:filters-only? true, :telemetry-caller :metabot}]]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Too many searches" (search/search args)))))
            (is (=? [[:metabase-search/stage-ms {:caller "mcp", :stage "queue"} #(<= 0 %)]
                     [:metabase-search/stage-ms {:caller "metabot", :stage "queue"} #(<= 0 %)]]
                    (counts :metabase-search/stage-ms)))
            (is (= [[:metabase-search/permit-attempts {:outcome "timeout"} 1]
                    [:metabase-search/permit-attempts {:outcome "timeout"} 1]]
                   (counts :metabase-search/permit-attempts))))))))))

(deftest search-permit-gauges-test
  (mt/with-prometheus-system! [_ system]
    (do-with-search-turns
     3 60000
     (fn [^Semaphore permits]
       (let [gauges (fn []
                      ((:f (analytics.core/pull-collector ::search/search-turns)))
                      {:in-use  (mt/metric-value system :metabase-search/permits-in-use)
                       :waiting (mt/metric-value system :metabase-search/permits-waiting)})]
         (.acquire permits 2)
         (is (= {:in-use 2.0, :waiting 0.0} (gauges)))
         (.acquire permits 1)
         (let [waiter (future (.tryAcquire permits 30 TimeUnit/SECONDS))]
           (try
             (is (u/poll {:thunk #(.hasQueuedThreads permits), :done? true?, :timeout-ms 5000}))
             (is (= {:in-use 3.0, :waiting 1.0} (gauges)))
             (finally
               (.release permits 3)
               @waiter))))))))

(deftest interrupted-search-stops-its-workers-test
  (testing "interrupting a search cancels its workers, and they take no further queries"
    (mt/with-test-user :rasta
      (mt/with-prometheus-system! [_ system]
        (do-with-search-turns
         0 60000
         (fn [^Semaphore permits]
           (do-with-search-stub!
            [:search.engine/appdb] {}
            (fn []
              ;; More queries than workers, so a worker that swallowed the interrupt would wait for another permit.
              (let [call (term-search! (mapv #(str "term " %) (range 7)))]
                (is (u/poll {:thunk #(.getQueueLength permits), :done? #(= 5 %), :timeout-ms 5000}))
                (future-cancel call)
                (is (u/poll {:thunk #(.getQueueLength permits), :done? zero?, :timeout-ms 5000}))
                ;; A worker leaves the queue just before it records its wait.
                (is (u/poll {:thunk      #(mt/metric-value system :metabase-search/permit-attempts
                                                           {:outcome "interrupted"})
                             :done?      #(= 5.0 %)
                             :timeout-ms 5000}))))))))))
  (testing "an interrupted filters-only search, which waits on the calling thread, keeps the interrupt flag set"
    (mt/with-test-user :rasta
      (do-with-search-turns
       0 60000
       (fn [^Semaphore permits]
         (do-with-search-stub!
          [:search.engine/appdb] {}
          (fn []
            (let [flag-set? (promise)
                  thread    (Thread. ^Runnable (bound-fn []
                                                 (try
                                                   (search/search {:filters-only? true})
                                                   (catch InterruptedException _
                                                     (deliver flag-set? (.isInterrupted (Thread/currentThread)))))))]
              (.start thread)
              (is (u/poll {:thunk #(.getQueueLength permits), :done? #(= 1 %), :timeout-ms 5000}))
              (.interrupt thread)
              (is (true? (deref flag-set? 5000 ::timed-out)))))))))))

(deftest fused-page-query-spans-test
  (mt/with-test-user :crowberto
    (mt/with-dynamic-fn-redefs [tracing/group-enabled?        #(= % :search)
                                search.engine/active-engines  (constantly [:search.engine/appdb])
                                search.engine/default-engine  (constantly :search.engine/appdb)
                                search-core/ranked-results    (constantly [])]
      (doseq [[args length] [[{:term-queries ["id" "orders"]} 6] [{:filters-only? true} 0]]]
        (tracing.tu/with-span-exporter [exporter]
          (search/search args)
          (is (=? [{:name "search.page", :attrs {"search.has_query" (pos? length), "search.query_length" length}}
                   {:name "search.enrich", :attrs {"search.has_query" (pos? length), "search.query_length" length}}]
                  (filter #(contains? #{"search.page" "search.enrich"} (:name %))
                          (tracing.tu/finished-spans exporter)))))))))

(deftest search-operation-and-permit-metrics-test
  (mt/with-test-user :crowberto
    (mt/with-prometheus-system! [_ system]
      (with-redefs [search.engine/disjunction (fn [_ terms] terms)]
        (do-with-search-stub!
         [:search.engine/appdb]
         {"orders" []}
         (fn []
           (is (= "incomplete"
                  (get-in (invoke-search [#'search/search-tool] {:keyword_queries ["orders" "broken"]})
                          [:structured-output :empty_reason])))
           (is (= ::search/missing-query
                  (get-in (invoke-search [#'search/search-tool] {}) [:error :code])))
           (is (= ::search/search-failed
                  (get-in (invoke-search [#'search/search-tool] {:keyword_queries ["broken"]}) [:error :code])))
           (is (empty? (search/search {:term-queries ["orders"]})))
           (doseq [[outcome expected] [["partial" 1.0] ["rejected" 1.0] ["error" 1.0] ["success" 0.0]]]
             (is (= expected (mt/metric-value system :metabase-search/operations
                                              {:caller "metabot", :outcome outcome}))))
           (is (= 4.0 (mt/metric-value system :metabase-search/permit-attempts {:outcome "acquired"})))))))))

(deftest tool-response-formatting-failure-counts-as-search-error-test
  (mt/with-test-user :crowberto
    (mt/with-prometheus-system! [_ system]
      (mt/with-dynamic-fn-redefs [search/search (constantly [])
                                  search/format-search-output (fn [& _] (throw (ex-info "Formatting failed" {})))]
        (is (= :internal (get-in (invoke-search [#'search/search-tool] {:keyword_queries ["orders"]}) [:error :code])))
        (is (= 1.0 (mt/metric-value system :metabase-search/operations {:caller "metabot", :outcome "error"})))))))

(deftest portable-id-lookup-failure-propagates-test
  (mt/with-test-user :crowberto
    (let [failure (ex-info "Portable ID lookup failed" {})]
      (mt/with-dynamic-fn-redefs [search.engine/default-engine           (constantly :search.engine/appdb)
                                  search.engine/active-engines           (constantly [:search.engine/appdb])
                                  search-core/ranked-results
                                  (constantly [{:model "card", :id 1, :name "Ibis"}])
                                  search/enrich-with-portable-entity-ids (fn [_] (throw failure))]
        (is (identical? failure (try (search/search {:term-queries ["ibis"]})
                                     (catch Exception e e))))))))

;;; ---------------------------------------- Document profile search (BOT-2560) ----------------------------------------

(defn- invoke-document-search
  "Call `search` as the document profile offers it to a user with `capabilities`, for the Metabot row `metabot`, with
  `memory` as the agent's memory.
  When the profile does not offer `search`, fail an assertion and return nil."
  ([args metabot] (invoke-document-search args metabot #{}))
  ([args metabot capabilities] (invoke-document-search args metabot capabilities {}))
  ([args metabot capabilities memory]
   (binding [scope/*current-user-scope* api-scope/unrestricted]
     (let [tool-list (vals (profiles/get-tools-for-profile :document-generate-content capabilities))
           entries   (metabot.tools/->entries tool-list (atom memory) metabot :document-generate-content)
           search-fn (get-in entries ["search" :fn])]
       (when (is (some? search-fn) "the document profile offers `search`")
         (search-fn args))))))

(defn- hit-ids
  "The ids of the hits in the `search` tool `result`."
  [result]
  (into #{} (map :id) (get-in result [:structured-output :data])))

(defn- temp-model
  "Attributes of a model named `model-name` in the collection `collection-id`, on the table `table-key`."
  [model-name collection-id table-key]
  {:type          :model
   :name          model-name
   :collection_id collection-id
   :database_id   (mt/id)
   :dataset_query (let [mp (mt/metadata-provider)]
                    (lib/query mp (lib.metadata/table mp (mt/id table-key))))})

(deftest document-search-confined-to-metabot-collection-test
  (testing "the document search stays inside the Metabot's collection and its children"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                       :model/Collection {d-id :id} {:name     "Quokka scope child"
                                                     :location (collection/location-path c-id)}
                       :model/Collection {e-id :id} {:name "Quokka elsewhere"}
                       :model/Card {in-c :id} (temp-model "Quokka sales" c-id :venues)
                       :model/Card {in-d :id} (temp-model "Quokka sales by city" d-id :venues)
                       :model/Card {in-e :id} (temp-model "Quokka sales outside" e-id :venues)]
          (let [found #(hit-ids (invoke-document-search {:keyword_queries ["quokka"]} %))]
            (testing "with a collection, only the models in it and in its children come back"
              (is (= #{in-c in-d} (found {:collection_id c-id}))))
            (testing "with no collection, nothing is filtered, as the list did"
              (is (every? (found {:collection_id nil}) [in-c in-d in-e])))))))))

(deftest confined-collection-accepts-keyword-profile-test
  (testing "the confinement accepts a profile id given as a keyword or a string"
    (mt/with-test-user :crowberto
      (mt/with-temp [:model/Collection {confined-id :id} {:name "Bot's collection"}
                     :model/Metabot metabot {:name "keyword profile bot" :collection_id confined-id}]
        (let [collection-for (fn [profile-id]
                               (let [captured (atom ::unset)]
                                 (mt/with-dynamic-fn-redefs [search-core/ranked-results
                                                             (fn [context]
                                                               (reset! captured
                                                                       (get-in context [:filters :collection-id]))
                                                               [])]
                                   (search/search {:term-queries ["anything"]
                                                   :entity-types ["model"]
                                                   :profile-id   profile-id
                                                   :metabot      metabot}))
                                 @captured))]
          (doseq [profile-id [:document-generate-content "document-generate-content" :nlq "nlq"]]
            (testing (pr-str profile-id)
              (is (= confined-id (collection-for profile-id)))))
          (testing "a chat profile is not confined"
            (is (nil? (collection-for :internal)))))))))

(defn- quokka-sql
  "A native query whose SQL holds the number 4242."
  []
  (lib/native-query (mt/metadata-provider) "SELECT 4242 AS QUOKKA"))

(def ^:private quokka-metadata
  "Stored result metadata with one column: a native model with it has known columns."
  [{:name "QUOKKA" :display_name "QUOKKA" :base_type :type/Integer}])

(defn- native-model
  "Attributes of a native model named `model-name` in the collection `collection-id`, with `result-metadata`."
  [model-name collection-id result-metadata]
  {:type            :model
   :name            model-name
   :collection_id   collection-id
   :database_id     (mt/id)
   :dataset_query   (quokka-sql)
   :result_metadata result-metadata})

(defn- stored-result-metadata
  "The `result_metadata` text stored for the Card `card-id`, read without the Card transforms."
  [card-id]
  (t2/select-one-fn :result_metadata (t2/table-name :model/Card) :id card-id))

(defn- store-null-result-metadata!
  "Store the JSON text `null` as the `result_metadata` of the Card `card-id`."
  [card-id]
  (t2/query {:update (t2/table-name :model/Card)
             :set    {:result_metadata "null"}
             :where  [:= :id card-id]}))

(defn- do-with-verified-and-unverified-models
  "Call `f` with the collection id, the verified model id and the unverified model id of two native models in a new
  collection. Each model's SQL holds the number 4242, and each model has stored result metadata."
  [f]
  (search.tu/with-legacy-search
    (mt/with-premium-features #{:content-verification}
      (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly false)]
        (mt/with-test-user :crowberto
          (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                         :model/Card {verified-id :id} (native-model "Quokka verified" c-id quokka-metadata)
                         :model/Card {unverified-id :id} (native-model "Quokka unverified" c-id quokka-metadata)
                         :model/ModerationReview _ {:moderated_item_id   verified-id
                                                    :moderated_item_type "card"
                                                    :moderator_id        (mt/user->id :crowberto)
                                                    :status              "verified"
                                                    :most_recent         true}]
            (f c-id verified-id unverified-id)))))))

(deftest document-search-curated-only-test
  (testing "with verified content only, the document search returns only curated models"
    (do-with-verified-and-unverified-models
     (fn [c-id verified-id _unverified-id]
       (is (= #{verified-id}
              (hit-ids (invoke-document-search {:keyword_queries ["quokka"]}
                                               {:collection_id c-id :use_verified_content true}))))))))

(deftest document-search-no-card-query-test
  (testing "with verified content only, no hit holds the query of a card"
    (do-with-verified-and-unverified-models
     (fn [c-id verified-id _unverified-id]
       (let [result (invoke-document-search {:keyword_queries ["quokka"]}
                                            {:collection_id c-id :use_verified_content true})]
         (is (= #{verified-id} (hit-ids result)))
         (is (not (str/includes? (str (:output result)) "4242")))
         (is (not (str/includes? (str (:output result)) "query_json"))))))))

(deftest document-search-drops-native-models-without-metadata-test
  (testing "the document search returns no native model without stored result metadata: its columns are unknown"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                       :model/Card {nil-id :id} (native-model "Quokka no metadata" c-id nil)
                       :model/Card {empty-id :id} (native-model "Quokka empty metadata" c-id [])
                       :model/Card {null-id :id} (native-model "Quokka null metadata" c-id nil)
                       :model/Card {live-id :id} (native-model "Quokka with metadata" c-id quokka-metadata)
                       :model/Card {mbql-id :id} (temp-model "Quokka MBQL" c-id :venues)]
          (store-null-result-metadata! null-id)
          (testing "the stored forms are SQL NULL, the text [] and the text null"
            (is (= [nil "[]" "null"] (map stored-result-metadata [nil-id empty-id null-id]))))
          (let [found (hit-ids (invoke-document-search {:keyword_queries ["quokka"]} {:collection_id c-id}))]
            (testing "a native model with metadata and an MBQL model come back"
              (is (= #{live-id mbql-id} found)))
            (testing "no native model without metadata comes back"
              (is (not-any? found [nil-id empty-id null-id])))))))))

(deftest document-search-page-fills-after-dropping-native-models-test
  (testing "the document search drops native models without metadata before it pages and counts"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                       :model/Card _ (native-model "Quokka dead one" c-id nil)
                       :model/Card _ (native-model "Quokka dead two" c-id nil)
                       :model/Card _ (native-model "Quokka dead three" c-id [])
                       :model/Card {live-id :id} (native-model "Quokka live" c-id quokka-metadata)
                       :model/Card {mbql-id :id} (temp-model "Quokka MBQL" c-id :venues)]
          (testing "through the tool, the page fills with the live models and asks for no higher limit"
            (let [result (invoke-document-search {:keyword_queries ["quokka"] :limit 2} {:collection_id c-id})]
              (is (= #{live-id mbql-id} (hit-ids result)))
              (is (not (str/includes? (str (:output result)) "Raise `limit`")))))
          (testing "the counts in the result metadata hold only the live models"
            (let [result (search/search {:term-queries                          ["quokka"]
                                         :entity-types                          ["model"]
                                         :limit                                 2
                                         :profile-id                            "document-generate-content"
                                         :metabot                               {:collection_id c-id}
                                         :skip-native-models-without-metadata? true})]
              (is (= 2 (:total (meta result))))
              (is (= 2 (:strong-total (meta result)))))))))))

(deftest document-search-drops-weak-native-models-without-metadata-test
  (testing "the document search drops a weak native model without metadata, and does not count it"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                       :model/Card {strong-id :id} (native-model "Quokka strong" c-id quokka-metadata)
                       :model/Card {dead-id :id} (native-model "Quokka weak dead" c-id nil)
                       :model/Card {live-id :id} (native-model "Quokka weak live" c-id quokka-metadata)]
          (do-with-search-stub!
           [:search.engine/semantic]
           {"quokka" [{:id strong-id :model "dataset" :name "Quokka strong"}
                      {:id dead-id :model "dataset" :name "Quokka weak dead" :weak_match true}
                      {:id live-id :model "dataset" :name "Quokka weak live" :weak_match true}]}
           (fn []
             (testing "through the tool, the weak live model stays and the weak dead model is dropped"
               (let [result (invoke-document-search {:semantic_queries ["quokka"]} {:collection_id c-id})]
                 (is (= #{strong-id live-id} (hit-ids result)))
                 (is (= "Total results: 2" (first (result-notes (:output result)))))))
             (testing "the total counts only the kept models"
               (is (=? {:total 2 :strong-total 1}
                       (meta (search/search {:semantic-queries                     ["quokka"]
                                             :entity-types                         ["model"]
                                             :profile-id                           "document-generate-content"
                                             :metabot                              {:collection_id c-id}
                                             :skip-native-models-without-metadata? true}))))))))))))

(deftest general-and-sql-search-keep-native-models-without-metadata-test
  (testing "only the document search drops native models without metadata"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                       :model/Card {dead-id :id} (native-model "Quokka no metadata" c-id nil)]
          (doseq [[label result] [["the general search tool"
                                   (invoke-search [#'search/search-tool] {:keyword_queries ["quokka"]})]
                                  ["the SQL search tool"
                                   (invoke-search [#'search/sql-search-tool]
                                                  {:keyword_queries ["quokka"] :database_id (mt/id)})]]]
            (testing label
              (is (contains? (hit-ids result) dead-id)))))))))

(deftest document-search-respects-collection-read-test
  (testing "the document search returns only models in collections the user can read"
    (search.tu/with-legacy-search
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {c-id :id :as c} {:name "Quokka scope"}
                       :model/Collection {d-id :id} {:name     "Quokka private child"
                                                     :location (collection/location-path c-id)}
                       :model/Card {in-c :id} (temp-model "Quokka sales" c-id :venues)
                       :model/Card {in-d :id} (temp-model "Quokka secrets" d-id :venues)]
          (perms/grant-collection-read-permissions! (perms-group/all-users) c)
          (let [found #(mt/with-test-user %
                         (hit-ids (invoke-document-search {:keyword_queries ["quokka"]} {:collection_id c-id})))]
            (testing "rasta reads only the parent collection"
              (is (= #{in-c} (found :rasta))))
            (testing "crowberto reads both"
              (is (= #{in-c in-d} (found :crowberto))))))))))

(defn- set-venues-only-perms!
  "Let the All Users group view and query VENUES, and no other table of the test Database."
  []
  (perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/view-data :unrestricted)
  (perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/create-queries :query-builder))

(defn- query-processor-runs?
  "Whether the query processor runs, for the current user, a query whose source is the Card `card-id`."
  [card-id]
  (try
    (let [mp (mt/metadata-provider)]
      (= :completed (:status (qp/process-query (lib/query mp (lib.metadata/card mp card-id))))))
    (catch clojure.lang.ExceptionInfo e
      (if (:permissions-error? (ex-data e))
        false
        (throw e)))))

(deftest document-search-drops-models-the-user-cannot-view-test
  (testing "the document search returns only the models whose data the user may view (BOT-2560)"
    (search.tu/with-legacy-search
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {c-id :id :as c} {:name "Quokka scope"}
                       :model/Card {orders-model :id} (temp-model "Quokka orders" c-id :orders)
                       :model/Card {venues-model :id} (temp-model "Quokka venues" c-id :venues)
                       :model/Card {native-model-id :id} (native-model "Quokka native" c-id quokka-metadata)]
          (perms/grant-collection-read-permissions! (perms-group/all-users) c)
          (let [all-models #{orders-model venues-model native-model-id}
                found      #(hit-ids (invoke-document-search {:keyword_queries ["quokka"]} {:collection_id c-id}))]
            (doseq [[label set-perms! expected]
                    [["no view-data on the database" (constantly nil) #{}]
                     ["view-data on VENUES only" set-venues-only-perms! #{venues-model}]
                     ["view-data on every table, and no permission to create queries"
                      #(perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
                      all-models]]]
              (testing label
                (mt/with-no-data-perms-for-all-users!
                  (set-perms!)
                  (mt/with-test-user :rasta
                    (is (= expected (found)))
                    ;; OSS has no block permissions, so there the query processor runs the native model in each case.
                    (when config/ee-available?
                      (testing "these are the models that the query processor runs"
                        (is (= expected (into #{} (filter query-processor-runs?) all-models)))))
                    (testing "the general search tool still returns every model"
                      (is (= all-models
                             (into #{}
                                   (filter all-models)
                                   (hit-ids (invoke-search [#'search/search-tool]
                                                           {:keyword_queries ["quokka"]})))))))
                  (testing "an admin still finds every model"
                    (mt/with-test-user :crowberto
                      (is (= all-models (found))))))))))))))

(deftest document-search-page-fills-after-dropping-unviewable-models-test
  (testing "the document search drops the models the user cannot view before it pages and counts"
    (search.tu/with-legacy-search
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {c-id :id :as c} {:name "Quokka scope"}
                       :model/Card _ (temp-model "Quokka" c-id :orders)
                       :model/Card _ (temp-model "Quokka" c-id :orders)
                       :model/Card {venues-model :id} (temp-model "Quokka venues by city and by price" c-id :venues)]
          (perms/grant-collection-read-permissions! (perms-group/all-users) c)
          (mt/with-no-data-perms-for-all-users!
            (set-venues-only-perms!)
            (mt/with-test-user :rasta
              (let [result (invoke-document-search {:keyword_queries ["quokka"] :limit 1} {:collection_id c-id})]
                (is (= #{venues-model} (hit-ids result)))
                (is (=? {:total 1 :strong-total 1}
                        (meta (get-in result [:structured-output :data]))))))))))))

(deftest document-search-view-check-statement-count-test
  (testing "the number of app-DB statements of a document search does not grow with the number of models it drops"
    (search.tu/with-legacy-search
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {few-id :id :as few} {:name "Few"}
                       :model/Collection {many-id :id :as many} {:name "Many"}
                       :model/Card {few-venues :id} (temp-model "Quokka" few-id :venues)
                       :model/Card _ (temp-model "Quokka orders" few-id :orders)
                       :model/Card _ (native-model "Quokka native" few-id quokka-metadata)
                       :model/Card {many-venues :id} (temp-model "Quokka" many-id :venues)
                       :model/Card _ (temp-model "Quokka orders" many-id :orders)
                       :model/Card _ (temp-model "Quokka people" many-id :people)
                       :model/Card _ (temp-model "Quokka products" many-id :products)
                       :model/Card _ (temp-model "Quokka reviews" many-id :reviews)
                       :model/Card _ (native-model "Quokka native one" many-id quokka-metadata)
                       :model/Card _ (native-model "Quokka native two" many-id quokka-metadata)]
          (run! #(perms/grant-collection-read-permissions! (perms-group/all-users) %) [few many])
          (mt/with-no-data-perms-for-all-users!
            (set-venues-only-perms!)
            (let [search-in (fn [collection-id]
                              (mt/with-test-user :rasta
                                (t2/with-call-count [calls]
                                  (let [found (hit-ids (invoke-document-search {:keyword_queries ["quokka"]}
                                                                               {:collection_id collection-id}))]
                                    {:found found :calls (calls)}))))
                  ;; The first search fills caches.
                  _         (search-in few-id)
                  few       (search-in few-id)
                  many      (search-in many-id)]
              (is (= #{few-venues} (:found few)))
              (is (= #{many-venues} (:found many)))
              (is (= (:calls few) (:calls many))))))))))

(deftest document-search-mentioned-database-first-test
  (testing "the document search ranks the results on a database that the user `@`-mentioned first (BOT-2560)"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temp [:model/Database {a :id} {}
                     :model/Database {b :id} {}
                     :model/Database {c :id} {}]
        (let [hit         (fn [id database-id & [weak?]]
                            (cond-> {:id id :model "metric" :name (str "Quokka " id) :database_id database-id}
                              weak? (assoc :weak_match true)))
              many        (for [id (range 1 26)] (hit id a))
              search-with (fn [references]
                            (invoke-document-search {:semantic_queries ["quokka"]} {} #{}
                                                    {:context {:references references}}))
              ids         #(mapv :id (get-in % [:structured-output :data]))
              note        #(u/seek (fn [line] (str/includes? line "The user mentioned")) (result-notes (:output %)))
              base        (vec (range 1 11))]
          (do-with-search-stub!
           [:search.engine/semantic]
           {"quokka" (concat many [(hit 26 b) (hit 27 c) (hit 28 b true)])}
           (fn []
             (mt/with-test-user :crowberto
               (testing "with no mention of a database, the ranking and the output stay as they are"
                 (doseq [references [nil {} {"card:1" "Sales"}]]
                   (let [result (search-with references)]
                     (is (= base (ids result)))
                     (is (nil? (note result))))))
               (testing "one mention: its results come first, a weak one too, and the others fill the page"
                 (let [result (search-with {(keyword (str "database:" b)) "B"})]
                   (is (= (into [26 28] (range 1 9)) (ids result)))
                   (is (= (str "The user mentioned database " b ", so its results come first. Use a result of another "
                               "database only if none of them fits.")
                          (note result)))))
               (testing "several mentions: the results on all of them come first, in the order of the ranking"
                 (let [result (search-with {(str "database:" b) "B" (str "database:" c) "C"})]
                   (is (= (into [26 27 28] (range 1 8)) (ids result)))
                   (is (str/starts-with? (str (note result)) (str "The user mentioned databases " b ", " c ", so")))))
               (testing "a mentioned database with no result: the other results stay, and the output says so"
                 (let [result (search-with {(str "database:" (mt/id)) "Test data"})]
                   (is (= base (ids result)))
                   (is (= (str "The user mentioned database " (mt/id) ", but no result is in it. Use a result of "
                               "another database only if it fits the request.")
                          (note result)))))
               (testing "a mentioned database that does not exist changes nothing"
                 (let [result (search-with {(str "database:" Integer/MAX_VALUE) "Gone"})]
                   (is (= base (ids result)))
                   (is (nil? (note result))))))
             (testing "a mentioned database that the user cannot read changes nothing"
               (mt/with-no-data-perms-for-all-users!
                 (mt/with-test-user :rasta
                   (let [result (search-with {(str "database:" b) "B"})]
                     (is (= base (ids result)))
                     (is (nil? (note result)))))))
             (testing "the general search tool ignores the mention"
               (mt/with-test-user :crowberto
                 (is (= base
                        (binding [scope/*current-user-scope* api-scope/unrestricted]
                          (let [memory    {:context {:references {(str "database:" b) "B"}}}
                                search-fn (get-in (metabot.tools/->entries [#'search/search-tool] (atom memory) {} nil)
                                                  ["search" :fn])]
                            (ids (search-fn {:semantic_queries ["quokka"]})))))))))))))))

(deftest document-search-has-no-database-argument-test
  (testing "the model gets no `database_id` argument: with one, it sent fewer `semantic_queries` (BOT-2560)"
    (is (=? {:error {:class :validation :code :invalid-arguments}}
            (invoke-document-search {:keyword_queries ["orders"] :database_id 1} {})))))

(deftest search-drops-destination-database-cards-test
  (testing "no Metabot search returns a card on a routed destination database"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Database router-db      {}
                       :model/Database destination-db {:router_database_id (:id router-db)}
                       :model/Card {destination-model :id} {:type          :model
                                                            :name          "Wombat routed"
                                                            :collection_id nil
                                                            :database_id   (:id destination-db)}
                       :model/Card {router-model :id}      {:type          :model
                                                            :name          "Wombat router"
                                                            :collection_id nil
                                                            :database_id   (:id router-db)}]
          (doseq [[label result] [["the general search tool"
                                   (invoke-search [#'search/search-tool] {:keyword_queries ["wombat"]})]
                                  ["the document search tool"
                                   (invoke-document-search {:keyword_queries ["wombat"]} {:collection_id nil})]]]
            (testing label
              (let [ids (hit-ids result)]
                (is (contains? ids router-model))
                (is (not (contains? ids destination-model))))))
          (testing "the counts leave out the card on the destination database"
            (let [result (search/search {:term-queries ["wombat"], :entity-types ["model"]})]
              (is (= [router-model] (map :id result)))
              (is (=? {:total 1, :strong-total 1} (meta result))))))))))

(deftest search-page-fills-after-dropping-destination-database-cards-test
  (testing "cards on a routed destination database are dropped before the ranking is paged and counted"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Database {router-id :id}      {}
                       :model/Database {destination-id :id} {:router_database_id router-id}]
          (let [card        (fn [id model database-id]
                              {:id id, :model model, :name (str "Wombat " id), :database_id database-id})
                ;; More cards than the 10 results a page holds by default, of every card model.
                destination (map #(card %1 %2 destination-id)
                                 (range 1000001 1000013)
                                 (cycle ["dataset" "metric" "card"]))
                router      (card 1000013 "dataset" router-id)
                weak        [(assoc (card 1000014 "dataset" destination-id) :weak_match true)
                             (assoc (card 1000015 "dataset" router-id) :weak_match true)]
                queries     {:semantic_queries ["wombat"]}]
            (do-with-search-stub!
             [:search.engine/semantic]
             {"wombat" (concat destination [router] weak)}
             (fn []
               (doseq [[label result] [["the general search tool"  (invoke-search [#'search/search-tool] queries)]
                                       ["the document search tool" (invoke-document-search queries {})]]]
                 (testing label
                   (is (= [1000013 1000015] (map :id (get-in result [:structured-output :data]))))
                   (is (= "Total results: 2" (first (result-notes (:output result)))))))
               (testing "the counts hold only the usable cards"
                 (is (=? {:total 2, :strong-total 1}
                         (meta (search/search {:semantic-queries ["wombat"], :limit 1})))))
               (testing "one query looks up the databases of the whole ranking"
                 (let [lookups (atom [])
                       lookup  (mt/original-fn #'metabot.db/destination-database-ids)]
                   (mt/with-dynamic-fn-redefs [metabot.db/destination-database-ids (fn [database-ids]
                                                                                     (swap! lookups conj database-ids)
                                                                                     (lookup database-ids))]
                     (search/search {:semantic-queries ["wombat"]})
                     (is (= [#{router-id destination-id}] @lookups)))))))))))))

(deftest entity-refs->search-results-drops-destination-database-cards-test
  (testing "the library retrieval path returns no card on a routed destination database"
    (mt/with-test-user :crowberto
      (mt/with-temp [:model/Database router-db      {}
                     :model/Database destination-db {:router_database_id (:id router-db)}
                     :model/Card {destination-model :id} {:type        :model
                                                          :name        "Wombat routed"
                                                          :database_id (:id destination-db)}
                     :model/Card {router-model :id}      {:type        :model
                                                          :name        "Wombat router"
                                                          :database_id (:id router-db)}]
        (let [ids (into #{} (map :id) (search/entity-refs->search-results
                                       [{:model "model" :id destination-model}
                                        {:model "model" :id router-model}]))]
          (is (contains? ids router-model))
          (is (not (contains? ids destination-model))))))))

(mt/when-ee-evailable
 (deftest document-search-skips-analytics-cards-test
   (testing "the document search does not return a card in the `analytics` namespace, even with the audit app"
     ;; Without the audit app, every search drops the `analytics` namespace, so the test would not reach the rule.
     (mt/with-premium-features #{:audit-app}
       (search.tu/with-legacy-search
         (mt/with-test-user :crowberto
           (mt/with-temp [:model/Collection {analytics-id :id} {:name "Quokka analytics" :namespace "analytics"}
                          :model/Collection {c-id :id} {:name "Quokka scope"}
                          :model/Card {audit-model :id} (temp-model "Quokka audit" analytics-id :venues)
                          :model/Card {plain-model :id} (temp-model "Quokka plain" c-id :venues)]
             (let [ids (hit-ids (invoke-document-search {:keyword_queries ["quokka"]} {:collection_id nil}))]
               (is (contains? ids plain-model))
               (is (not (contains? ids audit-model)))))))))))

(deftest document-search-entity-types-test
  (testing "the document search returns metrics and models only"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                       :model/Card {model-id :id} (temp-model "Quokka model" c-id :venues)
                       :model/Card {question-id :id} (assoc (temp-model "Quokka question" c-id :venues)
                                                            :type :question)]
          (testing "a question and a table do not come back by default"
            (let [result (invoke-document-search {:keyword_queries ["quokka" "venues"]} {:collection_id nil})
                  types  (into #{} (map :type) (get-in result [:structured-output :data]))]
              (is (contains? (hit-ids result) model-id))
              (is (not (contains? (hit-ids result) question-id)))
              (is (every? #{"metric" "model"} types))))
          (testing "other entity types fail validation"
            (doseq [entity-type ["table" "question" "dashboard"]]
              (is (=? {:error {:class :validation}}
                      (invoke-document-search {:keyword_queries ["quokka"] :entity_types [entity-type]}
                                              {:collection_id nil}))))))))))

(deftest document-search-limit-test
  (testing "the document search returns at most 10 hits by default, and accepts a limit of 1 to 50"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}]
          (mt/with-model-cleanup [:model/Card]
            (doseq [i (range 12)]
              (t2/insert! :model/Card (merge (mt/with-temp-defaults :model/Card)
                                             (temp-model (str "Quokka model " i) c-id :venues))))
            (let [search-c (fn [args] (invoke-document-search (merge {:keyword_queries ["quokka"]} args)
                                                              {:collection_id c-id}))]
              (is (= 10 (count (hit-ids (search-c {})))))
              (is (= 12 (count (hit-ids (search-c {:limit 50})))))
              (doseq [args [{:limit 0} {:limit 51} {:keyword_queries (mapv #(str "q" %) (range 11))}]]
                (testing (pr-str args)
                  (is (=? {:error {:class :validation}} (search-c args))))))))))))

(deftest document-search-result-text-test
  (testing "the document search result holds no rules; the tool description and the document prompt hold them"
    (mt/with-test-user :crowberto
      (mt/with-dynamic-fn-redefs [search/search (constantly (with-meta [] {:total 0}))]
        (doseq [[label capabilities] [["without SQL" #{}]
                                      ["with SQL" #{:permission-write-sql-queries}]]]
          (testing label
            (let [text (str (:output (invoke-document-search {:keyword_queries ["orders"]} {} capabilities)))]
              (is (not (str/includes? text "<instructions>")))
              (is (not (str/includes? text "ask the user to choose"))))))
        (testing "the tool description tells the model to read the columns of a hit"
          (is (str/includes? (:description (tools/declaration search/document-search-tool)) "read_resource")))))))

(deftest document-search-nothing-fits-step-test
  (testing "when nothing fits, the document search sends the model to a table, and the other searches to the user"
    (mt/with-test-user :crowberto
      (let [weak {:id 1 :type "metric" :name "Quokka" :weak_match true}]
        (doseq [[label results] [["no result" []] ["only weak results" [weak]]]]
          (testing label
            (mt/with-dynamic-fn-redefs [search/search (constantly (with-meta results {:total        (count results)
                                                                                      :strong-total 0}))]
              (let [document (:output (invoke-document-search {:keyword_queries ["quokka"]} {}))
                    general  (:output (invoke-search [#'search/search-tool] {:keyword_queries ["quokka"]}))]
                (is (str/includes? document "metabase://database/{id}/tables"))
                (is (not (str/includes? document "tell the user")))
                (is (str/includes? general "tell the user instead of searching again."))
                (is (not (str/includes? general "metabase://database/{id}/tables")))))))))))

(deftest document-search-hit-fields-test
  (testing "a document search hit carries what the chart query needs, in the text that the model reads"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (let [mp      (mt/metadata-provider)
              revenue (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                          (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total)))))]
          (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                         :model/Card {model-id :id} (temp-model "Quokka model" c-id :orders)
                         :model/Card {metric-id :id metric-eid :entity_id} {:type          :metric
                                                                            :name          "Quokka revenue"
                                                                            :collection_id c-id
                                                                            :database_id   (mt/id)
                                                                            :dataset_query revenue}]
            (let [output     (str (:output (invoke-document-search {:keyword_queries ["quokka"]}
                                                                   {:collection_id c-id})))
                  ;; The model hit holds `database_id` and `portable_entity_id` too, so check the metric's own tag.
                  metric-tag (re-find (re-pattern (str "<metric id=\"" metric-id "\"[^>]*>")) output)]
              (testing "a metric hit"
                (is (some? metric-tag))
                (is (str/includes? (str metric-tag) (str " portable_entity_id=\"" metric-eid "\"")))
                (is (str/includes? (str metric-tag) (str " database_id=\"" (mt/id) "\"")))
                (is (str/includes? (str metric-tag) " base_table_fully_qualified_name=\"PUBLIC.ORDERS\"")))
              (testing "a model hit"
                (is (str/includes? output
                                   (str "<model id=\"" model-id "\" uri=\"metabase://model/" model-id "\"")))))))))))

(defn- metric-block
  "The text of the `<metric>` element with `metric-id` in the search `output`, or nil."
  [output metric-id]
  (re-find (re-pattern (str "(?s)<metric id=\"" metric-id "\"[^>]*>.*?</metric>")) (str output)))

(defn- orders-revenue-metric
  "Attributes of a metric named `metric-name` in `collection-id`: the sum of ORDERS.TOTAL."
  [metric-name collection-id]
  (let [mp (mt/metadata-provider)]
    {:type          :metric
     :name          metric-name
     :collection_id collection-id
     :database_id   (mt/id)
     :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total)))))}))

(defn- orders-columns-line
  "The `Columns:` line that a metric on ORDERS shows: its visible columns in field position order."
  []
  (str "Columns: " (str/join ", " (t2/select-fn-vec :name :model/Field
                                                    :table_id (mt/id :orders)
                                                    :active true
                                                    :visibility_type [:not-in [:sensitive :retired]]
                                                    {:order-by [[:position :asc] [:id :asc]]}))))

(deftest document-search-metric-columns-test
  (testing "a document search metric hit lists the visible columns of its base table"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (mt/with-temp-vals-in-db :model/Field (mt/id :orders :tax) {:visibility_type :sensitive}
          (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                         :model/Card {model-id :id} (temp-model "Quokka model" c-id :orders)
                         :model/Card {metric-id :id} (orders-revenue-metric "Quokka revenue" c-id)
                         :model/Card {card-metric-id :id}
                         (let [mp (mt/metadata-provider)]
                           {:type          :metric
                            :name          "Quokka model revenue"
                            :collection_id c-id
                            :database_id   (mt/id)
                            :dataset_query (lib/aggregate (lib/query mp (lib.metadata/card mp model-id)) (lib/count))})]
            (let [output (:output (invoke-document-search {:keyword_queries ["quokka"]} {:collection_id c-id}))
                  block  (metric-block output metric-id)]
              (testing "the table metric shows its columns after its other lines, without the sensitive one"
                (is (some? block))
                (is (str/includes? (str block) (str "\n" (orders-columns-line) "\n")))
                (is (str/includes? (str block) "SUBTOTAL"))
                (is (not (str/includes? (str block) "TAX"))))
              (testing "a metric on a card source and a model hit show no columns"
                (is (some? (metric-block output card-metric-id)))
                (is (not (str/includes? (str (metric-block output card-metric-id)) "Columns:")))
                (is (= 1 (count (re-seq #"Columns:" (str output)))))))))))))

(deftest general-and-sql-search-show-no-metric-columns-test
  (testing "only the document search lists the columns of a metric hit"
    (search.tu/with-legacy-search
      (mt/with-test-user :crowberto
        (mt/with-temp [:model/Collection {c-id :id} {:name "Quokka scope"}
                       :model/Card {metric-id :id} (orders-revenue-metric "Quokka revenue" c-id)]
          (doseq [[label result] [["the general search tool"
                                   (invoke-search [#'search/search-tool] {:keyword_queries ["quokka"]})]
                                  ["the NLQ search tool"
                                   (invoke-search [#'search/nlq-search-tool] {:keyword_queries ["quokka"]})]
                                  ["the SQL search tool"
                                   (invoke-search [#'search/sql-search-tool]
                                                  {:keyword_queries ["quokka" "orders"] :database_id (mt/id)})]]]
            (testing label
              (when-not (= "the SQL search tool" label)
                (is (some? (metric-block (:output result) metric-id))))
              (is (not (str/includes? (str (:output result)) "Columns:"))))))))))

(deftest document-search-ranks-metrics-by-column-name-test
  (testing "a metric whose base table has a column named as a keyword query is a close match (BOT-2560)"
    (mt/with-premium-features #{:semantic-search}
      (mt/with-temp [:model/Card {product-id :id} (orders-revenue-metric "Quokka orders" nil)
                     :model/Card {people-id :id}
                     (let [mp (mt/metadata-provider)]
                       {:type          :metric
                        :name          "Quokka people"
                        :database_id   (mt/id)
                        :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                                           (lib/aggregate (lib/count)))})]
        (let [weak       (fn [id] {:id id :model "metric" :name (str "Quokka " id) :weak_match true})
              strong     (fn [id] (dissoc (weak id) :weak_match))
              fillers    (range 2000001 2000041)
              extra      (fn [id] (assoc (weak id) :extra_candidate true))
              ;; The engine's usual ten hits, then the extra candidates.
              ranked     (concat (map strong (take 3 fillers)) (map weak (take 7 (drop 3 fillers)))
                                 (map extra (drop 10 fillers)) [(extra people-id) (extra product-id)])
              usual      (vec (take 10 fillers))
              ranking    (fn [terms]
                           (search/search {:semantic-queries      ["quokka"]
                                           :term-queries          terms
                                           :entity-types          ["metric"]
                                           :limit                 50
                                           :match-metric-columns? true}))
              ids        #(mapv :id %)]
          (do-with-search-stub!
           [:search.engine/semantic]
           #(if (= "quokka" %) ranked [])
           (fn []
             (mt/with-test-user :crowberto
               (testing "a keyword that names a column lifts the metric into the close matches"
                 (doseq [term ["birth date" "Birth Date" "birth_date"]]
                   (let [rows (ranking [term])
                         hit  (u/seek #(= people-id (:id %)) rows)]
                     (is (some? hit) term)
                     (is (not (:weak_match hit)))
                     (is (< (.indexOf ^java.util.List (ids rows) people-id) 4))
                     (is (= usual (filterv (complement #{people-id}) (ids rows)))
                         "the other hits, and their number, stay as they are")
                     (is (= {:total 11 :strong-total 4} (select-keys (meta rows) [:total :strong-total]))))))
               (testing "without a match the ranking is the usual one"
                 (doseq [terms [[] ["koala"] ["birth"] ["state"] ["birth date of a person"]]]
                   (is (= usual (ids (ranking terms))) (pr-str terms))))
               (testing "a keyword that is the name of a hit asks for that hit, not for a column"
                 (mt/with-dynamic-fn-redefs [search-core/ranked-results
                                             (fn [{:keys [search-string]}]
                                               (if (= "quokka" search-string)
                                                 (cons (assoc (strong (first fillers)) :name "Birth date") (rest ranked))
                                                 []))]
                   (is (= usual (ids (ranking ["birth date"]))))))
               (testing "the match lifts at most three metrics"
                 (mt/with-dynamic-fn-redefs [search/metric-column-names
                                             (constantly {(mt/id :people) ["BIRTH_DATE"]})
                                             search/enrich-with-metric-sources
                                             (partial mapv #(assoc % :base_table_id (mt/id :people)))]
                   (is (= {:total 10 :strong-total 3}
                          (select-keys (meta (ranking ["birth date"])) [:total :strong-total]))
                       "the first three matches are the usual strong hits")))
               (testing "a column that the user may not see does not count"
                 (mt/with-temp-vals-in-db :model/Field (mt/id :people :birth_date) {:visibility_type :sensitive}
                   (is (= usual (ids (ranking ["birth date"])))))
                 (mt/with-dynamic-fn-redefs [metabot.perms/sandbox-restricted-fields
                                             (constantly {(mt/id :people) #{(mt/id :people :id)}})]
                   (is (= usual (ids (ranking ["birth date"])))))
                 (mt/with-dynamic-fn-redefs [metabot.perms/data-accessible-table-ids (constantly #{})]
                   (is (= usual (ids (ranking ["birth date"])))))))
             (testing "a user who may not query the table gets no match"
               (mt/with-no-data-perms-for-all-users!
                 (mt/with-test-user :rasta
                   (is (= usual (ids (ranking ["birth date"]))))))))))))))

(deftest document-search-metric-columns-permissions-test
  (testing "a metric hit lists the columns of its base table only for a user who may query the table"
    (search.tu/with-legacy-search
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {c-id :id :as c} {:name "Quokka scope"}
                       :model/Card {metric-id :id} (orders-revenue-metric "Quokka revenue" c-id)]
          (perms/grant-collection-read-permissions! (perms-group/all-users) c)
          (doseq [[label user grant! source? columns?]
                  [["an admin" :crowberto (constantly nil) true true]
                   ["a user with no data permissions" :rasta (constantly nil) false false]
                   ["a user who may view but not query ORDERS" :rasta
                    #(perms/set-table-permission! (perms-group/all-users) (mt/id :orders)
                                                  :perms/view-data :unrestricted)
                    false false]
                   ["a user who may query ORDERS" :rasta
                    #(do (perms/set-table-permission! (perms-group/all-users) (mt/id :orders)
                                                      :perms/view-data :unrestricted)
                         (perms/set-table-permission! (perms-group/all-users) (mt/id :orders)
                                                      :perms/create-queries :query-builder))
                    true true]]]
            (testing label
              (mt/with-no-data-perms-for-all-users!
                (grant!)
                (mt/with-test-user user
                  (let [block (metric-block (:output (invoke-document-search {:keyword_queries ["quokka"]}
                                                                             {:collection_id c-id}))
                                            metric-id)]
                    (is (some? block) "the metric is still a hit")
                    (is (= source? (str/includes? (str block) "base_table_fully_qualified_name=\"PUBLIC.ORDERS\"")))
                    (is (= columns? (str/includes? (str block) (orders-columns-line))))
                    (when-not columns?
                      (is (not (str/includes? (str block) "Columns:"))))))))))))))

(deftest document-search-metric-columns-view-data-test
  (testing "a metric hit lists no columns for a table without unrestricted view-data"
    (search.tu/with-legacy-search
      (mt/with-temp [:model/Collection {c-id :id :as c} {:name "Quokka scope"}
                     :model/Card {metric-id :id} (orders-revenue-metric "Quokka revenue" c-id)]
        (perms/grant-collection-read-permissions! (perms-group/all-users) c)
        (let [block (fn [user]
                      (mt/with-test-user user
                        (str (metric-block (:output (invoke-document-search {:keyword_queries ["quokka"]}
                                                                            {:collection_id c-id}))
                                           metric-id))))]
          (testing "an admin sees the columns"
            (is (str/includes? (block :crowberto) (str "\n" (orders-columns-line) "\n"))))
          ;; A Table is queryable only with unrestricted view-data on it (`query-permissions` `queryable-table-ids`),
          ;; so stub the check that the search calls to reach the case where the two differ.
          (let [asked (atom [])]
            (mt/with-dynamic-fn-redefs [metabot.perms/data-accessible-table-ids (fn [table-ids]
                                                                                  (swap! asked conj (set table-ids))
                                                                                  #{})]
              (let [rasta-block (block :rasta)]
                (testing "a user who may query ORDERS still sees it as the source"
                  (is (str/includes? rasta-block "base_table_fully_qualified_name=\"PUBLIC.ORDERS\"")))
                (testing "without unrestricted view-data on ORDERS, the user sees no columns"
                  (is (some #{#{(mt/id :orders)}} @asked))
                  (is (not (str/includes? rasta-block "Columns:"))))))))))))

(deftest document-search-metric-columns-sandbox-test
  (testing "a column sandbox limits the columns of a metric hit to its fields"
    (search.tu/with-legacy-search
      (mt/with-temp [:model/Collection {c-id :id :as c} {:name "Quokka scope"}
                     :model/Card {metric-id :id} (orders-revenue-metric "Quokka revenue" c-id)]
        (perms/grant-collection-read-permissions! (perms-group/all-users) c)
        (let [orders-id (mt/id :orders)
              allowed   #{(mt/id :orders :id) (mt/id :orders :subtotal) (mt/id :orders :total)}
              asked     (atom [])]
          ;; The OSS `sandbox-restricted-fields` returns nil, and this OSS namespace cannot make EE sandboxes. Stub
          ;; the lookup that the search calls instead.
          (mt/with-dynamic-fn-redefs [metabot.perms/sandbox-restricted-fields (fn [table-ids]
                                                                                (swap! asked conj (set table-ids))
                                                                                {orders-id allowed})]
            (mt/with-test-user :rasta
              (let [block (str (metric-block (:output (invoke-document-search {:keyword_queries ["quokka"]}
                                                                              {:collection_id c-id}))
                                             metric-id))]
                (is (some #{#{orders-id}} @asked) "the search asks for the sandbox of ORDERS")
                (is (str/includes? block "\nColumns: ID, SUBTOTAL, TOTAL\n"))
                (is (not (str/includes? block "TAX")))))))))))

(deftest ^:parallel metric-column-fields-cap-test
  (testing "a metric hit lists at most 30 column names and counts the rest"
    (let [column-fields #'search/metric-column-fields
          names         #(mapv (fn [i] (str "C" i)) (range %))]
      (is (nil? (column-fields [])))
      (is (= {:column_names ["C0"]} (column-fields (names 1))))
      (is (= {:column_names (names 29)} (column-fields (names 29))))
      (is (= {:column_names (names 30)} (column-fields (names 30))))
      (is (= {:column_names (names 30) :column_names_more 1} (column-fields (names 31))))
      (is (= {:column_names (names 30) :column_names_more 70} (column-fields (names 100)))))))

(deftest document-search-failure-browse-step-test
  (testing "a missing index lets the document model browse the Metabot's collection"
    (mt/with-test-user :crowberto
      (mt/with-dynamic-fn-redefs [search/search (fn [_] (throw (ex-info "Search Index not found."
                                                                        {:search/index-not-found? true})))]
        (is (= {:error  {:class :recoverable :code ::search/search-failed}
                :output (str "Search failed.\n"
                             "Find the data with `read_resource` instead: read `metabase://collection/42/items`.\n"
                             "Do not call `search` again in this turn. If you cannot find the data another "
                             "way, tell the user that search is unavailable right now.")}
               (invoke-document-search {:keyword_queries ["orders"]} {:collection_id 42})))))))
