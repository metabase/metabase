(ns metabase.metabot.tools.save-entity-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [malli.json-schema :as mjs]
   [metabase.api-scope.core :as api-scope]
   [metabase.app-db.core :as mdb]
   [metabase.documents.core :as documents]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.agent.core :as agent.core]
   [metabase.metabot.schema :as metabot.schema]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools :as metabot.tools]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.metabot.tools.recoverable.common :as recoverable.common]
   [metabase.metabot.tools.save-entity :as save-entity]
   [metabase.metabot.tools.shared :as shared]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.queries.models.card :as queries.card]
   [metabase.test :as mt]
   [metabase.users.models.user :as user]
   [metabase.util.json :as json]
   [metabase.util.malli.fn :as mu.fn]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- venues-query []
  (lib/query (mt/metadata-provider)
             (lib.metadata/table (mt/metadata-provider) (mt/id :venues))))

(defn- chart-memory
  "A memory atom holding one generated chart `c-1` over `query`, by default a real query of the venues table."
  ([]
   (chart-memory (venues-query)))
  ([query]
   (atom {:state   {:queries {"q-1" query}
                    :charts  {"c-1" {:chart_id "c-1"
                                     :query_id "q-1"
                                     :queries  [query]
                                     :visualization_settings {:chart_type :bar}}}}
          :context {}})))

(defn- persisted
  "`memory` with its state as a later turn of the conversation reads it back: JSON-encoded without
  [[lib/prepare-for-serialization]], as [[metabase.metabot.models.metabot-message]] stores it, then decoded and
  normalized."
  [memory]
  (doto memory
    (swap! update :state #(-> % json/encode json/decode+kw metabot.schema/normalize-state))))

(defn- seeded-chart-memory
  "A memory atom holding the chart `c-1` that [[agent.core/seed-charts]] seeds from a viewing context item whose
  query and chart config hold `query`."
  [query]
  (let [item {:id            "c-1"
              :type          "adhoc"
              :query         query
              :chart_configs [{:query query, :display_type "bar"}]}]
    (atom {:state   (agent.core/seed-charts {} {:user_is_viewing [item]})
           :context {}})))

(defn- rehydrated-chart-memory
  "A chart memory whose query has crossed the JSON persistence boundary between turns."
  []
  (let [query (-> (venues-query)
                  (dissoc :lib/metadata)
                  json/encode
                  json/decode+kw)]
    (atom {:state   {:queries {"q-1" query}
                     :charts  {"c-1" {:chart_id "c-1"
                                      :query_id "q-1"
                                      :queries  [query]
                                      :visualization_settings {:chart_type "bar"}}}}
           :context {}})))

(def ^:private chart-args
  {:chart_id    "c-1"
   :name        "Venues by price"
   :description "Count of venues grouped by price."})

(def ^:private tool-names
  "List the tools needed to show every recovery step in these tests."
  #{"search" "read_resource" "construct_notebook_query" "create_chart"})

(defn- call-save-entity [args]
  (test-util/call-tool save-entity/save-entity-tool args))

(defn- save! [destination]
  (binding [shared/*memory-atom* (chart-memory)]
    (call-save-entity (assoc chart-args :destination destination))))

(defn- failure
  "Return the error class and code, plus any recoverable error text shown to the model."
  ([destination]
   (failure (chart-memory) (assoc chart-args :destination destination)))
  ([memory args]
   (binding [shared/*memory-atom* memory]
     (test-util/tool-failure save-entity/save-entity-tool args tool-names))))

(deftest save-to-collection-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Collection coll {:name "Sales analytics"}]
        (let [result (save! {:target_type "collection" :collection_id (:id coll)})
              part   (first (:data-parts result))
              card   (t2/select-one :model/Card :id (get-in result [:structured-output :card-id]))]
          (testing "creates a saved question in the target collection"
            (is (some? card))
            (is (= "Venues by price" (:name card)))
            (is (= :bar (:display card)))
            (is (= (:id coll) (:collection_id card))))
          (testing "emits an entity_saved data part pointing at the chart and destination"
            (is (= "entity_saved" (:data-type part)))
            (is (= "c-1" (get-in part [:data :chart_id])))
            (is (= (:id card) (get-in part [:data :card_id])))
            (is (= {:type "collection" :id (:id coll)}
                   (get-in part [:data :destination]))))
          (testing "carries a markdown entity link the chain of thought shows as the Saved label"
            (is (= (str "[Venues by price](metabase://question/" (:id card) ")")
                   (get-in part [:data :title])))))))))

(deftest save-rehydrated-chart-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Collection coll {:name "Persisted charts"}]
        (let [result (binding [shared/*memory-atom* (rehydrated-chart-memory)]
                       (call-save-entity
                        {:chart_id    "c-1"
                         :name        "Venues by price"
                         :description "Count of venues grouped by price."
                         :destination {:target_type "collection" :collection_id (:id coll)}}))]
          (testing "saves a generated query after its enum values were stringified between turns"
            (is (integer? (get-in result [:structured-output :card-id])))))))))

(def ^:private venue-count-sql "SELECT COUNT(*) FROM VENUES")

(deftest save-native-chart-test
  (let [query  (lib/native-query (mt/metadata-provider) venue-count-sql)
        legacy {:database (mt/id), :type :native, :native {:query venue-count-sql}}]
    (testing "a later turn reads a query back with string enum values and no metadata provider"
      (is (=? {:lib/type "mbql/query", :lib/metadata nil, :stages [{:lib/type "mbql.stage/native"}]}
              (get-in @(persisted (chart-memory query)) [:state :charts "c-1" :queries 0])))
      (is (= {:database (mt/id), :type "native", :native {:query venue-count-sql}}
             (get-in @(persisted (chart-memory legacy)) [:state :charts "c-1" :queries 0]))))
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Collection {coll-id :id} {:name "SQL charts"}]
          ;; A conversation stored before Metabot kept its queries in MBQL 5 holds a SQL chart's query as legacy MBQL.
          (doseq [[description memory] [["an MBQL 5 query, as `create_sql_query` builds it" (chart-memory query)]
                                        ["that query as a later turn reads it back" (persisted (chart-memory query))]
                                        ["a legacy query" (chart-memory legacy)]
                                        ["a legacy query as a later turn reads it back"
                                         (persisted (chart-memory legacy))]]]
            (testing description
              (binding [shared/*memory-atom* memory]
                (testing "is checked and saved as MBQL 5"
                  (is (=? {:lib/type :mbql/query
                           :database (mt/id)
                           :stages   [{:lib/type :mbql.stage/native, :native venue-count-sql}]}
                          (:dataset_query (save-entity/savable-chart "c-1")))))
                (let [result  (call-save-entity (assoc chart-args :destination {:target_type   "collection"
                                                                                :collection_id coll-id}))
                      card-id (get-in result [:structured-output :card-id])
                      saved   (t2/select-one-fn :dataset_query :model/Card :id card-id)]
                  (testing "becomes a question that runs the same SQL"
                    (is (lib/native-only-query? saved))
                    (is (= venue-count-sql (lib/raw-native-query saved)))))))))))))

(deftest unsavable-query-test
  (let [native (lib/native-query (mt/metadata-provider) "SELECT 1")]
    (mt/with-no-data-perms-for-all-users!
      (mt/with-model-cleanup [:model/Card]
        (mt/with-current-user (mt/user->id :rasta)
          (let [personal-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :rasta))
                before      (t2/count :model/Card :collection_id personal-id)]
            ;; Rasta can't run any query, so these refusals also show that the query is judged before its
            ;; permissions. Schemas are not enforced in production, so each refusal must hold without them.
            ;; The viewing context sends an empty query, or a draft with no `:database` before the user picks one.
            (doseq [[description memory] [["an empty query" (seeded-chart-memory {})]
                                          ["a draft with no `:database`"
                                           (seeded-chart-memory (dissoc native :database :lib/metadata))]
                                          ["a query with `:stages` but no `:lib/type`"
                                           (chart-memory (dissoc native :lib/type :lib/metadata))]]
                    enforce?               [true false]]
              (testing (str description (when-not enforce? ", with schemas not enforced"))
                (binding [mu.fn/*enforce* enforce?]
                  (is (=? {:class :recoverable
                           :code  ::save-entity/invalid-query
                           :text  #(str/starts-with? % (str "This chart's query is empty or malformed,"
                                                            " so it can't be saved."))}
                          (failure memory (assoc chart-args :destination {:target_type "collection"})))))))
            (testing "no question is saved"
              (is (= before (t2/count :model/Card :collection_id personal-id))))))))))

(deftest save-native-chart-permissions-test
  ;; SQL whose variable has no value cannot be preprocessed, so the permissions of its tables cannot be worked out.
  (let [sql   "SELECT * FROM VENUES WHERE NAME = {{name}}"
        query (lib/native-query (mt/metadata-provider) sql)
        args  (assoc chart-args :destination {:target_type "collection"})]
    (mt/with-no-data-perms-for-all-users!
      (mt/with-model-cleanup [:model/Card]
        (mt/with-current-user (mt/user->id :rasta)
          (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (doseq [enforce? [true false]]
            (binding [mu.fn/*enforce* enforce?]
              (testing (str "a user who can't write SQL can't save a SQL chart"
                            (when-not enforce? ", with schemas not enforced"))
                (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder)
                (doseq [memory [(chart-memory query) (persisted (chart-memory query))]]
                  (is (=? {:class :unrecoverable, :code ::save-entity/no-query-permission}
                          (failure memory args)))))
              (testing "a user who can write SQL can"
                (perms/set-database-permission! (perms-group/all-users) (mt/id)
                                                :perms/create-queries :query-builder-and-native)
                (binding [shared/*memory-atom* (chart-memory query)]
                  (let [card-id (get-in (call-save-entity args) [:structured-output :card-id])]
                    (is (= sql (lib/raw-native-query (t2/select-one-fn :dataset_query :model/Card :id card-id))))))))))))))

(deftest save-stamps-card-origin-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Collection coll {}
                     :model/MetabotConversation {convo-id :id} {:user_id (mt/user->id :crowberto)}]
        (let [memory (doto (chart-memory) (swap! assoc :conversation-id convo-id))
              result (binding [shared/*memory-atom* memory]
                       (call-save-entity
                        {:chart_id    "c-1"
                         :name        "Venues by price"
                         :description "Count of venues grouped by price."
                         :destination {:target_type "collection" :collection_id (:id coll)}}))
              card-id (get-in result [:structured-output :card-id])]
          (testing "the card records which conversation + chart it was saved from"
            (is (= {:metabot_conversation_id convo-id
                    :metabot_chart_id        "c-1"}
                   (t2/select-one [:model/Card :metabot_conversation_id :metabot_chart_id]
                                  :id card-id)))))))))

(deftest save-without-conversation-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (testing "saving outside a conversation-backed run leaves the origin columns nil"
        (let [result  (save! {:target_type "collection" :collection_id nil})
              card-id (get-in result [:structured-output :card-id])]
          (is (= {:metabot_conversation_id nil :metabot_chart_id nil}
                 (t2/select-one [:model/Card :metabot_conversation_id :metabot_chart_id]
                                :id card-id))))))))

(deftest save-to-root-collection-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (let [result (save! {:target_type "collection" :collection_id nil})
            card   (t2/select-one :model/Card :id (get-in result [:structured-output :card-id]))]
        (testing "an explicit null collection_id saves to the root collection"
          (is (nil? (:collection_id card)))
          (is (nil? (get-in result [:data-parts 0 :data :destination :id]))))))))

(deftest save-to-personal-collection-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (let [result (save! {:target_type "collection"})
            card   (t2/select-one :model/Card :id (get-in result [:structured-output :card-id]))]
        (testing "omitting collection_id defaults to the user's personal collection"
          (is (= (t2/select-one-fn :id :model/Collection :personal_owner_id (mt/user->id :crowberto))
                 (:collection_id card))))))))

(deftest save-to-dashboard-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Collection coll {}
                     :model/Dashboard  dash {:name "Ops" :collection_id (:id coll)}]
        (let [result (save! {:target_type "dashboard" :dashboard_id (:id dash)})
              card   (t2/select-one :model/Card :id (get-in result [:structured-output :card-id]))]
          (testing "creates a dashboard question and places it on the dashboard"
            (is (= (:id dash) (:dashboard_id card)))
            (is (t2/exists? :model/DashboardCard :dashboard_id (:id dash) :card_id (:id card))))
          (testing "the destination points at the dashboard"
            (is (= {:type "dashboard" :id (:id dash)}
                   (get-in result [:data-parts 0 :data :destination])))))))))

(deftest save-seeded-chart-display-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (testing "charts seeded from the viewing context carry no :visualization_settings, so the display falls back to :chart_config :display_type"
        (let [query  (venues-query)
              memory (atom {:state   {:queries {}
                                      :charts  {"c-2" {:chart_id "c-2"
                                                       :queries  [query]
                                                       :visualization_settings nil
                                                       :chart_config {:display_type "line"}}}}
                            :context {}})
              result (binding [shared/*memory-atom* memory]
                       (call-save-entity
                        {:chart_id    "c-2"
                         :name        "Seeded chart"
                         :description "Seeded from the viewing context."
                         :destination {:target_type "collection" :collection_id nil}}))
              card   (t2/select-one :model/Card :id (get-in result [:structured-output :card-id]))]
          (is (= :line (:display card))))))))

(deftest curated-only-chart-test
  (mt/with-additional-premium-features #{:content-verification :official-collections :library}
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Collection {official :id}   {:name "Official", :authority_level "official"}
                     :model/Collection {coll :id}       {:name "Saved charts"}
                     :model/Card       {curated-id :id} {:name          "Curated venues"
                                                         :collection_id official
                                                         :dataset_query (venues-query)}
                     :model/Metabot    curated-metabot  {:name "curated", :use_verified_content true}
                     :model/Metabot    open-metabot     {:name "open", :use_verified_content false}]
        (mt/with-current-user (mt/user->id :crowberto)
          (let [destination {:target_type "collection" :collection_id coll}
                ;; The viewing context decodes the user's query to MBQL 5, but a chart seeded in a conversation stored
                ;; before Metabot kept its queries in MBQL 5 holds legacy MBQL.
                legacy      {:database (mt/id), :type :query, :query {:source-table (mt/id :venues)}}
                seeded      (atom {:state   {:queries {}
                                             :charts  {"c-1" {:chart_id     "c-1"
                                                              :queries      [legacy]
                                                              :chart_config {:display_type "bar"}}}}
                                   :context {}})
                as-metabot  (fn [metabot thunk]
                              (binding [shared/*metabot*    metabot
                                        shared/*profile-id* :internal]
                                (thunk)))]
            (testing "under curated-only, a chart that reads an uncurated table is refused, and nothing is saved"
              (is (=? {:class :recoverable
                       :code  ::recoverable.common/not-curated
                       :text  #"(?s)`chart c-1` is not available: this Metabot only uses curated content.*"}
                      (as-metabot curated-metabot
                                  #(failure seeded (assoc chart-args :destination destination)))))
              (is (not (t2/exists? :model/Card :collection_id coll))))
            (testing "under curated-only, a chart that reads a curated question is saved"
              (let [mp    (mt/metadata-provider)
                    query (lib/query mp (lib.metadata/card mp curated-id))]
                (as-metabot curated-metabot
                            #(binding [shared/*memory-atom* (atom {:state   {:queries {"q-1" query}
                                                                             :charts  {"c-1" {:chart_id "c-1"
                                                                                              :query_id "q-1"
                                                                                              :queries  [query]}}}
                                                                   :context {}})]
                               (call-save-entity (assoc chart-args :destination destination))))
                (is (= 1 (t2/count :model/Card :collection_id coll)))))
            (testing "with curation off, a chart that reads an uncurated table is saved"
              (let [result (as-metabot open-metabot
                                       #(binding [shared/*memory-atom* seeded]
                                          (call-save-entity (assoc chart-args :destination destination))))]
                (is (= 2 (t2/count :model/Card :collection_id coll)))
                (testing "with its legacy query in MBQL 5"
                  (is (=? {:lib/type :mbql/query
                           :database (mt/id)
                           :stages   [{:lib/type :mbql.stage/mbql, :source-table (mt/id :venues)}]}
                          (t2/select-one-fn :dataset_query :model/Card
                                            :id (get-in result [:structured-output :card-id])))))))))))))

(def ^:private document-ast
  {:type "doc"
   :content [{:type "paragraph" :content [{:type "text" :text "Intro"}]}
             {:type "paragraph" :content [{:type "text" :text "Outro"}]}]})

(defn- card-embed [card-id]
  {:type "resizeNode"
   :content [{:type "cardEmbed" :attrs {:id card-id :_id string?}}]})

(deftest save-to-document-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Collection coll {}
                     :model/Document  doc  {:name          "Q3 report"
                                            :collection_id (:id coll)
                                            :document      document-ast}]
        (let [result (save! {:target_type "document" :document_id (:id doc)})
              card   (t2/select-one :model/Card :id (get-in result [:structured-output :card-id]))]
          (testing "creates a document question inheriting the document's collection"
            (is (= (:id doc) (:document_id card)))
            (is (= (:id coll) (:collection_id card)))
            (is (= "Venues by price" (:name card))))
          (testing "omitting position appends a card embed at the end of the document"
            (is (=? (conj (:content document-ast) (card-embed (:id card)))
                    (get-in (t2/select-one :model/Document :id (:id doc)) [:document :content]))))
          (testing "the destination points at the document"
            (is (= {:type "document" :id (:id doc)}
                   (get-in result [:data-parts 0 :data :destination])))))))))

(deftest save-to-document-position-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Document doc {:name "Q3 report" :document document-ast}]
        (let [result (save! {:target_type "document" :document_id (:id doc) :position 1})
              card-id (get-in result [:structured-output :card-id])]
          (testing "an explicit position inserts before the block at that index"
            (is (=? [(first (:content document-ast))
                     (card-embed card-id)
                     (second (:content document-ast))]
                    (get-in (t2/select-one :model/Document :id (:id doc)) [:document :content])))))))))

(deftest ^:parallel arguments-the-schema-refuses-test
  (testing "a document destination needs a document_id"
    (is (= "Invalid tool arguments: `destination.document_id` is required."
           (test-util/tool-boundary-error "save_entity" #'save-entity/save-entity-tool
                                          (assoc chart-args :destination {:target_type "document"})))))
  (testing "a name must fit the application database column"
    (is (=? #"Invalid tool arguments: `name` must contain 1 to 254 .*"
            (test-util/tool-boundary-error "save_entity" #'save-entity/save-entity-tool
                                           (assoc chart-args
                                                  :name        (apply str (repeat 255 "x"))
                                                  :destination {:target_type "collection"}))))))

(deftest ^:parallel name-length-matches-app-db-test
  (let [args-schema (:args (tools.core/declaration save-entity/save-entity-tool))
        ^String ducks (apply str (repeat 128 "\uD83E\uDD86"))]
    (is (= [256 128] [(.length ducks) (.codePointCount ducks 0 (.length ducks))]))
    (doseq [db-type [:h2 :postgres :mysql]]
      (testing (str "the name limit matches " db-type)
        (mt/with-dynamic-fn-redefs [mdb/db-type (constantly db-type)]
          (is (= (not= :h2 db-type)
                 (mr/validate args-schema (assoc chart-args :name ducks :destination {:target_type "collection"})))))))
    (testing "the tool schema gives the LLM the same name length limit"
      (is (= {:type "string" :minLength 1 :maxLength 254}
             (get-in (mjs/transform args-schema) [:properties :name]))))))

(deftest ^:parallel unknown-chart-test
  (let [args (assoc chart-args :chart_id "c-9" :destination {:target_type "collection" :collection_id nil})]
    (testing "an unknown chart ID produces a recoverable error that lists the available IDs"
      (is (=? {:class :recoverable
               :code  ::recoverable.common/unknown-chart-id
               :text  (str "No chart with ID \"c-9\" exists in this conversation. The available chart IDs are c-1.\n"
                           "To make a new chart, call `construct_notebook_query` and use the chart ID that it returns.\n"
                           "To chart a query from this conversation, call `create_chart` with its"
                           " query ID.")}
              (failure (chart-memory) args))))
    (testing "charts without a query or with an ID longer than 36 characters are not offered"
      (let [long-id (apply str (repeat 37 "a"))
            memory  (doto (chart-memory)
                      (swap! update-in [:state :charts] assoc
                             "c-2"   {:chart_id "c-2" :queries [nil]}
                             long-id {:chart_id long-id :queries [(venues-query)]}))]
        (is (str/includes? (:text (failure memory args)) "The available chart IDs are c-1.\n"))))
    (testing "the error says when the conversation has no charts"
      (is (str/includes? (:text (failure (atom {}) args)) "No charts have been created in this conversation yet.")))))

(deftest no-personal-collection-test
  (mt/with-model-cleanup [:model/User]
    (let [[{user-id :id}] (user/create-users! [{:email (mt/random-email) :type :api-key}])]
      (mt/with-current-user user-id
        (testing "a user without a personal collection gets instructions for choosing a collection"
          (is (= {:class :recoverable
                  :code  ::save-entity/no-personal-collection
                  :text  (str "The user has no personal collection, so `collection_id` can't be omitted.\n"
                              "Read `metabase://collections?tree=true` with `read_resource` and pass the ID of a"
                              " collection with `can_write=true`.\n"
                              "Or ask the user which collection to save it to.")}
                 (failure {:target_type "collection"}))))))))

(deftest unreadable-destination-test
  (testing "a destination that is hidden from the user or does not exist is reported as not found"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Collection hidden {}
                       :model/Dashboard trashed-dash {:collection_id (:id hidden) :archived true}
                       :model/Document trashed-doc {:collection_id (:id hidden)
                                                    :archived true :document document-ast}]
          (doseq [[user target-type id] [[:rasta     "collection" (:id hidden)]
                                         [:rasta     "dashboard"  (:id trashed-dash)]
                                         [:rasta     "document"   (:id trashed-doc)]
                                         [:crowberto "dashboard"  Integer/MAX_VALUE]
                                         [:crowberto "document"   Integer/MAX_VALUE]]
                  :let [entity (str (str/capitalize target-type) " " id)]]
            (testing (str (name user) " saving to " entity)
              (mt/with-current-user (mt/user->id user)
                (is (=? {:class :recoverable
                         :code  ::recoverable.common/not-found
                         :text  #(str/starts-with? % (str entity " was not found."))}
                        (failure {:target_type target-type, (keyword (str target-type "_id")) id})))))))))))

(deftest read-only-destination-test
  (testing "a read-only destination produces a recoverable error that offers another collection"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Collection coll {}
                       :model/Dashboard  dash {:collection_id (:id coll)}
                       :model/Document   doc  {:collection_id (:id coll) :document document-ast}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) coll)
          (mt/with-current-user (mt/user->id :rasta)
            (doseq [[destination noun] [[{:target_type "collection" :collection_id (:id coll)}
                                         (str "collection " (:id coll))]
                                        [{:target_type "collection" :collection_id nil} "the root collection"]
                                        [{:target_type "dashboard" :dashboard_id (:id dash)}
                                         (str "dashboard " (:id dash))]
                                        [{:target_type "document" :document_id (:id doc)}
                                         (str "document " (:id doc))]]]
              (testing noun
                (is (= {:class :recoverable
                        :code  ::save-entity/destination-not-writable
                        :text  (str "The user doesn't have permission to save to " noun ".\n"
                                    "Tell the user and offer to save the chart to their personal collection."
                                    " Omit `collection_id` from a collection destination to use it.\n"
                                    "To offer another collection, read `metabase://collections?tree=true` with"
                                    " `read_resource` and pick one with `can_write=true`.")}
                       (failure destination)))))
            (testing "no card is saved in the read-only collection"
              (is (not (t2/exists? :model/Card :collection_id (:id coll)))))))))))

(deftest unrunnable-query-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-current-user (mt/user->id :rasta)
      (testing "a chart cannot be saved when the user lacks permission to run its query"
        (is (= {:class        :unrecoverable
                :code         ::save-entity/no-query-permission
                :user-message "You can't save this chart because you don't have permission to run its query."}
               (tools.error/classify
                (is (thrown? clojure.lang.ExceptionInfo (save! {:target_type "collection"}))))))))))

(defn- invoke-save-entity
  "Call `save_entity` with `args` through the tool runtime, in a conversation whose memory is `memory`, and return the
  outcome. The profile also offers the tools that the recovery steps name."
  ([args]
   (invoke-save-entity (chart-memory) args))
  ([memory args]
   (let [entries (binding [scope/*current-user-scope* api-scope/unrestricted]
                   (metabot.tools/->entries [#'save-entity/save-entity-tool
                                             #'metabot.tools/construct-notebook-query-tool
                                             #'metabot.tools/create-chart-tool]
                                            memory nil :internal))]
     ((:fn (get entries "save_entity")) args))))

(deftest unknown-chart-among-many-test
  (testing "with more than 30 charts, the error lists the first 30 and counts the rest, so the recovery steps fit"
    (let [query  (venues-query)
          ids    (map #(format "%08d-0000-4000-8000-000000000000" %) (range 120))
          memory (atom {:state {:charts (into {} (map (fn [id] [id {:chart_id id :queries [query]}])) ids)}})]
      (is (= {:output (str "No chart with ID \"c-9\" exists in this conversation. The available chart IDs are "
                           (str/join ", " (take 30 ids)) " and 90 more.\n"
                           "To make a new chart, call `construct_notebook_query` and use the chart ID that it returns.\n"
                           "To chart a query from this conversation, call `create_chart` with its query ID.")
              :error  {:class :recoverable :code ::recoverable.common/unknown-chart-id}}
             (invoke-save-entity memory (assoc chart-args
                                               :chart_id    "c-9"
                                               :destination {:target_type "collection" :collection_id nil})))))))

(deftest card-create-event-failure-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Collection coll {}]
        (with-redefs [events/publish-event! (fn [topic _event]
                                              (when (= :event/card-create topic)
                                                (throw (ex-info "A subscriber failed." {}))))]
          (testing "a failing card-create subscriber fails the save in its transaction, which leaves no card behind"
            (let [outcome (invoke-save-entity
                           (assoc chart-args :destination {:target_type "collection" :collection_id (:id coll)}))]
              (is (=? {:class :unrecoverable} (:error outcome)))
              (is (empty? (t2/select-pks-vec :model/Card :collection_id (:id coll)))))))))))

(deftest undeclared-failure-test
  (testing "an unexpected failure ends the turn without reaching the model"
    (mt/with-dynamic-fn-redefs [queries.card/create-cards! (fn [& _] (throw (ex-info "boom" {})))]
      (mt/with-current-user (mt/user->id :crowberto)
        (is (= {:class :unrecoverable :code :internal}
               (failure {:target_type "collection" :collection_id nil})))))))

(deftest transaction-api-error-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Collection coll {}
                     :model/Document doc {:document document-ast}]
        (testing "4xx failures during card creation reach the agent with their message"
          (doseq [status [400 403 404 409 422 499]]
            (mt/with-dynamic-fn-redefs [queries.card/create-cards!
                                        (fn [& _]
                                          (throw (ex-info "Uses content that is not remote synced."
                                                          {:status-code status})))]
              (is (=? {:error  {:class :recoverable :code ::save-entity/save-rejected}
                       :output #"Uses content that is not remote synced\."}
                      (invoke-save-entity
                       (assoc chart-args :destination {:target_type "collection" :collection_id (:id coll)})))))))
        (testing "a failed document insertion rolls back the card and returns its reason"
          (mt/with-dynamic-fn-redefs [documents/add-card-to-document!
                                      (fn [& _]
                                        (throw (ex-info "Uses content that is not remote synced."
                                                        {:status-code 400})))]
            (is (=? {:error  {:class :recoverable :code ::save-entity/save-rejected}
                     :output #"Uses content that is not remote synced\."}
                    (invoke-save-entity
                     (assoc chart-args :destination {:target_type "document" :document_id (:id doc)}))))
            (is (not (t2/exists? :model/Card :document_id (:id doc))))))))))

(deftest transaction-server-error-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-dynamic-fn-redefs [queries.card/create-cards!
                                (fn [& _] (throw (ex-info "Private save failure." {:status-code 500})))]
      (testing "the card may have been saved before the failure, so the turn ends and the user is told to check"
        (is (= {:output "This call failed and the user was shown the error (:unconfirmed-write). Don't retry it."
                :error  {:class        :unrecoverable
                         :code         :unconfirmed-write
                         :user-message (str "Something went wrong. The change may have been saved, "
                                            "so check before you try again.")}}
               (invoke-save-entity (assoc chart-args :destination {:target_type "collection"}))))))))

(deftest sensitive-query-test
  (let [provider (mt/metadata-provider)
        query    (-> (lib/query provider (lib.metadata/table provider (mt/id :users)))
                     (lib/filter (lib/= (lib.metadata/field provider (mt/id :users :password)) "secret")))
        memory   (chart-memory)]
    (swap! memory assoc-in [:state :charts "c-1" :queries] [query])
    (mt/with-current-user (mt/user->id :rasta)
      (testing "a sensitive-field refusal reaches the agent as a query error it can fix"
        (is (=? {:error  {:class :recoverable :code ::save-entity/invalid-query}
                 :output #(str/starts-with? % "This query refers to a field that is not available for querying.")}
                (invoke-save-entity memory (assoc chart-args :destination {:target_type "collection"}))))))))

(deftest read-only-destination-without-personal-collection-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-model-cleanup [:model/User]
      (let [[{user-id :id}] (user/create-users! [{:email (mt/random-email) :type :api-key}])]
        (mt/with-temp [:model/Collection coll {}
                       :model/Dashboard dash {:collection_id (:id coll)}
                       :model/Document doc {:collection_id (:id coll) :document document-ast}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) coll)
          (mt/with-current-user user-id
            (doseq [destination [{:target_type "collection" :collection_id (:id coll)}
                                 {:target_type "collection" :collection_id nil}
                                 {:target_type "dashboard" :dashboard_id (:id dash)}
                                 {:target_type "document" :document_id (:id doc)}]]
              (let [{:keys [class code text]} (failure destination)]
                (is (= [:recoverable ::save-entity/destination-not-writable] [class code]))
                (is (str/includes? text "`can_write=true`"))
                (is (str/includes? text "ask the user"))
                (is (not (str/includes? text "personal collection")))))))))))

(deftest h2-emoji-name-test
  (when (= :h2 (mdb/db-type))
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Collection coll {}]
          (doseq [[question-name expected-class] [[(apply str (repeat 140 "\uD83E\uDD86")) :validation]
                                                  [(apply str (repeat 128 "\uD83E\uDD86")) :validation]
                                                  [(apply str (repeat 127 "\uD83E\uDD86")) nil]
                                                  [(apply str (repeat 254 "x")) nil]]]
            (let [outcome (invoke-save-entity
                           (assoc chart-args
                                  :name question-name
                                  :destination {:target_type "collection" :collection_id (:id coll)}))]
              (is (= expected-class (get-in outcome [:error :class])))
              (when-not expected-class
                (is (= question-name
                       (t2/select-one-fn :name :model/Card :id (get-in outcome [:structured-output :card-id])))))))
          (is (= 2 (t2/count :model/Card :collection_id (:id coll)))))))))

(deftest trashed-destination-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Dashboard dash {:archived true}
                     :model/Document doc {:archived true :document document-ast}]
        (doseq [[kind id] [["dashboard" (:id dash)] ["document" (:id doc)]]]
          (is (= {:class :recoverable
                  :code ::save-entity/destination-archived
                  :text (str (str/capitalize kind) " " id " is in the trash.\n"
                             "Ask the user to restore it or choose another destination.")}
                 (failure {:target_type kind (keyword (str kind "_id")) id}))))
        (is (not (t2/exists? :model/Card :dashboard_id (:id dash))))
        (is (not (t2/exists? :model/Card :document_id (:id doc))))))))

(deftest blank-name-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Collection coll {}]
        (doseq [question-name ["" "   " "\t\r\n"]]
          (let [outcome (invoke-save-entity
                         (assoc chart-args
                                :name question-name
                                :destination {:target_type "collection" :collection_id (:id coll)}))]
            (is (= {:class :validation :code :invalid-arguments} (:error outcome)))
            (is (= "Invalid tool arguments: `name` must be a non-blank string; received a string."
                   (:output outcome)))))
        (is (not (t2/exists? :model/Card :collection_id (:id coll))))))))

(deftest save-chart-column-settings-test
  (testing "the saved question keeps the chart's column settings, after the chart's state went through JSON"
    (let [settings {"[\"name\",\"count\"]" {:number_style "percent" :decimals 1}}
          memory   (fn []
                     (doto (chart-memory)
                       (swap! assoc-in [:state :charts "c-1" :visualization_settings :column_settings] settings)))]
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-model-cleanup [:model/Card]
          (mt/with-temp [:model/Collection coll {}
                         :model/Dashboard  dash {:collection_id (:id coll)}
                         :model/Document   doc  {:name          "Q3 report"
                                                 :collection_id (:id coll)
                                                 :document      document-ast}]
            (doseq [[destination-name destination] {"a collection" {:target_type "collection" :collection_id (:id coll)}
                                                    "a dashboard"  {:target_type "dashboard" :dashboard_id (:id dash)}
                                                    "a document"   {:target_type "document" :document_id (:id doc)}}
                    [memory-name memory]           {"in this turn" (memory)
                                                    "read back"    (persisted (memory))}]
              (testing (str destination-name ", " memory-name)
                (let [result  (binding [shared/*memory-atom* memory]
                                (call-save-entity (assoc chart-args :destination destination)))
                      card-id (get-in result [:structured-output :card-id])]
                  (is (= {:column_settings settings}
                         (t2/select-one-fn :visualization_settings :model/Card :id card-id)))
                  (when (= "a dashboard" destination-name)
                    (testing "the dashcard sets nothing over the question's settings"
                      (is (= {} (t2/select-one-fn :visualization_settings :model/DashboardCard
                                                  :dashboard_id (:id dash) :card_id card-id))))))))))))))

(deftest save-chart-without-column-settings-test
  (testing "a chart without column settings is saved with empty settings, as before"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-model-cleanup [:model/Card]
        (let [card-id (get-in (save! {:target_type "collection" :collection_id nil}) [:structured-output :card-id])]
          (is (= {} (t2/select-one-fn :visualization_settings :model/Card :id card-id))))))))
