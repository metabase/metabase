(ns metabase-enterprise.advanced-permissions.api.proof-missing-recipient-id-test
  "A recipient id that names no user gets the same answer as the id of a user the writer may not see, on every alert
  and dashboard subscription write path, so the answer does not tell whether a user with that id exists. The writer
  is Rasta, who has no tenant; the hidden user is a user of a tenant."
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.alert :as tools.alert]
   [metabase.mcp.v2.tools.subscription :as tools.subscription]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(comment tools.alert/keep-me tools.subscription/keep-me)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(def ^:private missing-id
  "A user id that names no user."
  2147483000)

(defn- personal-collection-id
  [user-id]
  (t2/select-one-pk :model/Collection :personal_owner_id user-id))

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(defn- answer
  "The status of a response: what tells a caller whether its request was refused, and how."
  [response _id]
  {:status (:status response)})

(defn- request
  [method url body]
  (select-keys (mt/user-http-request-full-response :rasta method url body) [:status :body]))

(defn- client-error?
  [{:keys [status]}]
  (and (int? status) (<= 400 status 499)))

(defn- mcp!
  "Call MCP `tool` as Rasta. Returns `{:error? .. :text ..}`."
  [tool args]
  (let [{:keys [result error]} (mt/with-current-user (mt/user->id :rasta)
                                 (registry/call-tool v2.tu/all-scopes nil tool (-> args json/encode json/decode+kw)))]
    {:error? (boolean (or error (:isError result)))
     :text   (or (some-> error :message str) (-> result :content first :text))}))

(defn- mcp-answer
  "Whether an MCP call was refused."
  [result _id]
  (select-keys result [:error?]))

(defmacro ^{:private true :clj-kondo/lint-as 'clojure.core/fn} with-tenant-user
  "Bind `bob-id` to a user of a tenant, with the tenants feature on."
  [[bob-id] & body]
  `(mt/with-premium-features #{:tenants}
     (mt/with-temporary-setting-values [~'use-tenants true]
       (mt/with-temp [:model/Tenant {tenant-id# :id} {:name "Tenant A" :slug "tenant-a"}
                      :model/User   {~bob-id :id}    {:tenant_id tenant-id# :email "bob@tenant-a.example"}]
         ~@body))))

(defn- check-same-answer
  "Assert that `answer-for`, called with a user id, answers the missing id as it answers `bob-id`, and that the answer
  to the missing id is a refusal (`refused?`)."
  [answer-for bob-id refused?]
  (let [hidden  (answer-for bob-id)
        missing (answer-for missing-id)]
    (testing "the missing id is refused"
      (is (refused? missing) (pr-str missing)))
    (testing "the missing id gets the answer of the hidden user's id"
      (is (= hidden missing)))))

;;; ---------------------------------------------------- alerts ----------------------------------------------------

(defn- alert-body
  [card-id user-id]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition "has_result" :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   [{:type "notification-recipient/user" :user_id user-id}]}]})

(deftest alert-missing-recipient-id-answers-like-a-hidden-user-test
  (testing "Alert writes answer a missing user id like the id of a user the writer may not see"
    (mt/with-model-cleanup [:model/Notification]
      (with-tenant-user [bob-id]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id (mt/user->id :rasta))}]
          (testing "POST /api/notification"
            (check-same-answer #(answer (request :post "notification" (alert-body card-id %)) %)
                               bob-id client-error?))
          (testing "PUT /api/notification/:id"
            (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                                 (alert-body card-id (mt/user->id :rasta)))
                  url      (format "notification/%d" id)
                  put-body (fn [user-id]
                             (-> (mt/user-http-request :rasta :get 200 url)
                                 (dissoc :creator :creator_id)
                                 (assoc :handlers (:handlers (alert-body card-id user-id)))))]
              (check-same-answer #(answer (request :put url (put-body %)) %) bob-id client-error?)))
          (testing "MCP alert_write create"
            (check-same-answer #(mcp-answer (mcp! "alert_write" {:method     "create"
                                                                 :card_id    card-id
                                                                 :schedule   {:schedule_type "daily" :schedule_hour 9}
                                                                 :recipients [%]})
                                            %)
                               bob-id :error?)))))))

;;; ------------------------------------------------- subscriptions ------------------------------------------------

(defn- subscription-body
  [dash-id card-id dashcard-id user-id]
  {:payload_type  "notification/dashboard"
   :active        true
   :payload       {:dashboard_id                     dash-id
                   :parameters                       []
                   :skip_if_empty                    false
                   :dashboard_subscription_dashcards [{:card_id card-id :dashboard_card_id dashcard-id
                                                       :include_csv false :include_xls false}]}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   [{:type "notification-recipient/user" :user_id user-id}]}]})

(deftest subscription-missing-recipient-id-answers-like-a-hidden-user-test
  (testing "Dashboard subscription writes answer a missing user id like the id of a user the writer may not see"
    (mt/with-model-cleanup [:model/Notification]
      (with-tenant-user [bob-id]
        (mt/with-temp [:model/Card          {card-id :id}     {:dataset_query (venues-count-query)}
                       :model/Dashboard     {dash-id :id}     {}
                       :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
          (let [body     (partial subscription-body dash-id card-id dashcard-id)
                {id :id} (mt/user-http-request :rasta :post 200 "notification" (body (mt/user->id :rasta)))
                url      (format "notification/%d" id)]
            (testing "POST /api/notification"
              (check-same-answer #(answer (request :post "notification" (body %)) %) bob-id client-error?))
            (testing "PUT /api/notification/:id"
              (check-same-answer #(answer (request :put url (-> (mt/user-http-request :rasta :get 200 url)
                                                                (dissoc :creator :creator_id)
                                                                (assoc :handlers (:handlers (body %)))))
                                          %)
                                 bob-id client-error?))
            (testing "POST /api/notification/send"
              (notification.tu/with-channel-fixtures [:channel/email]
                (notification.tu/with-captured-channel-send!
                  (check-same-answer #(answer (request :post "notification/send" (body %)) %) bob-id client-error?))))
            (testing "MCP subscription_write create"
              (check-same-answer #(mcp-answer (mcp! "subscription_write" {:method       "create"
                                                                          :dashboard_id dash-id
                                                                          :schedule     {:schedule_type "daily" :schedule_hour 9}
                                                                          :recipients   [%]})
                                              %)
                                 bob-id :error?))
            (testing "MCP subscription_write update"
              (check-same-answer #(mcp-answer (mcp! "subscription_write" {:method     "update"
                                                                          :id         id
                                                                          :recipients [%]})
                                              %)
                                 bob-id :error?))))))))
