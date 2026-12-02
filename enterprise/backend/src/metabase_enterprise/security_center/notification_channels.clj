(ns metabase-enterprise.security-center.notification-channels
  "The work of the `notification-channels` health check: [[refresh]] probes each Security Center notification channel
  without sending anything, and [[items]] turns the stored result into the items of the check."
  (:require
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

(def ^:private failed-results
  "Results that fail the check."
  #{"no-recipients" "auth-failed" "unreachable" "not-connected"})

(def ^:private unknown-results
  "Results that say the probe can't tell: they never fail the check. A real send that fails still does."
  #{"error" "not-cached"})

(mr/def ::result
  "What the refresh found for one channel."
  (into [:enum "ok"] (concat (sort failed-results) (sort unknown-results))))

(mr/def ::channel-result
  "The result for one channel."
  [:map
   [:channel [:enum "email" "slack"]]
   [:target  {:optional true} :string]
   [:result  ::result]])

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

(defn- same-channel?
  [a b]
  (= (select-keys a [:channel :target]) (select-keys b [:channel :target])))

(mu/defn refresh :- ::stored
  "Probes every channel advisory notifications go through, without sending."
  []
  ;; one after the other: the timeouts of the SMTP connection and of the Slack call fit in the refresh timeout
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

(defn- status
  [{:keys [result]}]
  (cond
    (= result "ok")                   :pass
    (contains? failed-results result) :fail
    :else                             :unknown))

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
