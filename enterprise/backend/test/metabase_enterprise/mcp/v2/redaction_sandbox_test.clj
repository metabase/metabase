(ns metabase-enterprise.mcp.v2.redaction-sandbox-test
  "The v2 read paths whose redaction only has teeth where a sandbox exists: the sandboxed caller's
   view of alert and subscription recipients, and the fingerprint strip in
   `get_content`'s `fields` include. In OSS `sandboxed-or-impersonated-user?` is always false and no
   table is row-restricted, so neither branch can be driven there; the rules that hold in OSS too are
   pinned in `metabase.mcp.v2.redaction-test` and `metabase.mcp.v2.tools.content-test`."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.test :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.content :as tools.content]
   [metabase.metabot.metadata-perms :as metadata-perms]
   [metabase.notification.test-util :as notification.tu]
   [metabase.queries.models.card :as card]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

;; `deftool` registers on load, so the tool namespace has to be required for `call-tool` to find it.
(comment tools.content/keep-me)

(defn- get-content-one
  "`get_content` on the one `item`, as the current test user."
  [item]
  (let [{:keys [result error]} (registry/call-tool v2.tu/all-scopes "test-session" "get_content" {:items [item]})]
    (when error
      (throw (ex-info (str "get_content rejected: " (message/render (:message error))) {:error error})))
    (first (:results (json/decode+kw (v2.tu/strip-data-boundary (-> result :content first :text)))))))

(defn- visible-recipients
  "The user ids, group ids and raw emails among the recipients of `row`'s first handler."
  [row]
  (let [recipients (-> row :handlers first :recipients)]
    {:users  (into #{} (keep :user_id) recipients)
     :groups (into #{} (keep :permissions_group_id) recipients)
     :emails (into #{} (comp (remove :user_id) (keep :email)) recipients)}))

(deftest sandboxed-caller-sees-only-visible-notification-recipients-test
  (testing "a sandboxed caller reading an alert or a subscription sees only themselves among the user recipients,
            only the groups they belong to, and the raw emails, as on /api/notification"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "MCP redaction other group"}]
      (let [recipients [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                        {:type :notification-recipient/user :user_id (mt/user->id :lucky)}
                        {:type :notification-recipient/group :permissions_group_id group-id}
                        {:type :notification-recipient/raw-value :details {:value "outside@example.com"}}]
            handlers   [{:channel_type :channel/email :recipients recipients}]
            ;; a subscription has no group recipient
            no-group   (update-in handlers [0 :recipients] (partial filterv #(not (:permissions_group_id %))))
            everyone   {:users  #{(mt/user->id :rasta) (mt/user->id :lucky)}
                        :groups #{group-id}
                        :emails #{"outside@example.com"}}
            visible    {:users #{(mt/user->id :rasta)} :groups #{} :emails #{"outside@example.com"}}]
        (notification.tu/with-card-notification
          [alert {:notification {:creator_id (mt/user->id :rasta)} :handlers handlers}]
          (notification.tu/with-dashboard-notification
            [subscription {:notification {:creator_id (mt/user->id :rasta)} :handlers no-group}]
            (doseq [[type id everyone] [["alert" (:id alert) everyone]
                                        ["subscription" (:id subscription) (assoc everyone :groups #{})]]]
              (testing type
                (testing "an unsandboxed caller sees every recipient"
                  (mt/with-test-user :rasta
                    (is (= everyone (visible-recipients (get-content-one {:type type :id id}))))))
                (met/with-gtaps! {:gtaps {:venues {}}}
                  (mt/with-test-user :rasta
                    (is (= visible (visible-recipients (get-content-one {:type type :id id})))))
                  (testing "a superuser is not restricted"
                    (mt/with-test-user :crowberto
                      (is (= everyone (visible-recipients (get-content-one {:type type :id id})))))))))))))))

(defn- fingerprinted-columns
  "Names of the columns in a `fields` include payload that still carry a `:fingerprint`."
  [row]
  (into #{} (comp (filter :fingerprint) (map :name)) (:result_metadata row)))

(defn- get-content-fields
  "`get_content` on `card-id` with the `fields` include, as the current test user."
  [card-id]
  (let [{:keys [result error]} (registry/call-tool v2.tu/all-scopes "test-session" "get_content"
                                                   {:items [{:type "question" :id card-id}]
                                                    :include ["fields"]})]
    (when error
      (throw (ex-info (str "get_content rejected: " (message/render (:message error))) {:error error})))
    (first (:results (json/decode+kw (v2.tu/strip-data-boundary (-> result :content first :text)))))))

(deftest sandboxed-caller-does-not-receive-fingerprints-test
  (testing "a fingerprint is computed over every row of its table — `:min`/`:max` are individual cell
            values and `:distinct-count` counts them all — so a caller whose rows are narrowed by a
            sandbox must not receive one. Without the strip, a sandbox showing 10 of 100 rows still
            reports statistics over all 100."
    (met/with-gtaps-for-user! :rasta
      {:gtaps      {:venues {:remappings {:cat [:dimension [:field (mt/id :venues :category_id) nil]]}}}
       :attributes {"cat" "50"}}
      ;; The card is created inside the fixture so its stored `result_metadata` carries the
      ;; sandboxed database's table ids — the ones `row-restricted-table-ids` answers about.
      (let [mp (mt/metadata-provider)]
        (mt/with-model-cleanup [:model/Card]
          (let [[{card-id :id}] (card/create-cards! [{:type                   :question
                                                      :name                   "Venues"
                                                      :display                :table
                                                      :visualization_settings {}
                                                      :database_id            (mt/id)
                                                      :creator_id             (mt/user->id :crowberto)
                                                      :dataset_query          (lib/query mp (lib.metadata/table mp (mt/id :venues)))}])]
            (testing "unsandboxed, the fingerprints are present — otherwise this test could pass vacuously"
              (mt/with-test-user :crowberto
                (is (seq (fingerprinted-columns (get-content-fields card-id)))
                    "an admin with no row restriction still sees fingerprints")))
            (mt/with-test-user :rasta
              (testing "precondition: the sandbox really does narrow rasta's rows on VENUES"
                (is (contains? (metadata-perms/row-restricted-table-ids #{(mt/id :venues)})
                               (mt/id :venues))
                    "if this fails the strip has nothing to key off and the rest is vacuous"))
              (let [row (get-content-fields card-id)]
                (is (nil? (:error row)) "the read still succeeds — this redacts, it does not refuse")
                (is (seq (:result_metadata row)) "column metadata is still returned")
                (is (= #{} (fingerprinted-columns row))
                    (str "no column may carry a :fingerprint for a sandboxed caller; got "
                         (pr-str (fingerprinted-columns row))))))))))))
