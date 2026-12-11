(ns metabase.notification.api.recipients-test
  "Recipient visibility on `/api/notification`: what a sandboxed caller sees of a notification's recipients, and that
  an update does not delete the ones hidden from them."
  (:require
   [clojure.test :refer :all]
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
