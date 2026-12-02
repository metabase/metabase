(ns metabase-enterprise.security-center.notification-channels-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.security-center.notification :as notification]
   [metabase-enterprise.security-center.notification-channels :as notification-channels]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.channel.email :as email]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr])
  (:import
   (javax.mail AuthenticationFailedException MessagingException)))

(set! *warn-on-reflection* true)

(defn- slack-error
  [error-code error-type]
  (ex-info (str "Slack API error: " error-code) {:error-code error-code, :error-type error-type}))

(defn- probe!
  "Runs [[notification-channels/refresh]] on `previous` with the channels faked by `opts`. A function as `:smtp` or
  `:conversation` is called; a Throwable is thrown."
  [previous & {:keys [email? recipients smtp slack-channel slack-valid? cached conversation]
               :or   {email?       true
                      recipients   #{"admin@example.com"}
                      smtp         nil
                      slack-valid? true
                      cached       {:id "C123", :type "channel"}
                      conversation {:id "C123"}}}]
  (let [outcome (fn [x] (if (instance? Throwable x) (throw x) x))]
    (mt/with-dynamic-fn-redefs [channel.settings/email-configured?                   (constantly email?)
                                notification/email-addresses                         (constantly recipients)
                                email/check-smtp-connection!                         #(outcome smtp)
                                settings/security-center-slack-channel               (constantly slack-channel)
                                channel.settings/slack-configured?                   (constantly true)
                                slack/auth-test                                      (constantly {:ok true})
                                channel.settings/find-cached-slack-channel-or-username (constantly cached)
                                slack/conversation-info                              (fn [_] (outcome conversation))]
      (mt/with-temporary-setting-values [slack-token-valid? slack-valid?]
        (notification-channels/refresh previous)))))

(defn- results
  [stored]
  (into {} (map (juxt :channel :result)) (:channels stored)))

(deftest refresh-test
  (testing "every configured channel works"
    (is (= {"email" "ok", "slack" "ok"}
           (results (probe! nil :slack-channel "#security")))))
  (testing "only configured channels are checked"
    (is (= {"slack" "ok"}
           (results (probe! nil :email? false :slack-channel "#security"))))
    (is (= {:channels []}
           (probe! nil :email? false))))
  (testing "email"
    (are [expected opts] (= {"email" expected} (results (apply probe! nil (mapcat identity opts))))
      "no-recipients" {:recipients #{}}
      "auth-failed"   {:smtp (AuthenticationFailedException. "535 bad credentials")}
      "auth-failed"   {:smtp (MessagingException. "wrapped" (AuthenticationFailedException. "535"))}
      "unreachable"   {:smtp (MessagingException. "Couldn't connect to host")}))
  (testing "slack"
    (are [expected opts] (= {"slack" expected}
                            (results (apply probe! nil :email? false :slack-channel "#security" (mapcat identity opts))))
      "not-connected"     {:slack-valid? false}
      "channel-archived"  {:conversation {:id "C123", :is_archived true}}
      "channel-not-found" {:conversation (slack-error "channel_not_found" :slack/channel-not-found)}
      "not-connected"     {:conversation (slack-error "token_revoked" :slack/invalid-token)}
      "missing-scope"     {:conversation (slack-error "missing_scope" :slack/unknown)}
      "error"             {:conversation (ex-info "Read timed out" {})}
      "not-cached"        {:cached nil}
      "ok"                {:cached       {:id "U123", :type "user"}
                           :conversation (slack-error "channel_not_found" :slack/channel-not-found)}))
  (testing "the stored value survives the JSON round trip"
    (let [stored (probe! nil :slack-channel "#security" :smtp (MessagingException. "timeout"))]
      (is (mr/validate ::notification-channels/stored stored))
      (is (= stored (json/decode+kw (json/encode stored)))))))

(defn- items
  [stored & {:keys [email? slack-channel undelivered] :or {email? true}}]
  (mt/with-dynamic-fn-redefs [channel.settings/email-configured?            (constantly email?)
                              settings/security-center-slack-channel        (constantly slack-channel)
                              notification-channels/undelivered-counts      (constantly undelivered)]
    (notification-channels/items stored)))

(defn- item-statuses
  [stored & {:as opts}]
  (mapv :status (items stored opts)))

(deftest transient-failure-test
  (let [unreachable (MessagingException. "Couldn't connect to host")
        at          (fn [hours thunk]
                      (mt/with-clock (t/plus #t "2026-11-30T00:00:00Z[UTC]" (t/hours hours))
                        (json/decode+kw (json/encode (thunk)))))
        first-fail  (at 0 #(probe! nil :smtp unreachable))]
    (testing "a transient failure reads as unknown at first"
      (is (= [:unknown] (item-statuses first-fail))))
    (let [still-failing (at 6 #(probe! first-fail :smtp unreachable))]
      (testing "and while it has lasted less than 11 hours"
        (is (= "2026-11-30T00:00Z" (-> still-failing :channels first :failing_since)))
        (is (= [:unknown] (item-statuses still-failing))))
      (let [failed (at 12 #(probe! still-failing :smtp unreachable))]
        (testing "fails the check once it has lasted 11 hours"
          (is (= [:fail] (item-statuses failed))))
        (testing "one success clears it"
          (let [ok (at 13 #(probe! failed))]
            (is (= [:pass] (item-statuses ok)))
            (testing "and the next failure starts a new run"
              (let [again (at 14 #(probe! ok :smtp unreachable))]
                (is (= [:unknown] (item-statuses again)))))))))))

(deftest permanent-failure-test
  (testing "a permanent failure fails the check at once"
    (is (= [:fail] (item-statuses (probe! nil :smtp (AuthenticationFailedException. "535")))))
    (is (= [:fail] (item-statuses (probe! nil :email? false :slack-channel "#security" :slack-valid? false)
                                  :email? false :slack-channel "#security")))))

(deftest items-test
  (testing "no channel configured fails, whatever was stored"
    (is (= [:fail] (item-statuses nil :email? false)))
    (is (= [:fail] (item-statuses {:channels [{:channel "email", :result "ok"}]} :email? false))))
  (testing "not checked yet"
    (is (= [:unknown] (item-statuses nil))))
  (testing "the third failure in a row fails the check, though the job started a little early"
    (is (= [:fail] (item-statuses {:channels [{:channel       "email"
                                               :result        "unreachable"
                                               :failing_since "2026-11-30T00:00:00Z"
                                               :failed_at     "2026-11-30T11:59:59.995Z"}]}))))
  (testing "a Slack target missing from the cache never fails, however long it lasts"
    (is (= [:unknown] (item-statuses {:channels [{:channel "slack", :target "#private", :result "not-cached"}]}
                                     :email? false :slack-channel "#private"))))
  (testing "missing-scope never fails"
    (is (= [:unknown] (item-statuses {:channels [{:channel "slack", :target "#security", :result "missing-scope"}]}
                                     :email? false :slack-channel "#security"))))
  (testing "a channel the last refresh didn't check, because the settings changed since, reads as unknown"
    (is (= [:pass :unknown]
           (item-statuses {:channels [{:channel "email", :result "ok"}
                                      {:channel "slack", :target "#old", :result "channel-archived"}]}
                          :slack-channel "#new")))))

(deftest undelivered-advisories-test
  (let [ok-probe {:channels [{:channel "email", :result "ok"}
                             {:channel "slack", :target "#security", :result "ok"}]}]
    (testing "a channel that open advisories couldn't be delivered through gets a failing item, even when its probe passes"
      (is (= [:pass :pass :fail]
             (item-statuses ok-probe :slack-channel "#security" :undelivered {"slack" 2})))
      (is (=? [{} {:message "1 open advisory couldn't be delivered by email. Metabase retries on the next sync."} {}]
              (items ok-probe :slack-channel "#security" :undelivered {"email" 1}))))
    (testing "nothing undelivered, nothing added"
      (is (= [:pass :pass] (item-statuses ok-probe :slack-channel "#security" :undelivered {}))))
    (testing "shows before the first probe too"
      (is (= [:unknown :fail] (item-statuses nil :undelivered {"email" 1}))))))

(deftest undelivered-counts-test
  (mt/with-temp [:model/SecurityAdvisory _ {:advisory_id             "SC-UNDELIV-001"
                                            :severity                "critical"
                                            :title                   "t"
                                            :description             "d"
                                            :remediation             "r"
                                            :affected_versions       []
                                            :matching_query          {:default {:select [1]}}
                                            :match_status            "active"
                                            :published_at            #t "2026-11-01T00:00:00Z"
                                            :updated_at              #t "2026-11-01T00:00:00Z"
                                            :notification_deliveries {:email {:status "failed", :at "2026-11-30T10:00Z"}}}
                 :model/SecurityAdvisory _ {:advisory_id             "SC-UNDELIV-002"
                                            :severity                "critical"
                                            :title                   "t"
                                            :description             "d"
                                            :remediation             "r"
                                            :affected_versions       []
                                            :matching_query          {:default {:select [1]}}
                                            :match_status            "active"
                                            :acknowledged_at         #t "2026-11-30T00:00:00Z"
                                            :published_at            #t "2026-11-01T00:00:00Z"
                                            :updated_at              #t "2026-11-01T00:00:00Z"
                                            :notification_deliveries {:email {:status "failed", :at "2026-11-30T10:00Z"}}}]
    (mt/with-dynamic-fn-redefs [channel.settings/email-configured? (constantly true)]
      (testing "counts open advisories only"
        (is (= 1 (get (#'notification-channels/undelivered-counts) "email")))))))
