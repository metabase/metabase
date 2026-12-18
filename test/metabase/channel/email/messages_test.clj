(ns metabase.channel.email.messages-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-keys.core :as api-key]
   [metabase.channel.email :as email]
   [metabase.channel.email-test :as et]
   [metabase.channel.email.messages :as messages]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.util.retry :as retry]
   [metabase.util.retry-test :as rt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest password-reset-email
  (testing "password reset email can be sent successfully"
    (et/with-fake-inbox
      (messages/send-password-reset-email! "test@test.com" nil "http://localhost/some/url" true)
      (is (= [{:from    "notifications@metabase.com",
               :to      ["test@test.com"],
               :subject "[Metabase] Password Reset Request",
               :body    [{:type "text/html; charset=utf-8"}]}]
             (-> (@et/inbox "test@test.com")
                 (update-in [0 :body 0] dissoc :content))))))
  ;; Email contents contain randomized elements, so we only check for the inclusion of a single word to verify
  ;; that the contents changed in the tests below.
  (testing "password reset email tells user if they should log in with Google Sign-In"
    (et/with-fake-inbox
      (messages/send-password-reset-email! "test@test.com" :google "http://localhost/some/url" true)
      (is (-> (@et/inbox "test@test.com")
              (get-in [0 :body 0 :content])
              (str/includes? "Google")))))
  (testing "password reset email tells user if they should log in with (non-Google) SSO"
    (et/with-fake-inbox
      (messages/send-password-reset-email! "test@test.com" :saml nil true)
      (is (-> (@et/inbox "test@test.com")
              (get-in [0 :body 0 :content])
              (str/includes? "SSO")))))
  (testing "password reset email tells user if their account is inactive"
    (et/with-fake-inbox
      (messages/send-password-reset-email! "test@test.com" nil "http://localhost/some/url" false)
      (is (-> (@et/inbox "test@test.com")
              (get-in [0 :body 0 :content])
              (str/includes? "deactivated"))))))

(deftest admin-initiated-password-reset-email-test
  (mt/with-temporary-setting-values [admin-email "admin@example.com"]
    (et/with-fake-inbox
      (messages/send-admin-initiated-password-reset-email! "test@test.com" "http://localhost/some/url")
      (let [[email] (@et/inbox "test@test.com")
            content (get-in email [:body 0 :content])]
        (testing "subject"
          (is (= "[Metabase] Set a new password" (:subject email))))
        (testing "says an administrator asked for it, and links to the reset URL"
          (is (str/includes? content "An administrator has reset the password"))
          (is (str/includes? content "http://localhost/some/url")))
        (testing "doesn't tell the user to ignore a reset they didn't request"
          (is (not (str/includes? content "safe to ignore"))))
        (testing "points the user at the administrator"
          (is (str/includes? content "mailto:admin@example.com")))))))

(deftest user-joined-admin-notification-email-test
  (testing "the joined user's email links to the joined user, not to an admin"
    (mt/with-temporary-setting-values [admin-email "admin@example.com"]
      (et/with-fake-inbox
        (messages/send-user-joined-admin-notification-email! {:first_name  "New"
                                                              :common_name "New User"
                                                              :email       "new-user@example.com"})
        (let [content (-> (@et/inbox "admin@example.com")
                          (get-in [0 :body 0 :content]))]
          (is (str/includes? content "href=\"mailto:new-user@example.com\""))
          (is (not (str/includes? content "mailto:admin@example.com")))))))
  (testing "a `?` in the joined user's email is percent-encoded, so the link does not add a CC"
    (mt/with-temporary-setting-values [admin-email "admin@example.com"]
      (et/with-fake-inbox
        (messages/send-user-joined-admin-notification-email! {:first_name  "New"
                                                              :common_name "New User"
                                                              :email       "x?cc=y@example.com"})
        (is (str/includes? (get-in (@et/inbox "admin@example.com") [0 :body 0 :content])
                           "href=\"mailto:x%3Fcc&#x3D;y@example.com\""))))))

#_(deftest render-pulse-email-test
    (testing "Email with few rows and columns can be rendered when tracing (#21166)"
      (mt/with-log-level [metabase.channel.email :trace]
        (let [part {:card   {:id   1
                             :name "card-name"
                             :visualization_settings
                             {:table.column_formatting []}}
                    :result {:data {:cols [{:name "x"} {:name "y"}]
                                    :rows [[0 0]
                                           [1 1]]}}
                    :type :card}
              emails (messages/render-pulse-email "America/Pacific" {} {} [part] nil)]
          (is (vector? emails))
          (is (map? (first emails)))))))

(def test-email {:subject      "Test email subject"
                 :recipients   ["test@test.com"]
                 :message-type :html
                 :message      "test mmail body"})

(deftest send-email-retrying-test
  (testing "send email succeeds w/o retry"
    (let [[hook state] (rt/retry-analytics-config-hook)]
      (binding [retry/*test-time-config-hook* hook]
        (mt/with-dynamic-fn-redefs [email/send-email! mt/fake-inbox-email-fn]
          (mt/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                             email-smtp-port 587]
            (mt/reset-inbox!)
            (email/send-email-retrying! test-email)
            (is (= {:success true, :retries 0} @state))
            (is (= 1 (count @mt/inbox))))))))
  (testing "send email fails b/c retry limit"
    (let [[hook state] (rt/retry-analytics-config-hook {:max-retries 1})]
      (binding [retry/*test-time-config-hook* hook]
        (mt/with-dynamic-fn-redefs [email/send-email! (tu/works-after 2 mt/fake-inbox-email-fn)]
          (mt/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                             email-smtp-port 587]
            (mt/reset-inbox!)
            (try (#'email/send-email-retrying! test-email)
                 (catch Exception _))
            (is (= {:success false, :retries 1} @state))
            (is (= 0 (count @mt/inbox))))))))
  (testing "send email succeeds w/ retry"
    (let [[hook state] (rt/retry-analytics-config-hook {:max-retries 1})]
      (binding [retry/*test-time-config-hook* hook]
        (mt/with-dynamic-fn-redefs [email/send-email! (tu/works-after 1 mt/fake-inbox-email-fn)]
          (mt/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                             email-smtp-port 587]
            (mt/reset-inbox!)
            (#'email/send-email-retrying! test-email)
            (is (= {:success true, :retries 1} @state))
            (is (= 1 (count @mt/inbox)))))))))

(deftest logo-attachment-file-deleted-after-send-test
  (testing "the file of a data URI logo exists while the email is sent and is deleted once the email is sent"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [application-logo-url "data:image/png;base64,AQID"]
        (let [attempts (notification.tu/do-with-recorded-email-attachments
                        (constantly false)
                        #(messages/send-password-reset-email! "user@example.com" nil "http://localhost/some/url" true))]
          (is (= [#{"png"}] (map notification.tu/attachment-extensions attempts)))
          (is (every? :exists? (first attempts)))
          (is (empty? (notification.tu/left-attachment-files attempts))))))))

(deftest all-admin-recipients
  (mt/with-temp [:model/User   accepted-admin {:is_superuser true
                                               :email        "accepted-admin@example.com"}
                 :model/User   _pending-admin {:is_superuser true
                                               :email        "pending-admin@example.com"}
                 :model/ApiKey _              {::api-key/unhashed-key (api-key/generate-key)
                                               :name                  "Test API key"
                                               :user_id               (mt/user->id :crowberto)
                                               :creator_id            (mt/user->id :crowberto)
                                               :updated_by_id         (mt/user->id :crowberto)}]
    ;; `mt/with-temp` creates Users with `last_login = nil`, which the recipient filter treats as
    ;; "invited but not accepted." Mark one as having logged in to represent an accepted admin.
    (t2/update! :model/User :id (:id accepted-admin) {:last_login [:now]})
    (let [emails (set (#'messages/all-admin-recipients))]
      (testing "includes admins who have accepted their invitation"
        (is (contains? emails "accepted-admin@example.com")))
      (testing "excludes admins who have not yet accepted their invitation"
        (is (not (contains? emails "pending-admin@example.com"))))
      (testing "excludes API key users"
        (is (not (some #(str/starts-with? % "api-key-user") emails)))))))
