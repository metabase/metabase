(ns metabase-enterprise.notification.proof-removal-email-test
  "The email \"Subscription to … removed\" does not name a recipient to a creator who may not see that recipient."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.notification.broken-subscriptions :as notification.broken-subscriptions]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(defn- removal-email-body
  "The body of the email \"Subscription to `dashboard-name` removed\" that reached `email`, or nil."
  [email dashboard-name]
  (some (fn [message]
          (when (= (format "Subscription to %s removed" dashboard-name) (:subject message))
            (get-in message [:body 0 :content])))
        (get @mt/inbox email)))

(deftest removal-email-does-not-name-a-hidden-recipient-test
  (testing "PUT /api/dashboard/:id that removes a filter: the email to the subscription's creator does not name a tenant user"
    ;; The email goes out on a background thread after the save commits, so send it at once, outside with-temp's
    ;; transaction, which never commits.
    (mt/test-helpers-set-global-values!
      (mt/with-dynamic-fn-redefs [notification.broken-subscriptions/send-in-background! (fn [f] (f))]
        (mt/with-premium-features #{:tenants}
          (mt/with-temporary-setting-values [use-tenants true]
            (let [param {:name "Source" :slug "source" :id "_SOURCE_PARAM_ID_" :type :string/=}]
              (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Tenant B" :slug "tenant-b"}
                             :model/User   {bob-id :id}    {:tenant_id  tenant-id
                                                            :first_name "Bobolink"
                                                            :last_name  "Tenantson"
                                                            :email      "bob@tenant-b.example"}]
                (notification.tu/with-dashboard-notification
                  [{id :id :as subscription}
                   {:dashboard              {:name       "Removal Proof Dashboard"
                                             :creator_id (mt/user->id :crowberto)
                                             :parameters [param]}
                    :notification-dashboard {:parameters [(assoc param :value ["Twitter"])]}
                    :notification           {:creator_id (mt/user->id :rasta)}
                    :subscriptions          [notification.tu/default-cron-subscription]
                    :handlers               [(notification.tu/email-handler [(mt/user->id :rasta) bob-id])]}]
                  (testing "premise: the tenant user is a recipient of the subscription"
                    (is (= #{(mt/user->id :rasta) bob-id}
                           (into #{} (map :user_id) (-> subscription :handlers first :recipients)))))
                  (mt/with-fake-inbox
                    (mt/user-http-request :crowberto :put 200
                                          (str "dashboard/" (-> subscription :payload :dashboard_id)) {:parameters []})
                    (let [rasta-body (removal-email-body "rasta@metabase.com" "Removal Proof Dashboard")
                          admin-body (removal-email-body "crowberto@metabase.com" "Removal Proof Dashboard")]
                      (testing "premise: the subscription is archived"
                        (is (false? (t2/select-one-fn :active :model/Notification :id id))))
                      (testing "control: the subscription's creator gets the email, which names the creators"
                        (is (some? rasta-body))
                        (is (str/includes? (str rasta-body) "Rasta Toucan")))
                      (testing "control: the email to the dashboard's creator, an admin, names the tenant user"
                        (is (str/includes? (str admin-body) "Bobolink Tenantson")))
                      (testing "the email to the subscription's creator does not name the tenant user"
                        (is (not (str/includes? (str rasta-body) "Bobolink Tenantson")))
                        (is (not (str/includes? (str rasta-body) "bob@tenant-b.example")))))))))))))))
