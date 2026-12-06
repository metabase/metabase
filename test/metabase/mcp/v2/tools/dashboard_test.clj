(ns metabase.mcp.v2.tools.dashboard-test
  "Contract tests for the `dashboard_write` v2 MCP tool, driven through
   [[metabase.mcp.v2.registry/call-tool]] — the same seam the JSON-RPC route uses — so scope
   gating, nil-arg stripping, Malli validation, and teaching-error conversion are exercised for
   free. The op grammar itself is covered by `metabase.metabot.toolkit.dashboard-ops-test`; this suite
   pins the tool's contract, permission inheritance, and dry-run behavior on top of it."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.collections.models.collection :as collection]
   [metabase.dashboards.write :as dashboards.write]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.dashboard-errors :as dashboard-errors]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   ;; Registers the tool the assertions below drive.
   [metabase.mcp.v2.tools.dashboard :as tools.dashboard]
   [metabase.metabot.toolkit.dashboard-ops :as dashboard-ops]
   [metabase.metabot.toolkit.dashboard-write :as dashboard-write]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment tools.dashboard/keep-me)

(defn- call-tool!
  [user scopes tool args]
  (mt/with-current-user (if (keyword? user) (mt/user->id user) user)
    (registry/call-tool scopes nil tool args)))

(defn- tool-result
  [{:keys [result error]}]
  (when error
    (throw (ex-info (str "tool call rejected: " (message/render (:message error))) {:error error})))
  (when (:isError result)
    (throw (ex-info (str "tool call failed: " (-> result :content first :text))
                    {:result result})))
  (-> result :content first :text v2.tu/strip-data-boundary json/decode+kw))

(defn- tool-error
  [{:keys [result error]}]
  (cond
    error             (message/render (:message error))
    (:isError result) (-> result :content first :text)
    :else             (throw (ex-info "expected a tool error, got success" {:result result}))))

(defn- wire
  [x]
  (-> x json/encode json/decode+kw))

(deftest create-dashboard-test
  (testing "GHY-4147: method create makes a dashboard and returns it in concise projection form"
    (mt/with-model-cleanup [:model/Dashboard]
      (let [result (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                            (wire {:method "create" :name "Sales"
                                                   :description "Quarterly numbers"})))]
        (is (pos-int? (:id result)))
        (is (= "Sales" (:name result)))
        (testing "concise projection keys only"
          (is (= #{:id :name :description :tabs :parameters :dashcards}
                 (into #{} (keys result)))))))))

(deftest create-collection-target-test
  (mt/with-model-cleanup [:model/Dashboard]
    (let [create! (fn [args]
                    (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                             (wire (merge {:method "create"} args)))))]
      (testing "GHY-4218: an omitted collection_id saves to the caller's personal collection"
        (is (= (:id (collection/user->personal-collection (mt/user->id :crowberto)))
               (t2/select-one-fn :collection_id :model/Dashboard
                                 :id (:id (create! {:name "dashboard-test personal"}))))))
      (testing "GHY-4218: collection_id \"root\" still saves to the root collection"
        (is (nil? (t2/select-one-fn :collection_id :model/Dashboard
                                    :id (:id (create! {:name "dashboard-test root" :collection_id "root"}))))))
      (testing "GHY-4218: an explicit collection_id is unaffected"
        (mt/with-temp [:model/Collection {coll-id :id} {}]
          (is (= coll-id
                 (t2/select-one-fn :collection_id :model/Dashboard
                                   :id (:id (create! {:name "dashboard-test explicit"
                                                      :collection_id coll-id}))))))))))

(deftest create-requires-name-test
  (testing "GHY-4147: create without a name is a teaching error, not a schema dump"
    (is (re-find #"\"name\" is required"
                 (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write" (wire {:method "create"})))))))

(deftest dashboard-columns-follow-dashboard-schema-test
  (testing "names and widths outside the Dashboard schema entries are refused by the argument schema"
    (are [args field]
         (let [error (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                             (wire (merge {:method "create"} args))))]
           (and (str/starts-with? error "Invalid arguments: ")
                (str/includes? error field)))
      {:name "   "}                 "name"
      {:name "Sales" :width "wide"} "width")))

(deftest update-requires-id-test
  (testing "GHY-4147: update without an id is a teaching error"
    (is (re-find #"\"id\" is required"
                 (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write" (wire {:method "update"})))))))

(deftest unknown-op-lists-the-valid-ops-test
  (testing "an unknown op, refused by the registry before the handler runs, names the ops there are"
    (is (re-find #"\"op\": \"should be one of: add_card, add_text, .*, unwire_parameter\""
                 (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                         (wire {:method "create" :name "Sales" :ops [{:op "frobnicate"}]})))))))

(deftest create-with-ops-in-one-call-test
  (testing "GHY-4147: create accepts ops, so a dashboard and its cards land in a single call"
    (mt/with-model-cleanup [:model/Dashboard]
      (mt/with-temp [:model/Card card {:name "Revenue"}]
        (let [result (tool-result
                      (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                  (wire {:method "create" :name "Sales"
                                         :ops [{:op "add_card" :id -1 :card_id (:id card)}]})))]
          (is (= 1 (count (:dashcards result))))
          (is (= (:id card) (get-in result [:dashcards 0 :card :id])))
          (testing "the dashcard got a real id, not the temp one"
            (is (pos-int? (get-in result [:dashcards 0 :id])))))))))

(deftest add-card-with-restricted-timeline-to-shared-dashboard-test
  (testing "adding a card to a shared dashboard needs read access to the timelines it shows, as in the REST writer"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card card {:display                :line
                                       :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard dashboard {:public_uuid (str (random-uuid))}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (is (re-find #"You don't have permissions to do that"
                     (tool-error (call-tool! :rasta v2.tu/all-scopes "dashboard_write"
                                             (wire {:method "update" :id (:id dashboard)
                                                    :ops [{:op "add_card" :id -1 :card_id (:id card)}]})))))
        (is (empty? (t2/select :model/DashboardCard :dashboard_id (:id dashboard))))))))

(deftest add-card-with-restricted-goal-to-shared-dashboard-test
  (testing "adding a card to a shared dashboard needs read access to the sources of its goals, as in the REST writer"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Card goal-source {:collection_id (:id restricted)}
                     :model/Card card {:display                :gauge
                                       :visualization_settings {:gauge.segments [{:min   {:type   "card"
                                                                                          :id     (:id goal-source)
                                                                                          :column "count"}
                                                                                  :max   100
                                                                                  :color "red"}]}}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (doseq [[sharing dashboard-props] [["public"   {:public_uuid (str (random-uuid))}]
                                           ["embedded" {:enable_embedding true}]]]
          (testing sharing
            (mt/with-temp [:model/Dashboard dashboard dashboard-props]
              (letfn [(add-card! [user]
                        (call-tool! user v2.tu/all-scopes "dashboard_write"
                                    (wire {:method "update" :id (:id dashboard)
                                           :ops [{:op "add_card" :id -1 :card_id (:id card)}]})))]
                (is (re-find #"You don't have permissions to do that"
                             (tool-error (add-card! :rasta))))
                (is (empty? (t2/select :model/DashboardCard :dashboard_id (:id dashboard))))
                (testing "a user who can read the goal source can add it"
                  (tool-result (add-card! :crowberto))
                  (is (= [(:id card)]
                         (map :card_id (t2/select :model/DashboardCard :dashboard_id (:id dashboard))))))))))
        (testing "private: the same user can add it"
          (mt/with-temp [:model/Dashboard dashboard {}]
            (tool-result (call-tool! :rasta v2.tu/all-scopes "dashboard_write"
                                     (wire {:method "update" :id (:id dashboard)
                                            :ops [{:op "add_card" :id -1 :card_id (:id card)}]})))
            (is (= [(:id card)]
                   (map :card_id (t2/select :model/DashboardCard :dashboard_id (:id dashboard)))))))))))

(deftest duplicate-dashcard-with-inaccessible-goal-test
  (testing "a new dashcard may carry a goal the caller cannot read when the dashboard already carries it, as in the REST writer"
    (mt/with-temp [:model/Collection restricted {}
                   :model/Card goal-source {:collection_id (:id restricted)}
                   :model/Card card {:display :gauge}
                   :model/Dashboard dashboard {}
                   :model/DashboardCard dashcard {:dashboard_id           (:id dashboard)
                                                  :card_id                (:id card)
                                                  :visualization_settings {:gauge.segments [{:min   {:type   "card"
                                                                                                     :id     (:id goal-source)
                                                                                                     :column "count"}
                                                                                             :max   100
                                                                                             :color "red"}]}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
      (tool-result (call-tool! :rasta v2.tu/all-scopes "dashboard_write"
                               (wire {:method "update" :id (:id dashboard)
                                      :ops [{:op "duplicate_card" :id -1 :dashcard_id (:id dashcard)}]})))
      (is (= [(:id goal-source) (:id goal-source)]
             (map #(get-in % [:visualization_settings :gauge.segments 0 :min :id])
                  (t2/select :model/DashboardCard :dashboard_id (:id dashboard))))))))

(deftest move-card-between-tabs-on-shared-dashboard-test
  (testing "deleting a tab and re-adding its card on another tab in one update exposes nothing new, as in REST"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card card {:display                :line
                                       :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard dashboard {:public_uuid (str (random-uuid))}
                     :model/DashboardTab tab-a {:dashboard_id (:id dashboard) :name "A" :position 0}
                     :model/DashboardTab tab-b {:dashboard_id (:id dashboard) :name "B" :position 1}
                     :model/DashboardCard _ {:dashboard_id (:id dashboard) :dashboard_tab_id (:id tab-a)
                                             :card_id (:id card) :row 0 :col 0 :size_x 4 :size_y 4}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (mt/with-current-user (mt/user->id :rasta)
          (dashboards.write/update-dashboard!
           (:id dashboard)
           {:tabs      [tab-b]
            :dashcards [{:id -1 :card_id (:id card) :dashboard_tab_id (:id tab-b)
                         :row 0 :col 0 :size_x 4 :size_y 4}]}))
        (is (= [(:id tab-b)]
               (map :dashboard_tab_id (t2/select :model/DashboardCard :dashboard_id (:id dashboard)))))))))

(deftest create-with-a-bad-op-writes-nothing-test
  (testing "GHY-4147: a create whose ops fail leaves no dashboard behind — otherwise the agent sees
            an error, retries, and ends up with a pile of empty dashboards"
    (mt/with-model-cleanup [:model/Dashboard]
      (mt/with-temp [:model/Card card {}]
        (let [before (t2/count :model/Dashboard)
              err    (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                             (wire {:method "create" :name "Sales"
                                                    :ops [{:op "add_card" :id -1 :card_id (:id card)}
                                                          {:op "remove" :dashcard_id 999999}]})))]
          (is (re-find #"op 1" err))
          (is (= before (t2/count :model/Dashboard))))))))

(deftest create-rolls-back-when-the-second-save-fails-test
  (testing "GHY-4501: `create` with ops writes the row, then applies the ops in a second save. A
            failure in that second save must take the row with it — otherwise the agent sees an
            error, is told to retry, and leaves a pile of empty dashboards behind. The pre-compile
            above catches a bad OP; it cannot catch a save that fails for any other reason, which is
            what happened in the field."
    (mt/with-model-cleanup [:model/Dashboard]
      (mt/with-temp [:model/Card card {}]
        (let [before (t2/count :model/Dashboard)]
          ;; Fail only the real save: the pre-compile runs validate-only and never gets here.
          (mt/with-dynamic-fn-redefs [dashboards.write/update-dashboard!
                                      (fn [& _] (throw (ex-info "boom" {})))]
            (is (some? (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                               (wire {:method "create" :name "Sales"
                                                      :ops [{:op "add_card" :id -1 :card_id (:id card)}]}))))
                "the call reports an error"))
          (is (= before (t2/count :model/Dashboard))
              "and leaves no dashboard behind"))))))

(deftest ops-are-atomic-test
  (testing "GHY-4147: a batch with a bad op writes nothing — the error names the op index"
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}
                   :model/Card      card {}]
      (let [err (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                        (wire {:method "update" :id (:id dash)
                                               :ops [{:op "add_card" :id -1 :card_id (:id card)}
                                                     {:op "remove" :dashcard_id 999999}]})))]
        (is (re-find #"op 1" err))
        (is (zero? (t2/count :model/DashboardCard :dashboard_id (:id dash))))))))

(deftest validate-only-writes-nothing-test
  (testing "GHY-4147: validate_only returns the would-be layout without touching the database"
    (mt/with-temp [:model/Dashboard dash {:name "Sales" :description "Quarterly numbers"}
                   :model/Card      card {:name "Revenue"}]
      (let [args      {:method "update" :id (:id dash)
                       :ops [{:op "add_card" :id -1 :card_id (:id card)}]}
            dry       (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                               (wire (assoc args :validate_only true))))]
        (is (= 1 (count (:dashcards dry))))
        (is (zero? (t2/count :model/DashboardCard :dashboard_id (:id dash))))
        (testing "the dry run's shape matches a real response, so a caller can read it the same way"
          (let [real (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write" (wire args)))]
            (is (= (into #{} (keys real)) (into #{} (keys dry))))
            (is (= (into #{} (keys (first (:dashcards real))))
                   (into #{} (keys (first (:dashcards dry))))))))))))

(deftest placed-card-pushes-cards-down-test
  (mt/with-temp [:model/Dashboard     dash {:name "Sales"}
                 :model/Card          card {:name "Revenue"}
                 :model/DashboardCard left {:dashboard_id (:id dash) :card_id (:id card)
                                            :row 0 :col 0 :size_x 12 :size_y 6}
                 :model/DashboardCard right {:dashboard_id (:id dash) :card_id (:id card)
                                             :row 0 :col 12 :size_x 12 :size_y 6}]
    (let [args {:method "update" :id (:id dash)
                :ops    [{:op "resize" :dashcard_id (:id left) :size {:size_x 24 :size_y 6}}]}]
      (testing "a dry run reports the card the resize would push down, and writes nothing"
        (let [dry (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                           (wire (assoc args :validate_only true))))]
          (is (= [(:id right)] (:pushed_dashcard_ids dry)))
          (is (= 0 (t2/select-one-fn :row :model/DashboardCard :id (:id right))))))
      (testing "the save pushes the covered card down and lists it"
        (let [saved (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write" (wire args)))]
          (is (= [(:id right)] (:pushed_dashcard_ids saved)))
          (is (= 6 (t2/select-one-fn :row :model/DashboardCard :id (:id right))))))
      (testing "a save that moves nothing has no pushed_dashcard_ids"
        (is (not (contains? (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write" (wire args)))
                            :pushed_dashcard_ids)))))))

(defn- category-target
  "A filter mapping target on the venues category field."
  []
  [:dimension [:field (mt/id :venues :category_id) nil]])

(deftest replace-card-reports-dropped-connections-test
  (mt/with-temp [:model/Card          old  {:name "Old revenue"}
                 :model/Card          new  {:name "New revenue"}
                 :model/Dashboard     dash {:name       "Sales"
                                            :parameters [{:id   "cat"
                                                          :name "Category"
                                                          :slug "category"
                                                          :type "category"}]}
                 :model/DashboardCard dc   {:dashboard_id       (:id dash)
                                            :card_id            (:id old)
                                            :parameter_mappings [{:parameter_id "cat"
                                                                  :card_id      (:id old)
                                                                  :target       (category-target)}]}]
    (let [args {:method "update"
                :id     (:id dash)
                :ops    [{:op "replace_card", :dashcard_id (:id dc), :card_id (:id new)}]}]
      (testing "a token that can't read the dashboard back isn't told about the dropped connections"
        (is (= #{:id :note}
               (set (keys (tool-result (call-tool! :crowberto #{"agent:content:write"} "dashboard_write"
                                                   (wire (assoc args :validate_only true)))))))))
      (doseq [validate-only? [true false]]
        (testing (if validate-only? "dry run" "save")
          (is (= [{:parameter_id "cat", :dashcard_id (:id dc), :card_id (:id new), :series false}]
                 (-> (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                 (wire (assoc args :validate_only validate-only?)))
                     tool-result
                     :dropped_connections))))))))

(defn- venues-query
  "A query on the venues table, for a card a filter can be wired to."
  []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn- do-with-series-dashboard!
  "Call `f` with `{:dash-id :dc-id :open-card :hidden-card}` for a dashboard whose one dashcard shows two venues
  cards, both connected to its `cat` filter, one of them in a collection the non-admin groups can't read, being the
  dashcard's own card when `primary-hidden?` and its series card otherwise."
  [primary-hidden? f]
  (mt/with-model-cleanup [:model/Collection]
    (let [[{open-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
          [{locked-id :id}] (collection/create-collections! [{:name (mt/random-name)}])]
      (mt/with-temp [:model/Dashboard {dash-id :id} {:name          "Sales"
                                                     :collection_id open-id
                                                     :parameters    [{:id   "cat"
                                                                      :name "Category"
                                                                      :slug "category"
                                                                      :type "category"}]}
                     :model/Card {open-card :id} {:collection_id open-id
                                                  :dataset_query (venues-query)}
                     :model/Card {hidden-card :id} {:collection_id locked-id
                                                    :dataset_query (venues-query)}]
        (let [[primary series] (if primary-hidden? [hidden-card open-card] [open-card hidden-card])]
          (mt/with-temp [:model/DashboardCard       {dc-id :id} {:dashboard_id       dash-id
                                                                 :card_id            primary
                                                                 :parameter_mappings
                                                                 (for [card-id [primary series]]
                                                                   {:parameter_id "cat"
                                                                    :card_id      card-id
                                                                    :target       [:dimension
                                                                                   [:field (mt/id :venues :price) nil]]})}
                         :model/DashboardCardSeries _           {:dashboardcard_id dc-id
                                                                 :card_id          series
                                                                 :position         0}]
            (mt/with-non-admin-groups-no-collection-perms locked-id
              (f {:dash-id dash-id, :dc-id dc-id, :open-card open-card, :hidden-card hidden-card}))))))))

(deftest dropped-connections-leave-out-unreadable-cards-test
  (testing "a lost connection to a series card the user can't read isn't reported, as redaction hides its mapping"
    (do-with-series-dashboard!
     false
     (fn [{:keys [dash-id dc-id hidden-card]}]
       (let [args (wire {:method        "update"
                         :id            dash-id
                         :validate_only true
                         :ops           [{:op           "wire_parameter"
                                          :parameter_id "cat"
                                          :dashcard_id  dc-id
                                          :target_field (mt/id :venues :price)}]})]
         (is (=? [{:card_id hidden-card, :series true}]
                 (:dropped_connections (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write" args))))
             "a user who can read the card is told")
         (is (not (contains? (tool-result (call-tool! :rasta v2.tu/all-scopes "dashboard_write" args))
                             :dropped_connections))))))))

(deftest dropped-connections-leave-out-dashcards-with-unreadable-cards-test
  (testing "a series card's lost connection isn't reported when redaction hides the dashcard's own card"
    (do-with-series-dashboard!
     true
     (fn [{:keys [dash-id dc-id open-card]}]
       ;; No op can drop this connection for a user who can't read the dashcard's card, since every op that
       ;; reaches it names that card, so this calls the filter directly.
       (let [dropped [{:parameter_id "cat", :dashcard_id dc-id, :card_id open-card, :series true}]
             visible (fn [user]
                       (mt/with-test-user user
                         (let [dash (-> (t2/select-one :model/Dashboard :id dash-id)
                                        (t2/hydrate [:dashcards :series :card]))]
                           (#'tools.dashboard/visible-connections dash dash dropped))))]
         (is (= dropped (visible :crowberto)) "a user who can read the card is told")
         (is (empty? (visible :rasta))))))))

(deftest dropped-connections-leave-out-replaced-unreadable-cards-test
  (testing "a hidden card's lost connection isn't reported when replace_card puts a readable card in its place"
    (do-with-series-dashboard!
     true
     (fn [{:keys [dash-id dc-id]}]
       (mt/with-temp [:model/Card {readable-card :id} {:dataset_query (venues-query)}]
         (let [args (fn [validate-only?]
                      (wire {:method        "update"
                             :id            dash-id
                             :validate_only validate-only?
                             :ops           [{:op "replace_card", :dashcard_id dc-id, :card_id readable-card}]}))
               call (fn [user validate-only?]
                      (tool-result (call-tool! user v2.tu/all-scopes "dashboard_write" (args validate-only?))))]
           (is (=? [{:card_id readable-card, :series false}] (:dropped_connections (call :crowberto true)))
               "a user who can read the hidden card is told")
           (doseq [validate-only? [true false]]
             (testing (if validate-only? "dry run" "save")
               (let [result (call :rasta validate-only?)]
                 (is (= dash-id (:id result)))
                 (is (not (contains? result :dropped_connections))))))))))))

(deftest dropped-connections-report-replacements-with-unreadable-cards-test
  (testing "a connection the user saw is reported without the card when replace_card puts a hidden card in its place"
    (mt/with-model-cleanup [:model/Collection]
      (let [[{open-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
            [{locked-id :id}] (collection/create-collections! [{:name (mt/random-name)}])]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:name          "Sales"
                                                       :collection_id open-id
                                                       :parameters    [{:id   "cat"
                                                                        :name "Category"
                                                                        :slug "category"
                                                                        :type "category"}]}
                       :model/Card {open-card :id} {:collection_id open-id
                                                    :dataset_query (venues-query)}
                       :model/Card {hidden-card :id} {:collection_id locked-id
                                                      :dataset_query (venues-query)}
                       :model/DashboardCard {dc-id :id} {:dashboard_id       dash-id
                                                         :card_id            open-card
                                                         :parameter_mappings [{:parameter_id "cat"
                                                                               :card_id      open-card
                                                                               :target       (category-target)}]}
                       :model/DashboardCard _ {:dashboard_id dash-id
                                               :card_id      hidden-card
                                               :row          6}]
          (mt/with-non-admin-groups-no-collection-perms locked-id
            (let [call (fn [user validate-only?]
                         (-> (call-tool! user v2.tu/all-scopes "dashboard_write"
                                         (wire {:method        "update"
                                                :id            dash-id
                                                :validate_only validate-only?
                                                :ops           [{:op          "replace_card"
                                                                 :dashcard_id dc-id
                                                                 :card_id     hidden-card}]}))
                             tool-result
                             :dropped_connections))]
              (is (= [{:parameter_id "cat", :dashcard_id dc-id, :card_id hidden-card, :series false}]
                     (call :crowberto true))
                  "a user who can read the new card is told its id")
              (doseq [validate-only? [true false]]
                (testing (if validate-only? "dry run" "save")
                  (is (= [{:parameter_id "cat", :dashcard_id dc-id, :card_id nil, :series false}]
                         (call :rasta validate-only?))))))))))))

(deftest dropped-connections-leave-out-promoted-unreadable-series-test
  (testing "a hidden series card's lost connection isn't reported when replace_card promotes that card"
    (mt/with-model-cleanup [:model/Collection]
      (let [[{open-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
            [{locked-id :id}] (collection/create-collections! [{:name (mt/random-name)}])]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:name          "Sales"
                                                       :collection_id open-id
                                                       :parameters    [{:id   "cat"
                                                                        :name "Category"
                                                                        :slug "category"
                                                                        :type "category"}]}
                       :model/Card {open-card :id} {:collection_id open-id
                                                    :dataset_query (venues-query)}
                       :model/Card {hidden-card :id} {:collection_id locked-id
                                                      :dataset_query (venues-query)}
                       :model/DashboardCard {dc-id :id} {:dashboard_id dash-id
                                                         :card_id      open-card
                                                         ;; Only the series card is connected.
                                                         :parameter_mappings
                                                         [{:parameter_id "cat"
                                                           :card_id      hidden-card
                                                           :target       (category-target)}]}
                       :model/DashboardCardSeries _ {:dashboardcard_id dc-id
                                                     :card_id          hidden-card
                                                     :position         0}]
          (mt/with-non-admin-groups-no-collection-perms locked-id
            (let [call (fn [user]
                         (tool-result (call-tool! user v2.tu/all-scopes "dashboard_write"
                                                  (wire {:method        "update"
                                                         :id            dash-id
                                                         :validate_only true
                                                         :ops           [{:op          "replace_card"
                                                                          :dashcard_id dc-id
                                                                          :card_id     hidden-card}]}))))]
              (is (=? [{:parameter_id "cat", :card_id hidden-card}] (:dropped_connections (call :crowberto)))
                  "a user who can read the series card is told")
              (is (not (contains? (call :rasta) :dropped_connections))))))))))

(def ^:private gone-filter
  "The dashboard filter the archived-subscription tests remove."
  {:id   "gone"
   :name "Gone"
   :slug "gone"
   :type "category"})

(defn- remove-gone-filter!
  "The `dashboard_write` result of `user`, holding `scopes`, removing the filter `gone` from `dash`."
  [user scopes dash]
  (tool-result (call-tool! user scopes "dashboard_write"
                           (wire {:method "update"
                                  :id     (:id dash)
                                  :ops    [{:op "remove_parameter", :parameter_id "gone"}]}))))

(deftest remove-parameter-reports-archived-subscriptions-test
  (mt/with-fake-inbox
    (mt/with-temp [:model/Dashboard             dash             {:name       "Sales"
                                                                  :parameters [gone-filter]}
                   :model/Pulse                 {pulse-id :id}   {:dashboard_id (:id dash)
                                                                  :creator_id   (mt/user->id :rasta)
                                                                  ;; Saved before the filter was renamed "Gone".
                                                                  :parameters   [{:id    "gone"
                                                                                  :name  "Old name"
                                                                                  :value ["a"]}]}
                   :model/PulseChannel          {channel-id :id} {:channel_type :email
                                                                  :pulse_id     pulse-id
                                                                  :enabled      true}
                   :model/PulseChannelRecipient _                {:pulse_channel_id channel-id
                                                                  :user_id          (mt/user->id :crowberto)}]
      (testing "removing a filter a subscription uses reports the subscription it archived, without its values"
        (is (= [{:id              pulse-id
                 :filters         [{:id "gone", :name "Gone"}]
                 :already_broken  false
                 :creator         "Rasta Toucan"
                 :channels        ["email"]
                 :recipient_count 1}]
               (:archived_subscriptions (remove-gone-filter! :crowberto v2.tu/all-scopes dash))))))))

(deftest unreadable-archived-subscription-is-only-counted-test
  (testing "a subscription the caller can't read adds to the count and is left out of the list"
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard    dash        {:name       "Sales"
                                                      :parameters [gone-filter]}
                     :model/Pulse        {own :id}   {:dashboard_id (:id dash)
                                                      :creator_id   (mt/user->id :rasta)
                                                      :parameters   [{:id "gone", :name "Gone", :value ["a"]}]}
                     :model/Pulse        {other :id} {:dashboard_id (:id dash)
                                                      :creator_id   (mt/user->id :crowberto)
                                                      :parameters   [{:id "gone", :name "Gone", :value ["b"]}]}
                     :model/PulseChannel _           {:channel_type :slack
                                                      :pulse_id     other
                                                      :details      {:channel "#private"}
                                                      :enabled      true}]
        (is (=? {:archived_subscriptions      [{:id own, :creator "Rasta Toucan"}]
                 :archived_subscription_count 2}
                (remove-gone-filter! :rasta v2.tu/all-scopes dash)))))))

(deftest only-unreadable-archived-subscriptions-test
  (testing "when the caller can read none of the archived subscriptions, the result has only their count"
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard dash {:name       "Sales"
                                            :parameters [gone-filter]}
                     :model/Pulse     _    {:dashboard_id (:id dash)
                                            :creator_id   (mt/user->id :crowberto)
                                            :parameters   [{:id "gone", :name "Gone", :value ["a"]}]}]
        (is (= {:archived_subscription_count 1}
               (select-keys (remove-gone-filter! :rasta v2.tu/all-scopes dash)
                            [:archived_subscription_count :archived_subscriptions])))))))

(deftest write-only-token-gets-archived-subscription-count-test
  (testing "a token that can't read the dashboard back learns how many subscriptions the save archived"
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard dash {:name       "Sales"
                                            :parameters [gone-filter]}
                     :model/Pulse     _    {:dashboard_id (:id dash)
                                            :creator_id   (mt/user->id :rasta)
                                            :parameters   [{:id "gone", :name "Gone", :value ["a"]}]}]
        (is (= {:id (:id dash), :archived_subscription_count 1}
               (select-keys (remove-gone-filter! :crowberto #{"agent:content:write"} dash)
                            [:id :archived_subscription_count :archived_subscriptions])))))))

(deftest validate-only-reports-the-replacement-card-test
  (testing "a dry run of replace_card must name the NEW card: the projection prefers the hydrated `:card` over
            `:card_id`, so a stale one would report the replace as a no-op and an agent validating before
            committing would see the wrong thing"
    (mt/with-temp [:model/Dashboard     dash  {:name "Sales"}
                   :model/Card          old   {:name "Old revenue"}
                   :model/Card          new-c {:name "New revenue"}
                   :model/DashboardCard dc    {:dashboard_id (:id dash) :card_id (:id old)}]
      (let [args {:method "update" :id (:id dash)
                  :ops    [{:op "replace_card" :dashcard_id (:id dc) :card_id (:id new-c)}]}
            dry  (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                          (wire (assoc args :validate_only true))))
            real (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write" (wire args)))]
        (is (= {:id (:id new-c) :name "New revenue"}
               (-> dry :dashcards first :card)))
        (is (= (-> real :dashcards first :card)
               (-> dry :dashcards first :card))
            "the dry run and the real save must agree")))))

(deftest patch-dashcard-accepts-json-parameter-mappings-test
  (testing "`parameter_mappings` is advertised as patchable, and a mapping arrives as raw JSON with string
            clause heads. Without the same target coercion `wire_parameter` does, every such patch failed
            validation with \"should be :dimension\" — a documented key that could never be used."
    (mt/with-temp [:model/Dashboard     dash {:name       "Sales"
                                              :parameters [{:id "p1" :name "P1" :slug "p1" :type "category"}]}
                   :model/Card          card {:name "Revenue"}
                   :model/DashboardCard dc   {:dashboard_id (:id dash) :card_id (:id card)}]
      (let [result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                               (wire {:method "update" :id (:id dash)
                                      :ops [{:op "patch_dashcard" :dashcard_id (:id dc)
                                             :patch {:parameter_mappings
                                                     [{:parameter_id "p1"
                                                       :card_id (:id card)
                                                       :target ["dimension"
                                                                ["field" (mt/id :venues :price) nil]]}]}}]}))]
        (is (not (:isError result)) (-> result :content first :text))
        (is (=? [{:parameter_id "p1" :target [:dimension [:field (mt/id :venues :price) nil]]}]
                (t2/select-one-fn :parameter_mappings :model/DashboardCard :id (:id dc))))))))

(deftest wire-parameter-accepts-editor-target-on-native-model-column-test
  (testing "#88943: a column of a native model has no field id, and `target` takes the mapping the dashboard editor
            saves for it, its base type sent as a JSON string"
    (mt/with-temp [:model/Card model (assoc (mt/card-with-metadata
                                             {:dataset_query (lib/native-query (mt/metadata-provider)
                                                                               "SELECT NAME AS CATEGORY FROM CATEGORIES")})
                                            :type :model)]
      (let [mp     (mt/metadata-provider)
            query  (lib/query mp (lib.metadata/card mp (:id model)))
            column (m/find-first (comp #{"CATEGORY"} :name) (lib/filterable-columns query))
            target [:dimension (lib/->legacy-MBQL-ref (lib/ref column)) {:stage-number 0}]]
        (mt/with-temp [:model/Card          question {:dataset_query query}
                       :model/Dashboard     dash     {:name "Sales"}
                       :model/DashboardCard dc       {:dashboard_id (:id dash) :card_id (:id question)}]
          (let [args {:method "update"
                      :id     (:id dash)
                      :ops    [{:op "add_parameter", :parameter_id "cat", :name "Category", :type "string/="}
                               {:op "wire_parameter", :parameter_id "cat", :dashcard_id (:id dc), :target target}]}]
            (testing "the column named with another base type is refused, as the filter would fail to parse its value"
              (is (re-find #"resolves to nothing"
                           (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                                   (wire (-> args
                                                             (assoc :validate_only true)
                                                             (assoc-in [:ops 1 :target 1 2 :base-type] :type/Integer))))))))
            (doseq [validate-only? [true false]]
              (testing (if validate-only? "dry run" "save")
                (is (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                             (wire (assoc args :validate_only validate-only?)))))))
            (is (= [{:parameter_id "cat", :card_id (:id question), :target target}]
                   (t2/select-one-fn :parameter_mappings :model/DashboardCard :id (:id dc))))))))))

(deftest entity-id-is-accepted-test
  (testing "GHY-4147: `id` accepts a 21-character entity_id as well as a numeric id"
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
      (let [result (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                            (wire {:method "update" :id (:entity_id dash)
                                                   :description "Updated"})))]
        (is (= (:id dash) (:id result)))
        (is (= "Updated" (:description result)))))))

(deftest archived-round-trip-test
  (testing "GHY-4147: archived true trashes and false restores — the only removal path"
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
      (call-tool! :crowberto v2.tu/all-scopes "dashboard_write" (wire {:method "update" :id (:id dash) :archived true}))
      (is (true? (t2/select-one-fn :archived :model/Dashboard :id (:id dash))))
      (call-tool! :crowberto v2.tu/all-scopes "dashboard_write" (wire {:method "update" :id (:id dash) :archived false}))
      (is (false? (t2/select-one-fn :archived :model/Dashboard :id (:id dash)))))))

(deftest write-permission-is-inherited-test
  (testing "GHY-4147: a user who cannot write the dashboard gets an error and nothing changes"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection coll {}
                     :model/Dashboard  dash {:name "Sales" :collection_id (:id coll)}]
        (is (some? (tool-error (call-tool! :rasta v2.tu/all-scopes "dashboard_write"
                                           (wire {:method "update" :id (:id dash) :name "Hacked"})))))
        (is (= "Sales" (t2/select-one-fn :name :model/Dashboard :id (:id dash))))))))

(deftest write-readback-redacts-unreadable-cards-test
  (testing "GHY-4219: the row a write reads back is redacted like a read. Writing a dashboard needs
            only its own collection, so a writer can hold a dashcard pointing at a card they cannot
            read — the readback must still collapse it to an id, never leak the name."
    (mt/with-model-cleanup [:model/Collection]
      (let [[{open-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
            [{locked-id :id}] (collection/create-collections! [{:name (mt/random-name)}])]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:name "Sales" :collection_id open-id}
                       :model/Card {hidden-card :id} {:name "Hidden" :collection_id locked-id}
                       :model/DashboardCard {hidden-dc :id} {:dashboard_id dash-id
                                                             :card_id      hidden-card
                                                             :row          0 :col 0}]
          (mt/with-non-admin-groups-no-collection-perms locked-id
            (let [result (tool-result (call-tool! :rasta v2.tu/all-scopes "dashboard_write"
                                                  (wire {:method "update" :id dash-id
                                                         :name   "Renamed"})))
                  [dc]   (:dashcards result)]
              (is (= "Renamed" (:name result))
                  "the write itself succeeds — rasta can write the dashboard's own collection")
              (is (= hidden-dc (:id dc)))
              (is (= {:id hidden-card} (:card dc))
                  "the unreadable card comes back as an id with no name"))))))))

(deftest set-series-with-an-unreadable-stored-card-test
  ;; The save leaves stored card references alone, so a writer can overlay a card the dashboard already holds even
  ;; when they cannot read it. The dry run fetches no row for that card.
  (testing "a dry run overlays an unreadable stored card as an id, and the save goes through"
    (mt/with-model-cleanup [:model/Collection]
      (let [[{open-id :id}] (collection/create-collections! [{:name (mt/random-name)}])
            [{locked-id :id}] (collection/create-collections! [{:name (mt/random-name)}])]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:name "Sales" :collection_id open-id}
                       :model/Card {open-card :id} {:name "Revenue" :collection_id open-id}
                       :model/Card {hidden-card :id} {:name "CONFIDENTIAL" :collection_id locked-id}
                       :model/DashboardCard _ {:dashboard_id dash-id :card_id hidden-card :row 0 :col 0}
                       :model/DashboardCard {open-dc :id} {:dashboard_id dash-id :card_id open-card :row 4 :col 0}]
          (mt/with-non-admin-groups-no-collection-perms locked-id
            (doseq [validate-only? [true false]]
              (testing (str "validate_only " validate-only?)
                (let [result (tool-result (call-tool! :rasta v2.tu/all-scopes "dashboard_write"
                                                      (wire {:method        "update"
                                                             :id            dash-id
                                                             :validate_only validate-only?
                                                             :ops           [{:op          "set_series"
                                                                              :dashcard_id open-dc
                                                                              :card_ids    [hidden-card]}]})))]
                  (is (= [{:id hidden-card}]
                         (:series (first (filter #(= open-dc (:id %)) (:dashcards result)))))))))
            (is (= [hidden-card] (t2/select-fn-vec :card_id :model/DashboardCardSeries :dashboardcard_id open-dc))
                "the save went through")))))))

(deftest parameter-ops-accept-json-shapes-test
  (testing "GHY-4147: a parameter's JSON-shaped properties are coerced to the shape the REST save stores"
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
      (let [result (tool-result
                    (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                (wire {:method "update" :id (:id dash)
                                       :ops [{:op "add_parameter" :parameter_id "p1" :name "Category"
                                              :type "string/=" :sectionId "string"
                                              :values_query_type "list" :isMultiSelect true}]})))]
        (is (= [{:id "p1" :name "Category" :type "string/="}] (:parameters result)))
        (testing "the stored row carries the decoded enum, as it does when the REST endpoint saves the same body"
          (let [stored (first (t2/select-one-fn :parameters :model/Dashboard :id (:id dash)))]
            (is (= :list (:values_query_type stored)))
            (testing "and a slug derived from the name, so the parameter is URL-addressable"
              (is (= "category" (:slug stored))))))))))

(deftest add-parameter-requires-a-name-test
  (testing "GHY-4147: add_parameter without a name is refused up front. A nameless parameter gets no
            slug, which half-breaks embedding, public links and URL parameter sync, and
            `dashboard->resolved-params` requires a non-blank name — so the failure would otherwise
            land on read-back, after the write had already committed."
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
      (let [err (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                        (wire {:method "update" :id (:id dash)
                                               :ops [{:op "add_parameter" :parameter_id "p1"
                                                      :type "string/="}]})))]
        (is (re-find #"(?i)name" err))
        (testing "and the dashboard is left alone"
          (is (empty? (t2/select-one-fn :parameters :model/Dashboard :id (:id dash)))))))))

(deftest update-parameter-clear-test
  (testing "GHY-4191: `update_parameter` can remove a property it once set. Null can't say it —
            `compact-op` strips nulls per op for the same reason the top-level boundary does — so
            `clear` names them. A parameter is a map, so clearing removes the key outright rather
            than storing an explicit null, which is not the same thing to the REST shape."
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
      (let [param #(first (t2/select-one-fn :parameters :model/Dashboard :id (:id dash)))
            run!  (fn [ops] (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                                     (wire {:method "update" :id (:id dash) :ops ops}))))]
        (run! [{:op "add_parameter" :parameter_id "p1" :name "Category" :type "string/="
                :default ["Widget"] :sectionId "string"}])
        (is (= ["Widget"] (:default (param))) "precondition: the default is set")
        (testing "clearing removes the key rather than nulling it"
          (run! [{:op "update_parameter" :parameter_id "p1" :clear ["default"]}])
          (is (not (contains? (param) :default)))
          (testing "and leaves the parameter's other properties alone"
            (is (= "Category" (:name (param))))
            (is (= "string" (:sectionId (param))))))
        (testing "clearing alongside an ordinary set in the same op"
          (run! [{:op "update_parameter" :parameter_id "p1" :default ["Gadget"]}])
          (is (= ["Gadget"] (:default (param))))
          (run! [{:op "update_parameter" :parameter_id "p1" :name "Cat" :clear ["default" "sectionId"]}])
          (is (= "Cat" (:name (param))))
          (is (not (contains? (param) :default)))
          (is (not (contains? (param) :sectionId))))
        (testing "setting and clearing the same property in one op is a contradiction"
          (is (re-find #"both set and cleared"
                       (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                               (wire {:method "update" :id (:id dash)
                                                      :ops [{:op "update_parameter" :parameter_id "p1"
                                                             :default ["X"] :clear ["default"]}]})))))
          (testing "and the atomic save means nothing changed"
            (is (= "Cat" (:name (param))))))))))

(deftest response-echoes-parameter-default-and-value-source-test
  (testing "BOT-2524: the response shows each parameter's default, required flag, and value source"
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
      (let [write! (fn [ops] (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                                      (wire {:method "update", :id (:id dash), :ops ops}))))]
        (write! [{:op           "add_parameter"
                  :parameter_id "country"
                  :name         "Country"
                  :type         "string/="}])
        (is (=? {:parameters [{:id                   "country"
                               :default              ["US"]
                               :required             true
                               :values_source_type   "static-list"
                               :values_source_config {:values ["US" "CA"]}}]}
                (write! [{:op                   "update_parameter"
                          :parameter_id         "country"
                          :default              ["US"]
                          :required             true
                          :values_source_type   "static-list"
                          :values_source_config {:values ["US" "CA"]}}])))))))

(deftest unknown-card-is-a-teaching-error-test
  (testing "GHY-4147: add_card referencing a card the user cannot read fails before any write"
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
      (is (re-find #"op 0"
                   (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                           (wire {:method "update" :id (:id dash)
                                                  :ops [{:op "add_card" :id -1 :card_id 9999999}]}))))))))

(deftest unknown-card-error-text-test
  (testing "GHY-4544: the unknown-card refusal names the op as the caller sent it, quoted, and the card id as sent"
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
      (is (= "op 0 (\"add_card\"): no card with id 9999999 that you can read."
             (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                     (wire {:method "update" :id (:id dash)
                                            :ops [{:op "add_card" :id -1 :card_id 9999999}]}))))))))

(deftest dry-run-rejects-an-unreadable-parameter-source-card-test
  (testing "validate_only rejects a parameter drawing its values from a card the user cannot read, as the save does"
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}]
      (is (= "op 0 (\"add_parameter\"): no card with id 9999999 that you can read."
             (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                     (wire {:method        "update"
                                            :id            (:id dash)
                                            :validate_only true
                                            :ops           [{:op                   "add_parameter"
                                                             :parameter_id         "p"
                                                             :name                 "P"
                                                             :type                 "string/="
                                                             :values_source_type   "card"
                                                             :values_source_config {:card_id 9999999}}]}))))))))

(deftest dry-run-checks-a-reactivated-source-card-test
  (testing "an op that makes a parameter's existing source card its source is checked against that card"
    (mt/with-temp [:model/Card      card {}
                   :model/Dashboard dash {:name       "Sales"
                                          :parameters [{:id                   "p"
                                                        :name                 "P"
                                                        :slug                 "p"
                                                        :type                 "string/="
                                                        :values_source_type   "static-list"
                                                        :values_source_config {:card_id (:id card) :values ["a"]}}]}]
      (is (=? {:parameters [{:id "p"}]}
              (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                       (wire {:method        "update"
                                              :id            (:id dash)
                                              :validate_only true
                                              :ops           [{:op                 "update_parameter"
                                                               :parameter_id       "p"
                                                               :values_source_type "card"}]}))))))))

(deftest published-patch-mapping-schema-test
  (testing "a strict client can send every key of a patched parameter mapping, card_id included"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [schema   (:inputSchema (first (filter #(= "dashboard_write" (:name %)) (registry/list-tools))))
            mapping? (fn [x]
                       (let [props (when (map? x) (:properties x))]
                         ;; an op object (wire_parameter) has these keys too, but also `op`
                         (and (contains? props :target) (contains? props :parameter_id) (not (contains? props :op)))))
            mappings (filter mapping? (tree-seq coll? seq schema))]
        (is (= [{:keys     #{:parameter_id :card_id :target}
                 :required #{:parameter_id :card_id :target}
                 :closed?  true}]
               (for [m mappings]
                 {:keys     (set (keys (:properties m)))
                  :required (set (map keyword (:required m)))
                  :closed?  (false? (:additionalProperties m))})))))))

(deftest archived-on-create-error-text-test
  (testing "GHY-4544: `archived` on a create is a teaching error"
    (is (= "\"archived\" applies to method \"update\" only — remove it from this create call."
           (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                   (wire {:method "create" :name "Sales" :archived true})))))))

;; not ^:parallel: the `!` in write! trips the kondo deftest lint
(deftest invalid-payload-error-text-test
  (testing "GHY-4544: a payload the save would reject is explained as humanized, quoted schema detail"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Dashboard dash {}]
        (let [text (try (dashboard-errors/do-with-teaching-errors
                         #(dashboard-write/write! {:dashboard      (t2/hydrate dash [:dashcards :series :card] :tabs)
                                                   :attrs          {:cache_ttl 0}
                                                   :validate-only? true}))
                        nil
                        (catch clojure.lang.ExceptionInfo e (ex-message e)))]
          (is (str/starts-with? text "This change would produce an invalid dashboard: \"cache_ttl\": "))
          (is (not (str/includes? text "\n"))))))))

(deftest unreadable-card-is-refused-for-a-non-admin-test
  (testing "a card that EXISTS but the caller cannot read is refused the same way a nonexistent one is, before
            any write and without confirming it exists — the `can-read?` filter in `fetch-cards` is the only
            thing enforcing that, and an admin-only test can never exercise it"
    (mt/with-temp [:model/Collection {secret-id :id} {}
                   :model/Card       {hidden-id :id} {:name "CONFIDENTIAL" :collection_id secret-id}
                   :model/Dashboard  dash            {:name "Sales"}]
      ;; The dashboard stays in the root collection rasta can write; only the CARD is out of reach, so the
      ;; refusal under test is the card read check rather than the dashboard's own.
      (perms/revoke-collection-permissions! (perms-group/all-users) secret-id)
      (doseq [[label ops] [["card_id" [{:op "add_card" :id -1 :card_id hidden-id}]]
                           ["series"  [{:op "add_card" :id -1 :card_id hidden-id :series [hidden-id]}]]]]
        (testing label
          (let [error (tool-error (call-tool! :rasta v2.tu/all-scopes "dashboard_write"
                                              (wire {:method "update" :id (:id dash) :ops ops})))]
            (is (re-find #"you can read" error))
            (is (not (re-find #"CONFIDENTIAL" error))
                "the refusal must not leak the card's name"))))
      (is (zero? (t2/count :model/DashboardCard :dashboard_id (:id dash)))
          "nothing may be written before the refusal"))))

(deftest reactivated-source-card-is-refused-for-a-non-admin-test
  (testing "switching a parameter to the card its config already names checks that card, so a non-admin is refused one
            they cannot read before any write"
    (mt/with-temp [:model/Collection {secret-id :id} {}
                   :model/Card       {hidden-id :id} {:name "CONFIDENTIAL" :collection_id secret-id}
                   :model/Dashboard  dash            {:name       "Sales"
                                                      :parameters [{:id                   "p"
                                                                    :name                 "P"
                                                                    :slug                 "p"
                                                                    :type                 "string/="
                                                                    :values_source_type   "static-list"
                                                                    :values_source_config {:card_id hidden-id
                                                                                           :values  ["a"]}}]}]
      (perms/revoke-collection-permissions! (perms-group/all-users) secret-id)
      (doseq [validate-only? [true false]]
        (testing (str "validate_only " validate-only?)
          (is (re-find #"no card with id \d+ that you can read"
                       (tool-error (call-tool! :rasta v2.tu/all-scopes "dashboard_write"
                                               (wire {:method        "update"
                                                      :id            (:id dash)
                                                      :validate_only validate-only?
                                                      :ops           [{:op                 "update_parameter"
                                                                       :parameter_id       "p"
                                                                       :values_source_type "card"}]})))))))
      (is (= :static-list (:values_source_type (first (t2/select-one-fn :parameters :model/Dashboard :id (:id dash)))))
          "nothing may be written before the refusal"))))

(deftest stored-card-ids-match-the-save-test
  (testing "the compiler exempts exactly the card references the save treats as stored"
    (let [dash {:dashcards  [{:id 7 :card_id 9 :series [{:id 11}]} {:id 8 :card_id nil}]
                :parameters [{:id "p1" :values_source_type "card" :values_source_config {:card_id 45}}
                             {:id "p2" :values_source_type :card :values_source_config {:card_id 46}}
                             {:id "p3" :values_source_type "static-list" :values_source_config {:card_id 47}}
                             {:id "p4"}]}]
      (is (= #{9 11 45 46}
             (:cards (#'dashboards.write/references dash))
             (#'dashboard-ops/dashboard-card-ids dash))))))

(deftest create-applies-display-attributes-test
  (testing "GHY-4147: width and auto_apply_filters are honored on create, not silently dropped"
    (mt/with-model-cleanup [:model/Dashboard]
      (let [result (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                            (wire {:method "create" :name "Sales"
                                                   :width "full" :auto_apply_filters false})))]
        (is (= {:width "full" :auto_apply_filters false}
               (t2/select-one [:model/Dashboard :width :auto_apply_filters] :id (:id result))))))))

(deftest null-attributes-are-dropped-at-the-boundary-test
  (testing "GHY-4147: strict clients fill every declared property with null, and
            the registry strips those before the handler — so a null attribute leaves
            the stored value alone rather than reaching a NOT NULL column like `width`."
    (mt/with-temp [:model/Dashboard dash {:name "Sales" :width "full" :auto_apply_filters false}]
      (let [result (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                            (wire {:method "update" :id (:id dash)
                                                   :name nil :width nil
                                                   :auto_apply_filters nil :archived nil})))]
        (is (= "Sales" (:name result)))
        (is (= {:name "Sales" :width "full" :auto_apply_filters false :archived false}
               (t2/select-one [:model/Dashboard :name :width :auto_apply_filters :archived]
                              :id (:id dash))))))))

(deftest clear-list-clears-attributes-test
  (testing "GHY-4191: `clear` names the properties to unset, which null cannot say — the boundary
            strips nulls because strict clients flood every declared property with one."
    (mt/with-temp [:model/Dashboard dash {:name                "Sales"
                                          :description         "old"
                                          :collection_position 1
                                          :cache_ttl           10}]
      (testing "the named properties are unset, and unnamed ones are untouched"
        (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                 (wire {:method "update" :id (:id dash)
                                        :clear ["description" "cache_ttl"]})))
        (is (= {:name "Sales" :description nil :collection_position 1 :cache_ttl nil}
               (t2/select-one [:model/Dashboard :name :description :collection_position :cache_ttl]
                              :id (:id dash)))))
      (testing "clearing alongside an ordinary set in the same call"
        (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                 (wire {:method "update" :id (:id dash)
                                        :name "Renamed" :clear ["collection_position"]})))
        (is (= {:name "Renamed" :collection_position nil}
               (t2/select-one [:model/Dashboard :name :collection_position] :id (:id dash)))))
      (testing "a property that isn't clearable is refused rather than silently ignored. The
                schema enum rejects it at the boundary and names the ones that are clearable, so
                the handler's own check (see common-test) is only a backstop against the enum and
                the tool's `:clearable` set drifting apart"
        (let [err (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                          (wire {:method "update" :id (:id dash)
                                                 :clear ["name"]})))]
          (is (re-find #"clear" err))
          (is (re-find #"description" err)))
        (is (= "Renamed" (t2/select-one-fn :name :model/Dashboard :id (:id dash))))))))

(deftest clearable-attributes-cannot-be-cleared-with-null-test
  (testing "GHY-4147: the flip side of the boundary strip, pinned so it stays a decision rather
            than a surprise. These four columns are nullable and clearing them is meaningful, but
            null is already spoken for as \"I did not set this\", so it cannot express it — the
            `clear` list added in GHY-4191 is how a caller says it instead."
    (mt/with-temp [:model/Collection coll {}
                   :model/Dashboard  dash {:name                "Sales"
                                           :description         "old"
                                           :collection_id       (:id coll)
                                           :collection_position 1
                                           :cache_ttl           10}]
      (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                               (wire {:method "update" :id (:id dash)
                                      :description nil :collection_id nil
                                      :collection_position nil :cache_ttl nil})))
      (is (= {:description "old" :collection_id (:id coll) :collection_position 1 :cache_ttl 10}
             (t2/select-one [:model/Dashboard :description :collection_id :collection_position :cache_ttl]
                            :id (:id dash)))))))

(deftest collection-id-root-sentinel-clears-test
  (testing "GHY-4147: `collection_id` is the one clearable attribute with an escape hatch — the
            \"root\" sentinel resolves to nil, so a dashboard can be moved back to the top level"
    (mt/with-temp [:model/Collection coll {}
                   :model/Dashboard  dash {:name "Sales" :collection_id (:id coll)}]
      (tool-result (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                               (wire {:method "update" :id (:id dash) :collection_id "root"})))
      (is (nil? (t2/select-one-fn :collection_id :model/Dashboard :id (:id dash)))))))

(deftest add-card-with-series-test
  (testing "GHY-4147: add_card's series cards are fetched like card_id is — the response projects
            them by name, and a create (which dry-runs its ops first) does not blow up on them"
    (mt/with-model-cleanup [:model/Dashboard]
      (mt/with-temp [:model/Card base   {:name "Revenue"}
                     :model/Card overlay {:name "Forecast"}]
        (let [result (tool-result
                      (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                  (wire {:method "create" :name "Sales"
                                         :ops [{:op "add_card" :id -1 :card_id (:id base)
                                                :series [(:id overlay)]}]})))]
          (is (= [{:id (:id overlay) :name "Forecast"}]
                 (get-in result [:dashcards 0 :series]))))))))

(deftest unknown-series-card-is-a-teaching-error-test
  (testing "GHY-4147: a series card the user cannot read is rejected like card_id is, rather than
            being placed unchecked or reaching the projection unfetched"
    (mt/with-temp [:model/Dashboard dash {:name "Sales"}
                   :model/Card      card {:name "Revenue"}]
      (is (re-find #"op 0"
                   (tool-error (call-tool! :crowberto v2.tu/all-scopes "dashboard_write"
                                           (wire {:method "update" :id (:id dash)
                                                  :ops [{:op "add_card" :id -1 :card_id (:id card)
                                                         :series [9999999]}]}))))))))
