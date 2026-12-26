(ns metabase.mcp.v2.tools.content-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.collections.models.collection :as collection]
   [metabase.documents.core :as documents]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.projections :as projections]
   [metabase.mcp.v2.queries :as v2.queries]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.content :as tools.content]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.notification.test-util :as notification.tu]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.queries.models.card :as card]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment tools.content/keep-me)

(defn- call-content
  "Invoke get_content through the registry — the same seam the JSON-RPC route uses, so scope
   gating and argument validation are exercised. The 1-arity holds every MCP scope."
  ([args] (call-content v2.tu/all-scopes args))
  ([token-scopes args]
   ;; `call-tool` answers `{:result …}` after dispatch, or `{:error …}` when the registry rejects
   ;; the call before it. Present a rejection in the same `{:isError true}` shape a handler error
   ;; takes, so the error-reading helpers below see both alike — the assertions here read the
   ;; refusal text as a value, so a wrapper that threw would turn those into errors.
   (let [{:keys [result error]} (registry/call-tool token-scopes "test-session" "get_content" args)]
     (if error
       {:isError true :content [{:type "text" :text (message/render (:message error))}]}
       result))))

(defn- content-results
  "The `:results` vector from a successful get_content call. Throws when the call was rejected
   before per-item work, so a tool-level error can never masquerade as an empty batch."
  ([args] (content-results v2.tu/all-scopes args))
  ([token-scopes args]
   (let [result (call-content token-scopes args)]
     (when (:isError result)
       (throw (ex-info (str "get_content returned a tool-level error: "
                            (-> result :content first :text))
                       {:result result})))
     (:results (json/decode+kw (-> result :content first :text v2.tu/strip-data-boundary))))))

(defn- content-one
  ([args] (content-one v2.tu/all-scopes args))
  ([token-scopes args] (first (content-results token-scopes args))))

(defn- content-error
  "The tool-level error text for calls rejected before any per-item work."
  ([args] (content-error v2.tu/all-scopes args))
  ([token-scopes args] (-> (call-content token-scopes args) :content first :text)))

(defn- venues-query
  "A Lib query over VENUES — a runnable `:dataset_query` for fixtures that only need the card to
   have one."
  []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn- venues-count-query
  "[[venues-query]] aggregated to a single count, for fixtures that read as a scalar."
  []
  (lib/aggregate (venues-query) (lib/count)))

(deftest get-content-question-concise-test
  (testing "GHY-4140: a question read returns its concise projection with the type tag"
    (mt/with-temp [:model/Card {card-id :id} {:name          "Venue Count"
                                              :type          :question
                                              :display       :scalar
                                              :dataset_query (venues-count-query)}]
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type "question" :id card-id}]})]
          (is (nil? (:error row)))
          (is (= "question" (:type row)))
          (is (= card-id (:id row)))
          (is (= "Venue Count" (:name row)))
          (testing "concise omits the detailed-only columns"
            (is (nil? (:entity_id row)))
            (is (nil? (:created_at row)))))))))

(defn- measure-definition
  "A measure definition needs a real lib query against a synced table."
  [aggregation-clause]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate aggregation-clause))))

(deftest get-content-per-type-happy-path-test
  (testing "GHY-4140: each content type resolves by numeric id and returns a typed row"
    (mt/with-test-user :crowberto
      (testing "model"
        (mt/with-temp [:model/Card {id :id} {:type :model :dataset_query (venues-query)}]
          (let [row (content-one {:items [{:type "model" :id id}]})]
            (is (nil? (:error row)))
            (is (= {:type "model" :id id} (select-keys row [:type :id]))))))
      (testing "metric"
        (mt/with-temp [:model/Card {id :id} {:type          :metric
                                             :dataset_query (venues-count-query)}]
          (let [row (content-one {:items [{:type "metric" :id id}]})]
            (is (nil? (:error row)))
            (is (= "metric" (:type row))))))
      (testing "measure"
        (mt/with-temp [:model/Measure {id :id} {:name       "M1"
                                                :creator_id (mt/user->id :rasta)
                                                :definition (measure-definition (lib/count))}]
          (let [row (content-one {:items [{:type "measure" :id id}]})]
            (is (nil? (:error row)))
            (is (= "M1" (:name row))))))
      (testing "segment"
        (mt/with-temp [:model/Segment {id :id} {:name "S1"}]
          (let [row (content-one {:items [{:type "segment" :id id}]})]
            (is (nil? (:error row)))
            (is (= "S1" (:name row))))))
      (testing "collection"
        (mt/with-temp [:model/Collection {id :id} {:name "C1"}]
          (let [row (content-one {:items [{:type "collection" :id id}]})]
            (is (nil? (:error row)))
            (is (= "C1" (:name row))))))
      (testing "snippet"
        (mt/with-temp [:model/NativeQuerySnippet {id :id} {:name       "snip"
                                                           :content    "wow"
                                                           :creator_id (mt/user->id :lucky)}]
          (let [row (content-one {:items [{:type "snippet" :id id}]})]
            (is (nil? (:error row)))
            (is (= "wow" (:content row))))))
      (testing "document returns the serialized Markdown body"
        (mt/with-temp [:model/Document {id :id}
                       {:document     {:type    "doc"
                                       :content [{:type    "paragraph"
                                                  :content [{:type "text" :text "hello"}]}]}
                        :content_type "application/json+vnd.prose-mirror"}]
          (let [row (content-one {:items [{:type "document" :id id}]})]
            (is (nil? (:error row)))
            (is (re-find #"hello" (:content_markdown row)))))))))

(deftest get-content-fields-name-a-card-foreign-key-for-source-field-name-test
  (testing "the `fields` include gives each column the name `source-field-name` takes on a stage built on the card"
    (let [mp        (mt/metadata-provider)
          orders    (lib.metadata/table mp (mt/id :orders))
          field     #(lib.metadata/field mp (mt/id :orders %))
          ;; O2 is the order whose ID is this order's PRODUCT_ID, so the card's two USER_ID columns differ.
          self-join (-> (lib/join-clause orders [(lib/= (field :product_id) (field :id))])
                        (lib/with-join-alias "O2")
                        (lib/with-join-fields :all))
          by-source (fn [stage]
                      (-> (v2.queries/execute-representations-query
                           {:lib/type "mbql/query"
                            :stages   [(merge stage {:lib/type    "mbql.stage/mbql"
                                                     :aggregation [["count" {}]]})]})
                          (get-in [:structured-output :query])
                          qp/process-query
                          mt/rows))]
      (doseq [card-type [:question :model]]
        (mt/with-model-cleanup [:model/Card]
          (let [[{card-id :id}] (card/create-cards! [{:type                   card-type
                                                      :name                   (mt/random-name)
                                                      :creator_id             (mt/user->id :rasta)
                                                      :database_id            (mt/id)
                                                      :display                :table
                                                      :visualization_settings {}
                                                      :dataset_query          (lib/join (lib/query mp orders) self-join)}])]
            (mt/with-test-user :crowberto
              (testing card-type
                (let [user-id-cols (->> (content-one {:items [{:type (name card-type) :id card-id}] :include ["fields"]})
                                        :result_metadata
                                        (filterv #(= (mt/id :orders :user_id) (:id %))))
                      via          (fn [fk-name]
                                     (by-source {:source-card card-id
                                                 :breakout    [["field" {:source-field      (mt/id :orders :user_id)
                                                                         :source-field-name fk-name}
                                                                (mt/id :people :source)]]}))]
                  (is (= ["USER_ID" "O2__USER_ID"] (mapv :lib/desired-column-alias user-id-cols))
                      (pr-str user-id-cols))
                  (testing "and each name picks its own foreign key"
                    (is (= (by-source {:source-table (mt/id :orders)
                                       :breakout     [["field" {} (mt/id :people :source)]]})
                           (via "USER_ID")))
                    (is (not= (via "USER_ID") (via "O2__USER_ID")))))))))))))

(deftest card-column-error-hint-lists-the-card-columns-test
  (testing "a column the card does not return gets a hint naming the get_content call that lists the ones it does"
    (let [mp    (mt/metadata-provider)
          field #(lib.metadata/field mp (mt/id :orders %))]
      (mt/with-model-cleanup [:model/Card]
        (let [[{card-id :id}] (card/create-cards! [{:type                   :model
                                                    :name                   (mt/random-name)
                                                    :creator_id             (mt/user->id :rasta)
                                                    :database_id            (mt/id)
                                                    :display                :table
                                                    :visualization_settings {}
                                                    :dataset_query          (lib/with-fields
                                                                              (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                              [(field :id) (field :total)])}])]
          (mt/with-test-user :crowberto
            (let [e    (try
                         (v2.queries/execute-representations-query
                          {:lib/type "mbql/query"
                           :stages   [{:lib/type    "mbql.stage/mbql"
                                       :source-card card-id
                                       :aggregation [["count" {}]]
                                       :breakout    [["field" {} (mt/id :orders :quantity)]]}]})
                         nil
                         (catch clojure.lang.ExceptionInfo e e))
                  items (some->> (ex-message e)
                                 (re-find #"Call \"get_content\" with items (\[.*?\]) and include \[\"fields\"\]")
                                 second
                                 json/decode+kw)]
              (is (=? {:error :column-not-returned} (ex-data e)))
              (is (= [{:type "model" :id card-id}] items)
                  (ex-message e))
              (is (= ["ID" "TOTAL"]
                     (mapv :name (:result_metadata (content-one {:items items :include ["fields"]}))))
                  "and that call lists the columns the model returns"))))))))

(deftest card-fields-include-remapped-columns-test
  (testing "the fields section keeps the remapped columns, with the `remapped_from` that its description tells agents to check"
    (mt/with-column-remappings [orders.product_id products.title]
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card {card-id :id} (mt/card-with-source-metadata-for-query
                                                  (lib/query mp (lib.metadata/table mp (mt/id :orders))))]
          (mt/with-test-user :crowberto
            (is (= [["TITLE" "PRODUCT_ID"]]
                   (->> (content-one {:items [{:type "question" :id card-id}] :include ["fields"]})
                        :result_metadata
                        (filter :remapped_from)
                        (mapv (juxt :name :remapped_from)))))))))))

(deftest get-content-dashboard-skeleton-test
  (testing "GHY-4140: a dashboard returns the editing skeleton, never the raw REST dashcards array"
    (mt/with-temp [:model/Dashboard     {dash-id :id} {:parameters [{:name "Category" :slug "category"
                                                                     :id   "_CAT_"   :type "category"}]}
                   :model/Card          {card-id :id} {:name "Embedded"}
                   :model/DashboardTab  {tab-id :id}  {:dashboard_id dash-id :name "Tab 1" :position 0}
                   :model/DashboardCard {dc-id :id}   {:dashboard_id       dash-id
                                                       :card_id            card-id
                                                       :dashboard_tab_id   tab-id
                                                       :row                0
                                                       :col                0
                                                       :parameter_mappings
                                                       [{:parameter_id "_CAT_"
                                                         :card_id      card-id
                                                         :target       [:dimension
                                                                        [:field (mt/id :venues :name) nil]]}]}]
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type "dashboard" :id dash-id}]})]
          (is (nil? (:error row)))
          (is (= [{:id tab-id :name "Tab 1"}] (:tabs row)))
          (testing "each parameter names the dashcards it is wired to"
            (let [expected [{:id "_CAT_" :name "Category" :type "category" :dashcard_ids [dc-id]}]]
              (is (= expected (:parameters row)))))
          (testing "the parameters include returns each stored parameter with its wired dashcard ids"
            (is (= [{:id "_CAT_" :name "Category" :slug "category" :type "category" :dashcard_ids [dc-id]}]
                   (:parameters (content-one {:items   [{:type "dashboard" :id dash-id}]
                                              :include ["parameters"]})))))
          (testing "one summary row per dashcard, with the card reference resolved"
            (is (= [{:id dc-id :kind "card" :card {:id card-id :name "Embedded"}
                     :dashboard_tab_id tab-id :row 0 :col 0}]
                   (mapv #(select-keys % [:id :kind :card :dashboard_tab_id :row :col])
                         (:dashcards row))))))))))

(deftest get-content-dashboard-parameters-include-test
  (testing "BOT-2524: the parameters include shows the properties the concise row leaves out"
    (mt/with-temp [:model/Dashboard {dash-id :id} {:parameters [{:id   "state"
                                                                 :name "State"
                                                                 :slug "state"
                                                                 :type "string/="}
                                                                {:id                  "city"
                                                                 :name                "City"
                                                                 :slug                "city"
                                                                 :type                "string/="
                                                                 :values_query_type   "list"
                                                                 :isMultiSelect       false
                                                                 :filteringParameters ["state"]}]}]
      (mt/with-test-user :crowberto
        (let [city   (fn [opts]
                       (-> (content-one (merge {:items [{:type "dashboard" :id dash-id}]} opts))
                           :parameters
                           second
                           (select-keys [:values_query_type :isMultiSelect :filteringParameters])))]
          (is (= {} (city {})))
          (is (= {:values_query_type "list" :isMultiSelect false :filteringParameters ["state"]}
                 (city {:include ["parameters"]}))))))))

(defn- dashcard-refs
  "dashcard id -> its projected `:card` and `:series` references, for the redaction assertions."
  [row]
  (into {} (map (juxt :id #(select-keys % [:card :series]))) (:dashcards row)))

(deftest get-content-dashboard-redacts-unreadable-cards-test
  (testing "GHY-4219: a dashcard card and a series entry the caller cannot read collapse to an id
            with no name. The redaction runs in the tool before the pure projection sees the row,
            so this pins that get_content still applies it."
    (mt/with-model-cleanup [:model/Collection]
      (let [[{open-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
            [{locked-id :id}] (collection/create-collections! [{:name (mt/random-name)}])]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id open-id}
                       :model/Card {open-card :id} {:name "Open" :collection_id open-id}
                       :model/Card {hidden-card :id} {:name "Hidden" :collection_id locked-id}
                       :model/Card {hidden-series :id} {:name "Hidden Series"
                                                        :collection_id locked-id}
                       :model/DashboardCard {open-dc :id} {:dashboard_id dash-id
                                                           :card_id      open-card
                                                           :row          0 :col 0}
                       :model/DashboardCard {hidden-dc :id} {:dashboard_id dash-id
                                                             :card_id      hidden-card
                                                             :row          1 :col 0}
                       :model/DashboardCardSeries _ {:dashboardcard_id open-dc
                                                     :card_id          hidden-series
                                                     :position         0}]
          (mt/with-non-admin-groups-no-collection-perms locked-id
            (testing "an admin, who can read everything, sees every name"
              (mt/with-test-user :crowberto
                (let [refs (dashcard-refs (content-one {:items [{:type "dashboard" :id dash-id}]}))]
                  (is (= {:card   {:id open-card :name "Open"}
                          :series [{:id hidden-series :name "Hidden Series"}]}
                         (get refs open-dc)))
                  (is (= {:card {:id hidden-card :name "Hidden"}}
                         (get refs hidden-dc))))))
            (mt/with-test-user :rasta
              (let [row  (content-one {:items [{:type "dashboard" :id dash-id}]})
                    refs (dashcard-refs row)]
                (is (nil? (:error row))
                    "the dashboard itself is readable — only the nested cards are not")
                (testing "the readable card keeps its name"
                  (is (= {:id open-card :name "Open"} (:card (get refs open-dc)))))
                (testing "the unreadable card is an id and nothing else"
                  (is (= {:id hidden-card} (:card (get refs hidden-dc)))))
                (testing "and so is an unreadable series entry"
                  (is (= [{:id hidden-series}] (:series (get refs open-dc)))))))))))))

(deftest get-content-dashboard-layout-redacts-unreadable-series-card-test
  ;; The frontend keys `series_settings` by card name, alone or with a column or breakout value after it, and the
  ;; series card's filter mapping carries its field ids.
  (testing "BOT-2561: the layout include names an unreadable series card nowhere and keeps no mapping to it"
    (mt/with-model-cleanup [:model/Collection]
      (let [[{open-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
            [{locked-id :id}] (collection/create-collections! [{:name (mt/random-name)}])]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id open-id
                                                       :parameters    [{:id   "p"
                                                                        :name "P"
                                                                        :slug "p"
                                                                        :type "category"}]}
                       :model/Card {open-card :id} {:name "Open", :collection_id open-id}
                       :model/Card {hidden-series :id} {:name "SECRET Series", :collection_id locked-id}
                       :model/DashboardCard {dc-id :id} {:dashboard_id           dash-id
                                                         :card_id                open-card
                                                         :row                    0
                                                         :col                    0
                                                         :visualization_settings
                                                         {:series_settings {"Open"                 {:color "#111"}
                                                                            "SECRET Series"        {:color "#222"}
                                                                            "SECRET Series: Count" {:color "#333"}}}
                                                         :parameter_mappings
                                                         [{:parameter_id "p"
                                                           :card_id      open-card
                                                           :target       [:dimension [:field (mt/id :venues :price) nil]]}
                                                          {:parameter_id "p"
                                                           :card_id      hidden-series
                                                           :target       [:dimension [:field (mt/id :venues :name) nil]]}]}
                       :model/DashboardCardSeries _ {:dashboardcard_id dc-id
                                                     :card_id          hidden-series
                                                     :position         0}]
          (mt/with-non-admin-groups-no-collection-perms locked-id
            (let [read-dashboard  #(content-one {:items   [{:type "dashboard", :id dash-id}]
                                                 :include ["layout" "parameters"]})
                  layout-dashcard (fn [row] (some #(when (= dc-id (:id %)) %) (:dashcards (:layout row))))]
              (testing "an admin sees the series card's settings and mapping"
                (mt/with-test-user :crowberto
                  (let [dc (layout-dashcard (read-dashboard))]
                    (is (str/includes? (json/encode dc) "SECRET Series"))
                    (is (= #{open-card hidden-series} (set (map :card_id (:parameter_mappings dc))))))))
              (mt/with-test-user :rasta
                (let [row (read-dashboard)
                      dc  (layout-dashcard row)]
                  (is (some? dc))
                  (is (not (str/includes? (json/encode row) "SECRET Series"))
                      "checked on the whole response, so any include that shows it fails too")
                  (is (= [open-card] (map :card_id (:parameter_mappings dc))))
                  (testing "the series settings go whole, since composite keys also name the card"
                    (is (nil? (get-in dc [:visualization_settings :series_settings])))))))))))))

(defn- link-card-settings
  "Stored `visualization_settings` for a link dashcard pointing at `model`/`id`, carrying the
   cached entity name the frontend writes alongside the reference."
  [model id cached-name]
  {:virtual_card {:name nil :display "link" :visualization_settings {} :archived false}
   :link         {:entity {:model model :id id :name cached-name}}})

(defn- layout-links
  "dashcard id -> the `:link` visualization setting the `layout` include returns for it."
  [dash-id]
  (into {}
        (map (juxt :id (comp :link :visualization_settings)))
        (:dashcards (:layout (content-one {:items   [{:type "dashboard" :id dash-id}]
                                           :include ["layout"]})))))

(deftest get-content-dashboard-layout-link-entity-test
  (testing "GHY-4512: the layout include returns a link card's entity reference behind a read
            check. Dropping it outright left an entity link reading back as `link: {}` —
            indistinguishable from an empty card, and impossible to round-trip through
            patch_dashcard."
    (mt/with-temp [:model/Collection    {locked-id :id}     {}
                   :model/Dashboard     {open-target :id}   {:name "Open Target"}
                   :model/Dashboard     {hidden-target :id} {:name          "Hidden Target"
                                                             :collection_id locked-id}
                   :model/Dashboard     {dash-id :id}       {}
                   :model/DashboardCard {open-dc :id}       {:dashboard_id dash-id :row 0 :col 0
                                                             :visualization_settings
                                                             (link-card-settings "dashboard" open-target
                                                                                 "Stale Open Name")}
                   :model/DashboardCard {hidden-dc :id}     {:dashboard_id dash-id :row 1 :col 0
                                                             :visualization_settings
                                                             (link-card-settings "dashboard" hidden-target
                                                                                 "SECRET-Hidden-Target")}
                   :model/DashboardCard {url-dc :id}        {:dashboard_id dash-id :row 2 :col 0
                                                             :visualization_settings
                                                             {:virtual_card {:name                   nil
                                                                             :display                "link"
                                                                             :visualization_settings {}
                                                                             :archived               false}
                                                              :link         {:url "https://example.com"}}}]
      (mt/with-non-admin-groups-no-collection-perms locked-id
        (mt/with-test-user :rasta
          (let [links (layout-links dash-id)]
            (testing "a readable target reads back as the stored reference, the shape patch_dashcard takes verbatim"
              (is (= {:entity {:model "dashboard" :id open-target}} (get links open-dc))))
            (testing "an unreadable target is marked restricted rather than silently dropped"
              (is (= {:entity {:restricted true}} (get links hidden-dc))))
            (testing "the cached name stored beside the reference never rides along — no read check stands behind it"
              (is (not (str/includes? (json/encode links) "Stale Open Name")))
              (is (not (str/includes? (json/encode links) "SECRET-Hidden-Target"))))
            (testing "a url link is untouched"
              (is (= {:url "https://example.com"} (get links url-dc))))))))))

(deftest query-summary-does-not-name-an-unreadable-source-card-test
  (testing "GHY-4510: a readable wrapper's query_summary must not name a source card the caller cannot read"
    (mt/with-temp [:model/Collection {locked-id :id} {:name "Project Falcon (confidential)"}
                   :model/Card {secret-id :id} {:collection_id locked-id
                                                :name          "SECRET-SourceCard-NORTHWIND"
                                                :dataset_query (venues-query)}
                   :model/Card {wrapper-id :id} {:collection_id nil
                                                 :name          "wrapper"
                                                 :dataset_query (let [mp (mt/metadata-provider)]
                                                                  (lib/query mp (lib.metadata/card mp secret-id)))}]
      (mt/with-non-admin-groups-no-collection-perms locked-id
        (testing "the source card itself is denied outright"
          (mt/with-test-user :rasta
            (is (str/includes? (:error (content-one {:items [{:type "question" :id secret-id}]}))
                               "not found"))))
        (testing "an admin, who can read the source, still gets a summary"
          (mt/with-test-user :crowberto
            (let [row (content-one {:items [{:type "question" :id wrapper-id}]})]
              (is (nil? (:error row)))
              (is (some? (:query_summary row))))))
        (mt/with-test-user :rasta
          (let [row (content-one {:items [{:type "question" :id wrapper-id}]})]
            (is (nil? (:error row))
                "the wrapper is readable — only its source is not")
            (testing "the restricted card's name is nowhere in the response"
              (is (not (str/includes? (json/encode row) "SECRET-SourceCard-NORTHWIND"))))
            (testing "the summary is withheld rather than rendered from unreadable metadata"
              (is (nil? (:query_summary row))))))))))

(deftest get-content-alert-test
  (testing "GHY-4140: alert reads carry condition, schedule, and handlers"
    (notification.tu/with-card-notification
      [notification {:card              {:dataset_query (venues-query)}
                     :notification      {:creator_id (mt/user->id :crowberto)}
                     :subscriptions     [{:type            :notification-subscription/cron
                                          :cron_schedule   "0 0 0 * * ?"
                                          :ui_display_type :cron/builder}]
                     :handlers          [{:channel_type :channel/email
                                          :recipients   [{:type    :notification-recipient/user
                                                          :user_id (mt/user->id :crowberto)}]}]}]
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type "alert" :id (:id notification)}]})]
          (is (nil? (:error row)))
          (is (= "0 0 0 * * ?" (-> row :subscriptions first :cron_schedule)))
          (is (= "channel/email" (-> row :handlers first :channel_type))))))))

(deftest get-content-alert-strips-recipients-without-payload-read-test
  (testing "GHY-4219: a caller who can read an alert only as its creator — not its card — gets
            handlers with no recipients at all, the way /api/pulse redacts them. The strip runs in
            the tool now, so this pins that get_content still applies it."
    (mt/with-temp [:model/Collection {locked-id :id} {}]
      (notification.tu/with-card-notification
        [notification {:card         {:collection_id locked-id}
                       :notification {:creator_id (mt/user->id :rasta)}
                       :handlers     [{:channel_type :channel/email
                                       :recipients   [{:type    :notification-recipient/user
                                                       :user_id (mt/user->id :crowberto)}]}]}]
        (mt/with-non-admin-groups-no-collection-perms locked-id
          (testing "an admin, who can read the card, sees the recipient list"
            (mt/with-test-user :crowberto
              (let [handler (-> (content-one {:items [{:type "alert" :id (:id notification)}]})
                                :handlers first)]
                (is (= [(mt/user->id :crowberto)] (mapv :user_id (:recipients handler)))))))
          (mt/with-test-user :rasta
            (let [row (content-one {:items [{:type "alert" :id (:id notification)}]})]
              (is (nil? (:error row))
                  "the creator can still read the alert itself")
              (is (seq (:handlers row))
                  "the handler is still projected — only its recipients are withheld")
              (is (not (contains? (-> row :handlers first) :recipients))
                  "the recipient list is gone entirely, not merely filtered to empty"))))))))

(deftest get-content-alert-read-denial-test
  (testing "GHY-4140: `mi/can-read?` in fetch-notification is the permission boundary for alerts — a caller
            who is neither superuser, creator, nor recipient must get the not-found collapse, not the alert's
            card_id, schedule and handlers. Every other alert test here reads as an admin or the creator, so
            deleting that conjunct would leave the suite green."
    (mt/with-temp [:model/Collection {locked-id :id} {}]
      (notification.tu/with-card-notification
        [notification {:card         {:collection_id locked-id}
                       :notification {:creator_id (mt/user->id :crowberto)}
                       :handlers     [{:channel_type :channel/email
                                       :recipients   [{:type    :notification-recipient/user
                                                       :user_id (mt/user->id :crowberto)}]}]}]
        (mt/with-non-admin-groups-no-collection-perms locked-id
          (mt/with-test-user :lucky
            (let [row (content-one {:items [{:type "alert" :id (:id notification)}]})]
              (is (some? (:error row))
                  "a caller with no relationship to the alert is refused")
              (is (nil? (:handlers row))
                  "and gets none of its delivery configuration"))))))))

(deftest get-content-subscription-pulse-test
  (testing "GHY-4140: a live Pulse row reads as a subscription, with its channels and cards"
    (mt/with-temp [:model/Card         {card-id :id}  {:name "Sub Card"}
                   :model/Dashboard    {dash-id :id}  {}
                   :model/Pulse        {pulse-id :id} {:name "Weekly" :dashboard_id dash-id}
                   :model/PulseCard    _              {:pulse_id pulse-id :card_id card-id}
                   :model/PulseChannel {pc-id :id}    {:pulse_id pulse-id}
                   :model/PulseChannelRecipient _     {:pulse_channel_id pc-id
                                                       :user_id          (mt/user->id :rasta)}]
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type "subscription" :id pulse-id}]})]
          (is (nil? (:error row)))
          (is (= "Weekly" (:name row)))
          (is (= dash-id (:dashboard_id row)))
          (is (= [(mt/user->id :rasta)]
                 (keep :id (-> row :channels first :recipients)))))))))

(deftest get-content-subscription-strips-sensitive-metadata-test
  (testing "GHY-4219: a caller who can read a Pulse only as its creator, without collection read
            perms, loses its cards and its channel recipient lists. The strip runs in the tool now,
            so this pins that get_content still applies it."
    (mt/with-temp [:model/Collection   {locked-id :id} {}
                   :model/Card         {card-id :id}   {:name "Sub Card"}
                   :model/Dashboard    {dash-id :id}   {:collection_id locked-id}
                   :model/Pulse        {pulse-id :id}  {:name          "Private Weekly"
                                                        :dashboard_id  dash-id
                                                        :collection_id locked-id
                                                        :creator_id    (mt/user->id :rasta)}
                   :model/PulseCard    _               {:pulse_id pulse-id :card_id card-id}
                   :model/PulseChannel {pc-id :id}     {:pulse_id pulse-id}
                   :model/PulseChannelRecipient _      {:pulse_channel_id pc-id
                                                        :user_id          (mt/user->id :crowberto)}]
      (mt/with-non-admin-groups-no-collection-perms locked-id
        (testing "an admin, who has collection read perms, sees the cards and the recipients"
          (mt/with-test-user :crowberto
            (let [row (content-one {:items [{:type "subscription" :id pulse-id}]})]
              (is (= [card-id] (mapv :id (:cards row))))
              (is (= [(mt/user->id :crowberto)]
                     (mapv :id (-> row :channels first :recipients)))))))
        (mt/with-test-user :rasta
          (let [row (content-one {:items [{:type "subscription" :id pulse-id}]})]
            (is (nil? (:error row))
                "the creator can still read the subscription itself")
            (is (= "Private Weekly" (:name row)))
            (is (nil? (:cards row))
                "its cards are stripped")
            (is (seq (:channels row))
                "the channel is still projected — only its recipients are withheld")
            (is (not (contains? (-> row :channels first) :recipients))
                "and the channel recipient list is gone")))))))

(deftest get-content-has-no-transform-type-test
  (testing "GHY-4746: MCP v2 has no transforms, so get_content refuses the type, even for an admin on an instance
            with transforms enabled"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp-env-var-value! [mb-transforms-enabled true]
        (mt/with-temp [:model/Transform {id :id} {:name   "t1"
                                                  :source {:type  :query
                                                           :query (venues-query)}
                                                  :target {:type   "table"
                                                           :schema (t2/select-one-fn :schema :model/Table
                                                                                     :id (mt/id :venues))
                                                           :name   "t1_out"}}]
          (mt/with-test-user :crowberto
            (let [error (content-error {:items [{:type "transform" :id id}]})]
              (is (str/starts-with? error "Invalid arguments: "))
              (is (re-find #"\"type\": \"should be either" error)))))))
    (testing "a transform folder reads as not found, the same answer a missing id gets"
      (mt/with-temp [:model/Collection {folder-id :id} {:name "Rollups" :namespace "transforms"}]
        (mt/with-test-user :crowberto
          (is (re-find #"not found" (:error (content-one {:items [{:type "collection" :id folder-id}]})))))))))

(deftest get-content-resolves-entity-ids-test
  (testing "GHY-4140: `id` takes a 21-character entity_id as well as a numeric id, for every type
            carrying an entity_id column — the portable id a write echo hands back"
    (mt/with-temp [:model/Collection         {coll-id :id} {:name "C1"}
                   :model/Card               {card-id :id} {:name "Q1" :dataset_query (venues-query)}
                   :model/NativeQuerySnippet {snip-id :id} {:name       "snip"
                                                            :content    "wow"
                                                            :creator_id (mt/user->id :lucky)}
                   :model/Document           {doc-id :id}
                   {:document     {:type    "doc"
                                   :content [{:type    "paragraph"
                                              :content [{:type "text" :text "hello"}]}]}
                    :content_type "application/json+vnd.prose-mirror"}]
      (mt/with-test-user :crowberto
        (doseq [[type model id] [["collection" :model/Collection         coll-id]
                                 ["question"   :model/Card               card-id]
                                 ["snippet"    :model/NativeQuerySnippet snip-id]
                                 ["document"   :model/Document           doc-id]]]
          (testing type
            (let [eid (t2/select-one-fn :entity_id model :id id)]
              (is (= 21 (count eid)) "the fixture must actually carry an entity_id")
              (let [row (content-one {:items [{:type type :id eid}]})]
                (is (nil? (:error row)))
                (is (= id (:id row)) "resolves to the row the numeric id returns")))))))))

(deftest get-content-entity-id-teaching-errors-test
  (testing "GHY-4140: a type with no entity_id column names the fix rather than collapsing to
            not-found, and a string that is neither shape is rejected outright"
    (notification.tu/with-card-notification
      [notification {:card         {:dataset_query (venues-query)}
                     :notification {:creator_id (mt/user->id :crowberto)}
                     :handlers     []}]
      (mt/with-test-user :crowberto
        (testing "alerts are numeric-only"
          (is (= "Alerts take a numeric id — they have no entity_id."
                 (:error (content-one {:items [{:type "alert"
                                                :id   "abcdefghijklmnopqrstu"}]})))))
        (testing "and the alert still reads by its numeric id"
          (is (nil? (:error (content-one {:items [{:type "alert" :id (:id notification)}]})))))
        (testing "a string that is neither a numeric id nor an entity_id"
          (is (re-find #"21-character entity_id"
                       (:error (content-one {:items [{:type "question" :id "nope"}]})))))))))

(deftest get-content-not-found-is-not-an-existence-oracle-test
  (testing "GHY-4140: a nonexistent id and an existing-but-unreadable id are indistinguishable,
            so responses never form an existence oracle across the permission boundary"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Card       {card-id :id} {:collection_id coll-id
                                                    :dataset_query (venues-query)}]
      (mt/with-non-admin-groups-no-collection-perms coll-id
        (mt/with-test-user :rasta
          (let [unreadable (:error (content-one {:items [{:type "question" :id card-id}]}))
                missing    (:error (content-one {:items [{:type "question" :id 999999999}]}))]
            (is (some? unreadable))
            (is (some? missing))
            (testing "the two messages are identical apart from the id"
              (is (= (str/replace unreadable (str card-id) "ID")
                     (str/replace missing "999999999" "ID"))))))))))

(deftest get-content-fault-isolation-test
  (testing "GHY-4140: one bad item becomes its own error object and the rest of the batch survives"
    (mt/with-temp [:model/Card {card-id :id} {:name "Good" :dataset_query (venues-query)}]
      (mt/with-test-user :crowberto
        (let [rows (content-results {:items [{:type "question" :id card-id}
                                             {:type "question" :id 999999999}]})]
          (is (= 2 (count rows)))
          (is (= "Good" (:name (first rows))))
          (is (nil? (:error (first rows))))
          (testing "the failing item names its type and id alongside the error"
            (is (= {:type "question" :id 999999999} (select-keys (second rows) [:type :id])))
            (is (some? (:error (second rows))))))))))

(deftest get-content-item-error-is-judged-safe-test
  (testing "GHY-4322: a per-item failure is judged by the same rule as a tool-level error — an
            incidental exception (JDBC, library ex-info, NPE) becomes a generic internal error
            instead of leaking driver or app-DB detail, while deliberately caller-facing errors
            keep their full teaching message"
    (mt/with-temp [:model/Card {card-id :id} {:name "Good" :dataset_query (venues-query)}]
      (mt/with-test-user :crowberto
        (mt/with-dynamic-fn-redefs [tools.content/fetch-measure-or-segment
                                    (fn [& _]
                                      (throw (ex-info "ERROR: relation \"report_card\" does not exist"
                                                      {:sql "SELECT * FROM report_card"})))]
          (let [[leaky teaching good]
                (content-results {:items [{:type "measure" :id 1}
                                          {:type "question" :id 999999999}
                                          {:type "question" :id card-id}]})]
            (testing "the incidental exception's message never reaches the caller"
              (is (= {:type "measure" :id 1} (select-keys leaky [:type :id])))
              (is (= "Internal error" (:error leaky)))
              (is (not (str/includes? (:error leaky) "report_card"))))
            (testing "a teaching error still surfaces its full message"
              (is (str/includes? (:error teaching) "not found")))
            (testing "fault isolation survives: the good item is unaffected"
              (is (= "Good" (:name good)))
              (is (nil? (:error good))))))))))

(deftest get-content-item-error-text-is-cleaned-test
  (testing "GHY-4544: a caller-facing upstream string in an item's error is cleaned whole — JSON escapes control
            characters and quotes but not format characters like a bidi override or a zero-width space, so
            those must arrive as literal escapes rather than raw"
    (mt/with-test-user :crowberto
      (mt/with-dynamic-fn-redefs [tools.content/fetch-measure-or-segment
                                  (fn [& _]
                                    (throw (ex-info (str "Not found" (char 0x202E) "x" (char 0x200B))
                                                    {:status-code 404})))]
        (let [error (:error (content-one {:items [{:type "measure" :id 1}]}))]
          (is (= "\"Not found\\u202ex\\u200b\"" error))
          (is (not (re-find #"[‮​]" error))))))))

(deftest get-content-card-type-mismatch-test
  (testing "GHY-4140: asking for a model with type question teaches the actual type"
    (mt/with-temp [:model/Card {card-id :id} {:type :model :dataset_query (venues-query)}]
      (mt/with-test-user :crowberto
        (let [error (:error (content-one {:items [{:type "question" :id card-id}]}))]
          (is (some? error))
          (is (re-find #"has type \"model\"" error))
          (is (re-find #"type: \"model\"" error)))))))

(deftest get-content-batch-cap-test
  (testing "GHY-4140: the batch cap is a tool-level teaching error, not a silent truncation"
    (mt/with-test-user :crowberto
      (let [error (content-error {:items (vec (repeat 11 {:type "question" :id 1}))})]
        (is (re-find #"at most 10" error))
        (is (re-find #"you passed 11" error))))))

(deftest get-content-reads-formerly-gated-types-test
  (testing "GHY-4225: alerts, snippets and documents each used to need their own read
            scope on top of the base one. Those folded into `agent:content:read`, so the single
            scope now carries them — the per-type gate is gone, not merely renamed."
    (testing "alert"
      (notification.tu/with-card-notification
        [notification {:card         {:dataset_query (venues-query)}
                       :notification {:creator_id (mt/user->id :crowberto)}
                       :handlers     []}]
        (mt/with-test-user :crowberto
          (is (nil? (:error (content-one #{"agent:content:read"}
                                         {:items [{:type "alert" :id (:id notification)}]})))))))
    (testing "snippet, including its body"
      (mt/with-temp [:model/NativeQuerySnippet {id :id} {:name "snip" :content "wow"
                                                         :creator_id (mt/user->id :lucky)}]
        (mt/with-test-user :crowberto
          (let [row (content-one #{"agent:content:read"} {:items [{:type "snippet" :id id}]})]
            (is (nil? (:error row)))
            (is (= "wow" (:content row)))))))
    (testing "document, including its body"
      (mt/with-temp [:model/Document {id :id}
                     {:document     {:type "doc" :content [{:type "paragraph"
                                                            :content [{:type "text" :text "hello"}]}]}
                      :content_type "application/json+vnd.prose-mirror"}]
        (mt/with-test-user :crowberto
          (let [row (content-one #{"agent:content:read"} {:items [{:type "document" :id id}]})]
            (is (nil? (:error row)))
            (is (re-find #"hello" (:content_markdown row)))))))))

(defn- comment-content
  [text]
  {:type    "doc"
   :content [{:type "paragraph" :content [{:type "text" :text text}]}]})

(def ^:private commented-doc
  "Four top-level blocks with fixed node ids: a plain paragraph, a blockquote whose inner
   paragraph has its own id (nested blocks carry no span of their own), an empty paragraph
   (zero-width span), and a closing paragraph."
  {:type    "doc"
   :content [{:type    "paragraph" :attrs {:_id "para-1"}
              :content [{:type "text" :text "First paragraph."}]}
             {:type    "blockquote" :attrs {:_id "quote-1"}
              :content [{:type    "paragraph" :attrs {:_id "quote-para"}
                         :content [{:type "text" :text "Quoted text."}]}]}
             {:type "paragraph" :attrs {:_id "empty-1"}}
             {:type    "paragraph" :attrs {:_id "para-2"}
              :content [{:type "text" :text "Last paragraph."}]}]})

(deftest get-content-document-comments-include-test
  (testing "GHY-4159: the comments include anchors each thread to the exact markdown slice of its block"
    (mt/with-temp [:model/Document {doc-id :id} {:document     commented-doc
                                                 :content_type "application/json+vnd.prose-mirror"}
                   :model/Comment  {root-id :id} {:target_id       doc-id
                                                  :child_target_id "para-1"
                                                  :content         (comment-content "make this punchier")}
                   :model/Comment  {reply-id :id} {:target_id         doc-id
                                                   :child_target_id   "para-1"
                                                   :parent_comment_id root-id
                                                   :content           (comment-content "agreed")}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "quote-para"
                                      :content         (comment-content "on a nested block")}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "empty-1"
                                      :content         (comment-content "on an empty paragraph")}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "para-2"
                                      :is_resolved     true
                                      :content         (comment-content "resolved note")}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "para-2"
                                      :deleted_at      [:now]
                                      :content         (comment-content "deleted note")}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "gone-0000"
                                      :content         (comment-content "my block was rewritten")}]
      (mt/with-test-user :crowberto
        (let [row      (content-one {:items [{:type "document" :id doc-id}] :include ["comments"]})
              markdown (:content_markdown row)
              threads  (:comments row)
              by-id    (into {} (map (juxt :child_target_id identity)) threads)]
          (is (nil? (:error row)))
          (testing "every live anchored thread is present, in document order"
            (is (= ["para-1" "quote-para" "empty-1" "para-2"] (mapv :child_target_id threads))))
          (testing "the anchor is the exact [start, end) slice of the commented block"
            (let [{:keys [start end text]} (:anchor (by-id "para-1"))]
              (is (= "First paragraph." text))
              (is (= text (subs markdown start end)))))
          (testing "threads are flat and ordered, replies carrying parent_comment_id"
            (is (= [{:id root-id :text "make this punchier"}
                    {:id reply-id :parent_comment_id root-id :text "agreed"}]
                   (mapv #(select-keys % [:id :parent_comment_id :text])
                         (:thread (by-id "para-1"))))))
          (testing "a comment on a block nested in a blockquote anchors to the outermost block's span"
            (is (= "> Quoted text." (get-in (by-id "quote-para") [:anchor :text]))))
          (testing "an empty paragraph is a legal zero-width anchor"
            (let [{:keys [start end text]} (:anchor (by-id "empty-1"))]
              (is (= start end))
              (is (= "" text))))
          (testing "is_resolved is surfaced and deleted comments are excluded"
            (is (= [{:is_resolved true :text "resolved note"}]
                   (mapv #(select-keys % [:is_resolved :text]) (:thread (by-id "para-2"))))))
          (testing "the creator is the user's display name"
            (is (= "Rasta Toucan" (-> (by-id "para-1") :thread first :creator))))
          (testing "a thread whose block no longer exists lands in orphaned_comments, text readable"
            (is (= [{:child_target_id "gone-0000" :text "my block was rewritten"}]
                   (mapv #(assoc (select-keys % [:child_target_id])
                                 :text (-> % :thread first :text))
                         (:orphaned_comments row))))))))))

(def ^:private layout-commented-doc
  "A layout container holding a list. `resizeNode`/`flexContainer` carry no `_id` at all, so a
   block nested inside one has to resolve its anchor past them; the paragraph inside the list item
   is the block with no span of its own — the list re-renders it with a `- ` prefix."
  {:type    "doc"
   :content [{:type    "resizeNode" :attrs {:height 442 :minHeight 280}
              :content [{:type    "flexContainer" :attrs {:columnWidths [60 40]}
                         :content [{:type    "supportingText" :attrs {:_id "support-1"}
                                    :content [{:type    "bulletList" :attrs {:_id "list-1"}
                                               :content [{:type    "listItem"
                                                          :content [{:type    "paragraph" :attrs {:_id "list-para"}
                                                                     :content [{:type "text"
                                                                                :text "Nested in a list."}]}]}]}]}
                                   {:type    "supportingText" :attrs {:_id "support-2"}
                                    :content [{:type    "paragraph" :attrs {:_id "support-para"}
                                               :content [{:type "text" :text "Beside it."}]}]}]}]}
             {:type "paragraph" :attrs {:_id "tail"} :content [{:type "text" :text "Tail."}]}]})

(deftest get-content-document-comments-inside-a-layout-container-test
  (testing "a live comment inside a layout container is anchored, not reported orphaned — a block
            with no span of its own rolls up to the nearest ancestor that has one, and the
            id-less resizeNode/flexContainer wrappers in between must not break the chain"
    (mt/with-temp [:model/Document {doc-id :id} {:document     layout-commented-doc
                                                 :content_type "application/json+vnd.prose-mirror"}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "list-para"
                                      :content         (comment-content "on a list paragraph")}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "support-para"
                                      :content         (comment-content "on a supporting paragraph")}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "support-1"
                                      :content         (comment-content "on the supporting block")}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "gone-0000"
                                      :content         (comment-content "my block was rewritten")}]
      (mt/with-test-user :crowberto
        (let [row      (content-one {:items [{:type "document" :id doc-id}] :include ["comments"]})
              markdown (:content_markdown row)
              by-id    (into {} (map (juxt :child_target_id identity)) (:comments row))]
          (is (nil? (:error row)))
          (testing "every block that still exists is anchored, whatever it is nested in"
            (is (= #{"support-1" "list-para" "support-para"} (set (keys by-id)))))
          (testing "a paragraph the list re-renders anchors to its list's span"
            (is (= "- Nested in a list." (get-in (by-id "list-para") [:anchor :text]))))
          (testing "a block that has its own span still uses it rather than an ancestor's"
            (is (= "Beside it." (get-in (by-id "support-para") [:anchor :text])))
            (is (str/starts-with? (get-in (by-id "support-1") [:anchor :text]) "::: supporting")))
          (testing "every anchor is a true slice of the returned markdown"
            (doseq [[id thread] by-id
                    :let [{:keys [start end text]} (:anchor thread)]]
              (is (= text (subs markdown start end)) id)))
          (testing "a thread whose block is genuinely gone is still orphaned"
            (is (= ["gone-0000"] (mapv :child_target_id (:orphaned_comments row))))))))))

(deftest get-content-document-comments-scope-and-batch-test
  (mt/with-temp [:model/Document {doc-id :id} {:document     commented-doc
                                               :content_type "application/json+vnd.prose-mirror"}
                 :model/Comment  _ {:target_id       doc-id
                                    :child_target_id "para-1"
                                    :content         (comment-content "hi")}
                 :model/Card     {card-id :id} {:dataset_query (venues-query)}]
    (mt/with-test-user :crowberto
      (testing "GHY-4159/GHY-4225: comment threads are document content, so the tool's own
                agent:content:read carries them — they used to need agent:document:read on top,
                and that per-type gate is gone rather than renamed"
        (let [row (content-one #{"agent:content:read"}
                               {:items [{:type "document" :id doc-id}] :include ["comments"]})]
          (is (nil? (:error row)))
          (is (= 1 (count (:comments row))))))
      (testing "GHY-4159: in a mixed batch the section applies to the document and is skipped for the question"
        (let [[doc question] (content-results {:items   [{:type "document" :id doc-id}
                                                         {:type "question" :id card-id}]
                                               :include ["comments"]})]
          (is (nil? (:error doc)))
          (is (seq (:comments doc)))
          (is (nil? (:error question)))
          (is (nil? (:comments question))))))))

(deftest get-content-document-comments-serializer-fallback-test
  (testing "GHY-4159: on the flattened-text fallback read, threads come back unanchored under
            comments — absence of anchors means unknown, never orphaned"
    (mt/with-temp [:model/Document {doc-id :id} {:document     {:type    "doc"
                                                                :content [{:type    "mysteryBlock"
                                                                           :attrs   {:_id "m-1"}
                                                                           :content [{:type "text" :text "odd"}]}]}
                                                 :content_type "application/json+vnd.prose-mirror"}
                   :model/Comment  _ {:target_id       doc-id
                                      :child_target_id "m-1"
                                      :content         (comment-content "still here")}]
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type "document" :id doc-id}] :include ["comments"]})]
          (is (nil? (:error row)))
          (testing "the body is omitted rather than degraded: content_markdown is the key
                    document_write takes as a whole-body rewrite, so returning flattened prose
                    under it makes a read-modify-write silently drop the unrenderable block"
            (is (nil? (:content_markdown row)))
            (is (string? (:content_markdown_unavailable row))))
          (is (= [{:child_target_id "m-1" :thread-texts ["still here"]}]
                 (mapv #(-> (select-keys % [:child_target_id :anchor])
                            (assoc :thread-texts (mapv :text (:thread %))))
                       (:comments row))))
          (is (nil? (:orphaned_comments row))))))))

(deftest get-content-unrenderable-body-is-not-a-destructive-round-trip-test
  (testing "a document whose body holds a block with no Markdown form never returns text under
            content_markdown. document_write applies that key as a whole-body rewrite, and the
            flattened prose prose-mirror/ast->text produces drops headings, card embeds and layout
            containers — so echoing it back would replace a multi-block document with a single
            paragraph and orphan every anchored thread, while reporting success."
    (mt/with-temp [:model/Document {doc-id :id}
                   {:document     {:type    "doc"
                                   :content [{:type    "heading"
                                              :attrs   {:level 1 :_id "h-1"}
                                              :content [{:type "text" :text "Q3 revenue"}]}
                                             {:type  "mysteryBlock"
                                              :attrs {:_id "m-1"}}
                                             {:type  "cardEmbed"
                                              :attrs {:id 118 :_id "c-1"}}]}
                    :content_type "application/json+vnd.prose-mirror"}]
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type "document" :id doc-id}]})]
          (is (nil? (:error row))
              "the read still succeeds — an unrenderable body is not an error")
          (is (nil? (:content_markdown row))
              "the key document_write rewrites from must be absent, not degraded")
          (is (string? (:content_markdown_unavailable row))
              "and the caller is told why, rather than being handed a lossy body")
          (testing "nothing in the response is the flattened prose under any key"
            (is (not (contains? (set (vals row)) "Q3 revenue")))))))))

(defn- deeply-nested-ast
  "A prose-mirror body nested `n` levels deep."
  [n]
  {:type    "doc"
   :content [(reduce (fn [inner i]
                       {:type    "blockquote"
                        :attrs   {:_id (str "bq-" i)}
                        :content [inner]})
                     {:type    "paragraph"
                      :attrs   {:_id "leaf"}
                      :content [{:type "text" :text "buried"}]}
                     (range n))]})

(deftest get-content-renders-nested-document-test
  (let [depth 16]
    (mt/with-temp [:model/Document {doc-id :id}
                   {:document     (deeply-nested-ast depth)
                    :content_type "application/json+vnd.prose-mirror"}]
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type "document", :id doc-id}]})]
          (is (nil? (:error row)))
          (is (= (str (apply str (repeat depth "> ")) "buried")
                 (str/trim (:content_markdown row)))))))))

(deftest get-content-document-serializer-stack-overflow-test
  (mt/with-temp [:model/Document {bad-id :id}
                 {:document
                  {:type    "doc"
                   :content [{:type    "paragraph"
                              :attrs   {:_id "overflow"}
                              :content [{:type "text", :text "Unavailable"}]}]}
                  :content_type "application/json+vnd.prose-mirror"}
                 :model/Document {good-id :id}
                 {:document
                  {:type    "doc"
                   :content [{:type    "paragraph"
                              :content [{:type "text", :text "Still readable"}]}]}
                  :content_type "application/json+vnd.prose-mirror"}]
    (let [serialize (mt/original-fn #'documents/serialize)]
      (mt/with-dynamic-fn-redefs [documents/serialize
                                  (fn [ast]
                                    (if (= "overflow" (get-in ast [:content 0 :attrs :_id]))
                                      (throw (StackOverflowError. "Markdown rendering"))
                                      (serialize ast)))]
        (mt/with-test-user :crowberto
          (let [[bad good] (content-results {:items [{:type "document", :id bad-id}
                                                     {:type "document", :id good-id}]})]
            (is (= bad-id (:id bad)))
            (is (nil? (:error bad)))
            (is (not (contains? bad :content_markdown)))
            (is (string? (:content_markdown_unavailable bad)))
            (is (= good-id (:id good)))
            (is (= "Still readable" (str/trim (:content_markdown good))))))))))

(defn- migrate-notification-to-dashboard!
  "Repoint a payload-less notification row to :notification/dashboard via raw SQL, bypassing the
   model lifecycle — which validates a schema (and a create fn) that has no branch for dashboard
   payloads. Those rows only ever arrive by migration, so this stands in for that history. The
   row must carry no payload_id, so the before-delete dispatch is never exercised at teardown."
  [notif-id]
  (t2/query-one {:update (t2/table-name :model/Notification)
                 :set    {:payload_type "notification/dashboard"}
                 :where  [:= :id notif-id]}))

(deftest get-content-subscription-migrated-notification-test
  (testing "GHY-4140: a subscription migrated to the notification API reads by numeric id"
    (mt/with-temp [:model/Notification {notif-id :id} {:payload_type :notification/card
                                                       :creator_id   (mt/user->id :crowberto)
                                                       :active       true}]
      (migrate-notification-to-dashboard! notif-id)
      (mt/with-test-user :crowberto
        (let [row (content-one {:items           [{:type "subscription" :id notif-id}]
                                :response_format "detailed"})]
          (is (nil? (:error row)))
          (is (= "notification/dashboard" (:payload_type row))))))))

(deftest get-content-subscription-denied-pulse-does-not-fall-through-test
  (testing "GHY-4140: an unreadable Pulse must not fall through to a Notification that happens to
            share its numeric id — that would hand back a different entity than was requested,
            across the permission boundary"
    ;; The Pulse takes the notification's id explicitly, so both temps keep their real ids for
    ;; teardown while sharing one integer across the two id spaces.
    (mt/with-temp [:model/Collection   {coll-id :id}  {}
                   :model/Dashboard    {dash-id :id}  {}
                   :model/Notification {notif-id :id} {:payload_type :notification/card
                                                       :creator_id   (mt/user->id :rasta)
                                                       :active       true}
                   :model/Pulse        {pulse-id :id} {:id            notif-id
                                                       :name          "Private"
                                                       :dashboard_id  dash-id
                                                       :collection_id coll-id
                                                       :creator_id    (mt/user->id :crowberto)}]
      (migrate-notification-to-dashboard! notif-id)
      (mt/with-non-admin-groups-no-collection-perms coll-id
        (mt/with-test-user :rasta
          (let [row (content-one {:items           [{:type "subscription" :id pulse-id}]
                                  :response_format "detailed"})]
            (is (some? (:error row))
                "an unreadable pulse must produce not-found, never another entity's content")
            (is (not= "notification/dashboard" (:payload_type row)))))))))

(deftest get-content-include-mixed-batch-test
  (testing "GHY-4140: include sections apply to the items whose type supports them and are
            silently skipped for the rest, so the advertised mixed-type batch works"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card      {card-id :id} {:dataset_query (venues-query)}]
      (mt/with-test-user :crowberto
        (let [[dash question] (content-results {:items   [{:type "dashboard" :id dash-id}
                                                          {:type "question"  :id card-id}]
                                                :include ["definition" "layout"]})]
          (testing "the dashboard gets layout and is not failed by the question-only section"
            (is (nil? (:error dash)))
            (is (some? (:layout dash)))
            (is (nil? (:definition dash))))
          (testing "the question gets definition and is not failed by the dashboard-only section"
            (is (nil? (:error question)))
            (is (some? (:definition question)))
            (is (nil? (:layout question)))))))))

(deftest get-content-definition-include-per-type-test
  (testing "GHY-4140: every type declaring a `definition` section actually produces one. Each
            builder swallows its own failures and the section is simply omitted when it returns
            nil, so a broken exporter looks exactly like a type that has nothing to export."
    (testing "measure — the aggregation clause"
      (mt/with-temp [:model/Measure {id :id} {:name       "M1"
                                              :creator_id (mt/user->id :rasta)
                                              :definition (measure-definition (lib/count))}]
        (mt/with-test-user :crowberto
          (let [row (content-one {:items [{:type "measure" :id id}] :include ["definition"]})]
            (is (nil? (:error row)))
            (is (some? (:definition row)) "the definition section is present")
            (is (= "count" (-> row :definition first first))
                "and carries the stored aggregation")))))
    (testing "segment — the filter clauses"
      (mt/with-temp [:model/Segment {id :id} {:name       "S1"
                                              :definition (let [mp (mt/metadata-provider)]
                                                            (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                (lib/filter (lib/= (lib.metadata/field mp (mt/id :venues :price)) 2))))}]
        (mt/with-test-user :crowberto
          (let [row (content-one {:items [{:type "segment" :id id}] :include ["definition"]})]
            (is (nil? (:error row)))
            (is (some? (:definition row)) "the definition section is present")
            (is (= "=" (-> row :definition first first))
                "and carries the stored filter")))))))

(deftest get-content-include-unknown-for-every-item-test
  (testing "GHY-4140: a section no item in the batch supports is a tool-level teaching error,
            so a typo never silently returns nothing"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (venues-query)}]
      (mt/with-test-user :crowberto
        (let [error (content-error {:items [{:type "question" :id card-id}] :include ["layout"]})]
          (is (re-find #"does not apply to type \"question\"" error))
          (is (re-find #"available for: \"dashboard\", \"document\"" error)))))))

(deftest get-content-settings-include-test
  (testing "GHY-4511: a question's stored visualization_settings read back — through the
            `visualization_settings` include, through `detailed`, and as a `fields` path. Without a read-back
            an agent cannot check a goal line, a series binding or a hidden column it just wrote."
    (let [settings {:graph.show_goal true :graph.goal_value 50000}]
      (mt/with-temp [:model/Card {card-id :id} {:type                   :question
                                                :display                :line
                                                :dataset_query          (venues-count-query)
                                                :visualization_settings settings}]
        (mt/with-test-user :crowberto
          (testing "the concise shape alone still leaves the blob out"
            (is (nil? (:visualization_settings
                       (content-one {:items [{:type "question" :id card-id}]})))))
          (testing "the include adds it to the concise shape"
            (is (= settings (:visualization_settings
                             (content-one {:items   [{:type "question" :id card-id}]
                                           :include ["visualization_settings"]})))))
          (testing "detailed carries it"
            (is (= settings (:visualization_settings
                             (content-one {:items           [{:type "question" :id card-id}]
                                           :response_format "detailed"})))))
          (testing "and `visualization_settings` is a valid fields path"
            (is (= {:visualization_settings settings}
                   (content-one {:items [{:type   "question" :id card-id
                                          :fields ["visualization_settings"]}]})))))))
    (testing "a card with nothing stored answers {} — an omitted section would read as
              \"not available\" rather than \"not set\""
      (mt/with-temp [:model/Card {card-id :id} {:type :model :dataset_query (venues-query)}]
        (mt/with-test-user :crowberto
          (is (= {} (:visualization_settings
                     (content-one {:items   [{:type "model" :id card-id}]
                                   :include ["visualization_settings"]})))))))))

(deftest get-content-named-field-with-no-value-answers-null-test
  (testing "GHY-4511: a `fields` path the card has no value for comes back null. The compact
            projection drops nils, so an empty object was the only answer either way and a
            caller could not tell an unset cache_ttl from a field get_content cannot read."
    (mt/with-temp [:model/Card {unset-id :id} {:dataset_query (venues-query)}
                   :model/Card {set-id :id}   {:dataset_query (venues-query) :cache_ttl 100}]
      (mt/with-test-user :crowberto
        (is (= {:cache_ttl nil}
               (content-one {:items [{:type "question" :id unset-id :fields ["cache_ttl"]}]})))
        (is (= {:cache_ttl 100}
               (content-one {:items [{:type "question" :id set-id :fields ["cache_ttl"]}]})))))))

(deftest get-content-dimensions-include-does-not-write-test
  (testing "GHY-4140: the dimensions include computes on read but never persists, so the tool's
            readOnlyHint holds"
    (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                :dataset_query (venues-count-query)}]
      (mt/with-test-user :crowberto
        (let [stored-before (metrics.tu/stored-dimension-list metric-id)
              row           (content-one {:items [{:type "metric" :id metric-id}] :include ["dimensions"]})]
          (is (nil? (:error row)))
          (is (contains? row :dimensions)
              "the dimensions section is present")
          (is (seq (:dimensions row))
              "a count metric over venues yields at least one groupable dimension")
          (is (= stored-before (metrics.tu/stored-dimension-list metric-id))
              "the read persisted nothing to the metric's dimension columns"))))))

(deftest get-content-document-read-does-not-log-a-view-test
  (testing "GHY-4140: `get_content` declares readOnlyHint, so a document read must not record a
            view. `documents/get-document` publishes `:event/document-read` by default, which bumps
            `view_count`, stamps `last_viewed_at`, writes a view_log row, and pushes the document
            onto the caller's recently-viewed list — filling a user's recents with an agent's reads."
    (mt/with-temp [:model/Document {doc-id :id}
                   {:document     {:type    "doc"
                                   :content [{:type    "paragraph"
                                              :content [{:type "text" :text "hello"}]}]}
                    :content_type "application/json+vnd.prose-mirror"
                    :view_count   0}]
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type "document" :id doc-id}]})]
          (is (nil? (:error row)))
          (is (re-find #"hello" (:content_markdown row))
              "the read still returns the body")))
      (is (= 0 (t2/select-one-fn :view_count :model/Document :id doc-id))
          "and left view_count alone"))))

(deftest get-content-dimensions-respects-a-curated-metric-test
  (testing "GHY-4140: a metric whose dimensions were curated keeps them authoritative on read, the way
            GET /api/metric/:id does. Reconciling a metric the MEASURE way — which is what
            compute-dimensions did for every entity type — re-adds a dimension its owner deliberately
            removed, and mints a fresh random id for every computed pair with no persisted mapping, so
            two reads of an unchanged metric disagree."
    (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                :database_id   (mt/id)
                                                :table_id      (mt/id :venues)
                                                :dataset_query (venues-count-query)}]
      ;; Curate through the persisted set, not through `get_content`'s output: the tool returns the
      ;; encoded wire shape the endpoints return, which the model's `:dimensions` transform will not
      ;; take back. Reading the fixture out of the tool under test would also make this test agree
      ;; with whatever shape the tool happens to emit.
      (let [seeded (:dimensions (metrics.tu/store-default-dimensions! metric-id))]
        (is (seq seeded) "the metric must have at least one dimension for this to prove anything")
        (metrics.tu/store-curated-dimensions! metric-id (vec (take 1 (metrics.tu/curated-dimensions metric-id))))
        (mt/with-test-user :crowberto
          (let [row   (content-one {:items [{:type "metric" :id metric-id}] :include ["dimensions"]})
                again (content-one {:items [{:type "metric" :id metric-id}] :include ["dimensions"]})]
            (is (= 1 (count (:dimensions row)))
                "the curated set is not auto-extended back to every computed pair")
            (is (= (:dimensions row) (:dimensions again))
                "and two reads of an unchanged metric agree — no freshly minted ids")))))))

(defn- rest-dimensions
  "The `dimensions`/`dimension_mappings` pair `GET /api/<route>/:id` returns."
  [route id]
  (select-keys (mt/user-http-request :crowberto :get 200 (str route "/" id))
               [:dimensions :dimension_mappings]))

(defn- mcp-dimensions
  "The same pair from `get_content`'s `dimensions` include."
  [type id]
  (select-keys (mt/with-test-user :crowberto
                 (content-one {:items [{:type type :id id}] :include ["dimensions"]}))
               [:dimensions :dimension_mappings]))

(defn- without-clause-uuids
  "`pair` with the MBQL `:lib/uuid` clause identifiers stripped. A mapping target is computed on each read and
   carries the same field ref under a freshly minted clause uuid each time, so the uuids differ between two reads
   that agree on everything that identifies the column."
  [pair]
  (match/replace-all pair #'map? (dissoc &match :lib/uuid)))

(deftest get-content-dimensions-match-the-rest-endpoint-test
  (testing "GHY-4140: the `dimensions` include documents itself as returning the same
            `dimensions`/`dimension_mappings` pair `GET /api/metric/:id` and `GET /api/measure/:id`
            return, but nothing ever compared the two."
    (testing "a metric that stores no dimensions"
      (mt/with-temp [:model/Card {metric-id :id} {:name          "Venue count"
                                                  :type          :metric
                                                  :database_id   (mt/id)
                                                  :table_id      (mt/id :venues)
                                                  :dataset_query (venues-count-query)}]
        (let [mcp  (mcp-dimensions "metric" metric-id)
              rest (rest-dimensions "metric" metric-id)]
          (testing "names its keys the way the endpoint does, not in the internal kebab shape"
            (is (= (into (sorted-set) (mapcat keys) (:dimensions rest))
                   (into (sorted-set) (mapcat keys) (:dimensions mcp)))))
          (testing "reports the default set — own-table and explicitly-joined columns — rather than
                    every FK-reachable column"
            (is (= (sort (map :name (:dimensions rest)))
                   (sort (map :name (:dimensions mcp))))))
          (testing "and every dimension matches, ids included: they are derived from the metric and its
                    columns, not generated, so two reads agree though neither stores anything"
            (is (= (:dimensions rest)
                   (:dimensions mcp)))
            (is (= (without-clause-uuids (:dimension_mappings rest))
                   (without-clause-uuids (:dimension_mappings mcp)))))
          (testing "and neither read stored the dimensions"
            (is (= {:curated_dimensions               nil
                    :dimensions_for_downgrade         nil
                    :dimension_mappings_for_downgrade nil}
                   (metrics.tu/stored-dimension-list metric-id)))))))
    (testing "a metric with a dimension whose column disappeared"
      (mt/with-temp [:model/Card {metric-id :id} {:name          "Venue count"
                                                  :type          :metric
                                                  :database_id   (mt/id)
                                                  :table_id      (mt/id :venues)
                                                  :dataset_query (venues-count-query)}]
        ;; Store the dimensions, then point one at a column that Venues does not have, so that it is orphaned — the
        ;; setup [[metabase.metrics.api-dimension-test]] uses.
        (metrics.tu/store-default-dimensions! metric-id)
        (let [orphan-id (metrics.tu/orphan-first-dimension! metric-id)
              mcp       (mcp-dimensions "metric" metric-id)
              rest      (rest-dimensions "metric" metric-id)]
          (testing "drops it, because the endpoint drops it unless asked for it"
            (is (not (contains? (into #{} (map :id) (:dimensions mcp)) orphan-id))))
          (testing "and the pair matches, but for the clause uuids of the mapping targets, which are computed on
                    each read"
            (is (= (without-clause-uuids rest)
                   (without-clause-uuids mcp)))))))
    (testing "a measure"
      (mt/with-temp [:model/Measure {measure-id :id} {:name       "M1"
                                                      :creator_id (mt/user->id :crowberto)
                                                      :definition (measure-definition (lib/count))}]
        (let [mcp  (mcp-dimensions "measure" measure-id)
              rest (rest-dimensions "measure" measure-id)]
          (testing "the pair matches outright"
            (is (= (without-clause-uuids rest)
                   (without-clause-uuids mcp)))))))))

(deftest get-content-measure-dimensions-respect-permissions-test
  (testing "the `dimensions` include of a measure leaves out the tables behind its foreign keys that the user can view
            but not query"
    (mt/with-temp [:model/Measure {measure-id :id} {:name       "M1"
                                                    :creator_id (mt/user->id :crowberto)
                                                    :definition (measure-definition (lib/count))}]
      (let [tables (fn [user-kw]
                     (into #{}
                           (map (comp :display_name :group))
                           (:dimensions (mt/with-test-user user-kw
                                          (content-one {:items   [{:type "measure" :id measure-id}]
                                                        :include ["dimensions"]})))))]
        (mt/with-no-data-perms-for-all-users!
          (doseq [[table create-queries] {:venues :query-builder, :categories :no}]
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id table) :perms/view-data :unrestricted)
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id table) :perms/create-queries create-queries))
          (is (= #{"Venues"} (tables :rasta)))
          (is (= #{"Venues" "Category"} (tables :crowberto))))))))

(deftest question-projection-is-canonical-test
  (testing "GHY-4140: there is one :question projection, carrying get_content's enrichments, so
            loading this tool cannot silently reshape what browse_collection projects. A future
            competing lean registration would drop these keys and fail here."
    (let [catalog (set (projections/catalog :question))]
      (is (contains? catalog "query_summary"))
      (is (contains? catalog "template_tags"))
      (is (contains? catalog "source_card_id")))
    (testing "the concise projection compacts nils rather than emitting them"
      (is (= {:id 1 :name "Q"}
             (projections/project :question :concise {:id 1 :name "Q" :description nil})))))
  (testing "the same holds for the projections metric_write and document_write share with this tool —
            each had a competing registration whose winner was decided by load order"
    (is (contains? (set (projections/catalog :metric)) "query_summary"))
    (is (contains? (set (projections/catalog :document)) "content_markdown"))))

(deftest dashboard-catalog-covers-parameter-value-sources-test
  (testing "BOT-2524: get_content can select every key a dashboard parameter's value source config can hold"
    (let [catalog     (set (projections/catalog :dashboard))
          config-keys (mu/map-schema-keys ::parameters.schema/values-source-config)
          paths       (into #{} (map #(str "parameters.values_source_config." (name %))) config-keys)]
      (is (seq config-keys))
      (is (= #{} (set/difference paths catalog))))))

(deftest get-content-dashboard-parameter-value-sources-test
  (testing "BOT-2524: a fields selection reaches into a static list and a card source"
    (mt/with-temp [:model/Card {card-id :id} {:name "Countries"}]
      (let [field-ref   [:field (mt/id :venues :name) nil]
            static-list {:id                   "country"
                         :name                 "Country"
                         :slug                 "country"
                         :type                 "string/="
                         :values_source_type   "static-list"
                         :values_source_config {:values ["US" "CA"]}}
            card-source {:id                   "region"
                         :name                 "Region"
                         :slug                 "region"
                         :type                 "string/="
                         :values_source_type   "card"
                         :values_source_config {:card_id card-id, :value_field field-ref}}]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:parameters [static-list card-source]}]
          (mt/with-test-user :crowberto
            (is (=? {:parameters [{:values_source_config {:values ["US" "CA"]}}
                                  {:values_source_config {:card_id     card-id
                                                          :value_field ["field" (mt/id :venues :name) nil]}}]}
                    (content-one {:items [{:type   "dashboard"
                                           :id     dash-id
                                           :fields ["parameters.values_source_config.values"
                                                    "parameters.values_source_config.card_id"
                                                    "parameters.values_source_config.value_field"]}]})))))))))

(deftest get-content-subscription-fields-covers-notification-shape-test
  (testing "GHY-4140: the subscription fields catalog covers the notification-backed shape, not
            just the pulse shape — both are reachable under type subscription, so handlers.* must
            validate as a fields path"
    (mt/with-temp [:model/Notification {notif-id :id} {:payload_type :notification/card
                                                       :creator_id   (mt/user->id :crowberto)
                                                       :active       true}]
      (migrate-notification-to-dashboard! notif-id)
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type   "subscription"
                                         :id     notif-id
                                         :fields ["handlers.channel_type"]}]})]
          (is (nil? (:error row))
              "handlers.* is a valid fields path for a notification-backed subscription"))))))

(deftest question-template-tags-read-from-either-stored-shape-test
  (testing "template_tags surface for both stored query shapes, keyed by name, so the read round-trips
            through question_write regardless of which surface created the card"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [tag {:id           "0f8266e0-5df9-4b95-a6d9-fea1e4a4c3ff"
                 :name         "min"
                 :display-name "Min"
                 :type         :number}]
        (testing "legacy shape: a name-keyed map under [:native :template-tags]"
          (mt/with-temp [:model/Card card {:dataset_query {:database (mt/id)
                                                           :type     :native
                                                           :native   {:query         "SELECT 1 WHERE x > {{min}}"
                                                                      :template-tags {"min" tag}}}
                                           :query_type :native}]
            (is (=? {:min {:name "min" :type "number"}}
                    (:template_tags (content-one {:items [{:type "question" :id (:id card)}]}))))))
        (testing "MBQL 5 shape: a tag vector on the native stage (what question_write stores)"
          (mt/with-temp [:model/Card card {:dataset_query {:lib/type :mbql/query
                                                           :database (mt/id)
                                                           :stages   [{:lib/type      :mbql.stage/native
                                                                       :native        "SELECT 1 WHERE x > {{min}}"
                                                                       :template-tags [tag]}]}
                                           :query_type :native}]
            (is (=? {:min {:name "min" :type "number"}}
                    (:template_tags (content-one {:items [{:type "question" :id (:id card)}]}))))))))))

(defn- native-card-query
  "A stored native `:dataset_query` over the test database, in the legacy shape."
  [sql]
  {:database (mt/id) :type :native :native {:query sql}})

(deftest native-question-summary-shows-the-query-head-test
  (testing "GHY-4518: a native question's query_summary is the head of its own query text. Lib's
            native-stage display name is the placeholder \"Native query\", which tells a caller
            reading the row nothing about what the card does."
    (mt/with-current-user (mt/user->id :crowberto)
      (testing "the SQL itself, collapsed onto one line"
        (mt/with-temp [:model/Card {card-id :id}
                       {:query_type    :native
                        :dataset_query (native-card-query
                                        "select date_trunc('month', placed_at)\n  from orders\n group by 1")}]
          (is (= "SQL: select date_trunc('month', placed_at) from orders group by 1"
                 (:query_summary (content-one {:items [{:type "question" :id card-id}]}))))))
      (testing "a long query is truncated to a bounded head, marked with an ellipsis"
        (let [sql (str "select " (str/join ", " (repeat 100 "a_fairly_long_column_name")) " from orders")]
          (mt/with-temp [:model/Card {card-id :id}
                         {:query_type :native :dataset_query (native-card-query sql)}]
            (let [summary (:query_summary (content-one {:items [{:type "question" :id card-id}]}))]
              (is (str/starts-with? summary "SQL: select a_fairly_long_column_name"))
              (is (str/ends-with? summary "…"))
              (is (< (count summary) 320)
                  "the summary stays a summary — a whole query belongs in include: definition")))))
      (testing "an MBQL question keeps the Lib description"
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (venues-count-query)}]
          (let [summary (:query_summary (content-one {:items [{:type "question" :id card-id}]}))]
            (is (some? summary))
            (is (not (str/starts-with? summary "SQL: ")))))))))

(deftest native-question-summary-still-withholds-unreadable-source-cards-test
  (testing "GHY-4518 must not reopen GHY-4510: a native query names its source card in a template
            tag, so the SQL head goes behind the same gate the Lib description sits behind."
    (mt/with-temp [:model/Collection {locked-id :id} {}
                   :model/Card {secret-id :id} {:collection_id locked-id
                                                :name          "SECRET-SourceCard-NORTHWIND"
                                                :dataset_query (venues-query)}]
      (mt/with-temp [:model/Card {wrapper-id :id}
                     {:query_type    :native
                      :dataset_query {:database (mt/id)
                                      :type     :native
                                      :native   {:query "select * from {{#card}}"
                                                 :template-tags
                                                 {"card" {:id           "3f3c6e10-1bbb-4a2e-9b6e-2a2d3c4e5f60"
                                                          :name         "card"
                                                          :display-name "card"
                                                          :type         :card
                                                          :card-id      secret-id}}}}}]
        (mt/with-non-admin-groups-no-collection-perms locked-id
          (testing "an admin, who can read the source, gets the SQL head"
            (mt/with-test-user :crowberto
              (is (str/starts-with? (:query_summary (content-one {:items [{:type "question" :id wrapper-id}]}))
                                    "SQL: select * from"))))
          (testing "a caller who cannot read the source gets no summary at all"
            (mt/with-test-user :rasta
              (let [row (content-one {:items [{:type "question" :id wrapper-id}]})]
                (is (nil? (:error row)) "the wrapper itself is readable")
                (is (nil? (:query_summary row)))))))))))

(deftest question-carries-its-database-name-test
  (testing "GHY-4518: a question read names its database, so turning `database_id` into a name does
            not cost a second search call"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (venues-query)}]
      (mt/with-test-user :crowberto
        (let [row (content-one {:items [{:type "question" :id card-id}]})]
          (is (= (t2/select-one-fn :name :model/Database :id (mt/id)) (:database_name row)))
          (is (= (mt/id) (:database_id row))
              "the id stays — the name is additional, not a replacement"))))))

(deftest get-content-not-found-parity-across-types-test
  (testing "the not-found collapse holds for every type, not just question: a nonexistent id and an
            existing-but-unreadable one are indistinguishable apart from the id. Each type has its
            own fetch fn, so parity on one proves nothing about the others.

            Snippet is not in the loop: snippets live in the `snippets` collection namespace rather
            than under the restricted collection, so this fixture cannot make one unreadable."
    (mt/with-temp [:model/Collection {coll-id :id}    {}
                   :model/Card       {card-id :id}    {:collection_id coll-id :dataset_query (venues-query)}
                   :model/Card       {model-id :id}   {:collection_id coll-id :type :model
                                                       :dataset_query (venues-query)}
                   :model/Dashboard  {dash-id :id}    {:collection_id coll-id}
                   :model/Document   {doc-id :id}     {:collection_id coll-id
                                                       :document      {:type "doc" :content []}}]
      (mt/with-non-admin-groups-no-collection-perms coll-id
        (mt/with-test-user :rasta
          (doseq [[type existing-id] [["question"   card-id]
                                      ["model"      model-id]
                                      ["dashboard"  dash-id]
                                      ["document"   doc-id]
                                      ["collection" coll-id]]]
            (testing type
              (let [unreadable (:error (content-one {:items [{:type type :id existing-id}]}))
                    missing    (:error (content-one {:items [{:type type :id 999999999}]}))]
                (is (some? unreadable) "an unreadable entity is an error, not a silent success")
                (is (some? missing) "a nonexistent id is an error")
                (is (= (str/replace unreadable (str existing-id) "ID")
                       (str/replace missing "999999999" "ID"))
                    (str "the two messages must differ only by the id, or the error text tells the "
                         "caller which ids exist. unreadable=" (pr-str unreadable)
                         " missing=" (pr-str missing)))))))))))

(deftest get-content-reads-archived-content-test
  (testing "archived (trashed) content is readable rather than hidden — an agent asked to restore
            something has to be able to read it first — and the read reports the archived state so
            the agent is not misled into treating it as live."
    (mt/with-temp [:model/Card       {card-id :id} {:name "Trashed Q" :archived true
                                                    :dataset_query (venues-query)}
                   :model/Collection {coll-id :id} {:name "Trashed Coll" :archived true}
                   :model/Document   {doc-id :id}  {:name "Trashed Doc" :archived true
                                                    :document {:type "doc" :content []}}]
      (mt/with-test-user :crowberto
        (doseq [[type id label] [["question"   card-id "Trashed Q"]
                                 ["collection" coll-id "Trashed Coll"]
                                 ["document"   doc-id  "Trashed Doc"]]]
          (testing type
            (let [row (content-one {:items [{:type type :id id}]})]
              (is (nil? (:error row)) "archived content reads rather than 404ing")
              (is (= label (:name row)) "and comes back identified")
              (is (true? (:archived row))
                  "the archived flag is reported — a read that omitted it would present trashed
                   content as live"))))))
    (testing "a live entity of the same type reports archived false, so the flag above is not
              constant-true"
      (mt/with-temp [:model/Card {card-id :id} {:name "Live Q" :dataset_query (venues-query)}]
        (mt/with-test-user :crowberto
          (is (false? (:archived (content-one {:items [{:type "question" :id card-id}]})))))))))

(deftest get-content-numeric-string-id-test
  (testing "GHY-4498: a numeric id serialized as a JSON string reads the same row as the integer,
            including for the types that have no entity_id column"
    (notification.tu/with-card-notification
      [notification {:card         {:dataset_query (venues-query)}
                     :notification {:creator_id (mt/user->id :crowberto)}
                     :handlers     []}]
      (mt/with-temp [:model/Card {card-id :id} {:name "numeric string id card"}]
        (mt/with-test-user :crowberto
          (testing "a question"
            (let [row (content-one {:items [{:type "question" :id (str card-id)}]})]
              (is (nil? (:error row)))
              (is (= card-id (:id row)))))
          (testing "an alert, which is numeric-only"
            (let [row (content-one {:items [{:type "alert" :id (str (:id notification))}]})]
              (is (nil? (:error row)))
              (is (= (:id notification) (:id row)))))
          (testing "a string that only looks numeric is still rejected"
            (is (re-find #"numeric id"
                         (:error (content-one {:items [{:type "alert" :id "0"}]}))))))))))
