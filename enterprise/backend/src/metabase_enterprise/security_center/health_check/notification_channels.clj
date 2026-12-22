(ns metabase-enterprise.security-center.health-check.notification-channels
  "The work of the `notification-channels` health check: [[refresh]] probes each Security Center notification channel
  without sending anything, and [[items]] turns the stored result into the items of the check."
  (:require
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase-enterprise.security-center.health-check.util :as health-check.util]
   [metabase-enterprise.security-center.notification :as notification]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase-enterprise.security-center.version :as version]
   [metabase.channel.email :as email]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru trun]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.net SocketTimeoutException)
   (java.time OffsetDateTime)
   (javax.mail AuthenticationFailedException)))

(set! *warn-on-reflection* true)

(def ^:private result->status
  "The status of each result of a channel's probe. Unknown ones say the probe can't tell: a real send that fails still
  fails the check."
  {"ok"            :pass
   "no-recipients" :fail
   "auth-failed"   :fail
   "unreachable"   :fail
   "not-connected" :fail
   "error"         :unknown
   "not-cached"    :unknown})

(mr/def ::result
  "What the refresh found for one channel."
  (into [:enum] (keys result->status)))

(mr/def ::channel-result
  "The result for one channel. `fingerprint` identifies the email settings that the probe used."
  [:map
   [:channel     [:enum "email" "slack"]]
   [:target      {:optional true} :string]
   [:fingerprint {:optional true} :string]
   [:result      ::result]])

(mr/def ::stored
  "What [[refresh]] returns and the setting holds for this check."
  [:map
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
        (let [chain (u/full-exception-chain e)]
          (cond
            (some #(instance? AuthenticationFailedException %) chain)
            (do (log/error e "Security Center notifications: the SMTP server didn't accept the login")
                "auth-failed")

            ;; as for Slack, a timeout says the probe couldn't tell, not that sending fails
            (some #(instance? SocketTimeoutException %) chain)
            (do (log/warn e "Security Center notifications: the SMTP server didn't answer in time")
                "error")

            :else
            (do (log/warn e "Security Center notifications: couldn't connect to the SMTP server")
                "unreachable")))))))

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
      ;; the cache leaves out archived channels, private channels without the `groups:read` scope and channels created
      ;; since its last refresh, some of which a send may reach
      (if (:id (channel.settings/find-cached-slack-channel-or-username channel-name))
        "ok"
        "not-cached")
      (catch Throwable e
        (if (= :slack/invalid-token (:error-type (ex-data e)))
          "not-connected"
          (do (log/warn e "Security Center notifications: couldn't check Slack")
              "error"))))))

(defn- email-fingerprint
  "A digest of the SMTP settings and the recipient addresses, so a result reads as stale once either changes."
  []
  (:channel/email (notification/channel-fingerprints)))

(defn- configured-channels
  "The channels advisory notifications go through with the saved settings, as `{:channel ..., :target ...}` for Slack
  and `{:channel ..., :fingerprint ...}` for email."
  []
  (let [slack-channel (settings/security-center-slack-channel)]
    (cond-> []
      (channel.settings/email-configured?) (conj {:channel "email", :fingerprint (email-fingerprint)})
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

(defn- same-channel?
  [a b]
  (= (select-keys a [:channel :target :fingerprint]) (select-keys b [:channel :target :fingerprint])))

(mu/defn refresh :- ::stored
  "Probes every channel advisory notifications go through, without sending."
  []
  {:channels (mapv #(assoc % :result (check-channel %)) (configured-channels))})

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
    ["slack" "not-cached"]        (tru "Couldn''t check {0}: it isn''t in the list of Slack channels Metabase can see. If it''s a private channel, make sure the Metabase bot is in it." target)
    ["email" "error"]             (tru "Couldn''t check email. Check the server logs for the underlying error.")
    ["slack" "error"]             (tru "Couldn''t check Slack. Check the server logs for the underlying error.")
    (tru "Couldn''t check this channel. Check the server logs for the underlying error.")))

(def ^:private max-result-age
  ;; two 6-hour job intervals and a margin: a result this old means the refreshes since didn't finish
  (t/hours 13))

(defn- probe-item
  "The item for what the last refresh, at `checked-at`, found for `channel`: unknown when it didn't check that channel,
  or ran too long ago."
  [channel stored checked-at]
  (let [{:keys [result] :as channel-result} (m/find-first #(same-channel? channel %) (:channels stored))]
    (cond
      (nil? stored)
      (health-check.util/item :unknown (tru "Not checked yet"))

      (nil? channel-result)
      (health-check.util/item :unknown (tru "Not checked since the notification settings changed"))

      (and checked-at (t/before? checked-at (t/minus (t/offset-date-time) max-result-age)))
      (health-check.util/item
       :unknown
       (tru "Not checked in the last 12 hours: the checks since didn''t finish. Check the server logs."))

      :else
      (health-check.util/item (result->status result) (message channel-result)))))

(defn- undelivered-counts
  "Per channel name, how many open advisories' last notification through it failed."
  []
  (->> (security-center.db/unacknowledged-advisories-with-statuses version/impacting-statuses)
       version/impacting-advisories
       (mapcat (let [fingerprints (notification/channel-fingerprints)]
                 #(notification/failed-channel-types % fingerprints)))
       (map name)
       frequencies))

(defn- delivery-item
  "A failing item for the `undelivered-count` open advisories that couldn't be delivered through `channel`."
  [{:keys [channel]} undelivered-count]
  (health-check.util/item
   :fail
   (case channel
     "email" (trun "{0} open advisory couldn''t be delivered by email."
                   "{0} open advisories couldn''t be delivered by email."
                   undelivered-count)
     "slack" (trun "{0} open advisory couldn''t be delivered by Slack."
                   "{0} open advisories couldn''t be delivered by Slack."
                   undelivered-count))))

(mu/defn items :- ::health-check.util/items
  "Per configured channel, the item of `stored`, the last [[refresh]] result (nil before the first one) taken at
  `checked-at`, and a failing item when open advisories couldn't be delivered through it."
  [stored     :- [:maybe ::stored]
   checked-at :- [:maybe (ms/InstanceOfClass OffsetDateTime)]]
  (if-let [channels (seq (configured-channels))]
    (let [undelivered (undelivered-counts)]
      (vec (for [{:keys [channel] :as c} channels
                 item                    [(probe-item c stored checked-at)
                                          (some->> (get undelivered channel) (delivery-item c))]
                 :when item]
             item)))
    [(health-check.util/item :fail (tru "No notification channel is set up for Security Center"))]))
