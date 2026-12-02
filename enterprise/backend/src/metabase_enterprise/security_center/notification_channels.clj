(ns metabase-enterprise.security-center.notification-channels
  "The work of the `notification-channels` health check: [[refresh]] probes each Security Center notification channel
  without sending anything, and [[items]] turns the stored result into the items of the check."
  (:require
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase-enterprise.security-center.notification :as notification]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.channel.email :as email]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
   [metabase.security-center.schema :as security-center.schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru trun]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr])
  (:import
   (javax.mail AuthenticationFailedException)))

(set! *warn-on-reflection* true)

(def ^:private permanent-results
  "Results that a retry can't fix: they fail the check at once."
  #{"no-recipients" "auth-failed" "not-connected" "channel-not-found" "channel-archived"})

(def ^:private transient-results
  "Results that may go away by themselves: they fail the check once they have lasted [[transient-failure-threshold]]."
  #{"unreachable" "error"})

(def ^:private unknown-results
  "Results that say the probe can't tell: they never fail the check. A real send that fails still does."
  #{"missing-scope" "not-cached"})

(def ^:private transient-failure-threshold
  ;; under two 6-hour job intervals, so the third scheduled failure in a row fails the check even when the job starts
  ;; a little early
  (t/hours 11))

(mr/def ::result
  "What the refresh found for one channel."
  (into [:enum "ok"] (concat (sort permanent-results) (sort transient-results) (sort unknown-results))))

(mr/def ::channel-result
  "The result for one channel. A transient result has `failing_since`, the start of its run of transient failures."
  [:map {:closed true}
   [:channel       [:enum "email" "slack"]]
   [:target        {:optional true} :string]
   [:result        ::result]
   [:failing_since {:optional true} :string]
   [:failed_at     {:optional true} :string]])

(mr/def ::stored
  "What [[refresh]] returns and the setting holds for this check."
  [:map {:closed true}
   [:channels [:sequential ::channel-result]]])

;;; Checking the channels

(defn- check-email
  []
  (if (empty? (notification/email-addresses))
    "no-recipients"
    (try
      (email/check-smtp-connection)
      "ok"
      (catch Throwable e
        (if (some #(instance? AuthenticationFailedException %) (u/full-exception-chain e))
          (do (log/error e "Security Center notifications: the SMTP server didn't accept the login")
              "auth-failed")
          (do (log/warn e "Security Center notifications: couldn't connect to the SMTP server")
              "unreachable"))))))

(defn- slack-connected?
  ;; as for sending: without a valid token the Slack handler is dropped
  []
  (and (channel.settings/slack-configured?)
       (channel.settings/slack-token-valid?)))

(defn- check-slack
  [channel-name]
  (if-not (slack-connected?)
    "not-connected"
    (try
      (slack/auth-test)
      ;; the cache holds the ID that `conversations.info` needs. It leaves out archived channels, private channels
      ;; without the `groups:read` scope and channels created since its last refresh, all of which a send may reach
      (let [{:keys [id type]} (channel.settings/find-cached-slack-channel-or-username channel-name)]
        (cond
          (nil? id)                                   "not-cached"
          ;; a direct message: `conversations.info` takes channels only
          (= type "user")                             "ok"
          (:is_archived (slack/conversation-info id)) "channel-archived"
          :else                                       "ok"))
      (catch Throwable e
        (let [{:keys [error-type error-code]} (ex-data e)]
          (cond
            (= error-type :slack/invalid-token)     "not-connected"
            (= error-type :slack/channel-not-found) "channel-not-found"
            (= error-code "missing_scope")          "missing-scope"
            :else                                   (do (log/warn e "Security Center notifications: couldn't check Slack")
                                                        "error")))))))

(defn- configured-channels
  "The channels advisory notifications go through with the saved settings, as `{:channel ..., :target ...}`."
  []
  (let [slack-channel (settings/security-center-slack-channel)]
    (cond-> []
      (channel.settings/email-configured?) (conj {:channel "email"})
      slack-channel                        (conj {:channel "slack", :target slack-channel}))))

(defn- check-channel
  [{:keys [channel target]}]
  (try
    (case channel
      "email" (check-email)
      "slack" (check-slack target))
    (catch Throwable e
      (log/warnf e "Security Center notifications: couldn't check %s" channel)
      "error")))

(def ^:private check-timeout-ms
  "How long the channels' checks may run together. Under the refresh timeout of the health checks, so a slow channel
  doesn't lose the results of the others."
  45000)

(defn- check-channels
  "The result of each of `channels`, checked at the same time: each check can wait for its own timeouts."
  [channels]
  (let [deadline (+ (System/currentTimeMillis) check-timeout-ms)]
    (mapv (fn [{:keys [channel]} check]
            (let [result (deref check (max 0 (- deadline (System/currentTimeMillis))) ::timeout)]
              (if (= result ::timeout)
                (do (future-cancel check)
                    (log/warnf "Security Center notifications: the check of %s timed out" channel)
                    "error")
                result)))
          channels
          (mapv #(future (check-channel %)) channels))))

(defn- same-channel?
  [a b]
  (= (select-keys a [:channel :target]) (select-keys b [:channel :target])))

(defn- escalated?
  [{:keys [result failing_since failed_at]}]
  (and (contains? transient-results result)
       (some? failing_since)
       (some? failed_at)
       (not (t/before? (t/offset-date-time failed_at)
                       (t/plus (t/offset-date-time failing_since) transient-failure-threshold)))))

(defn- with-failure-times
  "`channel-result` with the times of its run of transient failures, carried over from `previous`."
  [channel-result previous now]
  (if (contains? transient-results (:result channel-result))
    (assoc channel-result
           :failing_since (or (when (contains? transient-results (:result previous))
                                (:failing_since previous))
                              now)
           :failed_at     now)
    channel-result))

(defn- log-result!
  [{:keys [channel target result] :as channel-result}]
  (let [label (cond-> channel target (str " " target))]
    (cond
      (or (contains? permanent-results result) (escalated? channel-result))
      (log/errorf "Security Center notifications can't be delivered through %s: %s" label result)

      (contains? transient-results result)
      (log/warnf "Security Center notifications: couldn't check %s: %s" label result))))

(mu/defn refresh :- ::stored
  "Probes every channel advisory notifications go through, without sending. `previous` is the last stored result."
  [previous :- [:maybe :map]]
  (let [now      (str (t/offset-date-time))
        channels (configured-channels)
        results  (check-channels channels)]
    {:channels (mapv (fn [channel result]
                       (u/prog1 (with-failure-times (assoc channel :result result)
                                  (m/find-first #(same-channel? channel %) (:channels previous))
                                  now)
                         (log-result! <>)))
                     channels
                     results)}))

;;; Items

(defn- message
  [{:keys [channel target result]}]
  (case [channel result]
    ["email" "ok"]                (tru "Email notifications can be sent")
    ["email" "no-recipients"]     (tru "No email recipient of Security Center notifications has an email address")
    ["email" "auth-failed"]       (tru "The SMTP server didn''t accept the login. Check the username, password and security settings.")
    ["email" "unreachable"]       (tru "Couldn''t connect to the SMTP server. Check the server logs for the underlying error.")
    ["slack" "ok"]                (tru "Slack notifications can be sent to {0}" target)
    ["slack" "not-connected"]     (tru "Slack isn''t connected, or its token is no longer valid")
    ["slack" "channel-not-found"] (tru "Slack can''t find the channel {0}" target)
    ["slack" "channel-archived"]  (tru "The Slack channel {0} is archived" target)
    ["slack" "missing-scope"]     (tru "The Slack app lacks a permission needed to check the channel {0}" target)
    ["slack" "not-cached"]        (tru "Couldn''t check {0}: it isn''t in the list of Slack channels Metabase can see. If it''s a private channel, make sure the Metabase bot is in it." target)
    ["email" "error"]             (tru "Couldn''t check email. Check the server logs for the underlying error.")
    ["slack" "error"]             (tru "Couldn''t check Slack. Check the server logs for the underlying error.")
    (tru "Couldn''t check this channel. Check the server logs for the underlying error.")))

(defn- status
  [{:keys [result] :as channel-result}]
  (cond
    (= result "ok")                         :pass
    (contains? permanent-results result)    :fail
    (escalated? channel-result)             :fail
    :else                                   :unknown))

(defn- probe-item
  [channel stored]
  (if-let [channel-result (m/find-first #(same-channel? channel %) (:channels stored))]
    {:status (status channel-result), :message (str (message channel-result))}
    {:status  :unknown
     :message (if stored
                (tru "Not checked since the notification settings changed")
                (tru "Not checked yet"))}))

(defn- undelivered-counts
  "Per channel name, how many open advisories' last notification through it failed."
  []
  (->> (security-center.db/unacknowledged-advisories-with-statuses ["active" "error"])
       (mapcat notification/failed-channel-types)
       (map name)
       frequencies))

(defn- delivery-item
  [{:keys [channel]} undelivered-count]
  (when (pos? (or undelivered-count 0))
    {:status  :fail
     :message (case channel
                "email" (trun "{0} open advisory couldn''t be delivered by email."
                              "{0} open advisories couldn''t be delivered by email."
                              undelivered-count)
                "slack" (trun "{0} open advisory couldn''t be delivered by Slack."
                              "{0} open advisories couldn''t be delivered by Slack."
                              undelivered-count))}))

(mu/defn items :- [:sequential {:min 1} ::security-center.schema/health-check-item]
  "Per configured channel, the item of `stored`, the last [[refresh]] result (nil before the first one), and a failing
  item when open advisories couldn't be delivered through it."
  [stored :- [:maybe ::stored]]
  (let [channels (configured-channels)]
    (if (empty? channels)
      [{:status :fail, :message (tru "No notification channel is set up for Security Center")}]
      (let [undelivered (undelivered-counts)]
        (into []
              (mapcat (fn [{:keys [channel] :as c}]
                        (cons (probe-item c stored)
                              (some-> (delivery-item c (get undelivered channel)) list))))
              channels)))))
