(ns metabase-enterprise.pulse.added-values-test
  "A subscription write is judged on what it adds, and a missing user id is answered like a hidden one."
  (:require
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.pulse.test-util :as pulse.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(defn- email-channel
  [recipients]
  {:enabled true :channel_type "email" :schedule_type "daily" :schedule_hour 9 :recipients recipients})

(defn- body
  [dash-id card-id channels]
  {:name         (mt/random-name)
   :dashboard_id dash-id
   :cards        [{:id card-id :include_csv false :include_xls false :dashboard_card_id nil}]
   :channels     channels})

(defn- request
  [user method url body]
  (select-keys (mt/user-http-request-full-response user method url body) [:status :body]))

(defmacro ^:private with-dashboard
  [[dash-id card-id] & body]
  `(mt/with-model-cleanup [:model/Pulse]
     (mt/with-temp [:model/Card          {~card-id :id} {:dataset_query (mt/mbql-query ~'venues {:aggregation [[:count]]})}
                    :model/Dashboard     {~dash-id :id} {}
                    :model/DashboardCard ~'_            {:dashboard_id ~dash-id :card_id ~card-id}]
       ~@body)))

(deftest missing-user-id-answers-like-a-hidden-user-test
  (testing "A user id that names no user gets the answer of the id of a tenant user the actor may not see"
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants true]
        (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Tenant A" :slug "tenant-a"}
                       :model/User   {bob-id :id}    {:tenant_id tenant-id}]
          (with-dashboard [dash-id card-id]
            (let [post-with (fn [user-id] (request :rasta :post "pulse" (body dash-id card-id [(email-channel [{:id user-id}])])))
                  hidden    (post-with bob-id)]
              (testing "premise: a tenant user is hidden from Rasta, who has no tenant"
                (is (= 403 (:status hidden))))
              (is (= hidden (post-with 2147483000))))))))))

(deftest stored-address-outside-the-allow-list-is-not-judged-again-test
  (testing "A subscription with a stored address outside the allow-list can still be edited, but an edit that adds
            such an address is refused"
    (mt/with-premium-features #{:email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
        (with-dashboard [dash-id card-id]
          (let [pulse (pulse.tu/create-pulse! (body dash-id card-id [(email-channel [{:email "old@disallowed-domain.com"}])]))
                url   (str "pulse/" (:id pulse))]
            (is (= 200 (:status (request :crowberto :put url {:name "New name"}))))
            (is (= {:status 403 :body "The following email addresses are not allowed: new@disallowed-domain.com"}
                   (request :crowberto :put url
                            {:channels [(email-channel [{:email "old@disallowed-domain.com"}
                                                        {:email "new@disallowed-domain.com"}])]})))))))))

(deftest unsubscribe-and-undo-test
  (testing "Unsubscribing works while another stored address is outside the allow-list, and undoing the unsubscribe
            adds an address back only if the allow-list lets it in"
    (mt/with-premium-features #{:email-allow-list}
      (mt/with-temporary-setting-values [subscription-allowed-domains "metabase.com"]
        (with-dashboard [dash-id card-id]
          (let [pulse     (pulse.tu/create-pulse! (body dash-id card-id [(email-channel [{:email "old@disallowed-domain.com"}
                                                                                         {:email "a@metabase.com"}])]))
                pulse-id  (:id pulse)
                post!     (fn [url status email]
                            (mt/client :post status url {:pulse-id pulse-id
                                                         :email    email
                                                         :hash     (messages/generate-pulse-unsubscribe-hash pulse-id email)}))
                emails    #(set (t2/select-one-fn (comp :emails :details) :model/PulseChannel :pulse_id pulse-id))]
            (post! "pulse/unsubscribe" 200 "a@metabase.com")
            (is (= #{"old@disallowed-domain.com"} (emails)))
            (is (= "The following email addresses are not allowed: new@disallowed-domain.com"
                   (post! "pulse/unsubscribe/undo" 403 "new@disallowed-domain.com")))
            (post! "pulse/unsubscribe/undo" 200 "a@metabase.com")
            (is (= #{"old@disallowed-domain.com" "a@metabase.com"} (emails)))))))))
