(ns metabase.metabot.tools.curated-content-test
  "BOT-1649: with `use_verified_content` on, Metabot tools that read or query entities directly stay within curated
  content, matching the `:curated` filter search applies."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.activity-feed.models.recent-views :as recent-views]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.content-verification.models.moderation-review :as moderation-review]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.agent.core :as agent]
   [metabase.metabot.agent.user-context :as user-context]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.test-util :as mut]
   [metabase.metabot.tools.autogen-dashboard :as autogen]
   [metabase.metabot.tools.construct :as construct]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.create-alert :as create-alert]
   [metabase.metabot.tools.dashboard-card :as dashboard-card]
   [metabase.metabot.tools.explorations :as explorations-tools]
   [metabase.metabot.tools.field-stats :as field-stats]
   [metabase.metabot.tools.metadata :as metadata-tools]
   [metabase.metabot.tools.resources :as read-resource]
   [metabase.metabot.tools.run-query :as run-query]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.shared :as tools.shared]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.tools.static-viz :as static-viz]
   [metabase.metabot.tools.subscriptions :as subscriptions]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-user-settings :as table-user-settings]
   [toucan2.core :as t2]))

(def ^:private curation-features
  "The features the verified, official, and Library curation signals are gated on. The test instance holds no
  token, so every test here grants them; [[premium-gates-test]] takes them away again."
  #{:content-verification :official-collections :library})

(use-fixtures :each (fn [thunk] (mt/with-additional-premium-features curation-features (thunk))))

(defmacro ^:private with-published-final-table
  "Run `body` with the Table with `table-id` published and in the final data layer."
  [table-id & body]
  `(mt/with-temp [:model/TableUserSettings ~'_ {:table_id ~table-id :is_published true}]
     (mt/with-temp-vals-in-db :model/Table ~table-id {:data_layer :final}
       ~@body)))

(defn- verify-card! [card-id]
  (moderation-review/create-moderation-reviews! [{:moderated_item_id   card-id
                                                  :moderated_item_type "card"
                                                  :moderator_id        (mt/user->id :crowberto)
                                                  :status              "verified"}]))

(defn- orders-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :orders)))))

(defn- orders-joined-query
  "ORDERS explicitly joined to `table-kw` on `ORDERS.<fk-kw> = <table-kw>.<pk-kw>`."
  [table-kw fk-kw pk-kw]
  (let [mp (mt/metadata-provider)]
    (lib/join (orders-query)
              (lib/join-clause (lib.metadata/table mp (mt/id table-kw))
                               [(lib/= (lib.metadata/field mp (mt/id :orders fk-kw))
                                       (lib.metadata/field mp (mt/id table-kw pk-kw)))]))))

(defn- count-metric-query [query]
  (lib/aggregate query (lib/count)))

(defn- as-metabot
  "Call `f` as a tool of the Metabot row `metabot` under `profile-id`, with tool state bound the way the runtime
  binds it."
  [metabot profile-id f]
  (binding [tools.shared/*metabot*    metabot
            tools.shared/*profile-id* profile-id]
    (f)))

(defn- call
  "Call `tool` with `args` through the tool contract, as the runtime does. `ctx` is laid over a ctx that holds the
  bound memory, so a tool reads the conversation the test bound."
  ([tool args] (call tool args nil))
  ([tool args ctx]
   (tools/call tool args (merge {:tool-names #{"search"} :memory-atom tools.shared/*memory-atom*} ctx))))

(def ^:private fake-slack
  "A connected Slack with one channel, for the alert and subscription tools."
  {:channels [{:display-name "#data-team" :name "data-team" :id "C123"}]})

(defmacro ^:private with-slack [& body]
  `(mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                               channel.settings/slack-cached-channels-and-usernames (constantly fake-slack)]
     ~@body))

(defn- slack-ctx
  "The ctx of a call that came from the Slack conversation `C123` of [[fake-slack]]."
  []
  {:memory-atom (atom {:context {:slack_channel_id "C123"}})})

(defn- fields-args
  "`list_available_fields` arguments naming `ids` of one `kind`: `:table_ids`, `:model_ids`, or `:metric_ids`."
  [kind ids]
  (assoc {:table_ids [] :model_ids [] :metric_ids []} kind ids))

(defn- metadata-errors
  "The error texts of a `list_available_fields` call for `args`: the per-item errors when some item loaded, or the
  message of the failed call when none did."
  [args]
  (try
    (get-in (call metadata-tools/list-available-fields-tool args) [:structured-output :errors])
    (catch clojure.lang.ExceptionInfo e
      [(ex-message e)])))

(def ^:private read-ctx
  {:tool-names #{"read_resource" "search"}})

(defn- read-uris
  "Run `read_resource` on `uris` as a tool of `metabot` under `profile-id`, one entry per URI, as
  `POST /v1/read-resource` reads them."
  [metabot profile-id & uris]
  (as-metabot metabot profile-id
              #(tools/with-batched-entries read-resource/read-resource-tool {:uris (vec uris)} read-ctx nil
                 (fn [entries]
                   (mapv (fn [{:keys [item output failed? structured-output]}]
                           (cond-> {:uri (:uri item)}
                             failed?       (assoc :error (tools/render-text output))
                             (not failed?) (assoc :content {:structured-output structured-output})))
                         entries)))))

(defn- item-ids [resource]
  (into #{} (map :id) (get-in resource [:content :structured-output :items])))

(defn- denied? [resource]
  (boolean (some-> (:error resource) (str/includes? "only uses curated content"))))

(defn- db-name []
  (t2/select-one-fn :name :model/Database :id (mt/id)))

(deftest read-resource-curated-only-tables-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {published :id} {:db_id db-id :name "published_orders" :schema "curated_schema"
                                                 :active true :data_layer :final}
                   :model/TableUserSettings _ {:table_id published :is_published true}
                   :model/Table {authoritative :id} {:db_id db-id :name "authoritative_people" :schema "curated_schema"
                                                     :active true :data_authority :authoritative}
                   :model/Table {raw :id} {:db_id db-id :name "raw_products" :schema "raw_schema" :active true}
                   :model/Metabot curated-metabot {:name "curated metabot" :use_verified_content true}
                   :model/Metabot open-metabot {:name "open metabot" :use_verified_content false}]
      (testing "curated-only Metabot"
        (testing "denies uncurated tables and their sub-resources without naming them"
          (doseq [uri [(str "metabase://table/" raw)
                       (str "metabase://table/" raw "/fields")]]
            (let [[resource] (read-uris curated-metabot :internal uri)]
              (is (denied? resource) uri)
              (is (not (str/includes? (:error resource) "raw_products"))))))
        (testing "reads curated tables"
          (is (=? [{:content {:structured-output map?}} {:content {:structured-output map?}}]
                  (read-uris curated-metabot :internal
                             (str "metabase://table/" published)
                             (str "metabase://table/" authoritative)))))
        (testing "lists only curated tables"
          (is (= #{published authoritative}
                 (item-ids (first (read-uris curated-metabot :internal (str "metabase://database/" db-id "/tables"))))))
          (is (= #{}
                 (item-ids (first (read-uris curated-metabot :internal
                                             (str "metabase://database/" db-id "/schemas/raw_schema/tables")))))))
        (testing "lists only schemas holding a curated table"
          (is (= ["curated_schema"]
                 (->> (read-uris curated-metabot :internal (str "metabase://database/" db-id "/schemas"))
                      first :content :structured-output :items (map :name))))))
      (testing "reads and lists everything readable when the Metabot isn't restricted, when no Metabot is bound
                (e.g. the agent API), and for the nlq profile"
        (doseq [[metabot profile-id] [[open-metabot :internal] [nil nil] [curated-metabot :nlq]]]
          (is (not (denied? (first (read-uris metabot profile-id (str "metabase://table/" raw))))))
          (is (= #{published authoritative raw}
                 (item-ids (first (read-uris metabot profile-id
                                             (str "metabase://database/" db-id "/tables")))))))))))

(deftest read-resource-curated-only-cards-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Collection {coll-id :id} {:name "curation test collection"}
                   :model/Card {verified-model :id} {:type :model :name "verified model" :collection_id coll-id
                                                     :dataset_query (orders-query)}
                   :model/Card {plain-model :id} {:type :model :name "plain model" :collection_id coll-id
                                                  :dataset_query (orders-query)}
                   :model/Card {plain-metric :id} {:type :metric :name "plain metric" :collection_id coll-id
                                                   :dataset_query (count-metric-query (orders-query))}
                   :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
      (verify-card! verified-model)
      (testing "reads an uncurated metric only when what it's defined on is curated, as construct_notebook_query does"
        (is (denied? (first (read-uris metabot :internal (str "metabase://metric/" plain-metric)))))
        (with-published-final-table (mt/id :orders)
          (is (not (denied? (first (read-uris metabot :internal (str "metabase://metric/" plain-metric))))))))
      (testing "denies uncurated cards"
        (is (denied? (first (read-uris metabot :internal (str "metabase://model/" plain-model "/fields"))))))
      (testing "reads curated cards, without their exported definition"
        (let [[resource] (read-uris metabot :internal (str "metabase://model/" verified-model "/fields"))]
          (is (not (denied? resource)))
          (is (map? (get-in resource [:content :structured-output])))
          (is (not (contains? (get-in resource [:content :structured-output]) :query_json))))
        (testing "(the unrestricted Metabot gets the definition)"
          (is (contains? (get-in (first (read-uris nil nil (str "metabase://model/" verified-model)))
                                 [:content :structured-output])
                         :query_json))))
      (testing "lists only curated cards"
        (let [models (item-ids (first (read-uris metabot :internal (str "metabase://database/" (mt/id) "/models"))))]
          (is (contains? models verified-model))
          (is (not (contains? models plain-model))))
        (is (= #{verified-model}
               (item-ids (first (read-uris metabot :internal (str "metabase://collection/" coll-id "/items")))))))
      (testing "lists an uncurated metric once what it's defined on is curated, agreeing with metric/{id}"
        (with-published-final-table (mt/id :orders)
          (is (= #{verified-model plain-metric}
                 (item-ids (first (read-uris metabot :internal
                                             (str "metabase://collection/" coll-id "/items")))))))))))

(deftest read-resource-curated-only-dashboards-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Collection {official :id} {:authority_level "official"}
                   :model/Dashboard {curated-dash :id} {:name "official dashboard" :collection_id official}
                   :model/Dashboard {plain-dash :id} {:name "plain dashboard"}
                   :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
      (testing "an uncurated dashboard and its items are denied"
        (is (denied? (first (read-uris metabot :internal (str "metabase://dashboard/" plain-dash)))))
        (is (denied? (first (read-uris metabot :internal (str "metabase://dashboard/" plain-dash "/items"))))))
      (testing "a curated dashboard reads"
        (is (not (denied? (first (read-uris metabot :internal (str "metabase://dashboard/" curated-dash))))))))))

(deftest read-resource-curated-only-dashboard-filters-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [mapping (fn [card-id] {:parameter_id "date", :card_id card-id, :target [:dimension [:field 1 nil]]})]
      (mt/with-temp [:model/Collection    {official :id}    {:authority_level "official"}
                     :model/Card          {curated-id :id}  {:collection_id official}
                     :model/Card          {plain-id :id}    {}
                     :model/Dashboard     {dash-id :id}     {:collection_id official
                                                             :parameters    [{:id "date", :name "Date", :slug "date"
                                                                              :type :date/all-options}]}
                     :model/DashboardCard {curated-dc :id}  {:dashboard_id       dash-id
                                                             :card_id            curated-id
                                                             :parameter_mappings [(mapping curated-id)]}
                     :model/DashboardCard _                 {:dashboard_id       dash-id
                                                             :card_id            plain-id
                                                             :parameter_mappings [(mapping plain-id)]}
                     :model/Card          {metric-id :id}   {:type          :metric
                                                             :dataset_query (count-metric-query (orders-query))}
                     :model/DashboardCard {metric-dc :id}   {:dashboard_id       dash-id
                                                             :card_id            metric-id
                                                             :parameter_mappings [(mapping metric-id)]}
                     :model/Metabot       metabot           {:name "curated metabot", :use_verified_content true}]
        (let [connected (fn []
                          (-> (read-uris metabot :internal (str "metabase://dashboard/" dash-id))
                              first
                              (get-in [:content :structured-output :parameters])
                              first
                              :connected_dashcards
                              set))
              items     (fn []
                          (into #{}
                                (keep :dashcard_id)
                                (get-in (first (read-uris metabot :internal
                                                          (str "metabase://dashboard/" dash-id "/items")))
                                        [:content :structured-output :items])))]
          (testing "a filter lists only the dashcards of curated questions, as the dashboard's items do"
            (is (= #{curated-dc} (connected) (items))))
          (testing "and of an uncurated metric once what it's defined on is curated"
            (with-published-final-table (mt/id :orders)
              (is (= #{curated-dc metric-dc} (connected) (items))))))))))

(defn- first-request-text!
  "The text of the first LLM request a turn of the agent loop makes for `opts`, with the LLM mocked to answer at once."
  [opts]
  (let [requests (atom [])]
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider "anthropic/claude-opus-5-5"]
      (mt/with-dynamic-fn-redefs [claude/claude (fn [llm-opts]
                                                  (swap! requests conj (claude/claude-request-body llm-opts))
                                                  (mut/mock-llm-response [{:type :text :text "Done."}]))]
        (reduce (fn [_ _]) nil (agent/run-agent-loop opts))))
    (str/join "\n" (filter string? (tree-seq coll? seq (first @requests))))))

(deftest viewing-context-dashboard-filters-curated-only-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [mapping (fn [card-id] {:parameter_id "date", :card_id card-id, :target [:dimension [:field 1 nil]]})]
      (mt/with-temp [:model/Collection    {official :id}   {:authority_level "official"}
                     :model/Card          {curated-id :id} {:collection_id official}
                     :model/Card          {plain-id :id}   {}
                     :model/Dashboard     {dash-id :id}    {:collection_id official
                                                            :parameters    [{:id "date", :name "Date", :slug "date"
                                                                             :type :date/all-options}]}
                     :model/DashboardCard {curated-dc :id} {:dashboard_id       dash-id
                                                            :card_id            curated-id
                                                            :parameter_mappings [(mapping curated-id)]}
                     :model/DashboardCard {plain-dc :id}   {:dashboard_id       dash-id
                                                            :card_id            plain-id
                                                            :parameter_mappings [(mapping plain-id)]}
                     :model/Metabot       curated          {:name "curated metabot", :use_verified_content true}
                     :model/Metabot       open             {:name "open metabot", :use_verified_content false}]
        (let [connected (fn [metabot]
                          (second (re-find #"connected_dashcards=\"([^\"]*)\""
                                           (first-request-text!
                                            {:messages   [{:role :user :content "What does this dashboard show?"}]
                                             :state      {}
                                             :profile-id :internal
                                             :metabot    metabot
                                             :context    {:user_is_viewing [{:type "dashboard" :id dash-id}]}}))))]
          (testing "the dashboard in view lists only the dashcards of curated questions under a filter"
            (is (= (str curated-dc) (connected curated))))
          (testing "without use_verified_content it lists every dashcard"
            (is (= (str curated-dc ", " plain-dc) (connected open)))))))))

(deftest excluded-signals-test
  (testing "search never returns these, so they aren't curated whatever their signals"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Collection {official :id} {:authority_level "official"}
                     :model/Card {archived :id} {:collection_id official :archived true :dataset_query (orders-query)}
                     :model/Dashboard {archived-dash :id} {:collection_id official :archived true}
                     :model/Document {doc-id :id} {:collection_id official}
                     :model/Card {doc-card :id} {:collection_id official :document_id doc-id
                                                 :dataset_query (orders-query)}
                     :model/Table {hidden :id} {:db_id (mt/id) :name "hidden_authoritative" :active true
                                                :data_layer :hidden :data_authority :authoritative}
                     :model/Table {live :id} {:db_id (mt/id) :name "live_authoritative" :active true
                                              :data_authority :authoritative}]
        (is (= #{["table" live]}
               (curation/curated-ids [["card" archived] ["dashboard" archived-dash] ["card" doc-card]
                                      ["table" hidden] ["table" live]])))))))

(deftest premium-gates-test
  (testing "verified, official, and Library signals count only while their feature is active; authoritative always"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Collection {official :id} {:authority_level "official"}
                     :model/Card {verified :id} {:dataset_query (orders-query)}
                     :model/Card {in-official :id} {:collection_id official :dataset_query (orders-query)}
                     :model/Table {published :id} {:db_id (mt/id) :name "gated_published" :active true
                                                   :data_layer :final}
                     :model/TableUserSettings _ {:table_id published :is_published true}
                     :model/Table {authoritative :id} {:db_id (mt/id) :name "gated_authoritative" :active true
                                                       :data_authority :authoritative}]
        (verify-card! verified)
        (let [items [["card" verified] ["card" in-official] ["table" published] ["table" authoritative]]]
          (is (= (set items) (curation/curated-ids items)))
          (mt/with-premium-features #{}
            (is (= #{["table" authoritative]} (curation/curated-ids items)))))))))

(deftest metric-read-judges-metric-cards-only-test
  (testing "the metric rule judges metric Cards with structured definitions, and nothing else passes through it"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Metabot metabot {:name "curated metabot" :use_verified_content true}
                     :model/Card {native-question :id} {:type :question :name "native question"
                                                        :dataset_query (mt/native-query {:query "SELECT 1"})}
                     :model/Card {plain-model :id} {:type :model :name "plain model"
                                                    :dataset_query (orders-query)}
                     :model/Card {native-metric :id native-metric-eid :entity_id}
                     {:type :metric :name "native metric"
                      :dataset_query (mt/native-query {:query "SELECT count(*) FROM ORDERS"})}
                     :model/Card {verified-native-metric :id}
                     {:type :metric :name "verified native metric"
                      :dataset_query (mt/native-query {:query "SELECT count(*) FROM ORDERS"})}
                     :model/Card {archived-metric :id}
                     {:type :metric :name "archived metric" :archived true
                      :dataset_query (count-metric-query (orders-query))}]
        (verify-card! verified-native-metric)
        (with-published-final-table (mt/id :orders)
          (let [read     (fn [id] (first (read-uris metabot :internal (str "metabase://metric/" id))))
                metadata (fn [id] {:errors (as-metabot metabot :internal
                                                       #(metadata-errors (fields-args :metric_ids [id])))})
                query    (fn [metric-eid]
                           {:lib/type "mbql/query"
                            :stages   [{:lib/type     "mbql.stage/mbql"
                                        :source-table [(db-name) "PUBLIC" "ORDERS"]
                                        :aggregation  [["metric" {} metric-eid]]}]})]
            (testing "an uncurated native question isn't readable through the metric URI"
              (is (denied? (read native-question)))
              (is (some #(str/includes? % "only uses curated content") (:errors (metadata native-question)))
                  "list_available_fields reads a question passed as a metric as a question, and judges it on curation"))
            (testing "an uncurated model on a curated table isn't readable through the metric URI"
              (is (denied? (read plain-model)))
              (is (some #(str/includes? % "only uses curated content") (:errors (metadata plain-model)))
                  "list_available_fields reads a model passed as a metric as a model, and judges it on curation"))
            (testing "an uncurated metric with a native definition is denied: it references no tables to judge it by"
              (is (denied? (read native-metric)))
              (testing "and construct_notebook_query refuses it before repair as an uncurated source"
                (is (= :uncurated-source
                       (try
                         (as-metabot metabot :internal
                                     #(construct/execute-representations-query (query native-metric-eid)))
                         nil
                         (catch clojure.lang.ExceptionInfo e
                           (:error (ex-data e))))))))
            (testing "an archived uncurated metric on a curated table is denied"
              (is (denied? (read archived-metric))))
            (testing "a curated metric with a native definition is readable, being curated itself"
              (is (not (denied? (read verified-native-metric)))))))))))

(deftest curated-non-metric-card-through-metric-paths-test
  (testing "a curated Card named where a metric is expected passes on its own curation; the metric paths then refuse
            it by kind, as they do for the unrestricted Metabot, list_available_fields reads it at its own type, and
            an uncurated question referenced as a metric fails closed"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {model-id :id} {:type :model :name "verified model" :dataset_query (orders-query)}
                     :model/Card {question-id :id} {:type :question :name "plain question"
                                                    :dataset_query (orders-query)}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (verify-card! model-id)
        (testing "read_resource metric URI"
          (let [read (fn [mb] (:error (first (read-uris mb :internal (str "metabase://metric/" model-id)))))]
            (is (str/includes? (read metabot) "not a metric"))
            (is (= (read nil) (read metabot)))))
        (testing "list_available_fields metric_ids reads the model as a model"
          (let [errors (fn [mb] (as-metabot mb :internal #(metadata-errors (fields-args :metric_ids [model-id]))))]
            (is (= [] (errors metabot)))
            (is (= (errors nil) (errors metabot)))))
        (testing "a question referenced as a metric in a query is judged as missing, not by its definition"
          (with-published-final-table (mt/id :orders)
            (is (= [["card" question-id]]
                   (curation/uncurated-query-sources
                    (lib/query (mt/metadata-provider)
                               {:database (mt/id)
                                :type     :query
                                :query    {:source-table (mt/id :orders)
                                           :aggregation  [["metric" question-id]]}}))))))))))

(deftest curated-question-fields-stay-within-its-results-test
  (testing "a verified question's field reads expose its own result columns, not every column of the raw table it
            reads: REVIEWS is neither curated nor FK-related to the question's results, and construct_notebook_query
            rejects joining it to the question"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card {question-id :id} {:type          :question
                                                      :name          "verified review count"
                                                      :dataset_query (lib/aggregate
                                                                      (lib/query mp (lib.metadata/table
                                                                                     mp (mt/id :reviews)))
                                                                      (lib/count))}
                       :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
          (verify-card! question-id)
          (let [rating (mt/id :reviews :rating)]
            (testing "construct_notebook_query's rule rejects the raw table joined to the question"
              (let [on-question (lib/query mp (lib.metadata/card mp question-id))
                    joined      (lib/join on-question
                                          (lib/join-clause (lib.metadata/table mp (mt/id :reviews))
                                                           [(lib/= (first (lib/returned-columns on-question))
                                                                   (lib.metadata/field mp (mt/id :reviews :id)))]))]
                (is (= [["table" (mt/id :reviews)]] (curation/uncurated-query-sources joined)))))
            (testing "read_resource doesn't serve the raw table's column through the question"
              (let [[resource] (read-uris metabot :internal
                                          (str "metabase://question/" question-id "/fields/" rating))]
                (is (nil? (get-in resource [:content :structured-output :value_metadata])))))
            (testing "get_field_values doesn't either: the column isn't among the question's fields"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"was not found in question"
                                    (as-metabot metabot :internal
                                                #(call metadata-tools/get-field-values-tool {:data_source "question"
                                                                                             :source_id   question-id
                                                                                             :field_id    rating})))))))))))

(deftest field-values-follow-the-definition-not-edited-metadata-test
  (testing "a curated model whose result metadata maps a column to a field of a table its definition never reads
            doesn't serve that field's values"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {model-id :id} {:type :model :name "verified orders model"
                                                 :dataset_query (orders-query)}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (let [rating (mt/id :reviews :rating)
              total  (mt/id :orders :total)
              ;; point one result column at REVIEWS.RATING, a field no FK from ORDERS reaches; verified afterwards,
              ;; since editing a verified card unverifies it
              _      (t2/update! :model/Card :id model-id
                                 {:result_metadata [{:name "TOTAL" :display_name "Total" :base_type :type/Float
                                                     :id total :table_id (mt/id :orders)}
                                                    {:name "RATING" :display_name "Rating" :base_type :type/Integer
                                                     :id rating :table_id (mt/id :reviews)}]})
              _      (verify-card! model-id)
              read   (fn [field-id]
                       (as-metabot metabot :internal
                                   #(call metadata-tools/get-field-values-tool {:data_source "model"
                                                                                :source_id   model-id
                                                                                :field_id    field-id})))]
          (is (some? (get-in (read total) [:structured-output :value_metadata])))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content" (read rating)))
          (testing "(the unrestricted Metabot serves it)"
            (is (some? (get-in (as-metabot nil nil
                                           #(call metadata-tools/get-field-values-tool {:data_source "model"
                                                                                        :source_id   model-id
                                                                                        :field_id    rating}))
                               [:structured-output :value_metadata])))))))))

(deftest covered-metric-as-source-card-test
  (testing "an uncurated metric that passes the metric rule may be a query's source card, as it may be read and used in
            an aggregation; one that doesn't pass is still rejected"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {metric-id :id metric-eid :entity_id}
                     {:type          :metric
                      :name          "plain metric"
                      :dataset_query (count-metric-query (orders-query))}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        ;; The stage aggregates the metric: construct_notebook_query rejects a metric `source-card` that the stage
        ;; does not aggregate, with `:metric-as-source-card`.
        (let [q         {:lib/type "mbql/query"
                         :stages   [{:lib/type    "mbql.stage/mbql"
                                     :source-card metric-eid
                                     :aggregation [["metric" {} metric-eid]]}]}
              construct (fn [metabot profile-id]
                          (as-metabot metabot profile-id #(construct/execute-representations-query q)))
              rejected? (fn []
                          (try
                            (construct metabot :internal)
                            false
                            (catch clojure.lang.ExceptionInfo e
                              (if (= :uncurated-source (:error (ex-data e))) true (throw e)))))]
          (testing "the query is valid without a restricted Metabot"
            (is (some? (:structured-output (construct nil nil)))))
          (testing "over a raw table the metric is rejected as a source"
            (is (rejected?)))
          (with-published-final-table (mt/id :orders)
            (testing "over a curated table it is readable"
              (is (not (denied? (first (read-uris metabot :internal (str "metabase://metric/" metric-id)))))))
            (testing "and queryable as a source card"
              (is (not (rejected?))))))))))

(deftest inactive-table-reads-as-missing-test
  (testing "a deactivated table reads as missing, as it does for the unrestricted Metabot, not as uncurated"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Table {inactive :id} {:db_id (mt/id) :name "dropped_raw_table" :active false}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (let [uri (str "metabase://table/" inactive)]
          (testing "read_resource"
            (let [[resource] (read-uris metabot :internal uri)]
              (is (some? (:error resource)))
              (is (not (denied? resource)))
              (is (= (:error (first (read-uris nil nil uri))) (:error resource)))))
          (testing "list_available_fields"
            (is (not-any? #(str/includes? % "only uses curated content")
                          (as-metabot metabot :internal
                                      #(metadata-errors (fields-args :table_ids [inactive])))))))))))

(deftest curated-entity-details-list-only-usable-metrics-test
  (testing "a curated table's or model's details list only the metrics this Metabot may use: a metric on curated
            ORDERS (or on a verified model over it) that joins raw REVIEWS fails the rule, so metric/{id} denies it and
            table/{ORDERS} and model/{id} must not list it; a metric that passes the rule stays listed"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {good-metric :id} {:type          :metric
                                                    :name          "orders count"
                                                    :dataset_query (count-metric-query (orders-query))}
                     :model/Card {bad-metric :id} {:type          :metric
                                                   :name          "orders joined to raw reviews"
                                                   :dataset_query (count-metric-query
                                                                   (orders-joined-query :reviews :product_id
                                                                                        :product_id))}
                     :model/Card {model-id :id} {:type :model :name "verified orders model"
                                                 :dataset_query (orders-query)}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (verify-card! model-id)
        (let [mp         (mt/metadata-provider)
              on-model   (lib/query mp (lib.metadata/card mp model-id))
              product-id (some #(when (= "PRODUCT_ID" (:name %)) %) (lib/returned-columns on-model))]
          (mt/with-temp [:model/Card {bad-model-metric :id}
                         {:type          :metric
                          :name          "model joined to raw reviews"
                          :dataset_query (count-metric-query
                                          (lib/join on-model
                                                    (lib/join-clause
                                                     (lib.metadata/table mp (mt/id :reviews))
                                                     [(lib/= product-id
                                                             (lib.metadata/field mp (mt/id :reviews :product_id)))])))}]
            (with-published-final-table (mt/id :orders)
              (let [listed (fn [uri]
                             (let [so (get-in (first (read-uris metabot :internal uri))
                                              [:content :structured-output])]
                               (is (map? so) uri)
                               (into #{} (map :id) (:metrics so))))]
                (testing "the failing metrics themselves are denied"
                  (is (denied? (first (read-uris metabot :internal (str "metabase://metric/" bad-metric)))))
                  (is (denied? (first (read-uris metabot :internal (str "metabase://metric/" bad-model-metric))))))
                (testing "table/{ORDERS} lists the passing metric and not the failing one"
                  (let [ids (listed (str "metabase://table/" (mt/id :orders)))]
                    (is (contains? ids good-metric))
                    (is (not (contains? ids bad-metric)))))
                (testing "model/{id} doesn't list the failing metric defined on it"
                  (is (not (contains? (listed (str "metabase://model/" model-id)) bad-model-metric))))))))))))

(defn- sum-metric-query [field-kw]
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (orders-query) (lib/sum (lib.metadata/field mp (mt/id :orders field-kw))))))

(deftest curated-table-details-judge-metrics-in-a-fixed-number-of-queries-test
  (testing "BOT-2619: the queries curation adds to a curated table's details do not grow with the number of uncurated
            metrics it lists"
    (mt/with-current-user (mt/user->id :rasta)
      (mt/with-temp [:model/Metabot metabot {:name "curated metabot" :use_verified_content true}
                     :model/Card {m1 :id} {:type          :metric
                                           :name          "orders count"
                                           :dataset_query (count-metric-query (orders-query))}]
        (with-published-final-table (mt/id :orders)
          (let [uri      (str "metabase://table/" (mt/id :orders))
                listed   #(into #{} (map :id) (get-in (first (read-uris % :internal uri))
                                                      [:content :structured-output :metrics]))
                counted  (fn [metabot]
                           ;; the first read warms the memoized lookups
                           (listed metabot)
                           (t2/with-call-count [call-count]
                             (listed metabot)
                             (call-count)))
                ;; the details have per-metric costs of their own; compare only what curation adds to them
                added    #(- (counted metabot) (counted (assoc metabot :use_verified_content false)))
                with-one (added)]
            (is (= #{m1} (listed metabot)))
            (mt/with-temp [:model/Card {m2 :id} {:type :metric :name "orders total" :dataset_query (sum-metric-query :total)}
                           :model/Card {m3 :id} {:type :metric :name "orders subtotal" :dataset_query (sum-metric-query :subtotal)}
                           :model/Card {m4 :id} {:type :metric :name "orders tax" :dataset_query (sum-metric-query :tax)}]
              (testing "every uncurated metric passes the rule, so each one is judged by its definition"
                (is (= #{m1 m2 m3 m4} (listed metabot))))
              (is (= with-one (added))))))))))

(deftest usable-metric-ids-judge-a-batch-in-a-fixed-number-of-queries-test
  (testing "BOT-2619: judging a batch of uncurated metrics reads the app DB a fixed number of times"
    (mt/with-current-user (mt/user->id :rasta)
      (mt/with-temp [:model/Card {m1 :id} {:type :metric :name "orders count" :dataset_query (count-metric-query (orders-query))}
                     :model/Card {m2 :id} {:type :metric :name "orders total" :dataset_query (sum-metric-query :total)}
                     :model/Card {m3 :id} {:type :metric :name "orders subtotal" :dataset_query (sum-metric-query :subtotal)}
                     :model/Card {m4 :id} {:type          :metric
                                           :name          "orders joined to raw reviews"
                                           :dataset_query (count-metric-query
                                                           (orders-joined-query :reviews :product_id :product_id))}]
        (with-published-final-table (mt/id :orders)
          (let [counted (fn [ids]
                          (curation/usable-metric-ids ids)
                          (t2/with-call-count [call-count]
                            (curation/usable-metric-ids ids)
                            (call-count)))]
            (testing "the batch keeps the verdicts each metric gets alone"
              (is (= #{m1 m2 m3} (curation/usable-metric-ids [m1 m2 m3 m4])))
              (is (= [true true true false] (mapv curation/curated-metric? [m1 m2 m3 m4]))))
            (is (= (counted [m1]) (counted [m1 m2 m3])))))))))

(deftest usable-metric-ids-judge-metrics-over-several-tables-in-a-fixed-number-of-queries-test
  (testing "BOT-2619: the app-DB queries judging a batch takes don't grow with the number of metrics when the
            metrics read more than one curated table"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp      (mt/metadata-provider)
            table-q #(lib/query mp (lib.metadata/table mp (mt/id %)))
            count-q #(lib/aggregate (table-q %) (lib/count))
            sum-q   #(lib/aggregate (table-q %1) (lib/sum (lib.metadata/field mp (mt/id %1 %2))))]
        (mt/with-temp [:model/Card {o1 :id} {:type :metric :name "orders count" :dataset_query (count-q :orders)}
                       :model/Card {p1 :id} {:type :metric :name "products count" :dataset_query (count-q :products)}
                       :model/Card {o2 :id} {:type :metric :name "orders total" :dataset_query (sum-q :orders :total)}
                       :model/Card {p2 :id} {:type :metric :name "products price" :dataset_query (sum-q :products :price)}]
          (with-published-final-table (mt/id :orders)
            (with-published-final-table (mt/id :products)
              (let [counted (fn [ids]
                              ;; the first read warms the memoized lookups
                              (curation/usable-metric-ids ids)
                              (t2/with-call-count [call-count]
                                (curation/usable-metric-ids ids)
                                (call-count)))]
                (testing "every metric is usable: each one reads a curated table only"
                  (is (= #{o1 o2 p1 p2} (curation/usable-metric-ids [o1 o2 p1 p2]))))
                (testing "a second metric over each table costs nothing"
                  (is (= (counted [o1 p1]) (counted [o1 o2 p1 p2]))))))))))))

(deftest usable-metric-ids-judge-each-metrics-sources-for-readability-test
  (testing "BOT-2619: in a batch, an uncurated metric over a Card the user cannot read fails closed, and a metric over
            what they can read keeps its verdict"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {hidden :id} {:name "hidden"}
                     :model/Card {model :id} {:collection_id hidden :type :model :name "verified hidden model"
                                              :dataset_query (orders-query)}
                     :model/Card {over-model :id} {:type          :metric
                                                   :name          "count over hidden model"
                                                   :dataset_query {:database (mt/id)
                                                                   :type     :query
                                                                   :query    {:source-table (str "card__" model)
                                                                              :aggregation  [[:count]]}}}
                     :model/Card {over-orders :id} {:type          :metric
                                                    :name          "orders count"
                                                    :dataset_query (count-metric-query (orders-query))}]
        (verify-card! model)
        (with-published-final-table (mt/id :orders)
          (testing "a user who cannot read the model"
            (mt/with-current-user (mt/user->id :rasta)
              (is (= #{over-orders} (curation/usable-metric-ids [over-model over-orders])))
              (is (= [false true] (mapv curation/curated-metric? [over-model over-orders])))))
          (testing "a user who can read it may use both: the model is curated"
            (mt/with-current-user (mt/user->id :crowberto)
              (is (= #{over-model over-orders} (curation/usable-metric-ids [over-model over-orders])))
              (is (= [true true] (mapv curation/curated-metric? [over-model over-orders]))))))))))

(defn- metric-on-metric-query
  "A legacy query over the Table `table-id` whose only aggregation is the metric `metric-id`."
  [table-id metric-id]
  {:database (mt/id) :type :query :query {:source-table table-id :aggregation [["metric" metric-id]]}})

(defn- insert-metric!
  "Insert a metric Card named `nm` with `dataset-query` and return its id, for a chain longer than `with-temp`
  spells out comfortably."
  [nm dataset-query]
  (t2/insert-returning-pk! :model/Card (assoc (mt/with-temp-defaults :model/Card)
                                              :name          nm
                                              :type          :metric
                                              :dataset_query dataset-query)))

(deftest usable-metric-ids-keep-each-metrics-nesting-limit-test
  (testing "BOT-2619: a curated metric deeper than the nesting limit covers no metric of the batch, so a metric
            whose own walk loads it doesn't change another metric's verdict"
    (mt/with-current-user (mt/user->id :rasta)
      (mt/with-model-cleanup [:model/Card]
        (let [products (mt/id :products)
              ;; a verified metric on raw PRODUCTS: a metric that reaches it may read PRODUCTS through it
              deepest  (insert-metric! "verified products count"
                                       {:database (mt/id) :type :query
                                        :query    {:source-table products :aggregation [[:count]]}})
              _        (verify-card! deepest)
              ;; nine uncurated metrics on PRODUCTS, each counting the one below it: [deepest link9 ... link1]
              chain    (reduce (fn [ids n]
                                 (conj ids (insert-metric! (str "link " n)
                                                           (metric-on-metric-query products (peek ids)))))
                               [deepest]
                               (range 9 0 -1))
              top      (peek chain)
              ;; one level above `top`, so the walk from it stops one metric short of the verified one
              root     (insert-metric! "root" (metric-on-metric-query products top))]
          (testing "the metric at the limit is usable: its own walk reaches the verified metric"
            (is (true? (curation/curated-metric? top)))
            (is (= #{top} (curation/usable-metric-ids [top]))))
          (testing "the metric one level above it is not"
            (is (false? (curation/curated-metric? root)))
            (is (= #{} (curation/usable-metric-ids [root]))))
          (testing "and judging the two together keeps both verdicts"
            (is (= #{top} (curation/usable-metric-ids [root top])))))))))

(deftest read-resource-curated-only-recents-test
  (testing "recent items (which carry keyword models) are filtered like any other list"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-model-cleanup [:model/RecentViews :model/Table]
        (let [[{raw-table :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id (mt/id) :name "raw_recent_table" :active true})])]
          (mt/with-temp [:model/Card {verified-model :id} {:type :model :name "verified recent model"
                                                           :dataset_query (orders-query)}
                         :model/Card {plain-question :id} {:type :question :name "plain recent question"
                                                           :dataset_query (orders-query)}
                         :model/Card {plain-metric :id} {:type :metric :name "plain recent metric"
                                                         :dataset_query (count-metric-query (orders-query))}
                         :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
            (verify-card! verified-model)
            (doseq [[model id] [[:model/Card verified-model] [:model/Card plain-question] [:model/Table raw-table]]]
              (recent-views/update-users-recent-views! (mt/user->id :crowberto) model id :view))
            (let [items (fn [metabot]
                          (filterv (comp #{["model" verified-model] ["question" plain-question] ["table" raw-table]
                                           ["metric" plain-metric]}
                                         (juxt :type :id))
                                   (get-in (first (read-uris metabot :internal "metabase://user/recent-items"))
                                           [:content :structured-output :items])))
                  pairs (fn [metabot] (into #{} (map (juxt :type :id)) (items metabot)))]
              ;; key on type and id: a temp Card's id can coincide with a temp Table's
              (is (=? [{:type "model" :id verified-model}] (items metabot)))
              (testing "the unrestricted Metabot lists them all, with their public types and URIs"
                (is (=? [{:type "table" :uri (str "metabase://table/" raw-table)}
                         {:type "question" :uri (str "metabase://question/" plain-question)}
                         {:type "model" :uri (str "metabase://model/" verified-model)}]
                        (items nil))))
              (testing "an uncurated metric is listed once what it's defined on is curated, as metric/{id} reads it"
                (recent-views/update-users-recent-views! (mt/user->id :crowberto) :model/Card plain-metric :view)
                (is (= #{["model" verified-model]} (pairs metabot)))
                (with-published-final-table (mt/id :orders)
                  (is (= #{["model" verified-model] ["metric" plain-metric]} (pairs metabot))))))))))))

(deftest curation-subject-test
  (testing "transforms can never be curated"
    (is (= ["transform" 1]
           (#'read-resource/curation-subject ["transform" "1" "sources"]))))
  (testing "navigation and table dependents aren't gated per entity"
    (is (nil? (#'read-resource/curation-subject ["databases"])))
    (is (nil? (#'read-resource/curation-subject ["collection" "1" "items"])))
    (is (nil? (#'read-resource/curation-subject ["table" "1" "derived"]))))
  (testing "tables, cards, and dashboards are judged as themselves"
    (is (= ["table" 1] (#'read-resource/curation-subject ["table" "1" "fields" "c75"])))
    (is (= ["metric" 2] (#'read-resource/curation-subject ["metric" "2" "dimensions"])))
    (is (= ["dashboard" 3] (#'read-resource/curation-subject ["dashboard" "3" "items"])))))

(defn- rejected?
  "Whether `construct_notebook_query` rejects `q` as uncurated for `metabot` under `profile-id`."
  [metabot profile-id q]
  (try
    (as-metabot metabot profile-id #(construct/execute-representations-query q))
    false
    (catch clojure.lang.ExceptionInfo e
      (if (= :uncurated-source (:error (ex-data e)))
        true
        (throw e)))))

(deftest construct-query-curated-only-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Card {verified-model :id verified-eid :entity_id} {:type :model :name "verified model"
                                                                             :dataset_query (orders-query)}
                   :model/Card {plain-eid :entity_id} {:type :model :name "plain model"
                                                       :dataset_query (orders-query)}
                   :model/Card {verified-metric :id verified-metric-eid :entity_id}
                   {:type :metric :name "verified metric" :dataset_query (count-metric-query (orders-query))}
                   :model/Card {plain-metric :id plain-metric-eid :entity_id}
                   {:type :metric :name "plain metric" :dataset_query (count-metric-query (orders-query))}
                   :model/Card {nested-metric-eid :entity_id}
                   {:type :metric :name "plain metric built on the plain metric"
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :orders)
                                               :aggregation  [["metric" plain-metric]]}}}
                   :model/Card {nested-on-verified :id nested-on-verified-eid :entity_id}
                   {:type :metric :name "plain metric built on the verified metric"
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :orders)
                                               :aggregation  [["metric" verified-metric]]}}}
                   :model/Card {verified-join-metric :id verified-join-metric-eid :entity_id}
                   {:type :metric :name "verified metric joining an unrelated table"
                    :dataset_query (count-metric-query (orders-joined-query :reviews :product_id :product_id))}
                   :model/Card {related-join-metric-eid :entity_id}
                   {:type :metric :name "plain metric joining a related table"
                    :dataset_query (count-metric-query (orders-joined-query :products :product_id :id))}
                   :model/Card {unrelated-join-metric-eid :entity_id}
                   {:type :metric :name "plain metric joining an unrelated table"
                    :dataset_query (count-metric-query (orders-joined-query :reviews :product_id :product_id))}
                   :model/Card {model-metric-eid :entity_id}
                   {:type :metric :name "plain metric on a model"
                    :dataset_query (let [mp (mt/metadata-provider)]
                                     (count-metric-query (lib/query mp (lib.metadata/card mp verified-model))))}
                   :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
      (verify-card! verified-model)
      (verify-card! verified-metric)
      (verify-card! verified-join-metric)
      (let [db-name        (db-name)
            stage          (fn [source] (merge {:lib/type "mbql.stage/mbql" :aggregation [["count" {}]]} source))
            query          (fn [source] {:lib/type "mbql/query" :stages [(stage source)]})
            orders-query   (query {:source-table [db-name "PUBLIC" "ORDERS"]})
            products-query (query {:source-table [db-name "PUBLIC" "PRODUCTS"]})
            joined-query   (assoc-in orders-query [:stages 0 :breakout]
                                     [["field" {:source-field [db-name "PUBLIC" "ORDERS" "PRODUCT_ID"]}
                                       [db-name "PUBLIC" "PRODUCTS" "CATEGORY"]]])
            ;; raw PRODUCTS as the source, explicitly joined to ORDERS
            products-joined-query
            (assoc-in products-query [:stages 0 :joins]
                      [{:lib/type   "mbql/join"
                        :fields     "all"
                        :strategy   "left-join"
                        :alias      "Orders"
                        :conditions [["=" {}
                                      ["field" {} [db-name "PUBLIC" "PRODUCTS" "ID"]]
                                      ["field" {:join-alias "Orders"} [db-name "PUBLIC" "ORDERS" "PRODUCT_ID"]]]]
                        :stages     [{:lib/type "mbql.stage/mbql" :source-table [db-name "PUBLIC" "ORDERS"]}]}])
            metric-query   (fn [metric-eid]
                             (assoc-in orders-query [:stages 0 :aggregation] [["metric" {} metric-eid]]))
            construct      (fn [metabot profile-id q]
                             (as-metabot metabot profile-id #(construct/execute-representations-query q)))
            accepted?      (fn [q] (some? (:structured-output (construct metabot :internal q))))]
        (testing "a raw table is rejected for a curated-only Metabot"
          (is (rejected? metabot :internal orders-query)))
        (testing "a raw table is queryable without a restricted Metabot, and for the nlq profile"
          (is (some? (:structured-output (construct nil nil orders-query))))
          (is (some? (:structured-output (construct metabot :nlq orders-query)))))
        (testing "a curated table is queryable"
          (with-published-final-table (mt/id :orders)
            (is (accepted? orders-query))
            (testing "along with the related tables it exposes, joined implicitly"
              (is (accepted? joined-query)))
            (testing "and the metrics defined on it, curated or not"
              (is (accepted? (metric-query plain-metric-eid)))
              (testing "as long as everything the metric's definition reads is curated or covered"
                (is (accepted? (metric-query related-join-metric-eid)))
                (is (rejected? metabot :internal (metric-query unrelated-join-metric-eid))))
              (testing "including a metric built on another uncurated metric over the curated table"
                (is (accepted? (metric-query nested-metric-eid)))))
            (testing "but a related table is still not a source of its own"
              (is (rejected? metabot :internal products-query))
              (testing "even when joined to the curated table"
                (is (rejected? metabot :internal products-joined-query))))))
        (testing "an uncurated metric defined on a curated model is accepted"
          (is (accepted? (assoc-in (query {:source-card verified-eid}) [:stages 0 :aggregation]
                                   [["metric" {} model-metric-eid]]))))
        (testing "a curated metric covers the raw table it's defined on, and that table's related tables"
          (is (accepted? (metric-query verified-metric-eid)))
          (is (accepted? (assoc-in (metric-query verified-metric-eid) [:stages 0 :breakout]
                                   (get-in joined-query [:stages 0 :breakout])))))
        (testing "an uncurated metric on a raw table is rejected"
          (is (rejected? metabot :internal (metric-query plain-metric-eid))))
        (testing "read_resource and construct_notebook_query agree on metrics over a raw table"
          (testing "a plain metric next to the verified one is rejected on both sides"
            (is (rejected? metabot :internal
                           (assoc-in orders-query [:stages 0 :aggregation]
                                     [["metric" {} verified-metric-eid] ["metric" {} plain-metric-eid]])))
            (is (denied? (first (read-uris metabot :internal (str "metabase://metric/" plain-metric))))))
          (testing "a plain metric built on the verified metric is accepted on both sides"
            (is (accepted? (metric-query nested-on-verified-eid)))
            (is (not (denied? (first (read-uris metabot :internal
                                                (str "metabase://metric/" nested-on-verified))))))))
        (testing "a table a curated metric only joins is not a source of its own"
          (is (rejected? metabot :internal
                         (assoc-in (query {:source-table [db-name "PUBLIC" "REVIEWS"]}) [:stages 0 :aggregation]
                                   [["metric" {} verified-join-metric-eid]]))))
        (testing "a table a curated metric joins widens coverage no further: PRODUCTS is one hop from ORDERS, so a
                  breakout on it passes, but REVIEWS' own FK targets don't become joinable through the metric"
          (is (accepted? (assoc-in (metric-query verified-join-metric-eid) [:stages 0 :breakout]
                                   (get-in joined-query [:stages 0 :breakout])))))
        (testing "source cards must be curated"
          (is (accepted? (query {:source-card verified-eid})))
          (is (rejected? metabot :internal (query {:source-card plain-eid}))))))))

(deftest construct-query-coarse-gate-runs-before-repair-test
  (testing "a query on a raw table with a column that doesn't exist is refused as uncurated, before repair can list
            the table's columns"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (let [db-name (db-name)
              q       {:lib/type "mbql/query"
                       :stages   [{:lib/type     "mbql.stage/mbql"
                                   :source-table [db-name "PUBLIC" "PRODUCTS"]
                                   :breakout     [["field" {} [db-name "PUBLIC" "PRODUCTS" "NO_SUCH_COLUMN"]]]}]}]
          (is (rejected? metabot :internal q))
          (testing "(the unrestricted Metabot gets the column error)"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?i)column|field"
                                  (as-metabot nil nil #(construct/execute-representations-query q))))))))))

(deftest measures-and-segments-follow-their-tables-test
  (testing "a measure or segment is usable only when its table and the tables its definition reads are curated or
            covered"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [mp            (mt/metadata-provider)
            reviews-count (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :reviews))) (lib/count))
            orders-count  (count-metric-query (orders-query))]
        (mt/with-temp [:model/Measure {raw-measure :id} {:name "reviews count"
                                                         :definition reviews-count}
                       :model/Measure {orders-measure :id} {:name "orders count"
                                                            :definition orders-count}
                       :model/Segment {raw-segment :id}
                       {:name       "rated"
                        :definition (lib/filter (lib/query mp (lib.metadata/table mp (mt/id :reviews)))
                                                (lib/> (lib.metadata/field mp (mt/id :reviews :rating)) 3))}]
          (with-published-final-table (mt/id :orders)
            (let [on-orders (fn [aggregation]
                              (lib/query mp {:database (mt/id)
                                             :type     :query
                                             :query    {:source-table (mt/id :orders)
                                                        :aggregation  [aggregation]}}))]
              (is (= [] (curation/uncurated-query-sources (on-orders [:measure orders-measure]))))
              (is (= [[:measure raw-measure]] (curation/uncurated-query-sources (on-orders [:measure raw-measure]))))
              (is (= [[:measure Integer/MAX_VALUE]]
                     (curation/uncurated-query-sources (on-orders [:measure Integer/MAX_VALUE])))
                  "a missing measure fails closed")
              (is (= [[:segment raw-segment]]
                     (curation/uncurated-query-sources
                      (lib/query mp {:database (mt/id)
                                     :type     :query
                                     :query    {:source-table (mt/id :orders)
                                                :filter       [:segment raw-segment]}})))))))))))

(deftest run-query-viewed-question-test
  (testing "run_query reads a saved question the user is viewing only when read_resource would"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {verified :id} {:dataset_query (count-metric-query (orders-query))}
                     :model/Card {plain :id} {:dataset_query (count-metric-query (orders-query))}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}
                     :model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :crowberto)}]
        (verify-card! verified)
        (let [run (fn [card-id]
                    (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
                      (as-metabot metabot :internal
                                  #(binding [tools.shared/*memory-atom*
                                             (atom {:conversation-id conversation-id
                                                    :state           {:queries {}}
                                                    :context         {:user_is_viewing [{:type "question"
                                                                                         :id   card-id}]}})]
                                     (tools/handle run-query/run-query-tool {:query_id (str card-id)} nil)))))]
          (is (str/includes? (:output (run verified)) "Count"))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content" (run plain))))))))

(deftest id-taking-tools-curated-only-test
  (with-slack
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {plain :id} {:dataset_query (orders-query)}
                     :model/Dashboard {plain-dash :id} {}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (as-metabot metabot :internal
                    (fn []
                      (testing "create_autogenerated_dashboard"
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                              (call autogen/create-autogenerated-dashboard-tool
                                                    {:source {:table_id (mt/id :orders)}})))
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                              (call autogen/create-autogenerated-dashboard-tool
                                                    {:source {:report_id plain}}))))
                      (testing "static_viz"
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                              (call static-viz/static-viz-tool {:entity_id plain}))))
                      (testing "create_alert"
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                              (call create-alert/create-alert-tool
                                                    {:card_id        plain
                                                     :send_condition "has_result"
                                                     :schedule       {:frequency "daily" :hour 9}}
                                                    (slack-ctx)))))
                      (testing "create_dashboard_subscription"
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                              (call subscriptions/create-dashboard-subscription-tool
                                                    {:dashboard_id  plain-dash
                                                     :slack_channel "#general"
                                                     :schedule      {:frequency "daily" :hour 9}}))))))))))

(deftest read-resource-curated-check-ordering-test
  (testing "the curation check runs after the entity's existence and read checks, but before its handler"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (testing "a missing table reads as missing, not as uncurated"
          (let [[resource] (read-uris metabot :internal "metabase://table/2147483647")]
            (is (some? (:error resource)))
            (is (not (denied? resource)))))
        (testing "a missing transform reads as missing, not as uncurated"
          (let [[resource] (read-uris metabot :internal "metabase://transform/2147483647")]
            (is (some? (:error resource)))
            (is (not (denied? resource)))))
        (testing "a card on a routing destination database reads as missing, not as uncurated"
          (mt/with-temp [:model/Database {router-id :id}      {}
                         :model/Database {destination-id :id} {:router_database_id router-id}
                         :model/Card     {card-id :id}        {:type :model :database_id destination-id}]
            (let [[resource] (read-uris metabot :internal (str "metabase://model/" card-id))]
              (is (some? (:error resource)))
              (is (not (denied? resource))))))
        (testing "a denied URI does none of its handler's work (field values and fingerprints aren't computed)"
          (mt/with-dynamic-fn-redefs [field-stats/field-values
                                      (fn [& _] (throw (ex-info "handler ran for a denied URI" {})))]
            (let [uri (str "metabase://table/" (mt/id :orders) "/fields/" (mt/id :orders :total))]
              (is (denied? (first (read-uris metabot :internal uri)))))))))
    (testing "an unreadable table doesn't reveal whether it's curated"
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Table {published :id} {:db_id db-id :name "hidden_published" :active true
                                                   :data_layer :final}
                     :model/TableUserSettings _ {:table_id published :is_published true}
                     :model/Table {raw :id} {:db_id db-id :name "hidden_raw" :active true}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (mt/with-no-data-perms-for-all-users!
          (mt/with-current-user (mt/user->id :rasta)
            (let [errors (mapv #(:error (first (read-uris metabot :internal (str "metabase://table/" %))))
                               [published raw])]
              (is (every? some? errors))
              (is (not-any? #(str/includes? % "only uses curated content") errors))
              (is (every? #(str/includes? % "was not found") errors)))))))))

(deftest read-resource-curated-action-uri-test
  (testing "an action dashcard keeps its backing model's uri only when that model is curated"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Collection {official :id} {:authority_level "official"}]
        (mt/with-actions [{model-id :id} {:type :model :dataset_query (orders-query)}
                          {:keys [action-id]} {:type :query :visualization_settings {}}]
          (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id official}
                         :model/DashboardCard _ {:dashboard_id dash-id :card_id model-id :action_id action-id
                                                 :row 0 :col 0 :size_x 4 :size_y 1
                                                 :visualization_settings {:button.label "Create Row"}}
                         :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
            (let [action-uris (fn []
                                (into []
                                      (keep :uri)
                                      (get-in (first (read-uris metabot :internal
                                                                (str "metabase://dashboard/" dash-id "/items")))
                                              [:content :structured-output :items])))]
              (is (= [] (action-uris)))
              (verify-card! model-id)
              (is (= [(str "metabase://model/" model-id)] (action-uris))))))))))

(deftest metadata-tools-curated-only-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Metabot metabot {:name "curated metabot" :use_verified_content true}
                   :model/Card {plain-metric :id} {:type :metric :name "plain metric"
                                                   :dataset_query (count-metric-query (orders-query))}]
      (as-metabot metabot :internal
                  (fn []
                    (testing "list_available_fields reports uncurated tables as errors"
                      (is (some #(str/includes? % "only uses curated content")
                                (metadata-errors (fields-args :table_ids [(mt/id :orders)])))))
                    (testing "get_field_values rejects uncurated tables"
                      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                            (call metadata-tools/get-field-values-tool
                                                  {:data_source "table"
                                                   :source_id   (mt/id :orders)
                                                   :field_id    (mt/id :orders :total)}))))
                    (testing "curated tables are readable"
                      (with-published-final-table (mt/id :orders)
                        (is (=? {:structured-output {:tables [{:id (mt/id :orders)}]}}
                                (call metadata-tools/list-available-fields-tool (fields-args :table_ids [(mt/id :orders)]))))
                        (testing "and so are the metrics defined on them"
                          (is (=? {:structured-output {:metrics [{:id plain-metric}]}}
                                  (call metadata-tools/list-available-fields-tool (fields-args :metric_ids [plain-metric])))))
                        (is (some? (call metadata-tools/get-field-values-tool
                                         {:data_source "table"
                                          :source_id   (mt/id :orders)
                                          :field_id    (mt/id :orders :total)}))))))))))

(def ^:private curated-probe-tool
  "A tool that reports whether the session it runs in is restricted to curated content."
  (reify tools/Tool
    (declaration [_] {:name "curated_probe" :description "Reports the session's curation verdict."
                      :args [:map {:closed true}]})
    (handle [_ _args _ctx] {:output (str (tools.shared/curated-only?))})))

(deftest runtime-binds-the-curated-only-verdict-test
  (testing "the tool runtime binds the session's Metabot and profile, from which curated-only? is derived"
    (mt/with-temp [:model/Metabot curated {:name "curated metabot" :use_verified_content true}
                   :model/Metabot open    {:name "open metabot" :use_verified_content false}]
      (let [entries (tools/entries [curated-probe-tool])
            probe   (fn [metabot profile-id]
                      (binding [scope/*current-user-scope* #{"agent:content:read"}]
                        (:output (tools.runtime/invoke entries
                                                       {:profile-id profile-id
                                                        :metabot    metabot
                                                        :tool-names #{"curated_probe"}
                                                        :user-scope api-scope/unrestricted}
                                                       "curated_probe" {}))))]
        (is (false? (tools.shared/curated-only?)) "unbound outside a session")
        (is (= "true" (probe curated :internal)))
        (is (= "false" (probe curated :nlq)) "the nlq profile is exempt")
        (is (= "false" (probe curated :nlq-fallback)))
        (is (= "false" (probe curated :sql)) "the SQL editor's profile writes SQL, which is outside the rule")
        (is (= "false" (probe open :internal)))
        (is (= "false" (probe nil :internal)))))))

(deftest construct-coarse-gate-runs-before-repair-test
  (testing "the gate before repair rejects an uncurated source whatever else the query names, so repair never lists
            its columns: an unusable metric, a metric reference without options, or a joined uncurated card"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card {raw-metric-eid :entity_id} {:type          :metric
                                                                :name          "raw orders count"
                                                                :dataset_query (count-metric-query (orders-query))}
                       :model/Card {verified-metric-eid :entity_id verified-metric :id}
                       {:type :metric :name "verified orders count" :dataset_query (count-metric-query (orders-query))}
                       :model/Card {plain-model-eid :entity_id} {:type          :model
                                                                 :name          "plain products model"
                                                                 :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :products)))}
                       :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
          (verify-card! verified-metric)
          (let [db-name   (db-name)
                error-of  (fn [q]
                            (try
                              (as-metabot metabot :internal #(construct/execute-representations-query q))
                              nil
                              (catch clojure.lang.ExceptionInfo e
                                (ex-data e))))
                bad-field ["field" {} [db-name "PUBLIC" "ORDERS" "NO_SUCH_COLUMN"]]
                query     (fn [stage]
                            {:lib/type "mbql/query"
                             :stages   [(merge {:lib/type "mbql.stage/mbql" :source-table [db-name "PUBLIC" "ORDERS"]}
                                               stage)]})]
            (testing "a metric this Metabot may not use doesn't authorize its table: rejected before repair"
              (is (= :uncurated-source
                     (:error (error-of (query {:aggregation [["metric" {} raw-metric-eid]] :breakout [bad-field]}))))))
            (testing "a metric reference without its options map is read the same way"
              (is (= :uncurated-source
                     (:error (error-of (query {:aggregation [["metric" raw-metric-eid]] :breakout [bad-field]}))))))
            (testing "a curated metric authorizes its own table as the source, so the query reaches repair"
              (is (= :unknown-field
                     (:error (error-of (query {:aggregation [["metric" {} verified-metric-eid]] :breakout [bad-field]}))))))
            (testing "a joined uncurated card is rejected before repair, even under a curated source"
              (with-published-final-table (mt/id :orders)
                (is (= :uncurated-source
                       (:error (error-of
                                (query {:aggregation [["count" {}]]
                                        :joins       [{:lib/type   "mbql/join"
                                                       :fields     "all"
                                                       :strategy   "left-join"
                                                       :alias      "P"
                                                       :conditions [["=" {}
                                                                     ["field" {} [db-name "PUBLIC" "ORDERS" "PRODUCT_ID"]]
                                                                     ["field" {:join-alias "P"} ["card" plain-model-eid "NO_SUCH"]]]]
                                                       :stages     [{:lib/type "mbql.stage/mbql" :source-card plain-model-eid}]}]})))))))
            (testing "each uncurated entity is listed once"
              (is (= [["table" (mt/id :orders)]]
                     (:uncurated (error-of (query {:breakout [bad-field]}))))))))))))

(deftest null-schema-fill-in-prefers-curated-tables-test
  (testing "under curated-only, a null schema resolves among the curated tables by that name when there are any"
    (mt/with-temp [:model/Database db {:name           (str "Analytics " (random-uuid))
                                       :engine         :h2
                                       :default_schema "raw"}
                   :model/Table    _  {:name "orders" :schema "raw" :db_id (:id db)}
                   :model/Table    _  {:name "orders" :schema "clean" :db_id (:id db)
                                       :data_authority :authoritative}
                   :model/Table    _  {:name "events" :schema "raw" :db_id (:id db)}
                   :model/Table    _  {:name "events" :schema "staging" :db_id (:id db)}]
      (let [db-name   (:name db)
            construct (fn [metabot table-name]
                        (try
                          (-> (as-metabot metabot :internal
                                          #(construct/execute-representations-query
                                            {:lib/type "mbql/query"
                                             :stages   [{:lib/type     "mbql.stage/mbql"
                                                         :source-table [db-name nil table-name]
                                                         :aggregation  [["count" {}]]}]}))
                              (get-in [:structured-output :query-json "stages" 0 "source-table"]))
                          (catch clojure.lang.ExceptionInfo e
                            (:error (ex-data e)))))
            curated   {:use_verified_content true}]
        (is (= {:curated-only [db-name "clean" "orders"]
                :unrestricted [db-name "raw" "orders"]
                ;; Neither events table is curated, so the default schema is picked and the gate refuses it.
                :none-curated :uncurated-source}
               (mt/with-current-user (mt/user->id :crowberto)
                 {:curated-only (construct curated "orders")
                  :unrestricted (construct nil "orders")
                  :none-curated (construct curated "events")})))))))

(deftest construct-coarse-gate-agrees-with-the-full-rule-test
  (testing "the gate before repair and the rule after resolve share one coverage computation: a table the full rule
            denies is refused before repair can list its columns"
    ;; A curated metric on REVIEWS joins a model over ORDERS. One FK hop from REVIEWS reaches PRODUCTS only; the
    ;; model's result columns reach PEOPLE. The rule covers the metric's primary source and one hop from it, and the
    ;; joined model without a hop, so PEOPLE is not covered. A coarse set that hopped from every table or card the
    ;; definition reads would pass PEOPLE to repair, whose error names PEOPLE's columns.
    (mt/with-current-user (mt/user->id :crowberto)
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card {model-id :id} {:type          :model
                                                   :name          "orders model"
                                                   :dataset_query (orders-query)}
                       :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
          (let [reviews    (lib/query mp (lib.metadata/table mp (mt/id :reviews)))
                definition (-> reviews
                               (lib/join (lib/join-clause (lib.metadata/card mp model-id)
                                                          [(lib/= (lib.metadata/field mp (mt/id :reviews :product_id))
                                                                  (lib/with-join-alias
                                                                   (lib.metadata/field mp (mt/id :orders :product_id))
                                                                   "orders model"))]))
                               (lib/aggregate (lib/count)))]
            (mt/with-temp [:model/Card {metric-id :id metric-eid :entity_id} {:type          :metric
                                                                              :name          "reviews count"
                                                                              :dataset_query definition}]
              (verify-card! metric-id)
              (with-published-final-table (mt/id :reviews)
                (let [db     (db-name)
                      people (fn [column] ["field" {:join-alias "J"} [db "PUBLIC" "PEOPLE" column]])
                      query  {:lib/type "mbql/query"
                              :stages   [{:lib/type     "mbql.stage/mbql"
                                          :source-table [db "PUBLIC" "REVIEWS"]
                                          :aggregation  [["metric" {} metric-eid]]
                                          :breakout     [(people "NO_SUCH_COLUMN")]
                                          :joins        [{:lib/type   "mbql/join"
                                                          :fields     "all"
                                                          :strategy   "left-join"
                                                          :alias      "J"
                                                          :conditions [["=" {} ["field" {} [db "PUBLIC" "REVIEWS" "ID"]]
                                                                        (people "ID")]]
                                                          :stages     [{:lib/type     "mbql.stage/mbql"
                                                                        :source-table [db "PUBLIC" "PEOPLE"]}]}]}]}
                      result (try
                               (as-metabot metabot :internal #(construct/execute-representations-query query))
                               (catch clojure.lang.ExceptionInfo e
                                 (ex-data e)))]
                  (is (= :uncurated-source (:error result)) (pr-str (select-keys result [:error :message])))
                  (is (= [["table" (mt/id :people)]] (:uncurated result))))))))))))

(deftest run-query-conversation-query-curated-only-test
  (testing "run_query and create_autogenerated_dashboard judge a query the conversation holds, which may come from the
            user's viewing context unjudged"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Metabot metabot {:name "curated metabot" :use_verified_content true}
                     :model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :crowberto)}]
        (let [orders-count {:database (mt/id)
                            :type     :query
                            :query    {:source-table (mt/id :orders) :aggregation [[:count]]}}
              with-query   (fn [f]
                             (as-metabot metabot :internal
                                         #(binding [tools.shared/*memory-atom* (atom {:conversation-id conversation-id
                                                                                      :state           {:queries {"adhoc" orders-count}}
                                                                                      :context         {}})]
                                            (f))))
              run          (fn []
                             (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
                               (with-query #(tools/handle run-query/run-query-tool {:query_id "adhoc"} nil))))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content" (run)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                (with-query #(call autogen/create-autogenerated-dashboard-tool {:source {:query_id "adhoc"}}))))
          (with-published-final-table (mt/id :orders)
            (is (str/includes? (:output (run)) "Count"))))))))

(deftest run-dashboard-card-curated-only-test
  (testing "run_dashboard_card doesn't find the dashcard of an uncurated question for a curated-only Metabot"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Collection          {official :id}        {:authority_level "official"}
                     :model/Card                {plain-id :id}        {:dataset_query (count-metric-query (orders-query))}
                     :model/Card                {curated-id :id}      {:collection_id official
                                                                       :dataset_query (count-metric-query (orders-query))}
                     :model/Dashboard           {dashboard-id :id}    {}
                     :model/DashboardCard       {plain-dc :id}        {:dashboard_id dashboard-id, :card_id plain-id}
                     :model/DashboardCard       {curated-dc :id}      {:dashboard_id dashboard-id, :card_id curated-id}
                     :model/Metabot             metabot               {:name "curated metabot" :use_verified_content true}
                     :model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :crowberto)}]
        (let [run (fn [dashcard-id]
                    (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
                      (as-metabot metabot :internal
                                  #(binding [tools.shared/*memory-atom*
                                             (atom {:conversation-id conversation-id
                                                    :context         {:user_is_viewing [{:type "dashboard"
                                                                                         :id   dashboard-id}]}})]
                                     (tools/handle dashboard-card/run-dashboard-card-tool
                                                   {:dashcard_id dashcard-id}
                                                   nil)))))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                (re-pattern (str "Dashcard " plain-dc " was not found on dashboard " dashboard-id))
                                (run plain-dc)))
          (testing "but runs the dashcard of a curated question"
            (is (=? {:structured-output {:dashcard-id curated-dc, :card-id curated-id}}
                    (run curated-dc)))))))))

(deftest conversation-query-rule-runs-before-permissions-test
  (testing "the curation rule judges a conversation query before the query processor checks permissions: an
            uncurated table the user may not query gets the curation refusal, a curated one the permission error"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {published :id} {:db_id db-id :name "hidden_published" :active true
                                                 :data_layer :final}
                   :model/TableUserSettings _ {:table_id published :is_published true}
                   :model/Table {raw :id} {:db_id db-id :name "hidden_raw" :active true}
                   :model/Field _ {:table_id published :name "A" :base_type :type/Integer}
                   :model/Field _ {:table_id raw :name "A" :base_type :type/Integer}
                   :model/Metabot metabot {:name "curated metabot" :use_verified_content true}
                   :model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :rasta)}]
      (mt/with-no-data-perms-for-all-users!
        (mt/with-current-user (mt/user->id :rasta)
          (let [run (fn [table-id]
                      (as-metabot metabot :internal
                                  #(binding [tools.shared/*memory-atom*
                                             (atom {:conversation-id conversation-id
                                                    :state           {:queries {"adhoc" {:database db-id
                                                                                         :type     :query
                                                                                         :query    {:source-table
                                                                                                    table-id}}}}
                                                    :context         {}})]
                                     (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
                                       (try
                                         (:output (tools/handle run-query/run-query-tool {:query_id "adhoc"} nil))
                                         (catch clojure.lang.ExceptionInfo e
                                           (ex-message e)))))))]
            (is (str/includes? (run raw) "only uses curated content"))
            (let [answer (run published)]
              (is (not (str/includes? answer "only uses curated content")))
              (is (re-find #"(?i)permission" answer)))))))))

(deftest library-table-read-grant-comes-from-user-settings-test
  ;; the Library grant exists only on EE
  (when config/ee-available?
    (testing "a table published through the Data Studio keeps its published flag in its user settings, and the read
            check sees it: a user with no query permission reads it through its Library collection"
      (mt/with-model-cleanup [:model/Collection]
        (let [[{lib :id}] (collection/create-collections! [{:type "library-data" :name "data library"}])]
          (mt/with-temp [:model/Table {table-id :id :as table} {:db_id      (mt/id)
                                                                :name       "published_by_settings"
                                                                :schema     "LIBRARY_SCHEMA"
                                                                :active     true
                                                                :data_layer :final}
                         :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
            (table-user-settings/upsert-table-user-settings! table {:is_published true :collection_id lib})
            (mt/with-no-data-perms-for-all-users!
              (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
              (mt/with-current-user (mt/user->id :rasta)
                (let [[resource] (read-uris metabot :internal (str "metabase://table/" table-id))]
                  (is (nil? (:error resource)) (:error resource))
                  (is (= table-id (get-in resource [:content :structured-output :id]))))
                (testing "and the listings, which keep the tables and schemas the user can read"
                  (let [items (fn [uri]
                                (let [[resource] (read-uris metabot :internal uri)]
                                  (is (nil? (:error resource)) (:error resource))
                                  (into #{} (map :name) (get-in resource [:content :structured-output :items]))))
                        db    (str "metabase://database/" (mt/id))]
                    (is (contains? (items (str db "/tables")) "published_by_settings"))
                    (is (contains? (items (str db "/schemas")) "LIBRARY_SCHEMA"))
                    (is (contains? (items (str db "/schemas/LIBRARY_SCHEMA/tables")) "published_by_settings"))))))))))))

(deftest check-curated-query-native-stages-test
  (testing "a native stage is left to the SQL gates and the structured stages around it are judged: a native join
            does not exempt the query, and what a native stage's template tags name is not judged"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {sql-card :id} {:dataset_query (mt/native-query {:query "SELECT 1 AS X"})}]
        (let [mp          (mt/metadata-provider)
              orders      (orders-query)
              order-id    (lib.metadata/field mp (mt/id :orders :id))
              native-join {:lib/type   :mbql/join
                           :alias      "N"
                           :strategy   :left-join
                           :conditions [(lib/= order-id order-id)]
                           :stages     [{:lib/type :mbql.stage/native :native "SELECT 1 AS ID"}]}
              joined      (assoc-in orders [:stages 0 :joins] [native-join])
              sql         (lib/native-query mp "SELECT 1")
              tagged      (-> (lib/native-query mp (str "SELECT * FROM {{#" sql-card "}}"))
                              (lib/with-template-tags {(str "#" sql-card) {:type         :card
                                                                           :name         (str "#" sql-card)
                                                                           :display-name (str "#" sql-card)
                                                                           :card-id      sql-card
                                                                           :id           (str (random-uuid))}}))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                (curation/check-curated-query! "q" joined))
              "raw ORDERS is judged although the query holds a native join")
          (with-published-final-table (mt/id :orders)
            (is (nil? (curation/check-curated-query! "q" joined)) "curated ORDERS passes"))
          (is (nil? (curation/check-curated-query! "q" sql)) "SQL names nothing to judge")
          (is (nil? (curation/check-curated-query! "q" tagged))
              "a saved question a SQL template tag names is the SQL gates' business"))))))

(deftest run-query-judges-a-notebook-over-a-metabot-sql-question-test
  (testing "a notebook query the viewing context holds over a SQL question Metabot saved is judged like any other,
            while SQL the query holds itself is left to the SQL gates"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Metabot metabot {:name "curated metabot" :use_verified_content true}
                     :model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :crowberto)}
                     :model/Card {sql-card :id} {:dataset_query           (mt/native-query {:query "SELECT 1 AS X"})
                                                 :metabot_conversation_id conversation-id}]
        (let [mp        (mt/metadata-provider)
              over-card (lib/query mp (lib.metadata/card mp sql-card))
              run       (fn [query]
                          (mt/with-temporary-setting-values [metabot-query-execution-enabled? true
                                                             metabot-sql-execution-enabled?   true]
                            (as-metabot metabot :internal
                                        #(binding [tools.shared/*memory-atom*
                                                   (atom {:conversation-id conversation-id
                                                          :state           {:queries {"q" query}}
                                                          :context         {}})
                                                   scope/*current-user-metabot-permissions* scope/all-yes-permissions
                                                   scope/*current-user-scope*
                                                   (scope/user-metabot-perms->scopes scope/all-yes-permissions)]
                                           (tools/handle run-query/run-query-tool {:query_id "q"} nil)))))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content" (run over-card)))
          (testing "inline SQL isn't judged here"
            (is (not (str/includes? (:output (run (mt/native-query {:query "SELECT 1 AS X"}))) "curated")))))))))

(deftest trashed-measures-fail-closed-test
  (testing "a measure in the trash is never curated"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [orders-count (lib/aggregate (orders-query) (lib/count))]
        (mt/with-temp [:model/Measure {live :id} {:name "orders count"
                                                  :definition orders-count}
                       :model/Measure {trashed :id} {:name "trashed orders count"
                                                     :archived true :definition orders-count}
                       :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
          (with-published-final-table (mt/id :orders)
            (is (true? (curation/measure-or-segment-curated? :measure live)))
            (is (not (curation/measure-or-segment-curated? :measure trashed)))
            (is (denied? (first (read-uris metabot :internal (str "metabase://measure/" trashed)))))))))))

(deftest trashed-measure-fails-closed-on-the-query-path-test
  (testing "a query using a measure in the trash is refused, as a read of that measure is"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [orders-count (lib/aggregate (orders-query) (lib/count))]
        (mt/with-temp [:model/Measure {live :id} {:name "orders count"
                                                  :definition orders-count}
                       :model/Measure {trashed :id} {:name "trashed orders count"
                                                     :archived true :definition orders-count}
                       :model/Metabot metabot {:name "curated metabot" :use_verified_content true}
                       :model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :crowberto)}]
          (with-published-final-table (mt/id :orders)
            (let [using (fn [measure-id]
                          (assoc-in (orders-query) [:stages 0 :aggregation]
                                    [[:measure {:lib/uuid (str (random-uuid))} measure-id]]))
                  run   (fn [query]
                          (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
                            (as-metabot metabot :internal
                                        #(binding [tools.shared/*memory-atom*
                                                   (atom {:conversation-id conversation-id
                                                          :state           {:queries {"q" query}}
                                                          :context         {}})]
                                           (tools/handle run-query/run-query-tool {:query_id "q"} nil)))))]
              (is (= [] (curation/uncurated-query-sources (using live))))
              (is (= [[:measure trashed]] (curation/uncurated-query-sources (using trashed))))
              (is (nil? (curation/check-curated-query! "q" (using live))))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                    (curation/check-curated-query! "q" (using trashed))))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content" (run (using trashed)))
                  "run_query refuses it, which the query processor would not"))))))))

(deftest unreadable-entities-answer-the-same-whether-curated-test
  (testing "for a user who can't read the entity, every gated path answers as it would unrestricted, the same for a
            curated and an uncurated entity, so no answer reveals curation"
    (with-slack
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {official :id} {:name "official" :authority_level "official"}
                       :model/Collection {plain :id} {:name "plain"}
                       :model/Card {curated-card :id curated-eid :entity_id}
                       {:collection_id official :type :model :name "official model" :dataset_query (orders-query)}
                       :model/Card {plain-card :id plain-eid :entity_id}
                       {:collection_id plain :type :model :name "plain model" :dataset_query (orders-query)}
                       :model/Dashboard {curated-dash :id} {:collection_id official}
                       :model/Dashboard {plain-dash :id} {:collection_id plain}
                       :model/Metabot metabot {:name "curated metabot" :use_verified_content true}
                       :model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :rasta)}]
          (mt/with-current-user (mt/user->id :rasta)
            (let [answer    (fn [id f]
                              (-> (try
                                    (let [r (as-metabot metabot :internal #(f id))]
                                      (or (:output r) (:error r) (pr-str (dissoc r :structured-output))))
                                    (catch Exception e
                                      (ex-message e)))
                                  (str/replace (str id) "<ID>")))
                  same?     (fn [label f curated-id plain-id]
                              (let [a (answer curated-id f)
                                    b (answer plain-id f)]
                                (testing label
                                  (is (= a b))
                                  (is (not (str/includes? a "only uses curated content")) a))))
                  run-query (fn [id]
                              (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
                                (binding [tools.shared/*memory-atom* (atom {:conversation-id conversation-id
                                                                            :state           {:queries {}}
                                                                            :context         {}})]
                                  (tools/handle run-query/run-query-tool {:query_id (str id)} nil))))]
              (same? "static_viz" #(call static-viz/static-viz-tool {:entity_id %}) curated-card plain-card)
              (same? "create_alert" #(call create-alert/create-alert-tool {:card_id        %
                                                                           :send_condition "has_result"
                                                                           :schedule       {:frequency "daily" :hour 9}}
                                           (slack-ctx))
                     curated-card plain-card)
              (same? "create_dashboard_subscription"
                     #(call subscriptions/create-dashboard-subscription-tool {:dashboard_id  %
                                                                              :slack_channel "#general"
                                                                              :schedule      {:frequency "daily" :hour 9}})
                     curated-dash plain-dash)
              (same? "create_autogenerated_dashboard"
                     #(call autogen/create-autogenerated-dashboard-tool {:source {:model_id %}}) curated-card plain-card)
              (same? "run_query" run-query curated-card plain-card)
              (same? "get_field_values" #(call metadata-tools/get-field-values-tool {:data_source "model"
                                                                                     :source_id   %
                                                                                     :field_id    (mt/id :orders :total)})
                     curated-card plain-card)
              (same? "list_available_fields" #(call metadata-tools/list-available-fields-tool {:table_ids  []
                                                                                               :model_ids  [%]
                                                                                               :metric_ids []})
                     curated-card plain-card)
              (same? "read_resource" (fn [id] (first (read-uris metabot :internal (str "metabase://model/" id))))
                     curated-card plain-card)
              (same? "construct_notebook_query"
                     #(construct/execute-representations-query {:lib/type "mbql/query"
                                                                :stages   [{:lib/type "mbql.stage/mbql" :source-card %}]})
                     curated-eid plain-eid))))))))

(deftest unreadable-entities-in-listings-answer-the-same-whether-curated-test
  ;; the user reads the published table through the Library grant, which exists only on EE
  (when config/ee-available?
    (testing "a listing under curated-only judges only what the user can read, so its membership reveals nothing about
            the curation of an entity they cannot read"
      (testing "the schema listing and a model's sources, with tables the user cannot read"
        (mt/with-model-cleanup [:model/Collection]
          (let [[{official :id}] (collection/create-collections! [{:name "official" :authority_level "official"}])]
            (mt/with-temp [:model/Database {db-id :id} {}
                           :model/Table {published :id} {:db_id db-id :schema "A" :name "a_published" :active true
                                                         :data_layer :final}
                           :model/TableUserSettings _ {:table_id published :is_published true}
                           :model/Table {raw :id} {:db_id db-id :schema "B" :name "b_raw" :active true}
                           :model/Field _ {:table_id published :name "X" :base_type :type/Integer}
                           :model/Field _ {:table_id raw :name "X" :base_type :type/Integer}
                           :model/Card {over-published :id} {:collection_id official :type :model :name "over published"
                                                             :database_id db-id :table_id published
                                                             :dataset_query {:database db-id :type :query
                                                                             :query {:source-table published}}}
                           :model/Card {over-raw :id} {:collection_id official :type :model :name "over raw"
                                                       :database_id db-id :table_id raw
                                                       :dataset_query {:database db-id :type :query
                                                                       :query {:source-table raw}}}
                           :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
              (mt/with-no-data-perms-for-all-users!
                (mt/with-current-user (mt/user->id :rasta)
                  (let [items (fn [uri]
                                (let [[resource] (read-uris metabot :internal uri)]
                                  (is (nil? (:error resource)) (:error resource))
                                  (get-in resource [:content :structured-output :items])))]
                    (is (empty? (items (str "metabase://database/" db-id "/schemas")))
                        "neither schema is listed: the user can read no table in them")
                    (is (= (map :type (items (str "metabase://model/" over-published "/sources")))
                           (map :type (items (str "metabase://model/" over-raw "/sources"))))
                        "the sources listings of the two models have the same shape"))))))))
      (testing "the metrics embedded in a table's details, with metrics the user cannot read"
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection {official :id} {:name "official" :authority_level "official"}
                         :model/Collection {plain :id} {:name "plain"}
                         :model/Card {curated-metric :id} {:collection_id official :type :metric :name "official count"
                                                           :dataset_query (count-metric-query (orders-query))}
                         :model/Card {plain-metric :id} {:collection_id plain :type :metric :name "plain count"
                                                         :dataset_query (count-metric-query (orders-query))}
                         :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
            (with-published-final-table (mt/id :orders)
              (mt/with-current-user (mt/user->id :rasta)
                (let [[resource] (read-uris metabot :internal (str "metabase://table/" (mt/id :orders)))
                      metric-ids (into #{} (map :id) (get-in resource [:content :structured-output :metrics]))]
                  (is (nil? (:error resource)) (:error resource))
                  (is (not (contains? metric-ids curated-metric)) "an unreadable curated metric is not listed")
                  (is (not (contains? metric-ids plain-metric))))))))))))

(deftest question-named-as-metric-is-refused-by-kind-test
  (testing "the metric path serves only metrics: a curated question named there is refused as the wrong kind, the same
            as for the unrestricted Metabot, and a curated metric keeps its base table, which the rule covers"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [mp      (mt/metadata-provider)
            reviews (lib/query mp (lib.metadata/table mp (mt/id :reviews)))]
        (mt/with-temp [:model/Collection {official :id} {:name "official" :authority_level "official"}
                       :model/Card {question :id} {:collection_id official :name "reviews count"
                                                   :dataset_query (lib/aggregate reviews (lib/count))}
                       :model/Card {metric :id} {:collection_id official :type :metric :name "reviews count metric"
                                                 :dataset_query (lib/aggregate reviews (lib/count))}
                       :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
          (let [read (fn [mb id] (first (read-uris mb :internal (str "metabase://metric/" id))))]
            (is (str/includes? (:error (read metabot question)) "not a metric"))
            (is (= (:error (read nil question)) (:error (read metabot question))))
            (let [resource (read metabot metric)]
              (is (nil? (:error resource)) (:error resource))
              (is (= (mt/id :reviews) (get-in resource [:content :structured-output :base_table_id]))
                  "a metric's base table is its source"))))))))

(deftest curated-metric-over-a-deleted-source-is-marked-unavailable-test
  (testing "a curated metric whose source card was deleted is marked unavailable"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {question :id} {:name "doomed question" :dataset_query (orders-query)}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card {metric :id} {:type          :metric
                                                   :name          "metric on a doomed question"
                                                   :dataset_query (count-metric-query
                                                                   (lib/query mp (lib.metadata/card mp question)))}]
            (verify-card! metric)
            (t2/delete! :model/Card :id question)
            (let [resource (first (read-uris metabot :internal (str "metabase://metric/" metric)))]
              (is (nil? (:error resource)) (:error resource))
              (is (true? (get-in resource [:content :structured-output :source_unavailable]))))))))))

(deftest uncurated-metric-over-an-unreadable-table-fails-closed-test
  ;; the user reads the published table through the Library grant, which exists only on EE
  (when config/ee-available?
    (testing "an uncurated metric the user can read is judged by its definition only when they can query its table: over
            a table they cannot, it is refused whether that table is curated or not, so the answer reveals nothing"
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Table {published :id} {:db_id db-id :name "hidden_published" :active true
                                                   :data_layer :final}
                     :model/TableUserSettings _ {:table_id published :is_published true}
                     :model/Table {raw :id} {:db_id db-id :name "hidden_raw" :active true}
                     :model/Field _ {:table_id published :name "A" :base_type :type/Integer}
                     :model/Field _ {:table_id raw :name "A" :base_type :type/Integer}
                     :model/Card {over-published :id} {:type :metric :name "count over published" :database_id db-id
                                                       :table_id published
                                                       :dataset_query {:database db-id :type :query
                                                                       :query {:source-table published
                                                                               :aggregation  [[:count]]}}}
                     :model/Card {over-raw :id} {:type :metric :name "count over raw" :database_id db-id :table_id raw
                                                 :dataset_query {:database db-id :type :query
                                                                 :query {:source-table raw :aggregation [[:count]]}}}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (mt/with-no-data-perms-for-all-users!
          (mt/with-current-user (mt/user->id :rasta)
            (let [read (fn [id] (first (read-uris metabot :internal (str "metabase://metric/" id))))
                  mask (fn [resource id] (str/replace (str (:error resource)) (str id) "<ID>"))]
              (is (denied? (read over-raw)))
              (is (denied? (read over-published)))
              (is (= (mask (read over-raw) over-raw) (mask (read over-published) over-published))))))))))

(deftest id-taking-tools-missing-id-reads-as-missing-test
  (with-slack
    (testing "a missing id gets the handler's own answer, not a curation verdict"
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
          (as-metabot metabot :internal
                      (fn []
                        (let [missing   2147483647
                              output-of (fn [f]
                                          (try
                                            (:output (f))
                                            (catch clojure.lang.ExceptionInfo e
                                              (ex-message e))))]
                          (doseq [f [#(call autogen/create-autogenerated-dashboard-tool {:source {:report_id missing}})
                                     #(call autogen/create-autogenerated-dashboard-tool {:source {:table_id missing}})
                                     #(call create-alert/create-alert-tool {:card_id        missing
                                                                            :send_condition "has_result"
                                                                            :schedule       {:frequency "daily" :hour 9}}
                                            (slack-ctx))
                                     #(call subscriptions/create-dashboard-subscription-tool {:dashboard_id  missing
                                                                                              :slack_channel "#general"
                                                                                              :schedule      {:frequency "daily" :hour 9}})]]
                            (let [text (output-of f)]
                              (is (string? text))
                              (is (not (str/includes? text "only uses curated content")) text)))))))))))

(deftest explorations-tools-curated-only-test
  (testing "the research catalog tools list and accept only the metrics this Metabot may use"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {raw-metric :id} {:type          :metric
                                                   :name          "zz raw orders count"
                                                   :dataset_query (count-metric-query (orders-query))}
                     :model/Card {verified-metric :id} {:type          :metric
                                                        :name          "zz verified orders count"
                                                        :dataset_query (count-metric-query (orders-query))}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (verify-card! verified-metric)
        (let [ours       #{raw-metric verified-metric}
              metric-ids (fn [metabot profile-id tool args]
                           (set/intersection ours
                                             (into #{}
                                                   (map :id)
                                                   (:metrics (json/decode+kw (:output (as-metabot metabot profile-id #(call tool args))))))))]
          (testing "list_research_metrics"
            (is (= ours (metric-ids nil nil explorations-tools/list-research-metrics-tool {:q "zz"})))
            (is (= #{verified-metric} (metric-ids metabot :internal explorations-tools/list-research-metrics-tool {:q "zz"}))))
          (testing "get_research_candidates by q"
            (is (= ours (metric-ids nil nil explorations-tools/get-research-candidates-tool {:q "zz"})))
            (is (= #{verified-metric} (metric-ids metabot :internal explorations-tools/get-research-candidates-tool {:q "zz"}))))
          (testing "get_research_candidates by id"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                  (as-metabot metabot :internal
                                              #(call explorations-tools/get-research-candidates-tool {:metric_ids [raw-metric]}))))
            (is (= #{verified-metric}
                   (metric-ids metabot :internal explorations-tools/get-research-candidates-tool {:metric_ids [verified-metric]})))))))))

(deftest listings-omit-query-json-curated-only-test
  (testing "under curated-only a card's details omit its definition in list_available_fields, as in read_resource"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {model-id :id} {:type :model :name "verified orders model" :dataset_query (orders-query)}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (verify-card! model-id)
        (let [model-entry (fn [metabot profile-id]
                            (first (get-in (as-metabot metabot profile-id
                                                       #(call metadata-tools/list-available-fields-tool {:table_ids  []
                                                                                                         :model_ids  [model-id]
                                                                                                         :metric_ids []}))
                                           [:structured-output :models])))]
          (is (contains? (model-entry nil nil) :query_json))
          (is (not (contains? (model-entry metabot :internal) :query_json))))))))

(deftest field-values-follow-the-definition-through-cards-test
  (testing "the field-owner rule follows a card's definition through its source cards, trusts no native definition,
            and judges a metric's columns the same way"
    (mt/with-current-user (mt/user->id :crowberto)
      (with-published-final-table (mt/id :orders)
        (let [mp    (mt/metadata-provider)
              total (mt/id :orders :total)]
          (mt/with-temp [:model/Card {base-model :id} {:type :model :name "orders model" :dataset_query (orders-query)}
                         :model/Card {stacked-model :id} {:type          :model
                                                          :name          "model on model"
                                                          :dataset_query (lib/query mp (lib.metadata/card mp base-model))}
                         :model/Card {native-model :id} {:type          :model
                                                         :name          "native model"
                                                         :dataset_query (mt/native-query {:query "SELECT TOTAL FROM ORDERS"})}
                         :model/Card {edited-native :id} {:type          :model
                                                          :name          "edited native model"
                                                          :dataset_query (mt/native-query
                                                                          {:query "SELECT TOTAL FROM ORDERS"})}
                         :model/Card {edited-model :id} {:type :model :name "edited model" :dataset_query (orders-query)}
                         :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
            (t2/update! :model/Card :id native-model
                        {:result_metadata [{:name "TOTAL" :display_name "Total" :base_type :type/Float
                                            :id total :table_id (mt/id :orders)}]})
            (doseq [id [edited-native edited-model]]
              (t2/update! :model/Card :id id
                          {:result_metadata [{:name "RATING" :display_name "Rating" :base_type :type/Integer
                                              :id (mt/id :reviews :rating) :table_id (mt/id :reviews)}]}))
            (doseq [id [base-model stacked-model native-model edited-native edited-model]]
              (verify-card! id))
            (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                        :name          "metric on edited model"
                                                        :dataset_query (count-metric-query
                                                                        (lib/query mp (lib.metadata/card mp edited-model)))}]
              (let [values (fn [source-type source-id field-id]
                             (as-metabot metabot :internal
                                         #(call metadata-tools/get-field-values-tool {:data_source source-type
                                                                                      :source_id   source-id
                                                                                      :field_id    field-id})))]
                (is (some? (get-in (values "model" stacked-model total) [:structured-output :value_metadata]))
                    "a model built on a model reaches the tables its source reads")
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                      (values "model" native-model total))
                    "a native definition names no tables, so none of its columns has a known owner")
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                      (values "model" edited-native (mt/id :reviews :rating)))
                    "a native model's result metadata can point anywhere and is not trusted")
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only uses curated content"
                                      (values "metric" metric-id (mt/id :reviews :rating)))
                    "a metric's columns are judged by its definition, source cards included")))))))))

(deftest measure-reads-follow-their-definitions-test
  (testing "read_resource judges a measure by its table and by the tables its definition reads"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [mp     (mt/metadata-provider)
            orders (lib/query mp (lib.metadata/table mp (mt/id :orders)))
            price  (first (filter #(= (:id %) (mt/id :products :price)) (lib/visible-columns orders)))]
        (mt/with-temp [:model/Measure {raw-measure :id} {:name       "reviews count"
                                                         :definition (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :reviews)))
                                                                                    (lib/count))}
                       :model/Measure {hop-measure :id} {:name       "orders product price"
                                                         :definition (lib/aggregate orders (lib/sum price))}
                       :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
          (with-published-final-table (mt/id :orders)
            (is (denied? (first (read-uris metabot :internal (str "metabase://measure/" raw-measure)))))
            (is (not (denied? (first (read-uris metabot :internal (str "metabase://measure/" hop-measure)))))
                "PRODUCTS is one FK hop from curated ORDERS")
            (is (false? (curation/measure-or-segment-curated? :measure raw-measure)))
            (is (true? (curation/measure-or-segment-curated? :measure hop-measure)))))))))

(defn- adhoc-viewing-context
  "The viewing context of an ad-hoc query on the card `card-id`, rendered for `metabot` under `profile-id`."
  [metabot profile-id card-id]
  (let [mp    (mt/metadata-provider)
        query (lib/query mp (lib.metadata/card mp card-id))]
    (as-metabot metabot profile-id
                #(user-context/format-viewing-context {:user_is_viewing [{:type "adhoc" :query query}]}))))

(deftest viewing-context-source-card-curated-only-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Collection {coll-id :id} {:name "curation test collection"}
                   :model/Card {plain-model :id} {:type :model :name "plain model" :collection_id coll-id
                                                  :dataset_query (orders-query)}
                   :model/Card {verified-model :id} {:type :model :name "verified model" :collection_id coll-id
                                                     :dataset_query (orders-query)}
                   :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
      (verify-card! verified-model)
      (testing "a curated-only Metabot gets no URI for an uncurated source card"
        (let [out (adhoc-viewing-context metabot :internal plain-model)]
          (is (str/includes? out "source-card") "the query text renders")
          (is (not (str/includes? out "Source model")))
          (is (not (str/includes? out (str "metabase://model/" plain-model))))))
      (testing "a curated-only Metabot gets the URI of a curated source card"
        (is (str/includes? (adhoc-viewing-context metabot :internal verified-model)
                           (str "Source model \"verified model\": metabase://model/" verified-model))))
      (testing "an exempt profile gets the URI of an uncurated source card"
        (is (str/includes? (adhoc-viewing-context metabot :sql plain-model)
                           (str "Source model \"plain model\": metabase://model/" plain-model)))))))

(deftest viewing-context-source-metric-curated-only-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {orders-metric :id} {:type :metric :name "orders count"
                                                      :dataset_query (count-metric-query (orders-query))}
                     :model/Card {reviews-metric :id} {:type :metric :name "reviews count"
                                                       :dataset_query (count-metric-query
                                                                       (lib/query mp (lib.metadata/table
                                                                                      mp (mt/id :reviews))))}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (with-published-final-table (mt/id :orders)
          (let [out (fn [metric-id]
                      ;; `lib/query` on a metric card does not make the metric the source card, so build the stage
                      ;; by hand.
                      (let [query {:database (mt/id) :type :query :query {:source-table (str "card__" metric-id)}}]
                        (is (:mp (shared.content-store/query-for-export query true))
                            "the permission check clears the query")
                        (as-metabot metabot :internal
                                    #(user-context/format-viewing-context
                                      {:user_is_viewing [{:type "adhoc" :query query}]}))))]
            (testing "a curated-only Metabot gets the URI of an uncurated metric on a curated table"
              (is (str/includes? (out orders-metric)
                                 (str "Source metric \"orders count\": metabase://metric/" orders-metric))))
            (testing "a curated-only Metabot gets no URI for an uncurated metric on an uncurated table"
              (let [text (out reviews-metric)]
                (is (str/includes? text "source-card") "the query text renders")
                (is (not (str/includes? text "Source metric")))))))))))

(defn- source-card-uris
  "The entity URI and the columns URI that the `Source …` line of a viewing context names, or nil when it has none."
  [viewing-context]
  (some->> (re-find #"Source \w+ \"[^\"]*\": (metabase://\S+) \(read its columns at (metabase://[^)\s]+)\)"
                    viewing-context)
           rest
           vec))

(deftest viewing-context-source-card-uris-read-test
  ;; `resource-card` in `metabase.metabot.agent.user-context` repeats the gates of `read_resource` by hand.
  ;; This test reads the URIs that the line names, so a change on one side only fails here.
  (mt/with-current-user (mt/user->id :crowberto)
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {plain-model :id} {:type :model :name "plain model" :dataset_query (orders-query)}
                     :model/Card {verified-model :id} {:type :model :name "verified model"
                                                       :dataset_query (orders-query)}
                     :model/Card {verified-question :id} {:type :question :name "verified question"
                                                          :dataset_query (orders-query)}
                     :model/Card {orders-metric :id} {:type :metric :name "orders count"
                                                      :dataset_query (count-metric-query (orders-query))}
                     :model/Card {reviews-metric :id} {:type :metric :name "reviews count"
                                                       :dataset_query (count-metric-query
                                                                       (lib/query mp (lib.metadata/table
                                                                                      mp (mt/id :reviews))))}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (verify-card! verified-model)
        (verify-card! verified-question)
        (with-published-final-table (mt/id :orders)
          (doseq [[profile-id card-type card-id line?] [[:internal "model"    verified-model    true]
                                                        [:internal "question" verified-question true]
                                                        [:internal "metric"   orders-metric     true]
                                                        [:sql      "model"    plain-model       true]
                                                        [:internal "metric"   reviews-metric    false]]]
            (testing (str profile-id " " card-type " " card-id)
              ;; `lib/query` on a metric card does not make the metric the source card, so build the stage by hand.
              (let [query {:database (mt/id) :type :query :query {:source-table (str "card__" card-id)}}
                    uris  (source-card-uris
                           (as-metabot metabot profile-id
                                       #(user-context/format-viewing-context
                                         {:user_is_viewing [{:type "adhoc" :query query}]})))]
                (if line?
                  (do
                    (is (= 2 (count uris)) "the line names the card and its columns")
                    (doseq [{:keys [uri error]} (apply read-uris metabot profile-id uris)]
                      (is (nil? error) (str "read_resource reads " uri))))
                  (do
                    (is (nil? uris) "no line")
                    (is (denied? (first (read-uris metabot profile-id
                                                   (str "metabase://" card-type "/" card-id))))
                        "read_resource refuses the card")))))))))))

(defn- metric-line-uris
  "The entity URI and the columns URI that the first `Metric …` line of a viewing context names, or nil when it has
  none."
  [viewing-context]
  (some->> (re-find #"Metric \"[^\"]*\": (metabase://\S+) \(read its columns at (metabase://[^)\s]+)\)"
                    viewing-context)
           rest
           vec))

(deftest viewing-context-metric-aggregation-curated-only-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {orders-metric :id} {:type :metric :name "orders count"
                                                      :dataset_query (count-metric-query (orders-query))}
                     :model/Card {reviews-metric :id} {:type :metric :name "reviews count"
                                                       :dataset_query (count-metric-query
                                                                       (lib/query mp (lib.metadata/table
                                                                                      mp (mt/id :reviews))))}
                     :model/Metabot metabot {:name "curated metabot" :use_verified_content true}]
        (with-published-final-table (mt/id :orders)
          ;; `adhoc-viewing-context` builds the query as the frontend does: the metric's table is the source, and the
          ;; stage aggregates the metric.
          (doseq [[profile-id metric-id line?] [[:internal orders-metric  true]
                                                [:sql      reviews-metric true]
                                                [:internal reviews-metric false]]]
            (testing (str profile-id " metric " metric-id)
              (let [text (adhoc-viewing-context metabot profile-id metric-id)
                    uris (metric-line-uris text)]
                (is (str/includes? text "notebook editor"))
                (if line?
                  (do
                    (is (= [(str "metabase://metric/" metric-id) (str "metabase://metric/" metric-id "/dimensions")]
                           uris)
                        "the line names the metric and its columns")
                    (doseq [{:keys [uri error]} (apply read-uris metabot profile-id uris)]
                      (is (nil? error) (str "read_resource reads " uri))))
                  (do
                    (is (nil? uris) "no line")
                    (is (denied? (first (read-uris metabot profile-id (str "metabase://metric/" metric-id))))
                        "read_resource refuses the metric")))))))))))
