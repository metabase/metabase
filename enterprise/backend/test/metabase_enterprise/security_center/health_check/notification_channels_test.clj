(ns metabase-enterprise.security-center.health-check.notification-channels-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.security-center.health-check.notification-channels :as notification-channels]
   [metabase-enterprise.security-center.notification :as notification]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.channel.email :as email]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr])
  (:import
   (java.net SocketTimeoutException)
   (javax.mail AuthenticationFailedException MessagingException)))

(set! *warn-on-reflection* true)

(defn- probe!
  "Runs [[notification-channels/refresh]] with the channels faked by `opts`. A Throwable as `:smtp` or `:auth` is
  thrown."
  [& {:keys [email? recipients smtp slack-channel slack-valid? cached auth]
      :or   {email?       true
             recipients   #{"admin@example.com"}
             slack-valid? true
             cached       {:id "C123", :type "channel"}
             auth         {:ok true}}}]
  (let [outcome (fn [x] (if (instance? Throwable x) (throw x) x))]
    (mt/with-dynamic-fn-redefs [channel.settings/email-configured?                     (constantly email?)
                                notification/email-addresses                           (constantly recipients)
                                notification-channels/email-fingerprint                (constantly "fp")
                                email/check-smtp-connection                            #(outcome smtp)
                                settings/security-center-slack-channel                 (constantly slack-channel)
                                channel.settings/slack-configured?                     (constantly true)
                                slack/auth-test                                        #(outcome auth)
                                channel.settings/find-cached-slack-channel-or-username (constantly cached)]
      (mt/with-temporary-setting-values [slack-token-valid? slack-valid?]
        (notification-channels/refresh)))))

(defn- results
  [stored]
  (into {} (map (juxt :channel :result)) (:channels stored)))

(deftest refresh-test
  (testing "every configured channel works"
    (is (= {"email" "ok", "slack" "ok"}
           (results (probe! :slack-channel "#security")))))
  (testing "only configured channels are checked"
    (is (= {"slack" "ok"}
           (results (probe! :email? false :slack-channel "#security"))))
    (is (= {:channels []}
           (probe! :email? false))))
  (testing "email"
    (are [expected opts] (= {"email" expected} (results (apply probe! (mapcat identity opts))))
      "no-recipients" {:recipients #{}}
      "auth-failed"   {:smtp (AuthenticationFailedException. "535 bad credentials")}
      "auth-failed"   {:smtp (MessagingException. "wrapped" (AuthenticationFailedException. "535"))}
      "unreachable"   {:smtp (MessagingException. "Couldn't connect to host")}
      "error"         {:smtp (MessagingException. "Read timed out" (SocketTimeoutException. "Read timed out"))}))
  (testing "slack"
    (are [expected opts] (= {"slack" expected}
                            (results (apply probe! :email? false :slack-channel "#security" (mapcat identity opts))))
      "not-connected" {:slack-valid? false}
      "not-connected" {:auth (ex-info "Slack API error: token_revoked" {:error-type :slack/invalid-token})}
      "error"         {:auth (ex-info "Read timed out" {})}
      "not-cached"    {:cached nil}
      "ok"            {:cached {:id "U123", :type "user"}}))
  (testing "an unexpected error in one channel's check keeps the result of the other"
    (mt/with-dynamic-fn-redefs [notification-channels/check-email (fn [] (throw (ex-info "boom" {})))]
      (is (= {"email" "error", "slack" "ok"}
             (results (probe! :slack-channel "#security"))))))
  (testing "the stored value survives the JSON round trip"
    (let [stored (probe! :slack-channel "#security" :smtp (MessagingException. "timeout"))]
      (is (mr/validate ::notification-channels/stored stored))
      (is (= stored (json/decode+kw (json/encode stored)))))))

(deftest email-fingerprint-test
  (testing "the fingerprint changes with the SMTP host, the password and the recipients"
    (mt/with-temporary-setting-values [email-smtp-host     "smtp.example.com"
                                       email-smtp-port     587
                                       email-smtp-username "user"
                                       email-smtp-password "secret"]
      (let [fingerprint  (fn [recipients]
                           (mt/with-dynamic-fn-redefs [notification/email-addresses (constantly recipients)]
                             (#'notification-channels/email-fingerprint)))
            original     (fingerprint #{"admin@example.com"})]
        (is (= original (fingerprint #{"admin@example.com"})))
        (is (not= original (fingerprint #{"admin@example.com" "sec@example.com"})))
        (mt/with-temporary-setting-values [email-smtp-host "smtp.other.com"]
          (is (not= original (fingerprint #{"admin@example.com"}))))
        (mt/with-temporary-setting-values [email-smtp-password "changed"]
          (is (not= original (fingerprint #{"admin@example.com"}))))))))

(defn- items
  [stored & {:keys [email? slack-channel undelivered checked-at fingerprint] :or {email? true, fingerprint "fp"}}]
  (mt/with-dynamic-fn-redefs [channel.settings/email-configured?            (constantly email?)
                              notification-channels/email-fingerprint       (constantly fingerprint)
                              settings/security-center-slack-channel        (constantly slack-channel)
                              notification-channels/undelivered-counts      (constantly undelivered)]
    (notification-channels/items stored (or checked-at (t/offset-date-time)))))

(defn- item-statuses
  [stored & {:as opts}]
  (mapv :status (items stored opts)))

(deftest failure-test
  (testing "a channel that can't be reached or logged in to fails the check"
    (is (= [:fail] (item-statuses (probe! :smtp (AuthenticationFailedException. "535")))))
    (is (= [:fail] (item-statuses (probe! :smtp (MessagingException. "Couldn't connect to host")))))
    (is (= [:fail] (item-statuses (probe! :email? false :slack-channel "#security" :slack-valid? false)
                                  :email? false :slack-channel "#security")))))

(deftest ^:parallel items-test
  (testing "no channel configured fails, whatever was stored"
    (is (= [:fail] (item-statuses nil :email? false)))
    (is (= [:fail] (item-statuses {:channels [{:channel "email", :fingerprint "fp", :result "ok"}]} :email? false))))
  (testing "not checked yet"
    (is (= [:unknown] (item-statuses nil))))
  (testing "a Slack target missing from the cache doesn't fail"
    (is (= [:unknown] (item-statuses {:channels [{:channel "slack", :target "#private", :result "not-cached"}]}
                                     :email? false :slack-channel "#private"))))
  (testing "a check that couldn't run doesn't fail"
    (is (= [:unknown] (item-statuses {:channels [{:channel "slack", :target "#security", :result "error"}]}
                                     :email? false :slack-channel "#security"))))
  (testing "a result older than two refresh intervals reads as unknown: the refreshes since didn't finish"
    (let [ok {:channels [{:channel "email", :fingerprint "fp", :result "ok"}]}]
      (is (= [:pass] (item-statuses ok :checked-at (t/minus (t/offset-date-time) (t/hours 12)))))
      (is (=? [{:status :unknown, :message #"Not checked in the last 12 hours.*"}]
              (items ok :checked-at (t/minus (t/offset-date-time) (t/days 30)))))))
  (testing "an email result taken with other SMTP settings or recipients reads as unknown"
    (is (=? [{:status :unknown, :message "Not checked since the notification settings changed"}]
            (items {:channels [{:channel "email", :fingerprint "fp", :result "ok"}]} :fingerprint "fp2"))))
  (testing "a channel the last refresh didn't check, because the settings changed since, reads as unknown"
    (is (= [:pass :unknown]
           (item-statuses {:channels [{:channel "email", :fingerprint "fp", :result "ok"}
                                      {:channel "slack", :target "#old", :result "not-connected"}]}
                          :slack-channel "#new")))))

(deftest ^:parallel undelivered-advisories-test
  (let [ok-probe {:channels [{:channel "email", :fingerprint "fp", :result "ok"}
                             {:channel "slack", :target "#security", :result "ok"}]}]
    (testing "a channel that open advisories couldn't be delivered through gets a failing item, even when its probe passes"
      (is (= [:pass :pass :fail]
             (item-statuses ok-probe :slack-channel "#security" :undelivered {"slack" 2})))
      (is (=? [{} {:message "1 open advisory couldn't be delivered by email."} {}]
              (items ok-probe :slack-channel "#security" :undelivered {"email" 1}))))
    (testing "nothing undelivered, nothing added"
      (is (= [:pass :pass] (item-statuses ok-probe :slack-channel "#security" :undelivered {}))))
    (testing "shows before the first probe too"
      (is (= [:unknown :fail] (item-statuses nil :undelivered {"email" 1}))))))

(defn- advisory
  [advisory-id overrides]
  (merge {:advisory_id       advisory-id
          :severity          "critical"
          :title             "t"
          :description       "d"
          :remediation       "r"
          :affected_versions []
          :matching_query    {:default {:select [1]}}
          :match_status      "active"
          :published_at      #t "2026-11-01T00:00:00Z"
          :updated_at        #t "2026-11-01T00:00:00Z"}
         overrides))

(deftest undelivered-counts-test
  (let [email-failed {:notification_deliveries {:email "fp"}}]
    (mt/with-temp [:model/SecurityAdvisory _ (advisory "SC-UNDELIV-001" email-failed)
                   :model/SecurityAdvisory _ (advisory "SC-UNDELIV-002" (assoc email-failed :acknowledged_at #t "2026-11-30T00:00:00Z"))]
      (mt/with-dynamic-fn-redefs [notification/channel-fingerprints (constantly {:channel/email "fp"})]
        (testing "counts open advisories only"
          (is (= 1 (get (#'notification-channels/undelivered-counts) "email"))))))))

(deftest undelivered-counts-reads-status-for-running-version-test
  (testing "a stored active or error status outside the running version's ranges is not open (GDGT-3584)"
    (let [overrides (fn [status]
                      {:notification_deliveries {:email "fp"}
                       :affected_versions       [{:min "1.52.0" :fixed "1.58.42"}
                                                 {:min "1.59.0" :fixed "1.64.8"}
                                                 {:min "1.65.0" :fixed "1.65.6"}]
                       :match_status            status})
          email-count (fn [tag]
                        (with-redefs [config/mb-version-info {:tag tag}]
                          (get (#'notification-channels/undelivered-counts) "email" 0)))]
      (mt/with-temp [:model/SecurityAdvisory _ (advisory "SC-3584-ACTIVE" (overrides "active"))
                     :model/SecurityAdvisory _ (advisory "SC-3584-ERROR" (overrides "error"))]
        (mt/with-dynamic-fn-redefs [notification/channel-fingerprints (constantly {:channel/email "fp"})]
          (is (= 0 (email-count "v1.65.8")))
          (testing "in range, both are open"
            (is (= 2 (email-count "v1.65.5")))))))))
