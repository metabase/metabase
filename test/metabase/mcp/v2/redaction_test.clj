(ns metabase.mcp.v2.redaction-test
  "Tests of the recipient redaction [[metabase.mcp.v2.redaction/hydrate-and-redact-notification]] applies, the
   rules of `/api/notification`. The wiring — that each tool calls it before projecting — is pinned by the
   `get_content` tests in `metabase.mcp.v2.tools.content-test`; a sandboxed caller through `get_content` is in
   `metabase-enterprise.mcp.v2.redaction-sandbox-test`."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.mcp.v2.projections :as projections]
   [metabase.mcp.v2.redaction :as redaction]
   [metabase.models.interface :as mi]
   [metabase.notification.permissions :as notification.permissions]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.util :as perms-util]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- handlers-with-recipients
  "The hydrated-and-redacted handlers of the persisted notification `notification-id`, as the
   current user sees them."
  [notification-id]
  (-> (t2/select-one :model/Notification :id notification-id)
      redaction/hydrate-and-redact-notification
      :handlers))

(defn- visible-user-ids
  "The user ids among the recipients of the first handler of the persisted notification `notification-id`, as the
   current user sees them."
  [notification-id]
  (->> (handlers-with-recipients notification-id) first :recipients (mapv :user_id) set))

(deftest tenant-recipients-test
  ;; Tenants are enterprise-only: :model/Tenant is not on the OSS classpath.
  (mt/when-ee-evailable
   (testing "a tenant caller sees only the user recipients of their tenant, deactivated ones included, and an
             internal caller sees only internal ones, as on /api/notification"
     (mt/with-premium-features #{:tenants}
       (mt/with-temp [:model/Tenant {tenant-id :id}       {:name "MCP redaction T1" :slug "mcp-redaction-t1"}
                      :model/Tenant {other-tenant-id :id} {:name "MCP redaction T2" :slug "mcp-redaction-t2"}
                      :model/User   {caller-id :id}       {:tenant_id tenant-id}
                      :model/User   {same-id :id}         {:tenant_id tenant-id :is_active false}
                      :model/User   {other-id :id}        {:tenant_id other-tenant-id}]
         (let [internal-id (mt/user->id :lucky)]
           (notification.tu/with-card-notification
             [notification {:handlers [{:channel_type :channel/email
                                        :recipients   (mapv (fn [id] {:type :notification-recipient/user :user_id id})
                                                            [internal-id same-id other-id])}]}]
             (let [id (:id notification)]
               ;; every caller reads the payload, so only the recipient rules are under test
               (mt/with-dynamic-fn-redefs [notification.permissions/payload-readable-fn (constantly (constantly true))]
                 (testing "a tenant caller"
                   (mt/with-current-user caller-id
                     (is (= #{same-id} (visible-user-ids id)))))
                 (testing "an internal caller"
                   (mt/with-test-user :rasta
                     (is (= #{internal-id} (visible-user-ids id)))))
                 (testing "a superuser"
                   (mt/with-test-user :crowberto
                     (is (= #{internal-id same-id other-id} (visible-user-ids id))))))))))))))

(deftest unreadable-payload-strips-recipient-lists-test
  (testing "a caller who reaches an alert only as its creator — not through its card — loses the
            recipient lists entirely. Driven on a persisted row through
            `hydrate-and-redact-notification`, since the strip hinges on what hydration actually
            attaches to the row."
    ;; A new collection inherits its parent's grants, and the test fixtures give All Users root
    ;; perms — revoke those so the collection (and so the card) is unreadable to rasta.
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection       {collection-id :id} {}
                     :model/Card             {card-id :id}       {:collection_id collection-id}
                     :model/NotificationCard {payload-id :id}    {:card_id card-id}
                     :model/Notification     {notif-id :id}      {:payload_type :notification/card
                                                                  :payload_id   payload-id
                                                                  :creator_id   (mt/user->id :rasta)}
                     :model/NotificationHandler {handler-id :id} {:notification_id notif-id
                                                                  :channel_type    :channel/email}
                     :model/NotificationRecipient _              {:notification_handler_id handler-id
                                                                  :type    :notification-recipient/user
                                                                  :user_id (mt/user->id :lucky)}]
        (mt/with-test-user :rasta
          (is (not-any? #(contains? % :recipients) (handlers-with-recipients notif-id))))
        (testing "a reader of the card keeps the (filtered) lists"
          (mt/with-test-user :crowberto
            (is (every? #(contains? % :recipients) (handlers-with-recipients notif-id)))))))))

(defn- migrate-to-dashboard-notification!
  "Repoint the payload-less notification `notification-id` to `:notification/dashboard` with raw
   SQL. The model lifecycle has no branch for the type — the insert schema rejects it and
   `create-notification!` cannot build one — so a migration is the only way such a row comes to
   exist, and raw SQL is the only way to stand one up here."
  [notification-id]
  (t2/query-one {:update (t2/table-name :model/Notification)
                 :set    {:payload_type "notification/dashboard"}
                 :where  [:= :id notification-id]}))

(deftest dashboard-notification-recipient-lists-test
  (testing "a dashboard notification's recipient lists survive only for a caller who can read its dashboard.
            Driven on a persisted row through `hydrate-and-redact-notification`."
    (let [coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :crowberto))]
      (notification.tu/with-dashboard-notification
        [notification {:dashboard    {:collection_id coll-id}
                       :card         {:collection_id coll-id}
                       :notification {:creator_id (mt/user->id :rasta)}
                       :handlers     [{:channel_type :channel/email
                                       :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :lucky)}]}]}]
        (mt/with-test-user :crowberto
          (is (every? #(contains? % :recipients) (handlers-with-recipients (:id notification)))))
        (testing "a creator who cannot read the dashboard is stripped"
          (mt/with-test-user :rasta
            (is (not-any? #(contains? % :recipients) (handlers-with-recipients (:id notification))))))))
    (testing "a reader of the dashboard keeps the lists"
      (notification.tu/with-dashboard-notification
        [notification {:notification {:creator_id (mt/user->id :rasta)}
                       :handlers     [{:channel_type :channel/email
                                       :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :lucky)}]}]}]
        (mt/with-test-user :rasta
          (is (every? #(contains? % :recipients) (handlers-with-recipients (:id notification)))))))
    (testing "a dashboard notification with no notification_dashboard row is stripped for a non-superuser"
      (mt/with-temp [:model/Notification        {notif-id :id}   {:payload_type :notification/card
                                                                  :creator_id   (mt/user->id :rasta)}
                     :model/NotificationHandler {handler-id :id} {:notification_id notif-id
                                                                  :channel_type    :channel/email}
                     :model/NotificationRecipient _              {:notification_handler_id handler-id
                                                                  :type    :notification-recipient/user
                                                                  :user_id (mt/user->id :lucky)}]
        (migrate-to-dashboard-notification! notif-id)
        (mt/with-test-user :crowberto
          (is (every? #(contains? % :recipients) (handlers-with-recipients notif-id))))
        (mt/with-test-user :rasta
          (is (not-any? #(contains? % :recipients) (handlers-with-recipients notif-id))))))))

(deftest filtered-to-empty-is-not-the-same-as-stripped-test
  (testing "a handler whose recipients are all hidden keeps the key with an empty list, while the payload-unreadable
            strip removes the key, so a caller can tell \"nobody you may see\" from \"withheld\""
    (notification.tu/with-card-notification
      [notification {:handlers [{:channel_type :channel/email
                                 :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}]
      (let [handler #(-> (t2/select-one :model/Notification :id (:id notification))
                         redaction/hydrate-and-redact-notification
                         projections/notification-row
                         :handlers
                         first)]
        (mt/with-test-user :rasta
          (testing "hidden from a sandboxed caller, the list projects empty"
            (mt/with-dynamic-fn-redefs [perms-util/sandboxed-or-impersonated-user? (constantly true)]
              (is (= [] (:recipients (handler))))))
          (testing "stripped, the handler projects without the key"
            (mt/with-dynamic-fn-redefs [perms-util/sandboxed-or-impersonated-user? (constantly false)]
              (mt/with-dynamic-fn-redefs [notification.permissions/payload-readable-fn (constantly (constantly false))]
                (is (not (contains? (handler) :recipients)))))))))))

(defn- redact-dashcard!
  "The dashcard as [[redaction/redact-dashboard]] returns it to a caller who can read every card except `hidden-ids`."
  [dashcard hidden-ids]
  (mt/with-dynamic-fn-redefs [mi/can-read? (fn [card] (not (contains? hidden-ids (:id card))))]
    (first (:dashcards (redaction/redact-dashboard {:dashcards [dashcard]})))))

(deftest unreadable-dashcard-loses-its-card-describing-settings-test
  ;; The `layout` include reads `:visualization_settings` and `:parameter_mappings` off the same dashcard. They are
  ;; stored snapshots of the card: its title, the warehouse columns it renders, click targets naming other entities,
  ;; its visualizer definition, and the field ids its filters are wired to.
  (testing "an unreadable main card takes the settings and filter mappings that describe it"
    (let [dashcard {:id                     1
                    :card_id                12
                    :row                    0
                    :col                    0
                    :size_x                 4
                    :size_y                 4
                    :card                   (t2/instance :model/Card {:id 12 :name "Executive Payroll" :collection_id nil})
                    :visualization_settings {:card.title          "Executive Payroll by Employee"
                                             :column_settings     {"[\"name\",\"base_salary\"]"
                                                                   {:column_title "Salary"}}
                                             :click_behavior      {:targetId 999}
                                             :visualization       {:columnValuesMapping
                                                                   {:COLUMN_1 [{:sourceId "card:12"}]}}
                                             :dashcard.background true}
                    :parameter_mappings     [{:card_id 12, :target [:dimension [:field 999 nil]]}]}]
      ;; Mappings are emptied rather than removed: the key is required on a DashboardCard, and the parameters summary
      ;; runs `dashboard->resolved-params` over this same row. The grid slot is dashboard data and stays.
      (is (=? {:card                   (symbol "nil #_\"key is not present.\"")
               :size_x                 4
               :visualization_settings #(= {:dashcard.background true} %)
               :parameter_mappings     #(= [] %)}
              (redact-dashcard! dashcard #{12})))
      (testing "readable: nothing is stripped"
        (is (= dashcard (redact-dashcard! dashcard #{}))))
      (testing "a bare map in place of a card row is redacted, without asking `mi/can-read?`"
        (let [dc (mt/with-dynamic-fn-redefs [mi/can-read? (fn [_] (throw (ex-info "can-read? called" {})))]
                   (first (:dashcards (redaction/redact-dashboard
                                       {:dashcards [(assoc dashcard
                                                           :card   {:id 12}
                                                           :series [{:id 99, :name "Hidden"}])]}))))]
          (is (=? {:card               (symbol "nil #_\"key is not present.\"")
                   :parameter_mappings #(= [] %)
                   :series             #(= [{:id 99}] %)}
                  dc)))))))

(deftest virtual-dashcard-keeps-its-mappings-test
  (testing "a text card has no card to hide, so its filter wiring and settings stay"
    (let [dashcard {:id                     2
                    :card_id                nil
                    :card                   nil
                    :visualization_settings {:text "{{x}}", :click_behavior {:type "link"}}
                    :parameter_mappings     [{:parameter_id "p", :card_id nil, :target [:text-tag "x"]}]}]
      (is (= dashcard (first (:dashcards (redaction/redact-dashboard {:dashcards [dashcard]}))))))))

(deftest unreadable-series-card-loses-its-settings-and-mappings-test
  ;; Mappings to a series card carry its field ids. Why each settings key goes is on `series-describing-viz-keys`.
  (testing "BOT-2561: an unreadable series card takes the series settings and its filter mappings with it"
    (let [card     (fn [id card-name] (t2/instance :model/Card {:id id :name card-name :collection_id nil}))
          dashcard {:id                     1
                    :card_id                12
                    :card                   (card 12 "Open")
                    :series                 [(card 13 "Hidden Series") (card 14 "Open Series")]
                    :visualization_settings {:series_settings       {:Open                            {:color "#111"}
                                                                     (keyword "Hidden Series")        {:color "#222"}
                                                                     (keyword "Hidden Series: Count") {:color "#333"}}
                                             :graph.series_order    [{:key "Hidden Series: Secret", :enabled true}]
                                             :graph.series_labels   ["Open" "Hidden Series" "Open Series"]
                                             :graph.tooltip_columns ["[\"name\",\"salary\"]"]
                                             :column_settings       {"[\"name\",\"salary\"]" {:column_title "Salary"}}
                                             :click_behavior        {:parameterMapping {"p" {:source {:id "salary"}}}}
                                             :visualization         {:columnValuesMapping
                                                                     {:COLUMN_2 [{:sourceId     "card:13"
                                                                                  :originalName "salary"
                                                                                  :name         "COLUMN_2"}]}}
                                             :dashcard.background   true}
                    :parameter_mappings     [{:parameter_id "p", :card_id 12, :target [:dimension [:field 1 nil]]}
                                             {:parameter_id "p", :card_id 13, :target [:dimension [:field 999 nil]]}
                                             {:parameter_id "p", :card_id 14, :target [:dimension [:field 2 nil]]}]}]
      (is (=? {:card                   {:id 12, :name "Open"}
               :series                 [#(= {:id 13} %) {:id 14, :name "Open Series"}]
               :visualization_settings #(= {:dashcard.background true} %)
               :parameter_mappings     [{:card_id 12} {:card_id 14}]}
              (redact-dashcard! dashcard #{13})))
      (testing "settings left with nothing else in them become nil, as for an unreadable main card"
        (is (nil? (:visualization_settings
                   (redact-dashcard! (update dashcard :visualization_settings dissoc :dashcard.background) #{13})))))
      (testing "a dashcard with none of the stripped settings gains no `:visualization_settings` key"
        (is (not (contains? (redact-dashcard! (dissoc dashcard :visualization_settings) #{13})
                            :visualization_settings))))
      (testing "readable series: nothing is stripped"
        (is (= dashcard (redact-dashcard! dashcard #{})))))))
