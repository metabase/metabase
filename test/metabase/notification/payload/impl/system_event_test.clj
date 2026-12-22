(ns metabase.notification.payload.impl.system-event-test
  (:require
   [clojure.test :refer :all]
   [metabase.channel.urls :as urls]
   [metabase.events.core :as events]
   [metabase.notification.models :as models.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.session.settings :as session.settings]
   [metabase.sso.settings :as sso.settings]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.users.models.user :as user]
   [toucan2.core :as t2]))

(use-fixtures
  :once
  (fixtures/initialize :test-users-personal-collections :web-server :plugins :notifications))

(defn- publish-user-invited-event!
  [user invitor from-setup?]
  (events/publish-event! :event/user-invited {:object  (assoc user
                                                              :is_from_setup from-setup?
                                                              :invite_method "email")
                                              :details {:invitor invitor}}))

(deftest system-event-e2e-test
  (testing "a system event that sends to an email channel with a custom template to an user recipient"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/ChannelTemplate tmpl {:channel_type :channel/email
                                                  :details      {:type    :email/handlebars-text
                                                                 :subject "Welcome {{payload.event_info.object.first_name}} to {{context.site_name}}"
                                                                 :body    "Hello {{payload.event_info.object.first_name}}! Welcome to {{context.site_name}}!"}}
                     :model/User             {user-id :id} {:email "ngoc@metabase.com"}
                     :model/PermissionsGroup {group-id :id} {:name "Avengers"}
                     :model/PermissionsGroupMembership _ {:group_id group-id
                                                          :user_id user-id}]
        (let [rasta (mt/fetch-user :rasta)]
          (models.notification/create-notifications! [{:payload_type :notification/system-event
                                                       :subscriptions [{:type       :notification-subscription/system-event
                                                                        :event_name :event/user-invited}]
                                                       :handlers [{:channel_type :channel/email
                                                                   :template_id  (:id tmpl)
                                                                   :recipients   [{:type    :notification-recipient/user
                                                                                   :user_id (mt/user->id :crowberto)}
                                                                                  {:type                 :notification-recipient/group
                                                                                   :permissions_group_id group-id}
                                                                                  {:type    :notification-recipient/raw-value
                                                                                   :details {:value "hi@metabase.com"}}]}]}])
          (mt/with-temporary-setting-values
            [site-name "Metabase Test"]
            (mt/with-fake-inbox
              (publish-user-invited-event! rasta {:first_name "Ngoc" :email "ngoc@metabase.com"} false)
              (let [email {:from    "notifications@metabase.com",
                           :subject "Welcome Rasta to Metabase Test"
                           :body    [{:type    "text/html; charset=utf-8"
                                      :content "Hello Rasta! Welcome to Metabase Test!"}]}]
                (is (=? {"crowberto@metabase.com" [email]
                         "ngoc@metabase.com"      [email]
                         "hi@metabase.com"        [email]}
                        @mt/inbox))))))))))

(deftest system-event-resouce-template-test
  (testing "a system event that sends to an email channel with a custom template to an user recipient"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/ChannelTemplate tmpl {:channel_type :channel/email
                                                  :details      {:type    :email/handlebars-resource
                                                                 :subject "Welcome {{payload.event_info.object.first_name}} to {{context.site_name}}"
                                                                 :path    "hello_world"}}
                     :model/User             {user-id :id} {:email "ngoc@metabase.com"}
                     :model/PermissionsGroup {group-id :id} {:name "Avengers"}
                     :model/PermissionsGroupMembership _ {:group_id group-id
                                                          :user_id user-id}]
        (let [rasta (mt/fetch-user :rasta)]
          (models.notification/create-notifications! [{:payload_type :notification/system-event
                                                       :subscriptions [{:type       :notification-subscription/system-event
                                                                        :event_name :event/user-invited}]
                                                       :handlers [{:channel_type :channel/email
                                                                   :template_id  (:id tmpl)
                                                                   :recipients   [{:type    :notification-recipient/user
                                                                                   :user_id (mt/user->id :crowberto)}
                                                                                  {:type                 :notification-recipient/group
                                                                                   :permissions_group_id group-id}
                                                                                  {:type    :notification-recipient/raw-value
                                                                                   :details {:value "hi@metabase.com"}}]}]}])
          (mt/with-temporary-setting-values
            [site-name "Metabase Test"]
            (mt/with-fake-inbox
              (publish-user-invited-event! rasta {:first_name "Ngoc" :email "ngoc@metabase.com"} false)
              (let [email {:from    "notifications@metabase.com",
                           :subject "Welcome Rasta to Metabase Test"
                           :body    [{:type    "text/html; charset=utf-8"
                                      :content "Hello Rasta! Welcome to Metabase Test!\n"}]}]
                (is (=? {"crowberto@metabase.com" [email]
                         "ngoc@metabase.com"      [email]
                         "hi@metabase.com"        [email]}
                        @mt/inbox))))))))))

(deftest deactivated-group-members-are-not-emailed-test
  (testing "system event emails skip deactivated members of a group recipient (GDGT-3651)"
    (notification.tu/with-notification-testing-setup!
      (mt/with-temp [:model/ChannelTemplate tmpl {:channel_type :channel/email
                                                  :details      {:type    :email/handlebars-text
                                                                 :subject "Welcome"
                                                                 :body    "Hello!"}}
                     :model/User                       {deactivated-id :id} {:email "deactivated@metabase.com" :is_active false}
                     :model/User                       {active-id :id}      {:email "active@metabase.com" :is_active true}
                     :model/PermissionsGroup           {group-id :id}       {}
                     :model/PermissionsGroupMembership _                    {:group_id group-id :user_id deactivated-id}
                     :model/PermissionsGroupMembership _                    {:group_id group-id :user_id active-id}]
        (models.notification/create-notifications!
         [{:payload_type :notification/system-event
           :subscriptions [{:type :notification-subscription/system-event :event_name :event/user-invited}]
           :handlers      [{:channel_type :channel/email
                            :template_id  (:id tmpl)
                            :recipients   [{:type :notification-recipient/group :permissions_group_id group-id}]}]}])
        (let [sent      (notification.tu/with-captured-channel-send!
                          (publish-user-invited-event! (t2/select-one :model/User)
                                                       {:first_name "Ngoc" :email "ngoc@metabase.com"}
                                                       false))
              ;; the seeded user-invited notification also sends, so check these two addresses only
              addresses (into #{} (mapcat :recipients) (:channel/email sent))]
          (is (contains? addresses "active@metabase.com"))
          (is (not (contains? addresses "deactivated@metabase.com"))))))))

(deftest user-invited-event-send-email-test
  (testing "publish an :user-invited event will send an email"
    (doseq [from-setup? [true false]]
      (testing (format "from %s page" (if from-setup? "setup" "invite"))
        (is (= {:channel/email 1}
               (update-vals (notification.tu/with-captured-channel-send!
                              (publish-user-invited-event! (t2/select-one :model/User)
                                                           {:first_name "Ngoc"
                                                            :email      "ngoc@metabase.com"}
                                                           from-setup?))
                            count)))))))

(deftest user-invited-email-content-test
  (let [check (fn [sent-from-setup? expected-subject regexes invitor-name]
                (let [email (mt/with-temporary-setting-values
                              [site-url  "https://metabase.com"
                               site-name "SuperStar"
                               application-logo-url "https://metabase.com/superstar.png"]
                              (-> (notification.tu/with-captured-channel-send!
                                    (publish-user-invited-event! (t2/select-one :model/User :email "crowberto@metabase.com")
                                                                 {:first_name invitor-name :email "ngoc@metabase.com"}
                                                                 sent-from-setup?))
                                  :channel/email first))]
                  (is (= {:recipients     #{"crowberto@metabase.com"}
                          :message-type   :attachments
                          :subject        expected-subject
                          :message        [(zipmap (map str regexes) (repeat true))]
                          :recipient-type :cc}
                         (apply mt/summarize-multipart-single-email email regexes)))))]
    (testing "sent from people page"
      (check false
             "You're invited to join SuperStar's Metabase"
             [#"Ngoc wants you to join them on Metabase"
              #"<a[^>]*href=\"https?://metabase\.com/auth/reset_password/.*#new\"[^>]*>Join Metabase now</a>"]
             "Ngoc")
      (testing "with sso enabled"
        (mt/with-dynamic-fn-redefs [sso.settings/sso-enabled? (constantly true)
                                    session.settings/enable-password-login (constantly false)]
          (check false
                 "You're invited to join SuperStar's Metabase"
                 [#"<a[^>]*href=\"https?://metabase\.com/auth/login\"[^>]*>Join Metabase now</a>"]
                 "Ngoc")))
      (testing "with invitor's first_name not defined"
        (check false
               "You're invited to join SuperStar's Metabase"
               [#"You are invited to join Metabase"
                #"<a[^>]*href=\"https?://metabase\.com/auth/reset_password/.*#new\"[^>]*>Join Metabase now</a>"]
               nil)))
    (testing "subject is translated"
      (mt/with-mock-i18n-bundles! {"es" {:messages {"You''re invited to join {0}''s {1}"
                                                    "Estás invitado a unirte al {0} de {1}"}}}
        (mt/with-temporary-setting-values [site-locale "es"]
          (check false "Estás invitado a unirte al SuperStar de Metabase" [] "Ngoc"))))
    (testing "sent from setup page"
      (check true
             "You're invited to join SuperStar's Metabase"
             [#"Kratos could use your help setting up Metabase"
              #"Your Metabase is up and running, but Kratos needs you to connect your data. You'll probably need:"
              #"<a[^>]*href=\"https?://metabase\.com/auth/reset_password/.*\?redirect(&#x3D;|=)/admin/databases/create.*#new\"[^>]*>"]
             "Kratos")
      (testing "with invitor's first_name not defined"
        (check true
               "You're invited to join SuperStar's Metabase"
               [#"You are invited to help setting up Metabase"
                #"Your Metabase is up and running, but your help is needed to connect data. You'll probably need:"
                #"<a[^>]*href=\"https?://metabase\.com/auth/reset_password/.*\?redirect(&#x3D;|=)/admin/databases/create.*#new\"[^>]*>"]
               nil)))
    (testing "with custom application logo (external URL)"
      (mt/with-premium-features #{:whitelabel}
        (check false
               "You're invited to join SuperStar's Metabase"
               [#"<img[^>]*src=\"https://metabase\.com/superstar\.png\"[^>]*>"]
               "Ngoc")))
    (testing "with custom application logo (data URI - embedded as attachment)"
      (mt/with-premium-features #{:whitelabel}
        (let [email (mt/with-temporary-setting-values
                      [site-url  "https://metabase.com"
                       site-name "SuperStar"
                       application-logo-url "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg=="]
                      (-> (notification.tu/with-captured-channel-send!
                            (publish-user-invited-event! (t2/select-one :model/User :email "crowberto@metabase.com")
                                                         {:first_name "Ngoc" :email "ngoc@metabase.com"}
                                                         false))
                          :channel/email first))]
          ;; The logo should be embedded as an attachment with a cid: reference
          (is (re-find #"<img[^>]*src=\"cid:[^\"]+@metabase\"[^>]*>" (-> email :message first :content)))
          ;; There should be an attachment for the logo
          (is (some #(and (= (:type %) :inline)
                          (= (:content-type %) "image/png"))
                    (rest (:message email)))))))))

(deftest create-and-invite-user-redirect-test
  (testing "create-and-invite-user! lands the invitee on the invite_target item after signup"
    (mt/with-model-cleanup [:model/User]
      (let [join-url-html (fn [invite-target]
                            (mt/with-temporary-setting-values [site-url "https://metabase.com"]
                              (-> (notification.tu/with-captured-channel-send!
                                    (user/create-and-invite-user! {:first_name "Newbie" :email (mt/random-email)}
                                                                  {:id (mt/user->id :crowberto) :first_name "Admin" :email "admin@metabase.com"}
                                                                  false
                                                                  invite-target))
                                  :channel/email first :message first :content)))]
        (testing "dashboard"
          (is (re-find #"/auth/reset_password/.*redirect(&#x3D;|=)/dashboard/42.*#new"
                       (join-url-html {:type "dashboard" :id 42 :name "Q3 KPIs"}))))
        (testing "question"
          (is (re-find #"/auth/reset_password/.*redirect(&#x3D;|=)/question/7.*#new"
                       (join-url-html {:type "question" :id 7 :name "Signups"}))))))))

(deftest create-and-invite-user-sso-redirect-test
  (testing "with SSO enabled and password login disabled, the invite link points at /auth/login carrying the item redirect"
    (mt/with-model-cleanup [:model/User]
      (mt/with-dynamic-fn-redefs [sso.settings/sso-enabled?              (constantly true)
                                  session.settings/enable-password-login (constantly false)]
        (let [join-url-html (fn [invite-target]
                              (mt/with-temporary-setting-values [site-url "https://metabase.com"]
                                (-> (notification.tu/with-captured-channel-send!
                                      (user/create-and-invite-user! {:first_name "Newbie" :email (mt/random-email)}
                                                                    {:id (mt/user->id :crowberto) :first_name "Admin" :email "admin@metabase.com"}
                                                                    false
                                                                    invite-target))
                                    :channel/email first :message first :content)))]
          (testing "dashboard"
            (is (re-find #"/auth/login\?redirect(&#x3D;|=)/dashboard/42"
                         (join-url-html {:type "dashboard" :id 42 :name "Q3 KPIs"}))))
          (testing "question"
            (is (re-find #"/auth/login\?redirect(&#x3D;|=)/question/7"
                         (join-url-html {:type "question" :id 7 :name "Signups"})))))))))

(deftest create-and-invite-user-email-content-test
  (testing "the invite email is scoped to the dashboard/question when an invite_target is present"
    (mt/with-model-cleanup [:model/User]
      (let [invite-email (fn [invite-target]
                           (mt/with-temporary-setting-values [site-url  "https://metabase.com"
                                                              site-name "SuperStar"]
                             (-> (notification.tu/with-captured-channel-send!
                                   (user/create-and-invite-user! {:first_name "Newbie" :email (mt/random-email)}
                                                                 {:id (mt/user->id :crowberto) :first_name "Ngoc" :email "ngoc@metabase.com"}
                                                                 false
                                                                 invite-target))
                                 :channel/email first)))
            body         (fn [email] (-> email :message first :content))]
        (testing "dashboard"
          (let [email (invite-email {:type "dashboard" :id 42 :name "Q3 KPIs"})]
            (is (= "You're invited to view the dashboard Q3 KPIs" (:subject email)))
            (is (re-find #"Ngoc wants to share a Metabase dashboard with you" (body email)))
            (is (re-find #"Q3 KPIs" (body email)))))
        (testing "question"
          (let [email (invite-email {:type "question" :id 7 :name "Signups"})]
            (is (= "You're invited to view the question Signups" (:subject email)))
            (is (re-find #"Ngoc wants to share a Metabase question with you" (body email)))
            (is (re-find #"Signups" (body email)))))
        (testing "no invite_target falls back to the generic invite"
          (let [email (invite-email nil)]
            (is (= "You're invited to join SuperStar's Metabase" (:subject email)))
            (is (re-find #"Ngoc wants you to join them on Metabase" (body email)))))))))

(deftest notification-create-email-test
  (mt/with-temporary-setting-values [site-url "https://metabase.com"]
    (let [rasta (mt/fetch-user :rasta)
          check (fn [send-condition condition-regex]
                  (notification.tu/with-card-notification [notification {:card              {:name "A Card"}
                                                                         :notification-card {:send_condition send-condition}
                                                                         :notification      {:creator_id (:id rasta)}}]
                    (let [card    (-> notification :payload :card)
                          regexes [#"This is just a confirmation"
                                   (re-pattern (format "<a href=\"%s\"*>%s</a>" (urls/card-url (:id card)) (:name card)))
                                   condition-regex]
                          email   (-> (notification.tu/with-captured-channel-send!
                                        (events/publish-event! :event/notification-create {:object notification
                                                                                           :user-id (:id rasta)}))
                                      :channel/email
                                      first)]
                      (is (= {:recipients     #{(:email rasta)}
                              :message-type   :attachments
                              :subject        "You set up an alert"
                              :message        [(zipmap (map str regexes) (repeat true))]
                              :recipient-type :cc}
                             (apply mt/summarize-multipart-single-email email regexes))))))]
      (doseq [[send-condition condition-regex]
              [[:has_result
                #"This alert will be sent\s+whenever this question has any results"]
               [:goal_above
                #"This alert will be sent\s+when this question meets its goal"]
               [:goal_below
                #"This alert will be sent\s+when this question goes below its goal"]]]
        (check send-condition condition-regex))))
  (notification.tu/with-notification-testing-setup!
    (notification.tu/with-card-notification
      [notification {:card              {:name "A Card"}
                     :notification      {:creator_id (mt/user->id :rasta)}}]
      (let [has-link? (fn [notification]
                        (->> (notification.tu/with-captured-channel-send!
                               (events/publish-event! :event/notification-create {:object notification
                                                                                  :user-id (:id (mt/user->id :rasta))}))
                             :channel/email first :message first :content
                             (re-find #"href=")
                             (= "href=")))]
        (testing "test that disable_links: false will keep links in the alert confirmation email"
          (is (true? (has-link? (assoc-in notification [:payload :disable_links] false)))))
        (testing "test that disable_links: nil will keep links in the alert confirmation email"
          (is (true? (has-link? (assoc-in notification [:payload :disable_links] nil)))))
        (testing "test that disable_links: true will disable all links in the alert confirmation email"
          (is (false? (has-link? (assoc-in notification [:payload :disable_links] true)))))))))

(deftest slack-error-token-email-test
  (let [check (fn [recipients regexes]
                (let [email (mt/with-temporary-setting-values
                              [site-url  "https://metabase.com"]
                              (-> (notification.tu/with-captured-channel-send!
                                    (events/publish-event! :event/slack-token-invalid {}))
                                  :channel/email
                                  first))]
                  (is (= {:recipients     recipients
                          :message-type   :attachments
                          :subject        "Your Slack connection stopped working"
                          :message        [(zipmap (map str regexes) (repeat true))]
                          :recipient-type :cc}
                         (apply mt/summarize-multipart-single-email email regexes)))))
        admin-emails (t2/select-fn-set :email :model/User :is_superuser true)]
    (testing "send to admins with a link to setting page"
      (check admin-emails [#"Your Slack connection stopped working"
                           #"<a[^>]*href=\"https?://metabase\.com/admin/settings/slack\"[^>]*>Go to settings</a>"]))
    (mt/with-temporary-setting-values
      [admin-email "it@metabase.com"]
      (check (conj admin-emails "it@metabase.com") []))))
