(ns metabase.channel.rest.api.slack
  "/api/slack endpoints"
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.analytics-interface.core :as analytics]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.bug-reporting.settings :as bug-reporting.settings]
   [metabase.channel.schema :as channel.schema]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
   [metabase.config.core :as config]
   [metabase.permissions.core :as perms]
   [metabase.settings.core :as setting]
   [metabase.slackbot.api :as slackbot]
   [metabase.slackbot.config :as slackbot.config]
   [metabase.system.core :as system]
   [metabase.util.api-error :as api-error]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(defn- truncate-url
  "Cut length of long URLs to avoid spamming the Slack channel"
  [url]
  (if (<= (count url) 45)
    url
    (str (subs url 0 38) "..." (subs url (- (count url) 5)))))

(defn- create-slack-message-blocks
  "Create blocks for the Slack message with diagnostic information"
  [diagnostic-info file-info]
  (let [version-info (get-in diagnostic-info [:bugReportDetails :metabase-info :version])
        description (get diagnostic-info :description)
        reporter (get diagnostic-info :reporter)
        file-url (if (string? file-info)
                   file-info
                   (:url file-info))]
    [{:type "rich_text"
      :elements [{:type "rich_text_section"
                  :elements [{:type "text"
                              :text "New bug report from "}
                             (if reporter
                               {:type "link"
                                :url (str "mailto:" (:email reporter))
                                :text (:name reporter)}
                               {:type "text"
                                :text "anonymous user"})
                             {:type "text"
                              :text "\n\nDescription:\n"
                              :style {:bold true}}]}]}
     {:type "section" :text {:type "mrkdwn" :text (or description "N/A")}}
     {:type "rich_text"
      :elements [{:type "rich_text_section"
                  :elements [{:type "text"
                              :text "\n\nURL:\n"
                              :style {:bold true}}
                             {:type "link"
                              :text (truncate-url (get diagnostic-info :url))
                              :url (get diagnostic-info :url)}
                             {:type "text"
                              :text "\n\nVersion info:\n"
                              :style {:bold true}}]}
                 {:type "rich_text_preformatted"
                  :border 0
                  :elements [{:type "text"
                              :text (json/encode version-info {:pretty true})}]}]}
     {:type "divider"}
     {:type "actions"
      :elements [{:type "button"
                  :text {:type "plain_text"
                         :text "Jump to debugger"
                         :emoji true}
                  :url (str "https://metabase-debugger.vercel.app/?fileId="
                            (if (string? file-info)
                              (last (str/split file-info #"/"))  ; Extract file ID from URL
                              (:id file-info)))
                  :style "primary"}
                 {:type "button"
                  :text {:type "plain_text"
                         :text "Download the report"
                         :emoji true}
                  :url file-url}]}]))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/settings"
  "Update Slack related settings. You must be a superuser to do this. Also updates the slack-cache.
  There are 3 cases where we alter the slack channel/user cache:
  1. falsy token           -> clear
  2. invalid token         -> clear
  3. truthy, valid token   -> refresh "
  [_route-params
   _query-params
   {:keys [slack-app-token slack-bug-report-channel] :as body}
   :- [:map {:closed true}
       [:slack-app-token          {:optional true} [:maybe ms/NonBlankString]]
       [:slack-bug-report-channel {:optional true} [:maybe :string]]]]
  (perms/check-has-application-permission :setting)
  (try
    ;; Only handle token changes when the key is explicitly provided in the request
    (when (contains? body :slack-app-token)
      (if (nil? slack-app-token)
        ;; Clear settings when token is explicitly set to nil/empty
        (do
          (setting/set-many! {:slack-token-valid?       false
                              :slack-app-token          nil
                              :slack-bug-report-channel nil})
          (slack/clear-channel-cache!)
          (slackbot/clear-slack-bot-settings!))
        ;; Set new token
        (do
          (when (and (not config/is-test?)
                     (not (slack/valid-token? slack-app-token)))
            (slack/clear-channel-cache!)
            (throw (ex-info (tru "Invalid Slack token.")
                            {:errors {:slack-app-token (tru "invalid token")}})))
          (setting/set-many! {:slack-app-token    slack-app-token
                              :slack-token-valid? true})
          (slack/clear-channel-cache!)
          (slack/refresh-channels-and-usernames-when-needed!))))
    (when (contains? body :slack-bug-report-channel)
      (let [processed-bug-channel (channel.settings/process-files-channel-name slack-bug-report-channel)]
        (when (and processed-bug-channel
                   (not (slack/channel-exists? processed-bug-channel)))
          (throw (ex-info (tru "Slack channel not found.")
                          {:errors {:slack-bug-report-channel (tru "channel not found")}})))
        (channel.settings/slack-bug-report-channel! processed-bug-channel)))
    {:ok true}
    (catch clojure.lang.ExceptionInfo info
      {:status 400, :body (api-error/response-data (ex-data info))})))

(def SlackManifest
  "Malli schema for Slack app manifest. OSS uses a simple manifest, while EE with metabot-v3
   returns a full manifest with additional features like slash commands, event subscriptions, etc."
  [:map
   [:display_information [:map
                          [:name :string]
                          [:description :string]
                          [:background_color :string]]]
   [:features [:map
               [:bot_user [:map
                           [:display_name :string]
                           [:always_online {:optional true} :boolean]]]
               [:app_home {:optional true} [:map
                                            [:home_tab_enabled :boolean]
                                            [:messages_tab_enabled :boolean]
                                            [:messages_tab_read_only_enabled :boolean]]]
               [:assistant_view {:optional true} [:map
                                                  [:assistant_description :string]]]
               [:slash_commands {:optional true} [:sequential [:map
                                                               [:command :string]
                                                               [:url ms/Url]
                                                               [:description :string]
                                                               [:should_escape :boolean]]]]]]
   [:oauth_config [:map
                   [:redirect_urls {:optional true} [:sequential ms/Url]]
                   [:scopes [:map
                             [:bot [:sequential :string]]]]]]
   [:settings {:optional true} [:map
                                [:event_subscriptions [:map
                                                       [:request_url ms/Url]
                                                       [:bot_events [:sequential :string]]]]
                                [:interactivity [:map
                                                 [:is_enabled :boolean]
                                                 [:request_url ms/Url]]]
                                [:org_deploy_enabled :boolean]
                                [:socket_mode_enabled :boolean]
                                [:token_rotation_enabled :boolean]]]])

(defn get-slack-manifest
  "Returns the Slack manifest for bootstrapping new Slack apps."
  []
  (let [base-url (system/site-url)]
    (when-not base-url
      (throw (ex-info (tru "You must configure a site-url for Slack integration to work.") {:status-code 503})))
    (slackbot.config/build-slack-manifest base-url)))

(api.macros/defendpoint :get "/manifest" :- SlackManifest
  "Returns the JSON manifest file that should be used to bootstrap new Slack apps"
  []
  (perms/check-has-application-permission :setting)
  (get-slack-manifest))

(def SlackAppInfo
  "Malli schema for Slack app info response. Fields are nullable when
   Slack is not configured or the token doesn't provide app info."
  [:map {:closed true}
   [:app_id  [:maybe ms/NonBlankString]]
   [:team_id [:maybe ms/NonBlankString]]
   [:scopes  [:maybe [:map {:closed true}
                      [:actual   [:sequential :string]]
                      [:required [:sequential :string]]
                      [:missing  [:sequential :string]]
                      [:extra    [:sequential :string]]]]]])

(defn- app-info
  "Returns the team_id, scopes, and app_id (requires users:read scope) from Slack's API.
   Returns nil values if Slack is not configured or the info isn't available."
  []
  (let [not-configured {:app_id nil :team_id nil :scopes nil}]
    (if-not (channel.settings/slack-configured?)
      not-configured
      (let [auth-response (try
                            (slack/GET "auth.test")
                            (catch Exception e
                              (if (= :slack/invalid-token (:error-type (ex-data e)))
                                nil
                                (throw e))))]
        (if (nil? auth-response)
          not-configured
          (let [team-id         (:team_id auth-response)
                bot-id          (:bot_id auth-response)
                app-id          (when bot-id
                                  (try
                                    (-> (slack/GET "bots.info" :bot bot-id)
                                        :bot
                                        :app_id)
                                    (catch Exception e
                                      ;; bots.info requires users:read scope which may not be present
                                      (log/warnf "Failed to fetch app_id from bots.info (may require users:read scope): %s" (ex-message e))
                                      nil)))
                scopes-header   (get-in auth-response [:metabase.channel.slack/headers "x-oauth-scopes"])
                actual-scopes   (if (str/blank? scopes-header)
                                  #{}
                                  (set (str/split scopes-header #",")))
                required-scopes (-> (get-slack-manifest) :oauth_config :scopes :bot set)
                missing-scopes  (set/difference required-scopes actual-scopes)
                extra-scopes    (set/difference actual-scopes required-scopes)]
            {:app_id  app-id
             :team_id team-id
             :scopes  {:actual   (vec (sort actual-scopes))
                       :required (vec (sort required-scopes))
                       :missing  (vec (sort missing-scopes))
                       :extra    (vec (sort extra-scopes))}}))))))

(api.macros/defendpoint :get "/app-info" :- SlackAppInfo
  "Returns the Slack app_id and team_id. Used by the frontend to construct
   direct links to the Slack app settings page."
  []
  (perms/check-has-application-permission :setting)
  (app-info))

(def ^:private LegacyReporter
  "The `reporter` shape clients before 0.64 send; counted so we know when it can stop being accepted."
  [:map {:closed true}
   [:name  :string]
   [:email :string]])

(def ^:private DiagnosticInfo
  "What the bug report modal collects. The nested blobs pass through as sent; they are only ever rendered as JSON for
  a human to read."
  ;; TODO FIXME -- this should not use `camelCase` keys
  [:map {:closed true}
   ;; whether to attribute the report to the current user. LegacyReporter comes before :boolean: with the scalar
   ;; branch first, a value failing both branches 500s while its error map is built
   [:reporter            {:optional true} [:maybe [:or LegacyReporter :boolean]]]
   [:url                 {:optional true} [:maybe :string]]
   [:description         {:optional true} [:maybe :string]]
   [:frontendErrors      {:optional true} [:maybe [:sequential :string]]]
   [:backendErrors       {:optional true} [:maybe [:sequential ::channel.schema/bug-report.object]]]
   [:userLogs            {:optional true} [:maybe [:sequential ::channel.schema/bug-report.object]]]
   [:logs                {:optional true} [:maybe [:sequential ::channel.schema/bug-report.object]]]
   [:entityName          {:optional true} [:maybe :string]]
   [:localizedEntityName {:optional true} [:maybe :string]]
   [:entityInfo          {:optional true} [:maybe ::channel.schema/bug-report.object]]
   [:queryResults        {:optional true} [:maybe ::channel.schema/bug-report.object]]
   [:bugReportDetails    {:optional true} [:maybe ::channel.schema/bug-report.object]]
   [:browserInfo         {:optional true} [:maybe ::channel.schema/bug-report.object]]])

(defn- current-user-reporter
  "Name and email of the user making the request, for attributing a bug report."
  []
  (let [{:keys [common_name email]} @api/*current-user*]
    {:name common_name, :email email}))

;; Handle bug report submissions to Slack
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/bug-report"
  "Send diagnostic information to the configured Slack channels. Requires bug reporting to be enabled. The report is
  attributed to the current user when `diagnosticInfo.reporter` is true, and anonymous otherwise. The `{name, email}`
  form of `reporter` that clients before 0.64 send is treated as true; the identity in it is ignored."
  [_route-params
   _query-params
   {diagnostic-info :diagnosticInfo}
   :- [:map {:closed true}
       ;; TODO FIXME -- this should not use `camelCase` keys
       [:diagnosticInfo DiagnosticInfo]]]
  (api/check (bug-reporting.settings/bug-reporting-enabled)
             403
             (tru "Bug reporting is not enabled."))
  (when (map? (:reporter diagnostic-info))
    (analytics/inc! :metabase-bug-report/legacy-reporter))
  (try
    (let [diagnostic-info (if (:reporter diagnostic-info)
                            (assoc diagnostic-info :reporter (current-user-reporter))
                            (dissoc diagnostic-info :reporter))
          bug-report-channel (slack/bug-report-channel)
          file-content (.getBytes (json/encode diagnostic-info {:pretty true}))
          file-info (slack/upload-file! file-content "diagnostic-info.json")
          blocks (create-slack-message-blocks diagnostic-info file-info)]
      (slack/post-chat-message!
       {:channel bug-report-channel :blocks blocks})
      {:success true
       :file-url (get file-info :permalink_public)})
    (catch Exception e
      {:success false
       :error (.getMessage e)})))
