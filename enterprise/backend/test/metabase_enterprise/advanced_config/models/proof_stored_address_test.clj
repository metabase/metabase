(ns metabase-enterprise.advanced-config.models.proof-stored-address-test
  "An alert that holds an address outside a narrowed email allow-list can still be edited and paused. Only an edit
  that adds an address outside the list is refused."
  (:require
   [clojure.test :refer :all]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.alert :as tools.alert]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(comment tools.alert/keep-me)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- raw-recipient
  [value]
  {:type "notification-recipient/raw-value" :details {:value value}})

(defmacro ^:private with-alert-to-an-address-the-list-later-excludes
  "Bind `id` to an alert that emails old@disallowed-domain.com, stored before the allow-list was narrowed to
  metabase.com, and run `body` with the narrowed list."
  [[id] & body]
  `(notification.tu/with-card-notification
     [notification# {:handlers [{:channel_type :channel/email
                                 :recipients   [{:type    :notification-recipient/raw-value
                                                 :details {:value "old@disallowed-domain.com"}}]}]}]
     (let [~id (:id notification#)]
       (mt/with-premium-features #{:email-allow-list}
         (mt/with-temporary-setting-values [~'subscription-allowed-domains "metabase.com"]
           ~@body)))))

(defn- active?
  [id]
  (t2/select-one-fn :active :model/Notification :id id))

(defn- as-read
  [id]
  (-> (mt/user-http-request :crowberto :get 200 (format "notification/%d" id))
      (dissoc :creator)))

(deftest rest-update-of-alert-with-stored-excluded-address-test
  (testing "PUT /api/notification/:id pauses an alert whose stored address the allow-list now excludes"
    (with-alert-to-an-address-the-list-later-excludes [id]
      (let [url (format "notification/%d" id)]
        (testing "control: an update that adds another excluded address is refused"
          (mt/user-http-request :crowberto :put 403 url
                                (update (as-read id) :handlers
                                        (fn [handlers]
                                          (update (vec handlers) 0 update :recipients
                                                  #(conj (vec %) (raw-recipient "new@disallowed-domain.com"))))))
          (is (true? (active? id))))
        (testing "the pause, sent as the alert was read, is written"
          (mt/user-http-request :crowberto :put 200 url (assoc (as-read id) :active false))
          (is (false? (active? id))))))))

(deftest mcp-update-of-alert-with-stored-excluded-address-test
  (testing "MCP alert_write update pauses an alert whose stored address the allow-list now excludes"
    (with-alert-to-an-address-the-list-later-excludes [id]
      (let [{:keys [result error]} (mt/with-current-user (mt/user->id :crowberto)
                                     (registry/call-tool v2.tu/all-scopes nil "alert_write"
                                                         (-> {:method "update" :id id :active false}
                                                             json/encode json/decode+kw)))]
        (is (not (or error (:isError result))) (pr-str (or error result)))
        (is (false? (active? id)))))))
