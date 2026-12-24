(ns metabase.notification.broken-subscriptions-test
  (:require
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.events.test-util :as events.tu]
   [metabase.notification.broken-subscriptions :as notification.broken-subscriptions]
   [metabase.notification.models :as models.notification]
   [metabase.notification.task.send :as task.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.util :as perms-util]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private gone {:id "gone", :name "Gone", :slug "gone", :type :string/=, :value ["x"]})
(def ^:private kept {:id "kept", :name "Kept", :slug "kept", :type :string/=, :value ["y"]})

(def ^:private original-params
  {"gone" {:id "gone", :name "Gone Before"}
   "kept" {:id "kept", :name "Kept"}})

(defn- user-recipient [user-key]
  {:type :notification-recipient/user :user_id (mt/user->id user-key)})

(defn- email-handler [& recipients]
  {:channel_type :channel/email :recipients (vec recipients)})

(defn- create-notifications!
  "Create `n` dashboard notifications on `dashboard-id`, each with `parameters`, as `props` says, and return them."
  [n dashboard-id parameters props]
  (notification.tu/create-notifications!
   (for [_ (range n)]
     (merge {:payload_type  :notification/dashboard
             :creator_id    (mt/user->id :rasta)
             :payload       {:dashboard_id                     dashboard-id
                             :parameters                       parameters
                             :dashboard_subscription_dashcards []}
             :subscriptions [notification.tu/default-cron-subscription]
             :handlers      []}
            props))))

(defmacro ^:private with-notifications
  "Bind `sym` to `notifications`, created by [[create-notifications!]], deleted after `body`."
  {:clj-kondo/lint-as 'clojure.core/let}
  [[sym notifications] & body]
  `(let [created# ~notifications
         ~sym     created#]
     (try
       ~@body
       (finally
         (models.notification/delete-notifications! (mapv :id created#))))))

(defn- handle!
  "Handle the broken dashboard notifications of `dashboard-id` as `user-key`, sending at once rather than on a
  background thread."
  ([user-key dashboard-id]
   (handle! user-key dashboard-id original-params))
  ([user-key dashboard-id params]
   (mt/with-current-user (mt/user->id user-key)
     (mt/with-dynamic-fn-redefs [notification.broken-subscriptions/send-in-background! (fn [f] (f))]
       (notification.broken-subscriptions/handle-broken-dashboard-notifications! dashboard-id params)))))

(defn- active? [notification-id]
  (t2/select-one-fn :active :model/Notification :id notification-id))

(deftest broken-dashboard-notifications-test
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (mt/test-helpers-set-global-values!
      (mt/with-fake-inbox
        (notification.tu/with-dashboard-notification
          [bad {:dashboard              {:parameters [kept]}
                :notification-dashboard {:parameters [kept gone]}
                :subscriptions          [{:type :notification-subscription/cron :cron_schedule "0 0 9 * * ? *"}]
                :handlers               [(email-handler (user-recipient :crowberto)
                                                        {:type    :notification-recipient/raw-value
                                                         :details {:value "outside@example.com"}})]
                :notification           {:creator_id (mt/user->id :rasta)}}]
          (let [dashboard-id (-> bad :payload :dashboard_id)
                sent         (atom [])]
            (with-notifications [[good]    (create-notifications! 1 dashboard-id [kept] {})]
              (with-notifications [[none]  (create-notifications! 1 dashboard-id [] {})]
                (with-notifications [[off] (create-notifications! 1 dashboard-id [gone]  {:active false})]
                  (mt/with-temp [:model/Dashboard {other-dashboard-id :id} {}]
                    (with-notifications [[other] (create-notifications! 1 other-dashboard-id [gone] {})]
                      (is (= 1 (count (notification.tu/notification-triggers (:id bad)))))
                      (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! #(swap! sent conj %)]
                        (let [result (handle! :crowberto dashboard-id)]
                          (testing "only the active notification with a missing filter is archived"
                            (is (false? (active? (:id bad))))
                            (is (every? true? (map (comp active? :id) [good none other])))
                            (is (false? (active? (:id off)))))
                          (testing "archiving removes the cron trigger"
                            (is (empty? (notification.tu/notification-triggers (:id bad)))))
                          (testing "the result describes the archived notification"
                            (is (=? [{:id              (:id bad)
                                      :creator-name    "Rasta Toucan"
                                      :parameters      [{:id "gone" :name "Gone Before"}]
                                      :channels        [:email]
                                      :recipient-count 2
                                      :already-broken? false
                                      :readable?       true}]
                                    result)))
                          (testing "the notification creator and the dashboard creator are emailed"
                            (is (=? [{:dashboard-id   dashboard-id
                                      :dashboard-name notification.tu/default-dashboard-name
                                      :pulse-creator  {:email "rasta@metabase.com"}
                                      :bad-parameters [{:id "gone"}]
                                      :affected-users [{:notification-type :email :recipient "Crowberto Corv"}
                                                       {:notification-type :email :recipient "outside@example.com"}]}]
                                    @sent))))))))))))))))

(deftest removed-and-already-missing-filters-test
  (testing "a filter the update removed is named as the dashboard named it, one missing from before is
            already-broken, and inactive handlers and deactivated users are not counted"
    (mt/with-fake-inbox
      (mt/with-temp [:model/User      {former-id :id}    {:is_active false}
                     :model/Dashboard {dashboard-id :id} {:parameters [kept]}]
        (let [stale (assoc gone :id "stale" :name "Stale")]
          (with-notifications [[removed]
                               (create-notifications!
                                1 dashboard-id [(assoc gone :name "Old name")]
                                {:handlers [(email-handler (user-recipient :crowberto)
                                                           {:type :notification-recipient/user :user_id former-id}
                                                           {:type    :notification-recipient/raw-value
                                                            :details {:value "outside@example.com"}})
                                            {:channel_type :channel/slack
                                             :active       false
                                             :recipients   [{:type    :notification-recipient/raw-value
                                                             :details {:value "#off"}}]}]})]
            (with-notifications [[already]
                                 (create-notifications!
                                  1 dashboard-id [stale]
                                  {:handlers [{:channel_type :channel/slack
                                               :recipients   [{:type    :notification-recipient/raw-value
                                                               :details {:value "#sales"}}]}]})]
              (with-notifications [[mixed] (create-notifications! 1 dashboard-id [stale gone] {})]
                (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! (fn [_])]
                  (is (= [{:id              (:id removed)
                           :creator-name    "Rasta Toucan"
                           :parameters      [{:id "gone" :name "Gone Before"}]
                           :channels        [:email]
                           :recipient-count 2
                           :already-broken? false
                           :readable?       true}
                          {:id              (:id already)
                           :creator-name    "Rasta Toucan"
                           :parameters      [{:id "stale" :name "Stale"}]
                           :channels        [:slack]
                           :recipient-count 1
                           :already-broken? true
                           :readable?       true}
                          {:id              (:id mixed)
                           :creator-name    "Rasta Toucan"
                           :parameters      [{:id "gone" :name "Gone Before"}]
                           :channels        []
                           :recipient-count 0
                           :already-broken? false
                           :readable?       true}]
                         (handle! :crowberto dashboard-id)))
                  (is (not-any? active? (map :id [removed already mixed]))))))))))))

(deftest missing-parameter-id-counts-as-broken-test
  (mt/with-fake-inbox
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
      (with-notifications [[notification] (create-notifications! 1 dashboard-id [gone] {})]
        (notification.tu/without-proof (t2/update! :model/NotificationDashboard :dashboard_id dashboard-id
                                                   {:parameters [{:name "No id" :slug "x" :type :string/= :value ["x"]}]}))
        (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! (fn [_])]
          (is (=? [{:id (:id notification) :already-broken? true :readable? true}]
                  (handle! :crowberto dashboard-id)))
          (is (false? (active? (:id notification)))))))))

(deftest no-original-params-checks-nothing-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
    (with-notifications [[notification] (create-notifications! 1 dashboard-id [gone] {})]
      (is (nil? (handle! :crowberto dashboard-id {})))
      (is (true? (active? (:id notification)))))))

(deftest group-and-slack-recipients-test
  (mt/test-helpers-set-global-values!
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
        (let [group (t2/select-one :model/PermissionsGroup :id 1)
              sent  (atom [])]
          (with-notifications [[notification] (create-notifications!
                                               1 dashboard-id [gone]
                                               {:handlers [(email-handler)
                                                           {:channel_type :channel/slack
                                                            :recipients   [{:type    :notification-recipient/raw-value
                                                                            :details {:value "#sales"}}]}]})]
            ;; no write stores a group recipient on a dashboard notification
            (notification.tu/without-proof
             (t2/insert! :model/NotificationRecipient
                         {:type                    :notification-recipient/group
                          :permissions_group_id    (:id group)
                          :notification_handler_id (t2/select-one-pk :model/NotificationHandler
                                                                     :notification_id (:id notification)
                                                                     :channel_type :channel/email)}))
            (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! #(swap! sent conj %)]
              (is (=? [{:channels [:email :slack] :recipient-count 2}]
                      (handle! :crowberto dashboard-id)))
              (is (=? [{:affected-users [{:notification-type :email :recipient (:name group)}
                                         {:notification-type :slack :recipient "#sales"}]}]
                      @sent)))))))))

(deftest unreadable-notification-test
  (testing "a notification the user cannot read is archived and only counted"
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
        (with-notifications [[notification] (create-notifications!
                                             1 dashboard-id [gone]
                                             {:creator_id (mt/user->id :crowberto)
                                              :handlers   [(email-handler (user-recipient :crowberto))]})]
          (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! (fn [_])]
            (is (= [{:readable? false}] (handle! :rasta dashboard-id)))
            (is (false? (active? (:id notification))))))))))

(deftest sandboxed-recipient-count-test
  (testing "a sandboxed user's count leaves out the other users"
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
        (with-notifications [[_] (create-notifications!
                                  1 dashboard-id [gone]
                                  {:handlers [(email-handler (user-recipient :rasta) (user-recipient :crowberto))]})]
          (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! (fn [_])
                                      perms-util/sandboxed-or-impersonated-user?      (constantly true)]
            (is (=? [{:readable? true :recipient-count 1}]
                    (handle! :rasta dashboard-id)))))))))

(defn- recipient-names
  "The `:recipient` of each affected user of each email `sent`, keyed by the email address it went to."
  [sent]
  (into {} (map (fn [{:keys [recipient affected-users]}]
                  [(:email recipient) (set (map :recipient affected-users))]))
        sent))

(deftest each-creator-sees-only-the-recipients-they-may-see-test
  (testing "each creator gets their own email, listing the recipients the notification API would show them"
    (mt/test-helpers-set-global-values!
      (mt/with-fake-inbox
        (mt/with-temp [:model/Dashboard {dashboard-id :id} {:creator_id (mt/user->id :crowberto)}]
          (let [sent (atom [])]
            (with-notifications [_ (create-notifications!
                                    1 dashboard-id [gone]
                                    {:creator_id (mt/user->id :rasta)
                                     :handlers   [(email-handler (user-recipient :rasta)
                                                                 (user-recipient :lucky)
                                                                 {:type    :notification-recipient/raw-value
                                                                  :details {:value "outside@example.com"}})]})]
              ;; a sandboxed caller sees only themselves among the user recipients; the admin sees everyone
              (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! #(swap! sent conj %)
                                          perms-util/sandboxed-or-impersonated-user?      (constantly true)]
                (handle! :crowberto dashboard-id))
              (is (= {"rasta@metabase.com"     #{"Rasta Toucan" "outside@example.com"}
                      "crowberto@metabase.com" #{"Rasta Toucan" "Lucky Pigeon" "outside@example.com"}}
                     (recipient-names @sent))))))))))

(deftest a-creator-who-cannot-read-the-notification-sees-no-recipients-test
  (testing "the dashboard's creator, who can't read the notification, is told about it without its recipients"
    (mt/test-helpers-set-global-values!
      (mt/with-fake-inbox
        (mt/with-temp [:model/Dashboard {dashboard-id :id} {:creator_id (mt/user->id :lucky)}]
          (let [sent (atom [])]
            (with-notifications [_ (create-notifications!
                                    1 dashboard-id [gone]
                                    {:creator_id (mt/user->id :rasta)
                                     :handlers   [(email-handler (user-recipient :crowberto)
                                                                 {:type    :notification-recipient/raw-value
                                                                  :details {:value "outside@example.com"}})]})]
              (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! #(swap! sent conj %)]
                (handle! :crowberto dashboard-id))
              (is (= {"rasta@metabase.com" #{"Crowberto Corv" "outside@example.com"}
                      "lucky@metabase.com" #{}}
                     (recipient-names @sent))))))))))

(deftest disable-links-test
  (mt/test-helpers-set-global-values!
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
        (let [sent (atom [])]
          (with-notifications [[_] (create-notifications! 1 dashboard-id [gone] {})]
            (notification.tu/without-proof (t2/update! :model/NotificationDashboard :dashboard_id dashboard-id {:disable_links true}))
            (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! #(swap! sent conj %)]
              (handle! :crowberto dashboard-id)
              (is (=? [{:disable_links true}] @sent)))))))))

(deftest email-waits-for-commit-test
  (testing "the emails go out only once the surrounding transaction commits"
    ;; with-temp's own transaction would never commit, so nothing would ever be sent
    (mt/test-helpers-set-global-values!
      (notification.tu/with-dashboard-notification
        [notification {:notification-dashboard {:parameters [gone]}}]
        (let [sent         (atom 0)
              dashboard-id (-> notification :payload :dashboard_id)]
          ;; the send is scheduled after the commit, outside `handle!`, so it must run at once there too
          (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification!       (fn [_] (swap! sent inc))
                                      notification.broken-subscriptions/send-in-background! (fn [f] (f))]
            (testing "rolled back: still active, nobody notified"
              (is (thrown-with-msg? Exception #"later step failed"
                                    (t2/with-transaction [_conn]
                                      (handle! :crowberto dashboard-id)
                                      (throw (ex-info "later step failed" {})))))
              (is (true? (active? (:id notification))))
              (is (zero? @sent)))
            (testing "committed: archived, notified after the commit"
              (t2/with-transaction [_conn]
                (handle! :crowberto dashboard-id)
                (is (zero? @sent)))
              (is (false? (active? (:id notification))))
              (is (= 2 @sent) "one email to each of the two creators"))))))))

(deftest one-failure-does-not-stop-the-rest-test
  (testing "a notification that throws is logged, and the remaining ones still go out"
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
        (with-notifications [notifications (create-notifications! 2 dashboard-id [gone] {})]
          (let [calls (atom 0)]
            (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification!
                                        (fn [_]
                                          (when (= 1 (swap! calls inc))
                                            (throw (ex-info "template failed" {}))))]
              (mt/with-log-messages-for-level [messages [metabase.notification.broken-subscriptions :error]]
                (is (= 2 (count (handle! :crowberto dashboard-id))))
                (is (= 2 @calls))
                (is (=? [{:level   :error
                          :message (re-pattern
                                    (format "Failed to notify user \\d+ of broken dashboard notification %d on dashboard %d"
                                            (:id (first notifications)) dashboard-id))
                          :e       #(= "template failed" (ex-message %))}]
                        (messages)))))))))))

(deftest handle-broken-dashboard-notifications-statement-count-test
  (testing "handling runs as many statements for 4 notifications as for 10"
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Sales"}]
        (let [props    {:subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 9 * * ? *"}]
                        :handlers      [(email-handler (user-recipient :rasta) (user-recipient :crowberto))
                                        {:channel_type :channel/slack
                                         :recipients   [{:type    :notification-recipient/raw-value
                                                         :details {:value "#sales"}}]}]}
              count-of (fn [n]
                         (with-notifications [created (create-notifications! n dashboard-id [gone] props)]
                           (let [archived (atom nil)
                                 stmts    (events.tu/real-statement-count! #(reset! archived (handle! :rasta dashboard-id)))]
                             {:ids (map :id created) :archived @archived :count stmts})))]
          (mt/with-dynamic-fn-redefs [messages/send-broken-subscription-notification! (fn [_])]
            (count-of 2)
            (let [small (count-of 4)
                  large (count-of 10)]
              (is (= (:count small) (:count large)))
              (doseq [{:keys [ids archived]} [small large]]
                (is (= (set ids) (set (map :id archived))))
                (is (every? #(and (:readable? %) (= [:email :slack] (:channels %)) (= 3 (:recipient-count %)))
                            archived))))))))))
