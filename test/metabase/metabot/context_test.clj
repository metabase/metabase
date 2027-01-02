(ns metabase.metabot.context-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.activity-feed.models.recent-views :as recent-views]
   [metabase.content-verification.models.moderation-review :as moderation-review]
   [metabase.driver.impl :as driver.impl]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.metabot.agent.user-context :as user-context]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.context :as context]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.table-utils :as table-utils]
   [metabase.permissions.core :as perms]
   [metabase.sql-tools.settings :as sql-tools.settings]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.models.table :as table]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private users-native-query (lib/native-query meta/metadata-provider "SELECT * FROM users"))
(def ^:private users-mbql-query (lib/query meta/metadata-provider (meta/table-metadata :users)))

(defn- create-context
  [context]
  (context/create-context context {:metabot (metabot.config/resolve-metabot metabot.config/internal-metabot-id)}))

(defn- query-without-table-names
  "A native query on the test Database, which exists, so the look-up in the SQL text also runs."
  []
  (lib/native-query (mt/metadata-provider) "SELECT 1"))

(deftest database-tables-for-context-returns-stubs
  (testing "Used tables become lightweight stubs — id/type/name/schema/description only, never columns"
    (let [used [{:id 1 :name "used1" :schema "public" :description "first"}
                {:id 2 :name "used2" :schema nil :description nil}]]
      (mt/with-dynamic-fn-redefs [table-utils/used-tables (fn [_ _] used)]
        (let [result (#'context/database-tables-for-context {:query users-native-query})]
          (is (= [{:id 1 :type :table :name "used1" :database_schema "public" :description "first"}
                  {:id 2 :type :table :name "used2" :database_schema nil :description nil}]
                 result)
              "Should return one stub per used table, in order")
          (is (not-any? #(contains? % :fields) result)
              "Stubs must not carry columns — the renderer re-fetches details by id"))))))

(deftest database-tables-for-context-no-used-tables
  (testing "Returns empty when the parser finds no table, also when the SQL text names one"
    (mt/with-dynamic-fn-redefs [table-utils/used-tables (fn [& _] [])]
      (mt/with-test-user :crowberto
        (let [query (lib/native-query (mt/metadata-provider) "SELECT * FROM orders")]
          (is (empty? (#'context/database-tables-for-context {:query query}))))))))

(deftest database-tables-for-context-exception-handling
  (testing "Returns empty when `used-tables` throws and the SQL names no table"
    (mt/with-dynamic-fn-redefs [table-utils/used-tables (fn [_ _] (throw (Exception. "boom")))]
      (let [result (#'context/database-tables-for-context {:query (query-without-table-names)})]
        (is (empty? result))))))

(deftest database-tables-for-context-nil-used-tables
  (testing "Handles nil used-tables gracefully"
    (mt/with-dynamic-fn-redefs [table-utils/used-tables (fn [_ _] nil)]
      (let [result (#'context/database-tables-for-context {:query (query-without-table-names)})]
        (is (empty? result) "Should return empty when used-tables is nil")))))

(deftest database-tables-for-context-duplicate-ids
  (testing "Deduplicates used tables by id"
    (let [used [{:id 1 :name "a"} {:id 1 :name "a"} {:id 2 :name "b"}]]
      (mt/with-dynamic-fn-redefs [table-utils/used-tables (fn [_ _] used)]
        (let [result (#'context/database-tables-for-context {:query users-native-query})]
          (is (= [1 2] (map :id result)) "Should preserve order and remove duplicates"))))))

;; --- enhance-context-with-schema tests ---

(deftest enhance-context-with-schema-native
  (let [mock-tables [{:id 1 :name "table1"} {:id 2 :name "table2"}]]
    (mt/with-dynamic-fn-redefs [context/database-tables-for-context (fn [_] mock-tables)]
      (testing "Enhances context with schema for native queries"
        (let [input {:user_is_viewing [{:query users-native-query}]}
              result (#'context/enhance-context-with-schema input)]
          (is (= (get-in result [:user_is_viewing 0 :used_tables]) mock-tables)))))))

(deftest enhance-context-with-schema-non-native
  (testing "Does not enhance context for non-native queries"
    (let [input {:user_is_viewing [{:query users-mbql-query}]}
          result (#'context/enhance-context-with-schema input)]
      (is (nil? (get-in result [:user_is_viewing 0 :used_tables]))))))

(deftest enhance-context-with-schema-no-database
  (testing "Does not enhance context if no database present"
    (let [input {:user_is_viewing [{:query (dissoc users-native-query :database)}]}
          result (#'context/enhance-context-with-schema input)]
      (is (nil? (get-in result [:user_is_viewing 0 :used_tables]))))))

(deftest enhance-context-with-schema-complete-native-query
  (testing "Enhances context with schema for complete native query structure"
    (let [mock-tables [{:id 1 :name "users"} {:id 2 :name "orders"}]]
      (mt/with-dynamic-fn-redefs [context/database-tables-for-context (fn [_] mock-tables)]
        (let [input {:user_is_viewing [{:query users-native-query}]}
              result (#'context/enhance-context-with-schema input)]
          (is (= (get-in result [:user_is_viewing 0 :used_tables]) mock-tables)))))))

(deftest enhance-context-with-schema-complete-mbql-query
  (testing "Does not enhance context for complete MBQL query structure and doesn't call database-tables-for-context"
    (let [call-count (atom 0)]
      (mt/with-dynamic-fn-redefs [context/database-tables-for-context (fn [_]
                                                                        (swap! call-count inc)
                                                                        [{:id 1 :name "should-not-be-used"}])]
        (let [input {:user_is_viewing [{:query users-mbql-query}]}
              result (#'context/enhance-context-with-schema input)]
          (is (nil? (get-in result [:user_is_viewing 0 :used_tables]))
              "Should not add database_schema for MBQL queries")
          (is (= 0 @call-count)
              "Should not call database-tables-for-context for MBQL queries"))))))

(deftest recent-views-in-context-test
  (testing "Adds recent views to context"
    (mt/with-test-user :rasta
      (mt/with-temp [:model/Collection {col-id :id}   {}
                     :model/Card       {card-id :id}   {:type "question"
                                                        :name "my question"
                                                        :description "question description"}
                     :model/Card       {card-id-2 :id} {:type "question"
                                                        :name "my question 2"
                                                        :description "question description 2"}
                     :model/Card       {model-id :id} {:type "model"
                                                       :name "my model"
                                                       :description "model description"}
                     :model/Dashboard  {dash-id :id}  {:name "my dashboard"
                                                       :description "dashboard description"}]
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id :id}] (table/create-tables! [{:db_id (mt/id) :name "recent_table" :active true}])]
            (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
            (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id-2 :view)
            (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card model-id :view)
            (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Table table-id :selection)
            (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Dashboard dash-id :view)
            (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Collection col-id :view)
            (let [recently-viewed (-> (create-context {})
                                      :user_recently_viewed)]
              (is (= 5 (count recently-viewed)))
              ;; Assert that collection is excluded even though it was viewed most recently
              (is (= #{"question" "model" "dashboard" "table"}
                     (set (map :type recently-viewed)))))))))))

(deftest recent-views-disabled-by-setting-test
  (testing "Omits recent views from context when metabot-recent-views-enabled? is false"
    (mt/with-test-user :rasta
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (mt/with-temp [:model/Card  {card-id :id}  {:type "question" :name "my question"}
                       :model/Table {table-id :id} {}]
          (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
          (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Table table-id :selection)
          (mt/with-temporary-setting-values [metabot-recent-views-enabled? false]
            (let [ctx (create-context {})]
              (is (not (contains? ctx :user_recently_viewed))))))))))

(deftest recent-views-disabled-strips-preexisting-test
  (testing "Disabling the setting strips a caller-supplied :user_recently_viewed already in the context"
    (mt/with-temporary-setting-values [metabot-recent-views-enabled? false]
      (is (not (contains? (#'context/add-recent-views {:user_recently_viewed [{:id 1 :name "stale"}]} {})
                          :user_recently_viewed))))))

(deftest recent-views-excluded-for-nlq-profile-test
  (testing "The :nlq profile never gets recent views, and caller-supplied ones are stripped"
    (is (not (contains? (#'context/add-recent-views {:user_recently_viewed [{:id 1 :name "stale"}]}
                                                    {:profile-id :nlq})
                        :user_recently_viewed)))))

(deftest recent-views-excluded-for-slackbot-profile-test
  (testing "The :slackbot profile never gets recent views, and caller-supplied ones are stripped"
    (is (not (contains? (#'context/add-recent-views {:user_recently_viewed [{:id 1 :name "stale"}]}
                                                    {:profile-id :slackbot})
                        :user_recently_viewed)))))

(deftest recent-views-excluded-for-document-generate-content-profile-test
  (testing "The :document-generate-content profile never gets recent views, and caller-supplied ones are stripped"
    (is (not (contains? (#'context/add-recent-views {:user_recently_viewed [{:id 1 :name "stale"}]}
                                                    {:profile-id :document-generate-content})
                        :user_recently_viewed)))))

(deftest recent-views-verified-content-filter-test
  (testing "Recent views filtering by curated content (verified is one curation signal)"
    (mt/with-test-user :rasta
      (mt/with-temp [:model/Card      {vq1 :id}        {:type "question" :name "verified q1"}
                     :model/Card      {vq2 :id}        {:type "question" :name "verified q2"}
                     :model/Card      {vm1 :id}        {:type "model"    :name "verified m1"}
                     :model/Card      {vm2 :id}        {:type "model"    :name "verified m2"}
                     :model/Dashboard {vd :id}         {:name "verified d"}
                     :model/Card      {uq :id}         {:type "question" :name "unverified q"}
                     :model/Card      {um :id}         {:type "model"    :name "unverified m"}
                     :model/Dashboard {ud :id}         {:name "unverified d"}
                     :model/Metabot   metabot {:name "test metabot"
                                               :use_verified_content true}]
        (mt/with-model-cleanup [:model/Table]
          (let [[{table-id :id}] (table/create-tables! [{:db_id (mt/id) :name "recent_table" :active true}])]
            (doseq [[id type] [[vq1 "card"] [vq2 "card"] [vm1 "card"] [vm2 "card"] [vd "dashboard"]]]
              (moderation-review/create-moderation-reviews! [{:moderated_item_id   id
                                                              :moderated_item_type type
                                                              :moderator_id        (mt/user->id :crowberto)
                                                              :status              "verified"}]))
            ;; Insert verified items first (oldest), then table, then unverified (newest). Without
            ;; filtering, `(take 5 …)` captures the 3 unverified + the table + 1 verified.
            ;; Recents in newest-first order: ud, um, uq, table, vd, vm2, vm1, vq2, vq1.
            (doseq [[model id] [[:model/Card vq1]
                                [:model/Card vq2]
                                [:model/Card vm1]
                                [:model/Card vm2]
                                [:model/Dashboard vd]
                                [:model/Table table-id]
                                [:model/Card uq]
                                [:model/Card um]
                                [:model/Dashboard ud]]]
              (recent-views/update-users-recent-views! (mt/user->id :rasta) model id :view))
            ;; IDs are unique per model but can collide across models (e.g. a Card and a Dashboard
            ;; can share the same id). Identify items by [:type :id] pairs so cross-model collisions
            ;; don't mask filtering bugs.
            (let [as-pair (fn [type id] [type id])
                  vq1*    (as-pair "question"  vq1)
                  vq2*    (as-pair "question"  vq2)
                  vm1*    (as-pair "model"     vm1)
                  vm2*    (as-pair "model"     vm2)
                  vd*     (as-pair "dashboard" vd)
                  uq*     (as-pair "question"  uq)
                  um*     (as-pair "model"     um)
                  ud*     (as-pair "dashboard" ud)
                  table*  (as-pair "table"     table-id)
                  keys-of (fn [items] (set (map (juxt :type :id) items)))]
              (testing "The default Metabot includes recent views"
                (mt/with-premium-features #{:content-verification}
                  (let [items (-> (create-context {}) :user_recently_viewed)
                        ks    (keys-of items)]
                    (is (= 5 (count items)))
                    (is (contains? ks uq*))
                    (is (contains? ks um*))
                    (is (contains? ks ud*))
                    (is (contains? ks table*)))))
              (testing "use_verified_content=true -> filters recents to curated content"
                (mt/with-premium-features #{:content-verification}
                  (let [items (-> (context/create-context {} {:metabot metabot})
                                  :user_recently_viewed)
                        ks    (keys-of items)]
                    (is (not (contains? ks table*)) "a plain table is not curated, so it is filtered out")
                    (is (contains? ks vd*))
                    (is (not (contains? ks uq*)))
                    (is (not (contains? ks um*)))
                    (is (not (contains? ks ud*)))
                    (testing "filter is applied *before* `take 5` — verified items deeper in the list survive"
                      (is (= 5 (count items))
                          "Should keep 5 items even though 3 unverified items were ahead of older verified items")
                      (is (contains? ks vm2*))
                      (is (contains? ks vm1*))))))
              (testing "the doctor's recents keep content that is not curated, as its search does"
                (mt/with-premium-features #{:content-verification}
                  (let [recents-of (fn [profile-id]
                                     (-> (context/create-context {} {:metabot metabot :profile-id profile-id})
                                         :user_recently_viewed
                                         keys-of))]
                    (is (= #{ud* um* uq* table* vd*} (recents-of :doctor)))
                    (testing "a profile whose search is curated keeps curated recents"
                      (is (= #{vq1* vq2* vm1* vm2* vd*} (recents-of :sql) (recents-of :internal)))))))
              (testing "filtering is gated on the setting, not the :content-verification feature — curated is
                    precomputed at ingestion, so recents still filter without the feature (matches search)"
                (mt/with-premium-features #{}
                  (let [items (-> (context/create-context {} {:metabot metabot})
                                  :user_recently_viewed)
                        ks    (keys-of items)]
                    (is (not (contains? ks uq*)))
                    (is (not (contains? ks um*)))
                    (is (not (contains? ks ud*)))))))))))))

(deftest recent-views-most-recent-review-wins-test
  (testing "A card that was verified and later un-verified is correctly excluded"
    (mt/with-test-user :rasta
      (mt/with-premium-features #{:content-verification}
        (mt/with-temp [:model/Card    {card-id :id}      {:type "question" :name "flip-flop"}
                       :model/Metabot metabot {:name "test metabot"
                                               :use_verified_content true}]
          ;; First verify, then un-verify. create-review! marks older rows as most_recent=false.
          (moderation-review/create-moderation-reviews! [{:moderated_item_id   card-id
                                                          :moderated_item_type "card"
                                                          :moderator_id        (mt/user->id :crowberto)
                                                          :status              "verified"}])
          (moderation-review/create-moderation-reviews! [{:moderated_item_id   card-id
                                                          :moderated_item_type "card"
                                                          :moderator_id        (mt/user->id :crowberto)
                                                          :status              nil}])
          (recent-views/update-users-recent-views! (mt/user->id :rasta) :model/Card card-id :view)
          (let [items (-> (context/create-context {} {:metabot metabot})
                          :user_recently_viewed)
                ids   (set (map :id items))]
            (is (not (contains? ids card-id))
                "Most-recent review with status=nil means the card is no longer verified")))))))

(deftest enhance-context-with-schema-mbql-query-test
  (testing "MBQL adhoc query gets source table added to used_tables"
    (mt/with-test-user :rasta
      (let [table-id (mt/id :orders)
            input    {:user_is_viewing [{:type  "adhoc"
                                         :query {:database    (mt/id)
                                                 :lib/type    "mbql/query"
                                                 :stages      [{:lib/type     "mbql.stage/mbql"
                                                                :source-table table-id}]}}]}
            result   (#'context/enhance-context-with-schema input)
            tables   (get-in result [:user_is_viewing 0 :used_tables])]
        (is (seq tables) "Should have used_tables for MBQL query")
        (is (some #(= table-id (:id %)) tables)
            (str "Should include source table " table-id " in used_tables"))
        (is (not-any? #(contains? % :fields) tables)
            "used_tables are lightweight stubs — columns are fetched at render time by entity-details")))))

(deftest enhance-context-mbql-viewing-context-rendering-test
  (testing "MBQL adhoc query viewing context includes table name for LLM"
    (mt/with-test-user :rasta
      (let [mp (mt/metadata-provider)
            raw      {:user_is_viewing [{:type  "adhoc"
                                         :query (lib/query  mp (lib.metadata/table mp (mt/id :orders)))}]
                      :current_time_with_timezone "2025-01-15T12:00:00+02:00"}
            enriched (create-context raw)
            uc-vars  (user-context/enrich-context-for-template enriched)
            viewing  (:viewing_context uc-vars)]
        (testing "viewing context is non-empty"
          (is (seq viewing)))
        (testing "mentions notebook editor"
          (is (re-find #"notebook editor" viewing)))
        (testing "mentions the source table name"
          ;; The test DB's orders table should appear
          (is (re-find #"(?i)orders" viewing)
              (str "Expected 'orders' in viewing context, got:\n" viewing)))))))

(deftest enhance-context-with-schema-mbql-not-native-test
  (testing "Native query inside adhoc still uses SQL parsing path, not MBQL path"
    (let [called-mbql?   (atom false)
          called-native? (atom false)]
      (mt/with-dynamic-fn-redefs [context/mbql-source-table-ids
                                  (fn [_] (reset! called-mbql? true) nil)
                                  context/database-tables-for-context
                                  (fn [_] (reset! called-native? true) [{:id 1 :name "t"}])]
        (let [input  {:user_is_viewing [{:type  "adhoc"
                                         :query {:database (mt/id)
                                                 :type     "native"
                                                 :native   {:query "SELECT 1"}}}]}
              _      (#'context/enhance-context-with-schema input)]
          (is (true? @called-native?) "Should use native SQL parsing path")
          (is (false? @called-mbql?) "Should NOT use MBQL path for native queries"))))))

(deftest filter-recents-to-curated-test
  (testing "keeps only recents that collections.curation marks curated, keyed by [model id] (BOT-1570)"
    (let [recents [{:model :card :id 1} {:model :table :id 2} {:model :dashboard :id 3}]]
      (mt/with-dynamic-fn-redefs [curation/curated-ids (constantly #{["card" 1] ["table" 2]})]
        (is (= [{:model :card :id 1} {:model :table :id 2}]
               (#'context/filter-recents-to-curated recents)))))))

(deftest ^:parallel host-app-request?-test
  (testing "the client header decides whether Metabase's own pages surround Metabot"
    (doseq [[client expected] {"embedding-sdk-react"       true
                               "embedding-simple"          true
                               "data-app"                  true
                               "embedding-iframe-full-app" false
                               "embedding-iframe-static"   false
                               nil                         false}]
      (testing (pr-str client)
        (is (= expected
               (context/host-app-request? {:headers (cond-> {} client (assoc "x-metabase-client" client))}))))))
  (testing "no request bound, e.g. a caller outside an HTTP handler"
    (is (false? (context/host-app-request? nil)))))

(deftest viewing-dashboard-tab-test
  (testing "a dashboard in view can name its open tab"
    (is (mr/validate ::context/context {:user_is_viewing [{:type "dashboard", :id 42, :tab_id 101}]}))))

;;; ------------------------------------------- Tables of broken SQL -------------------------------------------

(defn- do-with-tables!
  "Calls `f` with the metadata provider of a temporary Database that has `tables`, as the admin test user.
  Nothing runs SQL against this Database, so no real table is necessary."
  [engine tables f]
  (mt/with-temp [:model/Database {db-id :id} {:engine engine}]
    (doseq [table tables]
      (t2/insert! :model/Table (merge {:db_id db-id, :active true} table)))
    (mt/with-test-user :crowberto
      (f (lib-be/application-database-metadata-provider db-id)))))

(defn- viewing-context
  "The context of a user who has `query` open in the SQL editor."
  [query]
  (create-context {:user_is_viewing [{:type "adhoc", :query query}]}))

(defn- context-tables
  "The `[schema name]` of each table that the context gives for `query`."
  [query]
  (mapv (juxt :database_schema :name)
        (get-in (viewing-context query) [:user_is_viewing 0 :used_tables])))

(defn- sql-tables
  "Like [[context-tables]], for the text of a SQL query."
  [mp sql]
  (context-tables (lib/native-query mp sql)))

(defn- rendered-context
  "The text about `query` that the LLM gets."
  [query]
  (:viewing_context (user-context/enrich-context-for-template (viewing-context query))))

(defn- tagged-query-with-text
  "A query with one template tag and the text `sql`. `lib/native-query` refuses SQL with an open `[[` or `{{`, so this
  replaces the text of a valid query."
  [mp sql]
  (-> (lib/native-query mp "SELECT {{x}}")
      (assoc-in [:stages 0 :native] sql)
      lib-be/normalize-query))

(defn- throw-parse-error
  "A stub for [[table-utils/used-tables]] that throws, as for SQL that the parser cannot read."
  [& _]
  (throw (ex-info "parse error" {})))

(defn- query-tables
  "The `[schema name]` of each table that the look-up gives for `query`, without the rest of the context."
  [query]
  (mapv (juxt :database_schema :name)
        (#'context/database-tables-for-context {:query query})))

(deftest broken-sql-viewing-context-names-its-tables-test
  (mt/with-test-user :crowberto
    (doseq [sql ["SELECT status, COUNT(* FROM orders GROUP BY status"
                 "SELCT status, COUNT(*) FROM orders GROUP BY status"
                 "SELECT status, COUNT(*) FORM orders GROUP BY status"]]
      (testing sql
        (let [query    (lib/native-query (mt/metadata-provider) sql)
              rendered (rendered-context query)]
          (is (= [["PUBLIC" "ORDERS"]] (context-tables query)))
          (is (str/includes? rendered sql))
          (is (str/includes? rendered "Tables used"))
          (is (str/includes? rendered "ORDERS")))))))

(def ^:private recorded-tables
  [{:schema "stripe_data" :name "charge"}
   {:schema "stripe_data" :name "invoice"}
   {:schema "stripe_data" :name "refund"}
   {:schema "stripe_data" :name "subscription"}
   {:schema "shopify_data" :name "order"}
   {:schema "shopify_data" :name "customer"}
   {:schema "salesforce_data" :name "opportunity"}
   {:schema "salesforce_data" :name "lead"}
   {:schema "lever_data" :name "opportunity"}
   {:schema "calendly_data" :name "event"}
   {:schema "brex_data" :name "transaction"}
   {:schema "brex_data" :name "expense"}])

(deftest broken-sql-recorded-queries-test
  (do-with-tables!
   :postgres recorded-tables
   (fn [mp]
     (doseq [[expected & lines]
             [[["stripe_data" "charge"]
               "SELCT status, COUNT(*) AS charges"
               "FROM stripe_data.charge"
               "WHERE 1=1 [[AND currency = {{currency}}]]"
               "GROUP BY status"]
              [["shopify_data" "order"]
               "SELECT financial_status COUNT(*) AS orders, SUM(total_price) AS total"
               "FROM shopify_data.\"order\""
               "WHERE 1=1 [[AND currency = {{currency}}]]"
               "GROUP BY financial_status"]
              [["salesforce_data" "opportunity"]
               "SELECT stage_name, SUM(amount AS pipeline"
               "FROM salesforce_data.opportunity"
               "WHERE NOT is_closed [[AND type = {{type}}]]"
               "GROUP BY stage_name"]
              [["stripe_data" "invoice"]
               "SELCT status, SUM(amount_due) / 100.0 AS due"
               "FROM stripe_data.invoice"
               "WHERE 1=1 [[AND currency = {{currency}}]]"
               "GROUP BY status"]
              [["shopify_data" "customer"]
               "SELECT state, COUNT(*) AS customers, SUM(total_spent) AS spent"
               "FORM shopify_data.customer"
               "WHERE 1=1 [[AND accepts_marketing = {{accepts_marketing}}]]"
               "GROUP BY state"]
              [["calendly_data" "event"]
               "SELECT status, COUNT(* AS events"
               "FROM calendly_data.event"
               "WHERE 1=1 [[AND location_type = {{location_type}}]]"
               "GROUP BY status"]
              [["brex_data" "transaction"]
               "SELCT category, SUM(amount) AS spend"
               "FROM brex_data.transaction"
               "WHERE 1=1 [[AND merchant_name = {{merchant}}]]"
               "GROUP BY category"]
              [["stripe_data" "refund"]
               "SELECT reason COUNT(*) AS refunds, SUM(amount) / 100.0 AS refunded"
               "FROM stripe_data.refund"
               "WHERE 1=1 [[AND status = {{status}}]]"
               "GROUP BY reason"]
              [["stripe_data" "subscription"]
               "SELECT status, COUNT(*)) AS subscriptions"
               "FROM stripe_data.subscription"
               "WHERE 1=1 [[AND status = {{status}}]]"
               "GROUP BY status"]]
             :let [sql   (str/join "\n" lines)
                   query (lib/native-query mp sql)]]
       (testing sql
         (is (= [expected] (context-tables query)))
         (testing "the LLM gets the SQL unchanged, with its template tags"
           (is (str/includes? (rendered-context query) sql))))))))

(deftest broken-sql-that-parses-is-unchanged-test
  (do-with-tables!
   :postgres recorded-tables
   (fn [mp]
     (doseq [[expected & lines]
             [[["brex_data" "expense"]
               "SELECT status, SUM(amount) AS total"
               "FROM brex_data.expense"
               "GROUP BY status"
               "WHERE 1=1 [[AND currency = {{currency}}]]"]
              [["salesforce_data" "lead"]
               "SELECT source, COUNT(*) AS leads,"
               "FROM salesforce_data.lead"
               "WHERE 1=1 [[AND status = {{status}}]]"
               "GROUP BY source"]
              [["lever_data" "opportunity"]
               "SELECT origin, COUNT(*) AS candidates"
               "FROM lever_data.opportunity"
               "GROUP BY origin"
               "WHERE archived_at IS NULL [[AND location = {{location}}]]"]]
             :let [sql (str/join "\n" lines)]]
       (testing sql
         (is (= [expected] (sql-tables mp sql))))))))

(deftest lookup-after-exception-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}]
   (fn [mp]
     (testing "a closing quote is missing"
       (is (= [["public" "orders"]]
              (sql-tables mp "SELECT * FROM orders WHERE source = 'paid"))))
     (doseq [sql ["SELECT * FROM orders WHERE 1 = 1 [[AND id = {{x}}"
                  "SELECT * FROM orders WHERE id = {{x"]]
       (testing sql
         (is (= [["public" "orders"]]
                (query-tables (tagged-query-with-text mp sql)))))))))

(deftest lookup-survives-hostile-sql-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}]
   (fn [mp]
     ;; The parser is not under test here, so the time is the time of the look-up only.
     (mt/with-dynamic-fn-redefs [table-utils/used-tables throw-parse-error]
       (let [repeated (fn [n text] (str/join (repeat n text)))]
         (doseq [[description sql]
                 {"text value of 5,000 characters"    (str "SELECT '" (repeated 5000 "x") "', COUNT(* FROM orders")
                  "text value of 20,000 characters"   (str "SELECT '" (repeated 20000 "x") "', COUNT(* FROM orders")
                  "text value of 50,000 characters"   (str "SELECT '" (repeated 50000 "x") "', COUNT(* FROM orders")
                  "50,000 open template tags"         (str "SELECT " (repeated 50000 "{{") " FROM orders")
                  "50,000 open comments"              (str "SELECT * FROM orders " (repeated 50000 "/*"))
                  "50,000 names in a comma list"      (str "SELECT COUNT(* FROM orders" (repeated 50000 ", x"))
                  "50,000 single quotes"              (str "SELECT " (repeated 50000 "'") ", COUNT(* FROM orders")
                  "50,000 names and two look-ups"     (str "SELECT " (repeated 50000 "a, ") "COUNT(* FROM shop.orders")
                  "50,001 single quotes, one is open" (str "SELECT * FROM orders WHERE a = " (repeated 50001 "'"))}
                 :let [query (tagged-query-with-text mp sql)
                       timer (u/start-timer)]]
           (testing description
             (is (= [["public" "orders"]] (query-tables query)))
             (is (< (u/since-ms timer) 5000)))))))))

(deftest lookup-reads-only-table-positions-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}
              {:schema "ds" :name "orders"}
              {:schema "ds" :name "DS.ORDERS"}]
   (fn [mp]
     (testing "the table is found"
       (doseq [sql ["SELECT '--', COUNT(* FROM ds.orders"
                    "SELECT COUNT(* -- don't count\nFROM ds.orders"
                    "SELECT e.status, SUM(e.total / 100.0 FROM ds.orders e"
                    "SELECT COUNT(* FROM db.ds.orders"
                    "SELECT COUNT(* FROM `proj-1.ds.orders`"
                    "SELECT COUNT(* FROM `proj-1`.`ds`.`orders`"
                    "SELECT COUNT(* FROM (SELECT id FROM ds.orders"]]
         (testing sql
           (is (= [["ds" "orders"]] (sql-tables mp sql)))))
       (testing "a dot in double quotes is a part of the name"
         (is (= [["ds" "DS.ORDERS"]] (sql-tables mp "SELECT COUNT(* FROM ds.\"DS.ORDERS\""))))
       (testing "after an open {{ that comes before a closed tag"
         (is (= [["ds" "orders"]]
                (query-tables
                 (tagged-query-with-text mp "SELECT {{y, COUNT(* FROM ds.orders WHERE id = {{x}}"))))))
     (testing "a name that is not a table of the query gives no table"
       (doseq [sql ["SELECT COUNT(* FROM other -- FROM ds.orders"
                    "SELECT COUNT(* /* FROM ds.orders */ FROM other"
                    "SELECT 'FROM ds.orders', COUNT(* FROM other"
                    "SELECT COUNT(* FROM {{orders}}"
                    "SELECT COUNT(* FROM {{t}} orders"]]
         (testing sql
           (is (= [] (sql-tables mp sql)))))))))

(defn- text-tables-for-driver!
  "Like [[query-tables]], for the look-up in the SQL text only, as if the Database of `query` used `driver`."
  [driver query]
  ;; A test run without the driver plugins does not know drivers such as `:snowflake`.
  (with-redefs [driver.impl/hierarchy (cond-> driver.impl/hierarchy
                                        (not (isa? driver.impl/hierarchy driver :sql)) (derive driver :sql))]
    (mt/with-dynamic-fn-redefs [table-utils/used-tables  throw-parse-error
                                driver.u/database->driver (constantly driver)]
      (query-tables query))))

(deftest lookup-line-comments-test
  (do-with-tables!
   :postgres [{:schema "ds" :name "orders"}
              {:schema "ds" :name "refunds"}]
   (fn [mp]
     (doseq [[driver comment-start] [[:mysql "#"]
                                     [:bigquery-cloud-sdk "#"]
                                     [:clickhouse "#"]
                                     [:clickhouse "//"]
                                     [:snowflake "//"]
                                     [:postgres "--"]
                                     [:mysql "--"]
                                     [:snowflake "--"]]
             [description sql]      {"an apostrophe in a comment does not hide the table"
                                     " don't count tests\nSELECT COUNT(* FROM ds.orders WHERE s = 'paid'"
                                     "a table in a comment does not count"
                                     " FROM ds.refunds\nSELECT COUNT(* FROM ds.orders"}]
       (testing (str driver " " comment-start ": " description)
         (is (= [["ds" "orders"]]
                (text-tables-for-driver! driver (lib/native-query mp (str comment-start sql)))))))
     (testing "the # of a template tag does not start a comment"
       (doseq [driver [:mysql :bigquery-cloud-sdk :clickhouse]
               sql    ["SELECT COUNT(* FROM {{#5}} x JOIN ds.orders o"
                       "SELECT COUNT(* FROM {{#5 x JOIN ds.orders o"
                       "SELECT COUNT(* FROM {{ #5 x JOIN ds.orders o"]]
         (testing (str driver " " sql)
           (is (= [["ds" "orders"]]
                  (text-tables-for-driver! driver (tagged-query-with-text mp sql)))))))
     (testing "# and // do not start a comment in Postgres"
       (doseq [sql ["SELECT data #>> '{a}', COUNT(* FROM ds.orders"
                    "SELECT a // b, COUNT(* FROM ds.orders"]]
         (testing sql
           (is (= [["ds" "orders"]]
                  (text-tables-for-driver! :postgres (lib/native-query mp sql))))))))))

(deftest lookup-comma-list-test
  (do-with-tables!
   :postgres (for [table-name ["orders" "products" "people"]] {:schema "public" :name table-name})
   (fn [mp]
     (doseq [[from-list & expected] [["orders, products" "orders" "products"]
                                     ["orders o, products p" "orders" "products"]
                                     ["orders AS o, products AS p" "orders" "products"]
                                     ["orders o, products p, people" "orders" "products" "people"]
                                     ["orders o, products p JOIN people u" "orders" "products" "people"]
                                     ["orders o JOIN products p, people u" "orders" "products" "people"]
                                     ["public.orders o, products p" "orders" "products"]
                                     ["\"orders\" o, `products` p" "orders" "products"]
                                     ["orders o, -- the sales\n products p" "orders" "products"]]
             :let [sql (str "SELECT COUNT(* FROM " from-list " WHERE 1 = 1")]]
       (testing sql
         (is (= (for [table-name expected] ["public" table-name])
                (sql-tables mp sql))))))))

(deftest lookup-other-commas-test
  (testing "a comma that does not separate tables gives no table, also when a clause keyword has a typo"
    (do-with-tables!
     :postgres (for [table-name ["orders" "status" "total"]] {:schema "public" :name table-name})
     (fn [mp]
       (doseq [sql ["SELECT status, total, COUNT(* FROM orders"
                    "SELECT EXTRACT(YEAR FROM created_at), status, COUNT(* FROM orders"
                    "SELECT form, status, COUNT(* FROM orders"
                    "SELECT COUNT(* FROM orders WHERE id IN (status, total)"
                    "SELECT COUNT(* FROM orders GROUP BY id, status, total"
                    "SELECT COUNT(* FROM orders GRUOP BY id, status, total"
                    "SELECT COUNT(* FROM orders o ODRER BY id, status, total"
                    "SELECT COUNT(* FROM orders o, (SELECT id, status, total FROM other) x"
                    "SELECT COUNT(* FROM orders UNION SELECT id, status, total"
                    "SELECT COUNT(* FROM orders o, generate_series(id, status, total) g"
                    "DELETE FORM orders RETURNING id, status, total"]]
         (testing sql
           (is (= [["public" "orders"]]
                  (text-tables-for-driver! :postgres (lib/native-query mp sql))))))))))

(deftest lookup-survives-long-line-comments-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}]
   (fn [mp]
     (doseq [[driver text] [[:postgres "--"]
                            [:postgres "--\n"]
                            [:mysql "#"]
                            [:mysql "#\n"]
                            [:mysql "{{ #"]
                            [:clickhouse "//"]
                            [:snowflake "//"]
                            [:snowflake "//\n"]
                            [:snowflake "/"]]
             :let [sql   (str "SELECT COUNT(* FROM orders " (str/join (repeat 50000 text)))
                   query (tagged-query-with-text mp sql)
                   timer (u/start-timer)]]
       (testing (str driver " 50,000 times " (pr-str text))
         (is (= [["public" "orders"]] (text-tables-for-driver! driver query)))
         (is (< (u/since-ms timer) 5000)))))))

(deftest lookup-sql-server-brackets-test
  (do-with-tables!
   :postgres [{:schema "dbo" :name "Orders"}
              {:schema "dbo" :name "refunds"}
              {:schema "dbo" :name "Order Details"}]
   (fn [mp]
     (let [tables (fn [driver sql]
                    (text-tables-for-driver! driver (tagged-query-with-text mp sql)))]
       (testing "SQL Server: a name in brackets gives the table"
         (doseq [[sql expected] {"SELECT [status], COUNT(* FROM [dbo].[orders]"  [["dbo" "Orders"]]
                                 "SELECT COUNT(* FROM [Orders]"                  [["dbo" "Orders"]]
                                 "SELECT COUNT(* FROM dbo.[Orders]"              [["dbo" "Orders"]]
                                 "SELECT COUNT(* FROM [shop].[dbo].[Orders]"     [["dbo" "Orders"]]
                                 "SELECT COUNT(* FROM [dbo].[Order Details]"     [["dbo" "Order Details"]]
                                 "SELECT [status, COUNT(*) FROM [dbo].[Orders]"  [["dbo" "Orders"]]
                                 "SELECT COUNT(* FROM [dbo].[Orders] o, [dbo].[refunds] r"
                                 [["dbo" "Orders"] ["dbo" "refunds"]]
                                 "SELECT COUNT(* FROM [Orders] AS [o], [Order Details] [d], [refunds]"
                                 [["dbo" "Orders"] ["dbo" "Order Details"] ["dbo" "refunds"]]}]
           (testing sql
             (is (= expected (tables :sqlserver sql))))))
       (testing "SQL Server: the [[ ]] of an optional clause is not a name"
         (doseq [clause ["[[JOIN dbo.refunds r ON r.id = {{x}}]]"
                         "[[JOIN [dbo].[refunds]]]"]]
           (testing clause
             (is (= [["dbo" "Orders"] ["dbo" "refunds"]]
                    (tables :sqlserver (str "SELECT COUNT(* FROM dbo.orders " clause)))))))
       (testing "Postgres: brackets are not quotes"
         (is (= [] (tables :postgres "SELECT COUNT(* FROM [Orders]")))
         (is (= [["dbo" "Orders"]]
                (tables :postgres "SELECT COUNT(*, ARRAY[(SELECT MAX(id) FROM dbo.orders)] FROM other"))))))))

(deftest lookup-survives-long-brackets-test
  (do-with-tables!
   :postgres [{:schema "dbo" :name "orders"}]
   (fn [mp]
     (doseq [text ["[" "[ " "[x" "[[x" "]" "[x]" "[x]." "[x] ." "x"]
             :let [sql   (str "SELECT COUNT(* FROM [dbo].[orders] [" (str/join (repeat 50000 text)))
                   query (tagged-query-with-text mp sql)
                   timer (u/start-timer)]]
       (testing (str "50,000 times " (pr-str text))
         (is (= [["dbo" "orders"]] (text-tables-for-driver! :sqlserver query)))
         (is (< (u/since-ms timer) 5000)))))))

(deftest lookup-backslash-escapes-test
  (do-with-tables!
   :postgres [{:schema "ds" :name "orders"}
              {:schema "ds" :name "refunds"}]
   (fn [mp]
     ;; `:databricks` and `:sparksql` are children of `:hive-like`.
     (doseq [driver            [:mysql :bigquery-cloud-sdk :clickhouse :snowflake :hive-like :redshift]
             [description sql] {"an escaped quote does not end the text value"
                                "SELECT 'it\\'s', COUNT(* FROM ds.orders WHERE s = 'paid'"
                                "a table in the text value does not count"
                                "SELECT 'it\\'s FROM ds.refunds', COUNT(* FROM ds.orders"
                                "an escaped backslash does not escape the quote after it"
                                "SELECT 'C:\\\\', COUNT(* FROM ds.orders WHERE s = 'paid'"
                                "two quotes are still one quote"
                                "SELECT 'it''s', COUNT(* FROM ds.orders WHERE s = 'paid'"}]
       (testing (str driver ": " description)
         (is (= [["ds" "orders"]]
                (text-tables-for-driver! driver (lib/native-query mp sql))))))
     ;; `:motherduck` is a child of `:postgres`.
     (testing "a backslash is a usual character in Postgres"
       (is (= [["ds" "orders"]]
              (text-tables-for-driver!
               :postgres
               (lib/native-query mp "SELECT 'C:\\', COUNT(* FROM ds.orders WHERE s = 'paid'"))))))))

(deftest lookup-backslash-escapes-with-the-parser-test
  (testing "the parser throws for this SQL, so the look-up runs"
    (doseq [[engine sql] {:mysql    "SELECT 'it\\'s', COUNT(* FROM orders WHERE s = 'paid'"
                          :postgres "SELECT 'C:\\', COUNT(* FROM orders WHERE s = 'paid'"}]
      (testing (name engine)
        (do-with-tables!
         engine [{:schema nil :name "orders"}]
         (fn [mp]
           (is (= [[nil "orders"]] (sql-tables mp sql)))))))))

(deftest lookup-survives-many-backslashes-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}]
   (fn [mp]
     (doseq [[description sql] {"in a text value"         "SELECT COUNT(* FROM orders WHERE s = '%s'"
                                "in an open text value"   "SELECT COUNT(* FROM orders WHERE s = '%s"
                                "outside of a text value" "SELECT COUNT(* FROM orders WHERE s = %s"}
             text              ["\\'" "\\\\" "\\x" "\\"]
             :let [query (tagged-query-with-text mp (format sql (str/join (repeat 50000 text))))
                   timer (u/start-timer)]]
       (testing (str "50,000 times " (pr-str text) " " description)
         (is (= [["public" "orders"]] (text-tables-for-driver! :mysql query)))
         (is (< (u/since-ms timer) 5000)))))))

(deftest lookup-splits-only-backticks-at-inner-dots-test
  (do-with-tables!
   :postgres [{:schema "DS" :name "ORDERS"}]
   (fn [mp]
     (testing "a dot in double quotes is a part of the name"
       (doseq [sql ["SELECT COUNT(* FROM \"DS.ORDERS\""
                    "SELECT COUNT(* AS \"DS.ORDERS\" FROM other"]]
         (testing sql
           (is (= [] (sql-tables mp sql)))))))))

(deftest lookup-uses-exact-names-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}]
   (fn [mp]
     (doseq [sql ["SELECT COUNT(* FROM ordres"
                  "SELECT COUNT(* FROM public.ordres"
                  "SELECT COUNT(* FROM \"Orders\""]]
       (testing sql
         (is (= [] (sql-tables mp sql))))))))

(deftest lookup-permissions-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}
              {:schema "public" :name "hidden_orders" :data_layer :hidden}
              {:schema "public" :name "inactive_orders" :active false}]
   (fn [mp]
     (let [db-id          (:id (lib.metadata/database mp))
           check-orders   (fn [visible?]
                            (doseq [sql ["SELECT COUNT(*) FROM orders"
                                         "SELECT COUNT(* FROM orders"]
                                    :let [query (lib/native-query mp sql)]]
                              (testing sql
                                (is (= (if visible? [["public" "orders"]] [])
                                       (context-tables query)))
                                (is (= visible?
                                       (str/includes? (rendered-context query) "Tables used"))))))
           with-all-users (fn [view-data create-queries thunk]
                            (mt/with-no-data-perms-for-all-users!
                              (mt/with-db-perms-for-group! (perms/all-users-group) db-id
                                {:perms/view-data      view-data
                                 :perms/create-queries create-queries}
                                (mt/with-test-user :rasta
                                  (thunk)))))]
       (testing "an admin sees the table"
         (check-orders true))
       (testing "a user with native query access sees the table"
         (with-all-users :unrestricted :query-builder-and-native #(check-orders true)))
       (testing "a user with only the query builder does not see the table"
         (with-all-users :unrestricted :query-builder #(check-orders false)))
       (testing "a user without data access does not see the table"
         (with-all-users :blocked :no #(check-orders false)))
       (testing "an admin does not see a hidden or an inactive table"
         (doseq [sql ["SELECT COUNT(*) FROM hidden_orders"
                      "SELECT COUNT(* FROM hidden_orders"
                      "SELECT COUNT(*) FROM inactive_orders"
                      "SELECT COUNT(* FROM inactive_orders"]
                 :let [query (lib/native-query mp sql)]]
           (testing sql
             (is (= [] (context-tables query)))
             (is (not (str/includes? (rendered-context query) "Tables used"))))))))))

(deftest lookup-skips-non-sql-drivers-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}]
   (fn [mp]
     (let [query (lib/native-query mp "mail from orders")]
       (mt/with-dynamic-fn-redefs [table-utils/used-tables throw-parse-error]
         (testing "the text gives the table for a SQL database"
           (is (= [["public" "orders"]] (query-tables query))))
         (testing "the same text gives no table for a database that is not SQL"
           (mt/with-dynamic-fn-redefs [driver.u/database->driver (constantly :mongo)]
             (is (= [] (query-tables query))))))))))

(deftest lookup-after-used-tables-throws-test
  (testing "an exception in `used-tables` does not stop the look-up"
    (do-with-tables!
     :postgres [{:schema "public" :name "orders"}]
     (fn [mp]
       (let [query (lib/native-query mp "SELECT COUNT(* FROM orders")]
         (mt/with-dynamic-fn-redefs [table-utils/used-tables (fn [_ _] (throw (ex-info "boom" {})))]
           (is (= [["public" "orders"]] (query-tables query)))))))))

(deftest lookup-error-gives-no-tables-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}]
   (fn [mp]
     (let [query (lib/native-query mp "SELECT COUNT(* FROM orders")]
       (testing "the look-up finds the table when nothing throws"
         (is (= [["public" "orders"]] (query-tables query))))
       (testing "an exception in the look-up gives no table"
         (mt/with-dynamic-fn-redefs [metabot.db/query-table-references (fn [& _] (throw (ex-info "boom" {})))]
           (is (= [] (query-tables query)))))))))

(deftest valid-sql-does-not-use-the-lookup-test
  (testing "valid SQL that reads only a CTE with the name of a real table does not give that table"
    (do-with-tables!
     :postgres [{:schema "public" :name "orders"}]
     (fn [mp]
       (doseq [sql ["WITH orders AS (SELECT 1 AS a) SELECT * FROM orders"
                    "WITH orders AS (SELECT * FROM raw.not_in_metabase) SELECT * FROM orders"]]
         (testing sql
           (is (= [] (sql-tables mp sql)))))))))

(deftest no-lookup-without-an-exception-is-a-known-gap-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}]
   (fn [mp]
     (testing "the parser does not read the query in an EXPLAIN, and does not throw"
       (is (= [] (sql-tables mp "EXPLAIN SELECT * FROM orders"))))
     (testing "the Macaw parser does not throw for broken SQL"
       (binding [sql-tools.settings/*parser-backend-override* :macaw]
         (is (= [] (sql-tables mp "SELECT COUNT(* FROM orders"))))))))

(deftest lookup-table-limit-test
  ;; The order in the SQL is not the order of the IDs, and not the order of the names.
  (let [id-order  ["f" "b" "k" "d" "a" "h" "c" "j" "e" "g" "i"]
        sql-order ["c" "k" "a" "i" "f" "e" "b" "j" "d" "h" "g"]]
    (do-with-tables!
     :postgres (for [table-name id-order] {:schema "s" :name table-name})
     (fn [mp]
       (doseq [[named expected] {9 9, 10 10, 11 10}]
         (testing (str named " tables in the SQL")
           (is (= (for [table-name (take expected sql-order)] ["s" table-name])
                  (sql-tables mp (str "SELECT COUNT(* FROM "
                                      (str/join " JOIN " (map #(str "s." %) (take named sql-order)))))))))))))

(deftest lookup-table-limit-ignores-tables-without-access-test
  (testing "tables that the user cannot see do not use up the limit of 10 tables"
    (let [hidden (map #(str "hidden_" %) (range 10))]
      (do-with-tables!
       :postgres (cons {:schema "s" :name "orders"}
                       (for [table-name hidden] {:schema "s" :name table-name :data_layer :hidden}))
       (fn [mp]
         (is (= [["s" "orders"]]
                (sql-tables mp (str "SELECT COUNT(* FROM "
                                    (str/join " JOIN " (map #(str "s." %) (concat hidden ["orders"]))))))))))))

(deftest lookup-one-name-in-several-schemas-test
  (testing "one name in several schemas gives each table, in ID order, before the next name of the SQL"
    (do-with-tables!
     :postgres [{:schema "a" :name "products"}
                {:schema "z" :name "orders"}
                {:schema "b" :name "orders"}]
     (fn [mp]
       (is (= [["z" "orders"] ["b" "orders"] ["a" "products"]]
              (sql-tables mp "SELECT COUNT(* FROM orders JOIN products")))))))

(deftest lookup-without-schema-test
  (testing "a database without schemas, such as MySQL"
    (do-with-tables!
     :mysql [{:schema nil :name "customers"}
             {:schema nil :name "orders"}]
     (fn [mp]
       (doseq [[sql expected] {"SELECT COUNT(*) FROM shop.orders"     [[nil "orders"]]
                               "SELECT COUNT(* FROM shop.orders"      [[nil "orders"]]
                               "SELECT COUNT(* FROM `shop`.`orders`"  [[nil "orders"]]
                               "SELECT COUNT(* FROM `shop.orders`"    [[nil "orders"]]
                               "SELECT COUNT(* FROM shop.orders o JOIN shop.customers c ON o.customer_id = c.id"
                               [[nil "orders"] [nil "customers"]]
                               "SELECT COUNT(* FROM shop.orders o, shop.customers c WHERE o.customer_id = c.id"
                               [[nil "orders"] [nil "customers"]]
                               "SELECT COUNT(* FROM shop.orders o GROUP BY o.id, o.customers"
                               [[nil "orders"]]
                               "SELECT shop.orders, COUNT(* FROM shop.other" []
                               "SELECT COUNT(* FROM shop.ordres"             []}]
         (testing sql
           (is (= expected (sql-tables mp sql))))))))
  (testing "a schema with its catalog, as in Databricks with multi-level schemas"
    (do-with-tables!
     :postgres [{:schema "cat.sales" :name "orders"}]
     (fn [mp]
       (doseq [sql ["SELECT COUNT(* FROM sales.orders"
                    "SELECT COUNT(* FROM cat.sales.orders"
                    "SELECT COUNT(* FROM `cat`.`sales`.`orders`"]]
         (testing sql
           (is (= [["cat.sales" "orders"]] (sql-tables mp sql))))))))
  (testing "SQL Server names in brackets"
    (do-with-tables!
     :postgres [{:schema "dbo" :name "Order Details"}]
     (fn [mp]
       (doseq [sql ["SELECT COUNT(* FROM [shop].[order details]"
                    "SELECT COUNT(* FROM shop.[order details]"]]
         (testing sql
           (is (= [["dbo" "Order Details"]]
                  (text-tables-for-driver! :sqlserver (tagged-query-with-text mp sql))))))))))

(deftest lookup-with-schema-match-ignores-other-schemas-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}
              {:schema "archive" :name "orders"}
              {:schema "secret" :name "orders" :data_layer :hidden}]
   (fn [mp]
     (testing "a table that matches with its schema is the only one"
       (is (= [["archive" "orders"]] (sql-tables mp "SELECT COUNT(* FROM archive.orders"))))
     (testing "a table that the user cannot see does not give the table of another schema"
       (is (= [] (sql-tables mp "SELECT COUNT(* FROM secret.orders")))))))

(deftest lookup-table-limit-gives-each-name-a-place-test
  (let [tables  (fn [table-name schemas] (for [schema schemas] {:schema schema :name table-name}))
        tenants (map #(str "tenant_" %) (range 12))
        orders  (fn [n] (for [schema (take n tenants)] [schema "orders"]))]
    (do-with-tables!
     :postgres (concat [{:schema "hidden" :name "orders" :data_layer :hidden}
                        {:schema "hidden" :name "products" :data_layer :hidden}]
                       (tables "orders" tenants)
                       (tables "products" ["shop"])
                       (tables "items" ["x" "y" "z"]))
     (fn [mp]
       (testing "a name in more schemas than the limit leaves a place for the next name"
         (is (= (concat (orders 9) [["shop" "products"]])
                (sql-tables mp "SELECT COUNT(* FROM orders JOIN products"))))
       (testing "the names share the limit, and the tables stay in the order of the SQL"
         (is (= (concat (orders 6) [["shop" "products"] ["x" "items"] ["y" "items"] ["z" "items"]])
                (sql-tables mp "SELECT COUNT(* FROM orders JOIN products JOIN items"))))
       (testing "a name that the SQL gives with many schemas also leaves a place"
         (is (= (concat (orders 9) [["shop" "products"]])
                (sql-tables mp (str "SELECT COUNT(* FROM "
                                    (str/join " JOIN " (map #(str % ".orders") tenants))
                                    " JOIN shop.products")))))
       (testing "the look-up without schemas also leaves a place for each name"
         (is (= (concat (orders 9) [["shop" "products"]])
                (sql-tables mp "SELECT COUNT(* FROM other.orders JOIN other.products"))))
       (testing "one name alone fills the limit"
         (is (= (orders 10)
                (sql-tables mp "SELECT COUNT(* FROM orders"))))))))

(deftest lookup-candidate-limit-test
  (do-with-tables!
   :postgres [{:schema "public" :name "orders"}
              {:schema "public" :name "refunds"}]
   (fn [mp]
     (testing "names with a schema use up the limit of the look-up with schemas only"
       ;; `refunds` always matches with its schema, so the look-up without schemas does not run.
       (doseq [[position expected] {499 [["public" "refunds"] ["public" "orders"]]
                                    500 [["public" "refunds"] ["public" "orders"]]
                                    501 [["public" "refunds"]]}]
         (testing (str "the table is candidate " position)
           (is (= expected
                  (sql-tables mp (str "SELECT COUNT(*, public.refunds, "
                                      (str/join ", " (map #(str "t.c" %) (range (- position 2))))
                                      " FROM orders")))))))
     (testing "the look-up without schemas has its own limit, for names after FROM and JOIN"
       (is (= [["public" "orders"]]
              (sql-tables mp (str "SELECT COUNT(*, "
                                  (str/join ", " (map #(str "t.c" %) (range 500)))
                                  " FROM orders"))))
       (doseq [[position expected] {500 [["public" "orders"]]
                                    501 []}]
         (testing (str "the table is candidate " position)
           (is (= expected
                  (sql-tables mp (str "SELECT COUNT(* FROM "
                                      (str/join " JOIN " (map #(str "shop.t" %) (range (dec position))))
                                      " JOIN shop.orders"))))))))))
