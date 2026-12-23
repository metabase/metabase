(ns metabase.notification.api.proof-alert-shared-template-test
  "An update of one alert through the API leaves the handlers of every other alert as they were, also when another
  alert's handler names the template that the updated alert's handler owns."
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- template
  "An inline email template whose subject is `subject`."
  [subject]
  {:name         "Proof template"
   :channel_type "channel/email"
   :details      {:type "email/handlebars-text" :subject subject :body "{{payload.card.name}}"}})

(defn- alert-body
  "A `POST /api/notification` body of an alert on `card-id` with one email handler, merged with `handler`."
  [card-id handler]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition "has_result" :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [(merge {:channel_type "channel/email"
                           :recipients   [{:type "notification-recipient/user" :user_id (mt/user->id :crowberto)}]}
                          handler)]})

(defn- template-id
  "The stored `template_id` of the one handler of notification `id`."
  [id]
  (t2/select-one-fn :template_id :model/NotificationHandler :notification_id id))

(defn- put-body
  "The body of a `PUT /api/notification/:id` built from `notification` as `GET /api/notification/:id` answered it, with
  `f` applied to each handler."
  [notification f]
  (-> notification
      (dissoc :id :created_at :updated_at :can_write :creator)
      (update :handlers #(mapv f %))))

(defn- share-template!
  "`POST /api/notification` by `user` of an alert on `card-id` whose handler names the template `template-id`. Returns
  the response."
  [user card-id template-id]
  (mt/user-http-request-full-response user :post "notification" (alert-body card-id {:template_id template-id})))

(defn- check-other-handler-kept!
  "Create alert B with an inline template and alert A whose handler names B's template, run `update!` with the ids of
  both, then assert that the alert `update!` did not update keeps its template. Passes when the API refuses to let A
  name B's template."
  [card-id update! kept]
  (let [b      (mt/user-http-request :crowberto :post 200 "notification" (alert-body card-id {:template (template "B")}))
        tb     (template-id (:id b))
        shared (share-template! :crowberto card-id tb)]
    (if (not= 200 (:status shared))
      (testing "the API refuses an alert whose handler names another alert's template"
        (is (contains? #{400 403} (:status shared))))
      (let [ids {:a (-> shared :body :id) :b (:id b)}]
        (testing "premise: A's handler names B's template"
          (is (pos-int? tb))
          (is (= tb (template-id (:a ids)))))
        (update! ids)
        (testing (str "the template of " (name kept) "'s handler is the one it named before")
          (is (= tb (template-id (kept ids)))))))))

(deftest update-of-one-alert-keeps-the-template-of-another-test
  (testing "PUT /api/notification/:id of one alert leaves the template_id of another alert's handler"
    (mt/with-fake-inbox
      (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
        (mt/with-temp [:model/Card {card :id} {}]
          (testing "control: only a user who may write channel templates gets to name one"
            (let [b  (mt/user-http-request :crowberto :post 200 "notification" (alert-body card {:template (template "B")}))
                  tb (template-id (:id b))]
              (is (= 403 (:status (share-template! :rasta card tb))))
              (is (= 200 (:status (mt/user-http-request-full-response :rasta :post "notification" (alert-body card {})))))))
          (testing "B's update gives its handler a new inline template; A's handler named B's old one"
            (check-other-handler-kept!
             card
             (fn [{:keys [b]}]
               (let [read (mt/user-http-request :crowberto :get 200 (str "notification/" b))]
                 (mt/user-http-request :crowberto :put 200 (str "notification/" b)
                                       (put-body read #(assoc % :template (template "B2"))))
                 (testing "control: B's handler holds the new template"
                   (is (= "B2" (t2/select-one-fn (comp :subject :details) :model/ChannelTemplate :id (template-id b)))))))
             :a))
          (testing "A's update leaves its handler without a template; A's handler named B's"
            (check-other-handler-kept!
             card
             (fn [{:keys [a]}]
               (let [read (mt/user-http-request :crowberto :get 200 (str "notification/" a))]
                 (mt/user-http-request :crowberto :put 200 (str "notification/" a)
                                       (put-body read #(dissoc % :template :template_id)))
                 (testing "control: A's handler names no template"
                   (is (nil? (template-id a))))))
             :b)))))))
