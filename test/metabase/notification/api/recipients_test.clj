(ns metabase.notification.api.recipients-test
  "Recipient visibility on `/api/notification`: what a sandboxed caller sees of a notification's recipients, and that
  an update does not delete the ones hidden from them."
  (:require
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.notification.api.notification :as api.notification]
   [metabase.notification.api.recipients :as recipients]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.util :as perms-util]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.users.core :as users]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- handler-recipients
  "The user ids, group ids and raw values of the recipients of the handlers of `notification`."
  [notification]
  (let [recipients (mapcat :recipients (:handlers notification))]
    {:users  (into #{} (keep :user_id) recipients)
     :groups (into #{} (keep :permissions_group_id) recipients)
     :raw    (into #{} (keep (comp :value :details)) recipients)}))

(defn- stored-recipients
  "As [[handler-recipients]], from the app DB."
  [notification-id]
  (handler-recipients
   {:handlers [{:recipients (t2/select :model/NotificationRecipient
                                       :notification_handler_id [:in (t2/select-pks-vec :model/NotificationHandler
                                                                                        :notification_id notification-id)])}]}))

(defmacro ^:private with-notification
  "Binds `binding` to a card notification of rasta with his, crowberto's, the `other-group-id` group's and a raw
  email recipient."
  [[binding other-group-id] & body]
  `(mt/with-temp [:model/PermissionsGroup {~other-group-id :id} {:name "recipients-test other group"}]
     (notification.tu/with-card-notification
       [~binding {:notification {:creator_id (mt/user->id :rasta)}
                  :handlers     [{:channel_type :channel/email
                                  :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                                                 {:type :notification-recipient/user :user_id (mt/user->id :crowberto)}
                                                 {:type :notification-recipient/group :permissions_group_id ~other-group-id}
                                                 {:type :notification-recipient/raw-value :details {:value "outside@example.com"}}]}]}]
       ~@body)))

(defmacro ^:private sandboxed [& body]
  `(mt/with-dynamic-fn-redefs [perms-util/sandboxed-or-impersonated-user? (constantly true)]
     ~@body))

(deftest sandboxed-caller-sees-only-visible-recipients-test
  (with-notification [notification group-id]
    (let [id          (:id notification)
          all-users   #{(mt/user->id :rasta) (mt/user->id :crowberto)}
          list-result (fn [user]
                        (->> (mt/user-http-request user :get 200 "notification" :creator_id (mt/user->id :rasta))
                             (filter #(= id (:id %)))
                             first))]
      (testing "an unrestricted caller sees every recipient"
        (is (= {:users all-users :groups #{group-id} :raw #{"outside@example.com"}}
               (handler-recipients (mt/user-http-request :rasta :get 200 (str "notification/" id)))
               (handler-recipients (list-result :rasta)))))
      (testing "a sandboxed caller sees only themselves, no group they are not in, and the raw values"
        (sandboxed
         (is (= {:users #{(mt/user->id :rasta)} :groups #{} :raw #{"outside@example.com"}}
                (handler-recipients (mt/user-http-request :rasta :get 200 (str "notification/" id)))
                (handler-recipients (list-result :rasta))))))
      (testing "a superuser is never restricted"
        (sandboxed
         (is (= {:users all-users :groups #{group-id} :raw #{"outside@example.com"}}
                (handler-recipients (mt/user-http-request :crowberto :get 200 (str "notification/" id))))))))))

(deftest sandboxed-caller-sees-the-groups-they-belong-to-test
  (with-notification [notification group-id]
    (mt/with-temp [:model/PermissionsGroupMembership _ {:group_id group-id :user_id (mt/user->id :rasta)}]
      (sandboxed
       (is (= #{group-id}
              (:groups (handler-recipients (mt/user-http-request :rasta :get 200 (str "notification/" (:id notification)))))))))))

(deftest update-keeps-the-recipients-hidden-from-the-caller-test
  (with-notification [notification group-id]
    (let [id       (:id notification)
          url      (str "notification/" id)
          original (stored-recipients id)
          update!  (fn [f]
                     (sandboxed
                      (let [seen (mt/user-http-request :rasta :get 200 url)]
                        (mt/user-http-request :rasta :put 200 url (f (dissoc seen :creator_id))))))]
      (testing "an unchanged read-then-update deletes nothing"
        (update! identity)
        (is (= original (stored-recipients id))))
      (testing "what the caller can see they can still change, and the hidden recipients stay"
        (update! (fn [body]
                   (update-in (update body :handlers vec) [:handlers 0 :recipients]
                              (fn [recipients]
                                (-> (remove #(get-in % [:details :value]) recipients)
                                    vec
                                    (conj {:type :notification-recipient/raw-value :details {:value "new@example.com"}}))))))
        (is (= (assoc original :raw #{"new@example.com"})
               (stored-recipients id)))
        (is (= #{group-id (mt/user->id :crowberto)}
               (into (:groups (stored-recipients id)) (disj (:users (stored-recipients id)) (mt/user->id :rasta)))))))))

(deftest update-by-an-unrestricted-caller-can-remove-recipients-test
  (with-notification [notification _group-id]
    (let [url (str "notification/" (:id notification))]
      (mt/user-http-request :rasta :put 200 url
                            (-> (mt/user-http-request :rasta :get 200 url)
                                (dissoc :creator_id)
                                (update :handlers vec)
                                (update-in [:handlers 0 :recipients] (fn [rs] (filterv #(= (mt/user->id :rasta) (:user_id %)) rs)))))
      (is (= {:users #{(mt/user->id :rasta)} :groups #{} :raw #{}}
             (stored-recipients (:id notification)))))))

(deftest visible-user-ids-test
  (let [ids [(mt/user->id :rasta) (mt/user->id :crowberto) (mt/user->id :lucky)]]
    (testing "a superuser sees everyone"
      (mt/with-test-user :crowberto
        (is (= (set ids) (users/visible-user-ids ids)))
        (is (= #{} (users/visible-user-ids [])))))
    (testing "an internal user sees internal users"
      (mt/with-test-user :rasta
        (is (= (set ids) (users/visible-user-ids ids)))))
    (testing "a sandboxed user sees only themselves"
      (mt/with-test-user :rasta
        (sandboxed
         (is (= #{(mt/user->id :rasta)} (users/visible-user-ids ids))))))))

(def ^:private trimmed-user-keys #{:id :email :first_name :last_name :common_name})

(defn- hydrated-users
  "The creator and the `:user` of every user recipient of `notification`."
  [notification]
  (into [(:creator notification)]
        (comp (mapcat :handlers) (mapcat :recipients) (keep :user))
        [notification]))

(defn- hydrated-groups [notification]
  (into [] (comp (mapcat :handlers) (mapcat :recipients) (keep :permissions_group)) [notification]))

(deftest non-superuser-gets-trimmed-user-metadata-test
  (with-notification [notification group-id]
    (mt/with-temp [:model/PermissionsGroupMembership _ {:group_id group-id :user_id (mt/user->id :crowberto)}]
      (let [url     (str "notification/" (:id notification))
            listed  (fn [user]
                      (first (filter #(= (:id notification) (:id %))
                                     (mt/user-http-request user :get 200 "notification" :creator_id (mt/user->id :rasta)))))
            updated (fn [user]
                      (mt/user-http-request user :put 200 url
                                            (-> (mt/user-http-request user :get 200 url)
                                                (dissoc :creator_id :creator)
                                                (update :handlers (fn [hs] (mapv #(update % :recipients (fn [rs] (mapv (fn [r] (dissoc r :user :permissions_group)) rs))) hs))))))
            reads   {"GET /:id" #(mt/user-http-request % :get 200 url)
                     "GET /"    listed
                     "PUT /:id" updated}]
        (doseq [[label read] reads]
          (testing label
            (testing "a non-superuser sees only id, email, names on creator and user recipients, and no group members"
              (let [n (read :rasta)]
                (is (= 3 (count (hydrated-users n))))
                (doseq [user (hydrated-users n)]
                  (is (= trimmed-user-keys (set (keys user)))))
                (let [groups (hydrated-groups n)]
                  (is (= 1 (count groups)))
                  (is (= #{:id :name} (set (keys (first groups))))))))
            (testing "a superuser keeps the full objects"
              (let [n (read :crowberto)]
                (doseq [user (hydrated-users n)]
                  (is (contains? user :is_superuser))
                  (is (contains? user :last_login)))
                (is (seq (:members (first (hydrated-groups n)))))))))))))

(deftest create-response-trims-user-metadata-test
  (mt/with-temp [:model/Card {card-id :id} {}]
    (mt/with-model-cleanup [:model/Notification]
      (let [create! (fn [user]
                      (mt/user-http-request user :post 200 "notification"
                                            {:payload_type "notification/card"
                                             :creator_id   (mt/user->id user)
                                             :payload      {:card_id card-id :send_condition "has_result" :send_once false}
                                             :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 * * * ?"}]
                                             :handlers     [{:channel_type "channel/email"
                                                             :recipients   [{:type "notification-recipient/user" :user_id (mt/user->id :rasta)}]}]}))]
        (testing "a non-superuser gets trimmed creator and recipient users"
          (doseq [user (hydrated-users (create! :rasta))]
            (is (= trimmed-user-keys (set (keys user))))))
        (testing "a superuser gets the full objects"
          (doseq [user (hydrated-users (create! :crowberto))]
            (is (contains? user :is_superuser))))))))

(defmacro ^:private with-notification-on-unreadable-card
  "Binds `binding` to a card notification of crowberto with rasta as its recipient, on a Card in crowberto's personal
  Collection, which rasta cannot read."
  [[binding] & body]
  `(notification.tu/with-card-notification
     [~binding {:card         {:collection_id (t2/select-one-pk :model/Collection
                                                                :personal_owner_id (mt/user->id :crowberto))}
                :notification {:creator_id (mt/user->id :crowberto)}
                :handlers     [{:channel_type :channel/email
                                :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                                               {:type :notification-recipient/raw-value :details {:value "outside@example.com"}}]}]}]
     ~@body))

(defn- fetched-by
  "`notification` as `user` gets it from `GET /:id` and from `GET /`, in that order."
  [user notification]
  [(mt/user-http-request user :get 200 (str "notification/" (:id notification)))
   (->> (mt/user-http-request user :get 200 "notification" :creator_or_recipient_id (mt/user->id user))
        (filter #(= (:id notification) (:id %)))
        first)])

(deftest recipient-without-card-access-gets-a-stripped-notification-test
  (with-notification-on-unreadable-card [notification]
    (testing "a recipient who cannot read the card gets the notification without the card and the recipients"
      (doseq [fetched (fetched-by :rasta notification)]
        (is (some? fetched))
        (is (= (:id notification) (:id fetched)))
        (is (= (:payload_id notification) (:payload_id fetched)))
        (is (not (contains? (:payload fetched) :card)))
        (is (seq (:handlers fetched)))
        (is (every? #(not (contains? % :recipients)) (:handlers fetched)))))
    (testing "a superuser keeps the card and the recipients"
      (doseq [fetched (fetched-by :crowberto notification)]
        (is (some? (-> fetched :payload :card)))
        (is (= 2 (count (mapcat :recipients (:handlers fetched)))))))
    (testing "a user who is neither creator nor recipient cannot fetch it"
      (mt/user-http-request :lucky :get 403 (str "notification/" (:id notification))))))

(deftest recipient-without-dashboard-access-gets-a-stripped-notification-test
  (let [coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :crowberto))]
    (notification.tu/with-dashboard-notification
      [notification {:dashboard    {:collection_id coll-id}
                     :card         {:collection_id coll-id}
                     :notification {:creator_id (mt/user->id :crowberto)}
                     :handlers     [{:channel_type :channel/email
                                     :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                                                    {:type :notification-recipient/raw-value :details {:value "outside@example.com"}}]}]}]
      (testing "a recipient who cannot read the dashboard gets it without the dashcards and the recipients"
        (doseq [fetched (fetched-by :rasta notification)]
          (is (some? fetched))
          (is (not (contains? (:payload fetched) :dashboard_subscription_dashcards)))
          (is (seq (:handlers fetched)))
          (is (every? #(not (contains? % :recipients)) (:handlers fetched)))))
      (testing "a superuser keeps the dashcards and the recipients"
        (doseq [fetched (fetched-by :crowberto notification)]
          (is (seq (-> fetched :payload :dashboard_subscription_dashcards)))
          (is (= 2 (count (mapcat :recipients (:handlers fetched))))))))))

(deftest recipient-with-card-access-gets-the-full-notification-test
  (with-notification [notification _group-id]
    (testing "a recipient who can read the card keeps the card and the recipients"
      (doseq [fetched (fetched-by :rasta notification)]
        (is (some? (-> fetched :payload :card)))
        (is (seq (mapcat :recipients (:handlers fetched))))))))

(deftest unsubscribe-works-on-every-recipient-test
  (with-notification [notification group-id]
    (let [id      (:id notification)
          emailed (atom nil)]
      (sandboxed
       (mt/with-dynamic-fn-redefs [messages/send-you-unsubscribed-notification-card-email!
                                   (fn [notification _emails] (reset! emailed notification))]
         (mt/user-http-request :rasta :post 204 (str "notification/" id "/unsubscribe"))))
      (testing "the hidden recipients are still stored, and only the caller left"
        (is (= {:users #{(mt/user->id :crowberto)} :groups #{group-id} :raw #{"outside@example.com"}}
               (stored-recipients id))))
      (testing "the unsubscribe email is built from the notification with every recipient"
        (is (= {:users #{(mt/user->id :crowberto)} :groups #{group-id} :raw #{"outside@example.com"}}
               (handler-recipients @emailed)))))))

(deftest sandboxed-caller-of-a-dashboard-notification-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "recipients-test dashboard group"}]
    (notification.tu/with-dashboard-notification
      [notification {:notification {:creator_id (mt/user->id :rasta)}
                     :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 8 * * ?"}]
                     :handlers     [{:channel_type :channel/email
                                     :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                                                    {:type :notification-recipient/user :user_id (mt/user->id :crowberto)}
                                                    {:type :notification-recipient/group :permissions_group_id group-id}
                                                    {:type :notification-recipient/raw-value :details {:value "outside@example.com"}}]}]}]
      (let [id       (:id notification)
            url      (str "notification/" id)
            original (stored-recipients id)]
        (testing "a sandboxed caller sees only themselves, no group they are not in, and the raw values"
          (sandboxed
           (is (= {:users #{(mt/user->id :rasta)} :groups #{} :raw #{"outside@example.com"}}
                  (handler-recipients (mt/user-http-request :rasta :get 200 url))))))
        (testing "an unchanged read-then-update keeps the recipients hidden from the caller"
          (sandboxed
           (mt/user-http-request :rasta :put 200 url (dissoc (mt/user-http-request :rasta :get 200 url) :creator_id)))
          (is (= original (stored-recipients id))))))))

(defn- recipient-flags [notification]
  (select-keys notification [:caller_is_recipient :has_other_recipients]))

(deftest caller-with-hidden-co-recipients-has-other-recipients-test
  (notification.tu/with-dashboard-notification
    [notification {:notification  {:creator_id (mt/user->id :rasta)}
                   :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 8 * * ?"}]
                   :handlers      [{:channel_type :channel/email
                                    :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                                                   {:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}]
    (testing "a sandboxed creator who sees only themselves still learns that someone else gets it"
      (sandboxed
       (let [url (str "notification/" (:id notification))]
         (doseq [fetched (conj (fetched-by :rasta notification)
                               (mt/user-http-request :rasta :put 200 url (dissoc (mt/user-http-request :rasta :get 200 url) :creator_id)))]
           (is (= #{(mt/user->id :rasta)} (:users (handler-recipients fetched))))
           (is (= {:caller_is_recipient true :has_other_recipients true}
                  (recipient-flags fetched)))))))))

(deftest caller-who-cannot-read-the-dashboard-has-other-recipients-test
  (let [coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :crowberto))]
    (notification.tu/with-dashboard-notification
      [notification {:dashboard    {:collection_id coll-id}
                     :card         {:collection_id coll-id}
                     :notification {:creator_id (mt/user->id :rasta)}
                     :handlers     [{:channel_type :channel/slack
                                     :recipients   [{:type :notification-recipient/raw-value :details {:value "#general"}}]}]}]
      (testing "a creator whose recipients are stripped still learns that the Slack channel gets it"
        (doseq [fetched (fetched-by :rasta notification)]
          (is (every? #(not (contains? % :recipients)) (:handlers fetched)))
          (is (= {:caller_is_recipient false :has_other_recipients true}
                 (recipient-flags fetched))))))))

(deftest sole-recipient-has-no-other-recipients-test
  (notification.tu/with-dashboard-notification
    [notification {:notification {:creator_id (mt/user->id :rasta)}
                   :handlers     [{:channel_type :channel/email
                                   :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}]
    (testing "a creator who is the only recipient"
      (doseq [fetched (fetched-by :rasta notification)]
        (is (= {:caller_is_recipient true :has_other_recipients false}
               (recipient-flags fetched)))))
    (testing "the flags are the caller's: for a superuser who is not a recipient, rasta is another recipient"
      (is (= {:caller_is_recipient false :has_other_recipients true}
             (recipient-flags (mt/user-http-request :crowberto :get 200 (str "notification/" (:id notification)))))))))

(deftest can-write-matches-the-archive-check-test
  (let [coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :crowberto))]
    (doseq [[readable? expected-can-write archive-status] [[true true 200] [false false 403]]]
      (testing (if readable? "a creator who can read the dashboard" "a creator who can no longer read the dashboard")
        (notification.tu/with-dashboard-notification
          [notification (cond-> {:notification  {:creator_id (mt/user->id :rasta)}
                                 :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 8 * * ?"}]
                                 :handlers      [{:channel_type :channel/email
                                                  :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}
                          (not readable?) (assoc :dashboard {:collection_id coll-id}
                                                 :card      {:collection_id coll-id}))]
          (let [url (str "notification/" (:id notification))]
            (doseq [fetched (fetched-by :rasta notification)]
              (is (= expected-can-write (:can_write fetched))))
            (testing "archiving answers as can_write says"
              (mt/user-http-request :rasta :put archive-status url
                                    (assoc (dissoc (mt/user-http-request :rasta :get 200 url) :creator_id) :active false))
              (is (= (not readable?) (t2/select-one-fn :active :model/Notification :id (:id notification)))))))))))

(deftest create-and-update-responses-carry-can-write-test
  (mt/with-temp [:model/Card {card-id :id} {}]
    (mt/with-model-cleanup [:model/Notification]
      (let [created (mt/user-http-request :rasta :post 200 "notification"
                                          {:payload_type  "notification/card"
                                           :creator_id    (mt/user->id :rasta)
                                           :payload       {:card_id card-id :send_condition "has_result" :send_once false}
                                           :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 * * * ?"}]
                                           :handlers      [{:channel_type "channel/email"
                                                            :recipients   [{:type "notification-recipient/user" :user_id (mt/user->id :rasta)}]}]})
            updated (mt/user-http-request :rasta :put 200 (str "notification/" (:id created)) (dissoc created :creator_id))]
        (is (true? (:can_write created)))
        (is (true? (:can_write updated)))))))

(deftest can-write-is-hydrated-in-a-batch-test
  (let [handlers [{:channel_type :channel/email
                   :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]]
    (notification.tu/with-card-notification [n1 {:notification {:creator_id (mt/user->id :rasta)} :handlers handlers}]
      (notification.tu/with-card-notification [n2 {:notification {:creator_id (mt/user->id :rasta)} :handlers handlers}]
        (notification.tu/with-card-notification [n3 {:notification {:creator_id (mt/user->id :rasta)} :handlers handlers}]
          (mt/with-test-user :rasta
            (let [calls (fn [notifications]
                          (let [fetched (mapv (comp api.notification/fetch-notification :id) notifications)]
                            (t2/with-call-count [call-count]
                              (is (every? true? (map :can_write (recipients/for-caller fetched))))
                              (call-count))))]
              (calls [n1])
              (is (= (calls [n1]) (calls [n1 n2 n3]))))))))))

(deftest recipients-of-a-turned-off-handler-are-not-other-recipients-test
  (doseq [[slack-active? expected] [[false {:caller_is_recipient true :has_other_recipients false}]
                                    [true  {:caller_is_recipient true :has_other_recipients true}]]]
    (testing (str "a creator who is the only recipient of the email handler, with the Slack handler "
                  (if slack-active? "on" "turned off"))
      (notification.tu/with-dashboard-notification
        [notification {:notification  {:creator_id (mt/user->id :rasta)}
                       :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 8 * * ?"}]
                       :handlers      [{:channel_type :channel/email
                                        :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}
                                       {:channel_type :channel/slack
                                        :active       slack-active?
                                        :recipients   [{:type :notification-recipient/raw-value :details {:value "#general"}}]}]}]
        (doseq [fetched (fetched-by :rasta notification)]
          (is (= expected (recipient-flags fetched))))))))

(deftest recipient-filters-match-nothing-for-a-hidden-user-test
  (with-notification [notification _group-id]
    (let [listed? (fn [filter-key user]
                    (contains? (into #{} (map :id) (mt/user-http-request :rasta :get 200 "notification"
                                                                         filter-key (mt/user->id user)))
                               (:id notification)))]
      (doseq [filter-key [:recipient_id :creator_or_recipient_id]]
        (testing filter-key
          (testing "a sandboxed caller filtering by a user hidden from them matches nothing"
            (sandboxed
             (is (false? (listed? filter-key :crowberto)))))
          (testing "a sandboxed caller filtering by a user they can see, themselves, matches"
            (sandboxed
             (is (true? (listed? filter-key :rasta)))))
          (testing "an unrestricted caller filtering by the same user matches"
            (is (true? (listed? filter-key :crowberto)))))))))
