(ns metabase-enterprise.metabot.doctor.tools.setting-disclosure
  "Which setting values the doctor's `settings` tool shows.

  A setting of a type that cannot hold a secret (boolean, number, keyword, timestamp) shows its value. When a custom
  getter of such a setting returns a value that is not of one of these types, the tool does not show it. A
  `:sensitive?` setting never shows its value, whatever its type: it is `:secret`, or `:sign-in-status` when its
  decision in [[text-settings]] is `:sign-in-status`, because `sign_in_status` reads its fields that are not secret.
  Every other setting holds text or JSON, and [[text-settings]] decides for each one.
  `metabase-enterprise.metabot.doctor.tools.settings-test` fails when a registered setting of this kind has no
  decision, so the person who adds a setting decides whether the doctor shows its value.

  The visibility of a setting does not change the decision. Metabase shows an `:internal` setting to nobody, but such
  a setting can be the cause of a problem, for example a network policy. So the tool shows it and marks it `internal`."
  (:require
   [metabase.util.malli :as mu]))

(def ^:private plain-types
  "The setting types whose values cannot hold a secret, so they need no decision in [[text-settings]]. Metabase also
  stores them without encryption by default."
  #{:boolean :integer :positive-integer :double :keyword :timestamp})

(def disclosures
  "What the `settings` tool does with the value of a text or JSON setting:

  - `:show`: it shows the value. For a host, a URL, a name, an attribute, a path, a schedule or a list of these.
  - `:secret`: it shows only whether the setting is set. For a credential, a signing key, or a text that can hold one,
    also when the setting is not `:sensitive?`.
  - `:withheld`: it shows only whether the setting is set. For a value that is not a secret but does not help a
    diagnosis and can be large or written by a person: file or image data, free text for a model or for people,
    caches, and identifiers of the instance.
  - `:sign-in-status`: it shows only whether the setting is set, and points to `sign_in_status`, which reads the
    value: a certificate, group mappings with group names, OIDC providers, and the session timeout. Of a
    `:sensitive?` setting, `sign_in_status` reads only the fields that are not secret."
  #{:show :secret :withheld :sign-in-status})

(def text-settings
  "The [[disclosures]] decision of each registered setting that holds text or JSON and is not `:sensitive?`, and the
  `:sign-in-status` decision of each `:sensitive?` setting that `sign_in_status` reads."
  {:additional-search-engines                          :show
   :admin-email                                        :show
   :ai-service-base-url                                :show
   :allow-connection-parameters                        :show
   :allowed-iframe-hosts                               :show
   :analytics-uuid                                     :withheld
   :api-key                                            :secret
   :application-colors                                 :show
   :application-favicon-url                            :withheld
   :application-font                                   :show
   :application-font-files                             :show
   :application-logo-url                               :withheld
   :application-name                                   :show
   :audit-max-retention-days                           :show
   :available-fonts                                    :withheld
   :available-locales                                  :withheld
   :cloud-gateway-ips                                  :show
   :csp-img-allowed-hosts                              :show
   :csv-field-separator                                :show
   :custom-formatting                                  :show
   :custom-geojson                                     :withheld
   :data-complexity-scoring-claim                      :withheld
   :data-complexity-scoring-last-fingerprint           :withheld
   :data-complexity-scoring-synonym-embedding-model    :show
   :data-complexity-scoring-synonym-embedding-provider :show
   :database-replication-connections                   :secret
   :deprecation-notice-version                         :show
   :ee-embedding-model                                 :show
   :ee-embedding-provider                              :show
   :ee-embedding-query-prefix                          :show
   :ee-embedding-service-base-url                      :show
   :email-from-address                                 :show
   :email-from-address-override                        :show
   :email-from-name                                    :show
   :email-reply-to                                     :show
   :email-smtp-host                                    :show
   :email-smtp-host-override                           :show
   ;; The SMTP user name of some providers is an access key, for example of Amazon SES.
   :email-smtp-username                                :secret
   :email-smtp-username-override                       :secret
   :embedding-app-origin                               :show
   :embedding-app-origins-interactive                  :show
   :embedding-app-origins-sdk                          :show
   :embedding-secret-key                               :secret
   :entity-id-translation-counter                      :withheld
   :experimental-search-weight-overrides               :show
   :git-sync-branch                                    :show
   :git-sync-url                                       :show
   :google-auth-auto-create-accounts-domain            :show
   :google-auth-client-id                              :show
   ;; Its getter writes the setting.
   :gsheets                                            :show
   :help-link-custom-destination                       :show
   ;; Its getter saves a value at the first read.
   :instance-creation                                  :show
   :instance-workspace                                 :withheld
   :isolated-origin                                    :show
   :jwt-attribute-email                                :show
   :jwt-attribute-firstname                            :show
   :jwt-attribute-groups                               :show
   :jwt-attribute-lastname                             :show
   :jwt-attribute-tenant                               :show
   :jwt-attribute-tenant-attributes                    :show
   :jwt-group-mappings                                 :sign-in-status
   :jwt-identity-provider-uri                          :show
   :landing-page                                       :show
   :landing-page-illustration                          :show
   :landing-page-illustration-custom                   :withheld
   :ldap-attribute-email                               :show
   :ldap-attribute-firstname                           :show
   :ldap-attribute-lastname                            :show
   :ldap-bind-dn                                       :show
   :ldap-group-base                                    :show
   :ldap-group-mappings                                :sign-in-status
   :ldap-group-membership-filter                       :show
   :ldap-host                                          :show
   :ldap-sync-user-attributes-allowlist                :show
   :ldap-sync-user-attributes-blacklist                :show
   :ldap-trust-store                                   :show
   :ldap-user-base                                     :show
   :ldap-user-filter                                   :show
   :license-token-missing-banner-dismissal-timestamp   :show
   :llm-anthropic-api-base-url                         :show
   :llm-azure-api-base-url                             :show
   :llm-azure-deployment-name                          :show
   :llm-azure-model-family                             :show
   :llm-bedrock-region                                 :show
   :llm-deepseek-api-base-url                          :show
   :llm-google-api-base-url                            :show
   :llm-google-location                                :show
   :llm-google-project-id                              :show
   :llm-metabot-provider                               :show
   :llm-mini-model                                     :show
   :llm-mistral-api-base-url                           :show
   :llm-moonshot-api-base-url                          :show
   :llm-ollama-api-base-url                            :show
   :llm-openai-api-base-url                            :show
   :llm-openai-compatible-api-base-url                 :show
   :llm-openai-model                                   :show
   :llm-openrouter-api-base-url                        :show
   :llm-proxy-base-url                                 :show
   :llm-proxy-configured?                              :show
   :llm-vllm-api-base-url                              :show
   :llm-xai-api-base-url                               :show
   :llm-zai-api-base-url                               :show
   :locked-meters                                      :show
   :login-page-illustration                            :show
   :login-page-illustration-custom                     :withheld
   :map-tile-server-url                                :show
   :mcp-apps-cors-custom-origins                       :show
   :mcp-apps-cors-enabled-clients                      :show
   :metabot-chat-system-prompt                         :withheld
   :metabot-icon                                       :withheld
   :metabot-id                                         :show
   :metabot-name                                       :show
   :metabot-nlq-system-prompt                          :withheld
   :metabot-quota-reached-message                      :withheld
   :metabot-slack-signing-secret                       :secret
   :metabot-sql-system-prompt                          :withheld
   :metaplow-url                                       :show
   :mfa-challenge-signing-key                          :secret
   :migration-dump-file                                :show
   :migration-dump-version                             :show
   :no-data-illustration                               :show
   :no-data-illustration-custom                        :withheld
   :no-object-illustration                             :show
   :no-object-illustration-custom                      :withheld
   :notification-link-base-url                         :show
   :oidc-login-providers                               :sign-in-status
   ;; It is `:sensitive?`. `sign_in_status` shows only its fields that are not secret.
   :oidc-providers                                     :sign-in-status
   :other-sso-enabled?                                 :show
   :password-complexity                                :show
   :persisted-model-refresh-cron-schedule              :show
   :python-runner-url                                  :show
   :python-storage-s-3-bucket                          :show
   :python-storage-s-3-container-endpoint              :show
   :python-storage-s-3-endpoint                        :show
   :python-storage-s-3-prefix                          :show
   :python-storage-s-3-region                          :show
   :queue-backend                                      :show
   :readable-paths                                     :show
   :report-timezone                                    :show
   :report-timezone-long                               :show
   :report-timezone-short                              :show
   :saml-application-name                              :show
   :saml-attribute-email                               :show
   :saml-attribute-firstname                           :show
   :saml-attribute-group                               :show
   :saml-attribute-lastname                            :show
   :saml-attribute-tenant                              :show
   :saml-group-mappings                                :sign-in-status
   :saml-identity-provider-certificate                 :sign-in-status
   :saml-identity-provider-issuer                      :show
   :saml-identity-provider-slo-uri                     :show
   :saml-identity-provider-uri                         :show
   :saml-keystore-alias                                :show
   :saml-keystore-path                                 :show
   :scim-base-url                                      :show
   :search-language                                    :show
   :security-center-email-recipients                   :show
   :security-center-severity-repeat-days               :show
   :security-center-slack-channel                      :show
   :session-timeout                                    :sign-in-status
   :settings-last-updated                              :show
   :setup-token                                        :secret
   :site-locale                                        :show
   :site-name                                          :show
   :site-url                                           :show
   :site-uuid                                          :withheld
   :site-uuid-for-premium-features-token-checks        :withheld
   ;; Unsubscribe links are signed with it.
   :site-uuid-for-unsubscribing-url                    :secret
   :site-uuid-for-version-info-fetching                :withheld
   :slack-app-token                                    :secret
   :slack-bug-report-channel                           :show
   :slack-cached-channels-and-usernames                :withheld
   :slack-connect-attribute-team-id                    :show
   :slack-connect-authentication-mode                  :show
   :slack-connect-client-id                            :show
   :slack-connect-client-secret                        :secret
   :slack-files-channel                                :show
   :snowplow-url                                       :show
   :source-address-header                              :show
   :store-api-url                                      :show
   :store-url                                          :show
   :subscription-allowed-domains                       :show
   :support-access-grant-email                         :show
   :support-access-grant-first-name                    :show
   :support-access-grant-last-name                     :show
   :system-timezone                                    :show
   :token-features                                     :show
   ;; It holds the emails of the store users; `instance_status` shows the token features.
   :token-status                                       :withheld
   :tracing-endpoint                                   :show
   :tracing-groups                                     :show
   :tracing-log-level                                  :show
   :tracing-service-name                               :show
   :uploads-schema-name                                :show
   :uploads-settings                                   :show
   :uploads-table-prefix                               :show
   :usage-metadata-last-completed-day                  :show
   :usage-metadata-schedule                            :show
   :version                                            :show
   :writable-paths                                     :show})

(mu/defn plain-type? :- :boolean
  "Whether `setting` has a type whose values cannot hold a secret, so it needs no decision in [[text-settings]]."
  [{:keys [type]} :- [:map [:type :keyword]]]
  (contains? plain-types type))

(mu/defn disclosure :- (into [:enum] disclosures)
  "What the `settings` tool shows of the value of `setting`, one of [[disclosures]]. A text setting with no decision in
  [[text-settings]] does not show its value. A `:sensitive?` setting is `:secret`, unless its decision is
  `:sign-in-status`."
  [{setting-name :name :keys [sensitive?] :as setting} :- [:map [:name :keyword] [:type :keyword]]]
  (let [decision (get text-settings setting-name)]
    (cond
      (= :sign-in-status decision) :sign-in-status
      sensitive?                   :secret
      (plain-type? setting)        :show
      :else                        (or decision :withheld))))
