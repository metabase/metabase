(ns metabase.driver.snowflake
  "Snowflake Driver."
  (:refer-clojure :exclude [some select-keys not-empty mapv])
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.string :as str]
   [honey.sql :as sql]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common :as driver.common]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.sql-jdbc.common :as sql-jdbc.common]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.execute.legacy-impl :as sql-jdbc.legacy]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.common :as sql-jdbc.sync.common]
   [metabase.driver.sql-jdbc.sync.describe-database :as sql-jdbc.describe-database]
   [metabase.driver.sql-jdbc.sync.describe-table :as sql-jdbc.describe-table]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync.interface]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor.util :as sql.qp.u]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.http :as u.http]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf :refer [mapv not-empty select-keys some]]
   [ring.util.codec :as codec])
  (:import
   (java.io File)
   (java.net URI URLDecoder)
   (java.sql Connection DatabaseMetaData ResultSet ResultSetMetaData Statement Types)
   (java.time LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime)
   (net.snowflake.client.api.exception SnowflakeSQLException)))

(set! *warn-on-reflection* true)

(driver/register! :snowflake, :parent #{:sql-jdbc ::sql-jdbc.legacy/use-legacy-classes-for-read-and-set})

;; `authenticator` is left out: it names a host only for native Okta (`https://<okta-account>.okta.com`), and otherwise
;; a flow such as `SNOWFLAKE_JWT`, which is not a name to hand the resolver. See the `connection-parameter-hosts` method
;; below.
(defmethod driver/host-carrying-parameters :snowflake
  [_driver]
  ["proxyHost" "host" "serverURL" "oauthTokenRequestUrl" "oauthAuthorizationUrl" "workloadIdentityHost"])

(defmethod driver/non-host-parameters :snowflake
  [_driver]
  ["oauthRedirectUri" "nonProxyHosts" "proxyPort" "proxyUser" "proxyPassword" "proxyProtocol" "useProxy"
   "disableSocksProxy" "allowUnderscoresInHost" "disableSamlURLCheck"])

(defmethod driver/disallowed-connection-parameters :snowflake
  [driver]
  (into ((get-method driver/disallowed-connection-parameters :sql-jdbc) driver)
        [;; Reads a local config file that sets where the client writes its logs
         "client_config_file"
         ;; Picks a local directory to write the CRL cache to (the client reads it as a system property)
         "CRL_RESPONSE_CACHE_DIR"
         ;; Makes the client connect to every host in the diagnostics allowlist
         "ENABLE_DIAGNOSTICS"
         ;; Reads a local file
         "DIAGNOSTICS_ALLOWLIST_FILE"
         ;; Reads a private key from a local file
         "private_key_file"]))

(defn- authenticator-values
  "Every `authenticator` the client could be handed by `spec`: each one in the connection string, as written and as the
  client percent-decodes it, and each property whose name matches regardless of case -- the client looks property
  names up case-insensitively, and details the driver does not recognize are passed through as properties. All are
  returned rather than guessing which one the client lets win. The connection string is `:connection-uri` when the
  driver has built one (private-key auth does), otherwise `:subname`; both are read."
  [spec]
  (into (into []
              (mapcat #(sql-jdbc.common/connection-string-parameter-values % "authenticator"))
              [(:connection-uri spec) (:subname spec)])
        (keep (fn [[k v]]
                (when (= "authenticator" (u/lower-case-en (str/trim (name k))))
                  v)))
        spec))

(defmethod driver/connection-parameter-hosts :snowflake
  [driver details]
  (let [spec (try
               (sql-jdbc.conn/connection-details->spec driver details)
               ;; details that do not make a spec cannot open a connection either; the `:sql-jdbc` method below
               ;; answers the same way
               (catch Throwable _ nil))]
    (into ((get-method driver/connection-parameter-hosts :sql-jdbc) driver details)
          (comp (filter #(and (string? %) (re-find #"(?i)^\s*https?://" %)))
                (keep u.http/->hostname))
          (authenticator-values spec))))

(defmethod driver/connection-hosts :snowflake
  [_driver {:keys [account host use-hostname]}]
  (driver/hosts-from-details
   {:host (if (and use-hostname (string? host) (not (str/blank? host)))
            host
            (when (string? account)
              (str account ".snowflakecomputing.com")))}
   [:host]))

(doseq [[feature supported?] {:connection-impersonation               true
                              :connection-impersonation-requires-role true
                              :rename                                 true
                              :convert-timezone                       true
                              :datetime-diff                          true
                              :describe-fields                        false
                              :describe-default-expr                  true
                              ;; JDBC driver always provides "NO" for the IS_GENERATEDCOLUMN JDBC metadata
                              :describe-is-generated                  false
                              :describe-is-nullable                   true
                              :expression-literals                    true
                              :expressions/integer                    true
                              :expressions/text                       true
                              :expressions/float                      true
                              :expressions/date                       true
                              :identifiers-with-spaces                true
                              :index/fetch                            true
                              :index/standalone-create                true
                              :split-part                             true
                              :collate                                true
                              :now                                    true
                              :database-routing                       true
                              :transforms/index-ddl                   true
                              :uploads                                true
                              :metadata/table-existence-check         true
                              :native-pivot-tables                    true
                              :percentile-aggregations/discrete       true
                              :regex/lookaheads-and-lookbehinds       false
                              :transforms/accurate-rows-affected      false
                              :transforms/python                      true
                              :transforms/table                       true
                              :transforms/testing                     false
                              :stage-ctes                             true
                              :workspace                              false}]
  (defmethod driver/database-supports? [:snowflake feature] [_driver _feature _db] supported?))

(mu/defn- quote-schema ^String [s :- :string] (sql.u/quote-name :snowflake :schema s))
(mu/defn- quote-field  ^String [s :- :string] (sql.u/quote-name :snowflake :field s))

(defmethod driver/humanize-connection-error-message :snowflake
  [_ messages]
  (let [message      (first messages)
        any-message? (fn [re] (boolean (some (partial re-find re) (filter string? messages))))]
    (cond
      (any-message? #"(?s)privateKeyPwd.*is null")
      (tru "This private key is encrypted. Enter the passphrase to connect.")

      (any-message? #"(?s)Error finalising cipher|unable to read encrypted data")
      (tru "The passphrase for this private key is incorrect.")

      (any-message? #"No OIDC token was specified")
      (tru "No OIDC token was provided. Paste a JWT or set the token file path.")

      (any-message? #"(?s)Failed to parse JWT|Unable to extract JWT claims")
      (tru "The OIDC token isn''t a valid JWT. Check the token you pasted or the file at the provided path.")

      (any-message? #"Missing issuer claim in JWT token")
      (tru "The OIDC token is missing the required `iss` (issuer) claim.")

      (any-message? #"Missing sub claim in JWT token")
      (tru "The OIDC token is missing the required `sub` (subject) claim.")

      (any-message? #"No AWS credentials were found")
      (tru "No AWS credentials found. Make sure Metabase''s workload has an IAM role attached (instance profile, ECS task role, IRSA, etc.).")

      (any-message? #"No AWS region was found")
      (tru "No AWS region was found. Set AWS_REGION in Metabase''s environment.")

      (any-message? #"Managed identity is not enabled")
      (tru "No Azure managed identity is configured on Metabase''s host.")

      (any-message? #"(?s)Could not fetch Azure token|No access token found in Azure response")
      (tru "Metabase couldn''t obtain a token from Azure''s identity endpoint.")

      (any-message? #"No GCP token was found")
      (tru "Metabase couldn''t obtain a GCP identity token. Check that the workload has a service account attached.")

      (and (string? message) (re-matches #"(?s).*Object does not exist.*$" message))
      :database-name-incorrect

      ;; default - the Snowflake errors have a \n in them
      :else message)))

(defmethod driver/db-start-of-week :snowflake
  [_]
  :sunday)

(defmethod driver.sql/default-schema :snowflake
  [driver database]
  ;; Details naming no schema leave the session without one. Metabase has always read an unqualified reference as
  ;; PUBLIC in that case, so keep doing so rather than resolving it to nothing.
  (or (sql-jdbc.execute/do-with-connection-with-options
       driver database nil
       (fn [^Connection conn]
         (not-empty (.getSchema conn))))
      "PUBLIC"))

(defmethod driver/temp-table-name :snowflake
  [_driver]
  (str "MB_TEST_" (u/upper-case-en (str/replace (str (random-uuid)) "-" ""))))

(defn- start-of-week-setting->snowflake-offset
  "Value to use for the `WEEK_START` connection parameter -- see
  https://docs.snowflake.com/en/sql-reference/parameters.html#label-week-start -- based on
  the [[metabase.lib-be.core/start-of-week]] Setting. Snowflake considers `:monday` to be `1`, through `:sunday`
  as `7`."
  []
  (inc (driver.common/start-of-week->int)))

(def ^:private auth-mode->credential-keys
  "Credential-carrying detail keys owned by each auth mode."
  {"password"                 #{:password}
   "key-pair"                 #{:private-key :private-key-value :private-key-path :private-key-id
                                :private-key-options :private-key-passphrase
                                :private-key-source :private-key-creator-id :private-key-created-at}
   "wif"                      #{:wif-provider :wif-token :wif-token-file-path}
   "oauth-client-credentials" #{:oauth-client-id :oauth-client-secret :oauth-token-request-url
                                :oauth-scope}})

(def ^:private metabase-auth-detail-keys
  "Every Metabase-side detail key that carries auth information for any supported mode."
  (into #{:auth-mode :use-password} cat (vals auth-mode->credential-keys)))

(defn- strip-metabase-auth-keys [details]
  (apply dissoc details metabase-auth-detail-keys))

(defn- strip-other-mode-credentials
  "Return `details` with every credential key not owned by `keep-mode` dissoc'd."
  [details keep-mode]
  (transduce cat dissoc details (vals (dissoc auth-mode->credential-keys keep-mode))))

(def ^:private hosted-allowed-wif-providers
  ;; OIDC is the only WIF mode on Metabase Cloud where the identity is admin-supplied (a token or a
  ;; token file). Every other provider — AWS/AZURE/GCP today, and anything the Snowflake JDBC
  ;; driver adds later — pulls an attestation from the host's cloud metadata and would silently
  ;; authenticate as the Metabase host. A blank provider also falls through to auto-detect, which
  ;; walks the same ambient paths. Whitelisting here fails closed on both.
  #{"OIDC"})

(defn- wif-jdbc-properties
  "Return the Snowflake JDBC WIF connection properties for the given WIF details. For OIDC, a
  `:wif-token-file-path` is slurped and wins over an inline `:wif-token`. When the resulting
  token carries an `exp` claim, the returned map includes `:password-expiry-timestamp`."
  [{:keys [wif-provider wif-token wif-token-file-path]}]
  (let [provider  (some-> wif-provider u/upper-case-en)
        _         (when (and (driver-api/is-hosted?)
                             (not (contains? hosted-allowed-wif-providers provider)))
                    (throw (ex-info (if (str/blank? provider)
                                      (tru (str "A workload-identity provider is required on Metabase Cloud. "
                                                "Use OIDC with an explicit token."))
                                      (tru (str "Workload identity federation with the {0} provider is not available "
                                                "on Metabase Cloud. Use OIDC with an explicit token.")
                                           provider))
                                    {:wif-provider provider})))
        token     (when (= "OIDC" provider)
                    (cond
                      (not (str/blank? wif-token-file-path))
                      ;; an admin-supplied path the Metabase server reads, so it must be one `readable-paths` allows
                      (str/trim (slurp (driver-api/ensure-readable-path! wif-token-file-path)))

                      (not (str/blank? wif-token))
                      wif-token))
        expiry-ms (u/ignore-exceptions (some-> token driver.u/jwt-expiry-ms))]
    (cond-> {:authenticator            "WORKLOAD_IDENTITY"
             :workloadIdentityProvider provider}
      token     (assoc :token token)
      expiry-ms (assoc :password-expiry-timestamp expiry-ms))))

(defn- oauth-client-credentials-jdbc-properties
  "Return the Snowflake JDBC OAuth client-credentials connection properties for the given OAuth
  details. A blank `:oauth-scope` is omitted from the result."
  [{:keys [oauth-client-id oauth-client-secret oauth-token-request-url oauth-scope]}]
  (cond-> {:authenticator        "oauth_client_credentials"
           :oauthClientId        oauth-client-id
           :oauthClientSecret    oauth-client-secret
           :oauthTokenRequestUrl oauth-token-request-url}
    (not (str/blank? oauth-scope)) (assoc :oauthScope oauth-scope)))

(defn- password-jdbc-properties [{:keys [password]}]
  {:password password})

(defn- key-pair-jdbc-properties
  "Return the Snowflake JDBC key-pair connection properties for the given details. Materializes
  the private-key secret to a file and emits `:private_key_file`, a `:connection-uri` carrying
  user, key file, db and (form-encoded) passphrase, a trimmed `:account`, and `:private_key_pwd`
  when the key is encrypted. Returns nil when no private-key secret is configured."
  [{:keys [user account private-key-passphrase db subname] :as details}]
  (when-let [private-key-file (driver-api/secret-value-as-file! :snowflake details "private-key")]
    (let [existing-conn-uri (or (:connection-uri details)
                                (when subname (format "jdbc:snowflake:%s" subname))
                                (format "jdbc:snowflake://%s.snowflakecomputing.com" account))
          opts-str          (sql-jdbc.common/additional-opts->string
                             :url
                             (cond-> {:user             (codec/url-encode user)
                                      :private_key_file (codec/url-encode (.getCanonicalPath ^File private-key-file))}
                               db                                        (assoc :db (codec/url-encode db))
                               (not (str/blank? private-key-passphrase)) (assoc :private_key_pwd
                                                                                (codec/form-encode private-key-passphrase))))
          new-conn-uri      (sql-jdbc.common/conn-str-with-additional-opts existing-conn-uri :url opts-str)]
      ;; :private_key_pwd lives in both the connection spec (raw) and the URI (form-encoded above).
      (cond-> {:private_key_file private-key-file
               :connection-uri   new-conn-uri}
        account                                   (assoc :account (first (str/split account #"\.")))
        (not (str/blank? private-key-passphrase)) (assoc :private_key_pwd private-key-passphrase)))))

(defn- quote-name
  [raw-name]
  (when raw-name
    (str "\"" (str/replace raw-name "\"" "\"\"") "\"")))

(def ^:private snowflake-url-prefix "jdbc:snowflake://")

(defn connection-str->parameters
  "Get map of parameters from Snowflake `conn-str`, where keys are uppercase string parameter names and values
  are strings. Returns nil when string is invalid.
  This is based on the implementation of SnowflakeConnectString.parse in https://github.com/snowflakedb/snowflake-jdbc"
  [conn-str]
  (when (and conn-str (str/starts-with? conn-str snowflake-url-prefix))
    (let [after-prefix (subs conn-str (count snowflake-url-prefix))
          after-prefix' (if (or (str/starts-with? after-prefix "http://")
                                (str/starts-with? after-prefix "https://"))
                          after-prefix
                          (subs conn-str (str/index-of conn-str "snowflake:")))
          uri (URI. after-prefix')]
      (when-let [query-data (.getRawQuery uri)]
        (->> (str/split query-data #"&")
             (keep (fn [param]
                     (let [key-val (str/split param #"=")]
                       (if-not (= 2 (count key-val))
                         (log/warn "Invalid Snowflake connection URI parameter")
                         (let [[k v] key-val]
                           [(u/upper-case-en (URLDecoder/decode ^String k "UTF-8"))
                            (URLDecoder/decode ^String v "UTF-8")])))))
             (into {})
             not-empty)))))

(defn- maybe-add-role-to-spec-url
  "Maybe add role to `spec`'s `:connection-uri`. This is necessary for rsa auth to work, because at the time of writing
  Snowflake jdbc driver ignores `:role` connection property when `:connection-uri` (presumably containing
  private_key_file) is used."
  [spec details]
  (if (and (string? (not-empty (:connection-uri spec)))
           (string? (not-empty (:role details)))
           (not (contains? (connection-str->parameters (:connection-uri spec)) "ROLE")))
    (let [role-opts-str (sql-jdbc.common/additional-opts->string :url {:role (codec/url-encode (:role details))})]
      (-> spec
          (update :connection-uri sql-jdbc.common/conn-str-with-additional-opts :url role-opts-str)))
    spec))

(defmethod driver/db-details-to-test-and-migrate :snowflake
  [_ {:keys [password private-key-id private-key-value private-key-path
             use-password private-key-options
             auth-mode wif-token wif-token-file-path
             oauth-client-id oauth-client-secret oauth-token-request-url]
      :as details}]
  ;; Private-key fields are counted independently because Metabase's history has left DBs with more
  ;; than one populated at once (legacy `-value` plus a persisted `-id`, etc.) — the migrate flow
  ;; tries each. WIF and oauth-client-credentials are newer, have no such legacy state, and have a
  ;; deterministic within-mode shape, so each counts as one signal.
  (let [wif-signal   (or wif-token wif-token-file-path)
        oauth-signal (or oauth-client-id oauth-client-secret oauth-token-request-url)]
    (when-not (= 1 (count (remove nil? [password private-key-id private-key-value private-key-path
                                        wif-signal oauth-signal])))
      (let [wif-details (when wif-signal
                          (-> details
                              (strip-other-mode-credentials "wif")
                              (dissoc :use-password)
                              (assoc :auth-mode "wif")
                              (with-meta {:auth :wif})))
            oauth-details (when oauth-signal
                            (-> details
                                (strip-other-mode-credentials "oauth-client-credentials")
                                (dissoc :use-password)
                                (assoc :auth-mode "oauth-client-credentials")
                                (with-meta {:auth :oauth-client-credentials})))
            password-details (when password
                               (-> details
                                   (strip-other-mode-credentials "password")
                                   ;; Setting private-key-value to nil will delete the secret
                                   (assoc :use-password true :private-key-value nil :auth-mode "password")
                                   ;; Add meta for testing
                                   (with-meta {:auth :password})))
            private-key-path-details (when private-key-path
                                       (-> details
                                           (strip-other-mode-credentials "key-pair")
                                           (dissoc :private-key-value)
                                           (assoc :use-password false :private-key-options "local" :auth-mode "key-pair")
                                           (with-meta {:auth :private-key-path})))
            private-key-value-details (when private-key-value
                                        (-> details
                                            (strip-other-mode-credentials "key-pair")
                                            (dissoc :private-key-path)
                                            (assoc :use-password false :private-key-options "uploaded" :auth-mode "key-pair")
                                            (with-meta {:auth :private-key-value})))
            private-key-id-details (when private-key-id
                                     (-> details
                                         (strip-other-mode-credentials "key-pair")
                                         (dissoc :private-key-value :private-key-path :private-key-options)
                                         (assoc :use-password false :auth-mode "key-pair")
                                         (with-meta {:auth :private-key-id})))]
        (cond-> []
          (and (= "wif" auth-mode) wif-details)
          (conj wif-details)

          (and (= "oauth-client-credentials" auth-mode) oauth-details)
          (conj oauth-details)

          (and use-password password-details)
          (conj password-details)

          (and (= "local" private-key-options) private-key-path-details)
          (conj private-key-path-details)

          private-key-value-details
          (conj private-key-value-details)

          (and (not= "local" private-key-options) private-key-path-details)
          (conj private-key-path-details)

          private-key-id-details
          (conj private-key-id-details)

          (and (not use-password) password-details)
          (conj password-details)

          ;; WIF / oauth as last-resort when their fields are present but auth-mode names a different mode
          (and (not= "wif" auth-mode) wif-details)
          (conj wif-details)

          (and (not= "oauth-client-credentials" auth-mode) oauth-details)
          (conj oauth-details))))))

(defn- normalize-additional-options [additional-options]
  (when-not (str/blank? additional-options)
    (not-empty
     (str/join "&" (remove #(re-matches #"(?i)enablePutGet(=.*)?" %)
                           (str/split additional-options #"&"))))))

;; we used to have schema as a top-level key but it's been gone for a while now
;; but there's no way to remove it; you can only set it in additional-options.
;; so that method needs to take precedence.
(defn- remove-schema-if-in-additional [{:keys [additional-options] :as details}]
  (if (and additional-options (re-find #"schema=" additional-options))
    (dissoc details :schema)
    details))

(defn- infer-auth-mode
  "Returns \"password\" or \"key-pair\" implied by the auth-related keys in `details`,
  or nil when none are present."
  [{:keys [password use-password private-key-id private-key-path private-key-value]}]
  (cond
    (and (true? use-password) password)                    "password"
    (false? use-password)                                  "key-pair"
    (or private-key-id private-key-path private-key-value) "key-pair"
    password                                               "password"))

(defn- resolve-credentials
  "Return `details` with Metabase-side auth fields replaced by the Snowflake JDBC credential
  properties of the mode selected by `:auth-mode`, falling back to inference when `:auth-mode`
  is absent."
  [{:keys [auth-mode] :as details}]
  (let [mode (or (#{"wif" "password" "key-pair" "oauth-client-credentials"} auth-mode)
                 (infer-auth-mode details)
                 "key-pair")]
    (merge (strip-metabase-auth-keys details)
           (case mode
             "wif"                      (wif-jdbc-properties details)
             "oauth-client-credentials" (oauth-client-credentials-jdbc-properties details)
             "password"                 (password-jdbc-properties details)
             "key-pair"                 (key-pair-jdbc-properties details)))))

(defmethod sql-jdbc.conn/connection-details->spec :snowflake
  [_ {:keys [account additional-options host use-hostname], :as details}]
  (when (get "week_start" (sql-jdbc.common/additional-options->map additional-options :url))
    (log/warn (str "You should not set WEEK_START in Snowflake connection options; this might lead to incorrect "
                   "results. Set the Start of Week Setting instead.")))
  (let [upcase-not-nil (fn [s] (when s (u/upper-case-en s)))]
    ;; it appears to be the case that their JDBC driver ignores `db` -- see my bug report at
    ;; https://support.snowflake.net/s/question/0D50Z00008WTOMCSA5/
    (-> (merge {:classname                                  "net.snowflake.client.api.driver.SnowflakeDriver"
                :subprotocol                                "snowflake"
                :client_metadata_request_use_connection_ctx true
                :ssl                                        true
                ;; keep open connections open indefinitely instead of closing them. See #9674 and
                ;; https://docs.snowflake.net/manuals/sql-reference/parameters.html#client-session-keep-alive
                :client_session_keep_alive                  true
                ;; identify this connection as coming from Metabase for easier monitoring in Snowflake
                :application                                "Metabase_Metabase"
                ;; other SESSION parameters
                ;; not 100% sure why we need to do this but if we don't set the connection to UTC our report timezone
                ;; stuff doesn't work, even though we ultimately override this when we set the session timezone
                :timezone                                   "UTC"
                ;; tell Snowflake to use the same start of week that we have set for the
                ;; [[metabase.lib-be.core/start-of-week]] Setting.
                :week_start                                 (start-of-week-setting->snowflake-offset)}
               (-> details
                   ;; see https://github.com/metabase/metabase/issues/22133
                   (update :subname (fn [subname]
                                      (if subname
                                        subname
                                        (let [base-url (if (and use-hostname (string? host) (not (str/blank? host)))
                                                         (cond-> host
                                                           (not= (last host) \/) (str "/"))
                                                         (str account ".snowflakecomputing.com/"))]
                                          (str "//" base-url)))))
                   ;; original version of the Snowflake driver incorrectly used `dbname` in the details fields instead
                   ;; of `db`. If we run across `dbname` without a `db`, correct our behavior
                   (as-> dtls (if (contains? dtls :db)
                                (dissoc dtls :dbname)
                                (set/rename-keys dtls {:dbname :db})))
                   ;; see https://github.com/metabase/metabase/issues/27856
                   (update :db quote-name)
                   ;; see https://github.com/metabase/metabase/issues/9511
                   (update :warehouse upcase-not-nil)
                   (m/update-existing :schema upcase-not-nil)
                   (remove-schema-if-in-additional)
                   resolve-credentials
                   (dissoc :host :port :timezone :auth-mode)))
        (sql-jdbc.common/handle-additional-options (update details
                                                           :additional-options normalize-additional-options))
        ;; Role is not respected when used as connection property if connection string is present with private key
        ;; file. Hence it is moved to connection url. https://github.com/metabase/metabase/issues/43600
        (maybe-add-role-to-spec-url details)
        ;; `PUT` and `GET` move files between the Metabase host and a stage. Details are merged into the spec above, and
        ;; the client reads property names case-insensitively, so a detail key such as `Enableputget` would otherwise
        ;; sit beside ours and, depending on hash order, win.
        (as-> spec (m/remove-keys #(= "enableputget" (u/lower-case-en (str/trim (name %)))) spec))
        (assoc :enablePutGet "false"))))

(mu/defn- database-type->base-type
  [database-type :- string?
   jdbc-type     :- [:maybe int?]]
  (case database-type
    "BIGINT"           :type/BigInteger
    "BINARY"           :type/*
    "BOOLEAN"          :type/Boolean
    "BYTEINT"          :type/Integer
    "CHAR"             :type/Text
    "CHARACTER"        :type/Text
    "DECIMAL"          :type/Decimal
    "DOUBLE PRECISION" :type/Float
    "DOUBLE"           :type/Float
    "FLOAT"            :type/Float
    "FLOAT4"           :type/Float
    "FLOAT8"           :type/Float
    "GEOGRAPHY"        :type/SerializedJSON
    "INT"              :type/Integer
    "INTEGER"          :type/Integer
    "NUMBER"           (if (= jdbc-type Types/BIGINT)
                         :type/BigInteger
                         :type/Number)
    "NUMERIC"          :type/Number
    "REAL"             :type/Float
    "SMALLINT"         :type/Integer
    "STRING"           :type/Text
    "TEXT"             :type/Text
    "TINYINT"          :type/Integer
    "VARBINARY"        :type/*
    "VARCHAR"          :type/Text
    "DATE"             :type/Date
    "DATETIME"         :type/DateTime
    "TIME"             :type/Time
    "TIMESTAMP"        :type/DateTime
    ;; This is a weird one. A timestamp with local time zone, stored without time zone but treated as being in the
    ;; Session time zone for filtering purposes etc.
    "TIMESTAMPLTZ"     :type/DateTimeWithTZ
    ;; timestamp with no time zone
    "TIMESTAMPNTZ"     :type/DateTime
    ;; timestamp with time zone normalized to UTC, similar to Postgres
    "TIMESTAMPTZ"      :type/DateTimeWithLocalTZ
    ;; `VARIANT` is allowed to be any type. See https://docs.snowflake.com/en/sql-reference/data-types-semistructured
    "VARIANT"          :type/SnowflakeVariant
    ;; Maybe also type *
    "OBJECT"           :type/Dictionary
    "ARRAY"            :type/*
    #_else             :type/*))

(defmethod sql-jdbc.sync/database-type->base-type :snowflake
  [_driver database-type]
  (database-type->base-type (name database-type) nil))

(defmethod sql-jdbc.execute/column-metadata :snowflake
  [driver ^ResultSetMetaData rsmeta]
  (mapv (fn [^Long i]
          (let [col-name     (.getColumnLabel rsmeta i)
                db-type-name (sql-jdbc.execute/db-type-name driver rsmeta i)
                jdbc-type    (.getColumnType rsmeta i)
                base-type    (database-type->base-type db-type-name jdbc-type)]
            (log/tracef "Column %d '%s' is a %s (JDBC Type = %d) which is mapped to base type %s for driver %s\n"
                        i col-name db-type-name jdbc-type base-type driver)
            {:name          col-name
             :base_type     (or base-type :type/*)
             :database_type db-type-name}))
        (sql-jdbc.execute/column-range rsmeta)))

(defmulti ^:private type->database-type
  "Internal type->database-type multimethod for Snowflake that dispatches on type."
  {:arglists '([type])}
  identity)

(defmethod type->database-type :type/Array [_] [:ARRAY])
(defmethod type->database-type :type/Boolean [_] [:BOOLEAN])
(defmethod type->database-type :type/Date [_] [:DATE])
(defmethod type->database-type :type/DateTime [_] [:DATETIME])
(defmethod type->database-type :type/DateTimeWithLocalTZ [_] [:TIMESTAMPTZ])
(defmethod type->database-type :type/DateTimeWithTZ [_] [:TIMESTAMPLTZ])
(defmethod type->database-type :type/Decimal [_] [:DECIMAL])
(defmethod type->database-type :type/Float [_] [:DOUBLE])
(defmethod type->database-type :type/Number [_] [:BIGINT])
(defmethod type->database-type :type/BigInteger [_] [:BIGINT])
(defmethod type->database-type :type/Integer [_] [:INTEGER])
(defmethod type->database-type :type/Text [_] [:TEXT])
(defmethod type->database-type :type/Time [_] [:TIME])

(defmethod driver/type->database-type :snowflake
  [_driver base-type]
  (type->database-type base-type))

(defmethod driver/upload-type->database-type :snowflake
  [_driver upload-type]
  (case upload-type
    :metabase.upload/varchar-255              [[:varchar 255]]
    :metabase.upload/text                     [:text]
    :metabase.upload/int                      [:bigint]
    ;; `_mb_row_id` must follow insertion order, but the default `NOORDER` allocates ids from per-cluster
    ;; ranges, leaving gaps or even out-of-order values between inserts. `ORDER` fixes that by serializing
    ;; id generation -- an acceptable cost, since uploads insert from a single connection.
    :metabase.upload/auto-incrementing-int-pk [:number [:identity 1 1] :order]
    :metabase.upload/float                    [:double]
    :metabase.upload/boolean                  [:boolean]
    :metabase.upload/date                     [:date]
    :metabase.upload/datetime                 [:timestamp_ntz]
    :metabase.upload/offset-datetime          [:timestamp_tz]))

;; Snowflake's JDBC driver cannot bind `java.time` values: `setObject` handles temporal binds only via the
;; legacy `java.sql.Date`/`Time`/`Timestamp` classes, and throws on anything else.
;;
;; Converting through those legacy classes is no better: `setTimestamp` binds nanos-since-epoch as
;; `TIMESTAMP_LTZ` computed in the JVM default zone, while the session runs with `TIMEZONE=UTC`
;; (see [[connection-details->spec]]), so wall-clock times would shift whenever the JVM zone isn't UTC.
;;
;; String binds sidestep both problems: Snowflake parses them server-side into the column's type, independent
;; of any timezone. Nine fractional digits keep full nanosecond precision -- the CSV parser accepts arbitrary
;; sub-second precision and Snowflake timestamps store up to 9 digits.
(defn- temporal-bind->string
  "Convert a temporal upload value to a string bind that Snowflake will coerce to the column type.
  Non-temporal values pass through unchanged."
  [v]
  (condp instance? v
    LocalDate      (u.date/format v)
    LocalDateTime  (u.date/format "yyyy-MM-dd HH:mm:ss.SSSSSSSSS" v)
    OffsetDateTime (u.date/format "yyyy-MM-dd HH:mm:ss.SSSSSSSSS xx" v)
    v))

(defmethod driver/insert-into! :snowflake
  [driver db-id table-name column-names values]
  ;; Snowflake's fast bulk path (`PUT` + `COPY INTO` from a stage) is unavailable because Metabase's
  ;; Snowflake connections set `enablePutGet=false`, so use the generic multi-row `INSERT`.
  ((get-method driver/insert-into! :sql-jdbc)
   driver db-id table-name column-names
   (map #(mapv temporal-bind->string %) values)))

(defmethod driver/add-columns! :snowflake
  [driver db-id table-name column-definitions & args]
  ;; Snowflake doesn't support adding multiple columns in one statement, so add them one at a time
  (let [add-column! (get-method driver/add-columns! :sql-jdbc)]
    (perf/run! (fn [[column definition]] (apply add-column! driver db-id table-name {column definition} args))
               column-definitions)))

(defmethod driver/allowed-promotions :snowflake
  [_driver]
  ;; Snowflake's `ALTER COLUMN` can widen a type (e.g. VARCHAR length, NUMBER precision) but never convert
  ;; to a different one, so no promotions are possible
  {})

(defmethod sql.qp/unix-timestamp->honeysql [:snowflake :seconds]      [_ _ expr] [:to_timestamp_tz expr])
(defmethod sql.qp/unix-timestamp->honeysql [:snowflake :milliseconds] [_ _ expr] [:to_timestamp_tz expr 3])
(defmethod sql.qp/unix-timestamp->honeysql [:snowflake :microseconds] [_ _ expr] [:to_timestamp_tz expr 6])

(def ^:private snowflake-date-part-units
  #{:millisecond :second :minute :hour :day :week :month :quarter :year})

(defn- snowflake-date-part [unit]
  (when-not (contains? snowflake-date-part-units unit)
    (throw (ex-info (str "Invalid temporal unit: " (pr-str unit)) {:unit unit})))
  (name unit))

(defmethod sql.qp/add-interval-honeysql-form :snowflake
  [_driver hsql-form amount unit]
  ;; return type is always the same as expr type, unless expr is a DATE and you're adding something not in a DATE e.g.
  ;; `:seconds`, in which case it returns `timestamp_ntz`. See
  ;; https://docs.snowflake.com/en/sql-reference/functions/dateadd
  (let [db-type     (h2x/database-type hsql-form)
        return-type (if (and (= db-type "date")
                             (not (contains? driver-api/date-bucketing-units unit)))
                      "timestamp_ntz"
                      db-type)]
    (-> [:dateadd
         [:raw (snowflake-date-part unit)]
         [:inline (int amount)]
         hsql-form]
        (h2x/with-database-type-info return-type))))

(defn- in-report-timezone
  "Convert timestamps with time zones (`timestamp_tz`) to timestamps that should be interpreted in the session
  timezone (`timestamp_ltz`) so various datetime extraction and truncation operations work as expected."
  [expr]
  (let [report-timezone (driver-api/report-timezone-id-if-supported)]
    (if (and report-timezone
             (h2x/database-or-effective-type-isa? expr "timestamptz" :type/DateTimeWithLocalTZ))
      [:to_timestamp_ltz expr]
      expr)))

(defn- extract
  [unit expr]
  (-> [:date_part (h2x/literal unit) (in-report-timezone expr)]
      (h2x/with-database-type-info "integer")))

(defn- date-trunc
  [unit expr]
  (let [[acceptable-types effective-supertype]
        (case unit
          (:millisecond :second :minute :hour) [#{"time" "timestampltz" "timestampntz" "timestamptz"} :type/Temporal]
          (:day :week :month :quarter :year)   [#{"date" "timestampltz" "timestampntz" "timestamptz"} :type/HasDate])
        expr (h2x/cast-unless-type-in "timestampntz" acceptable-types effective-supertype expr)]
    (-> [:date_trunc (h2x/literal unit) (in-report-timezone expr)]
        (h2x/with-database-type-info (h2x/database-type expr)))))

(defmethod sql.qp/date [:snowflake :default]         [_ _ expr] expr)
(defmethod sql.qp/date [:snowflake :minute]          [_ _ expr] (date-trunc :minute expr))
(defmethod sql.qp/date [:snowflake :minute-of-hour]  [_ _ expr] (extract :minute expr))
(defmethod sql.qp/date [:snowflake :hour]            [_ _ expr] (date-trunc :hour expr))
(defmethod sql.qp/date [:snowflake :hour-of-day]     [_ _ expr] (extract :hour expr))
(defmethod sql.qp/date [:snowflake :day-of-month]    [_ _ expr] (extract :day expr))
(defmethod sql.qp/date [:snowflake :day-of-year]     [_ _ expr] (extract :dayofyear expr))
(defmethod sql.qp/date [:snowflake :month]           [_ _ expr] (date-trunc :month expr))
(defmethod sql.qp/date [:snowflake :month-of-year]   [_ _ expr] (extract :month expr))
(defmethod sql.qp/date [:snowflake :quarter]         [_ _ expr] (date-trunc :quarter expr))
(defmethod sql.qp/date [:snowflake :quarter-of-year] [_ _ expr] (extract :quarter expr))
(defmethod sql.qp/date [:snowflake :year]            [_ _ expr] (date-trunc :year expr))
(defmethod sql.qp/date [:snowflake :year-of-era]     [_ _ expr] (extract :year expr))

(defmethod sql.qp/date [:snowflake :day]
  [_driver _unit expr]
  (if (= (h2x/database-type expr) "date")
    expr
    (-> [:to_date [:to_timestamp_ltz expr]]
        (h2x/with-database-type-info "date"))))

;; these don't need to be adjusted for start of week, since we're Setting the WEEK_START connection parameter
(defmethod sql.qp/date [:snowflake :week]
  [_driver _unit expr]
  (date-trunc :week expr))

(defmethod sql.qp/date [:snowflake :week-of-year-iso]
  [_ _ expr]
  (extract :weekiso expr))

(defmethod sql.qp/date [:snowflake :week-of-year-us]
  [driver _ expr]
  ;; TODO: probably not hard to figure this out
  ;; we don't support it at the moment because the implementation in (defmethod date [:sql :week-of-year-us])
  ;; relies on the ability to dynamicall change `start-of-week` setting, but with snowflake we set the
  ;; start-of-week in connection session instead of manipulate in MBQL
  ;;
  ;; TODO -- what about the `weekofyear()` or `week()` functions in Snowflake? Would that do what we want?
  ;; https://docs.snowflake.com/en/sql-reference/functions/year
  (throw (ex-info (tru "Snowflake doesn''t support extract us week")
                  {:driver driver
                   :form   expr
                   :type   driver-api/qp.error-type.invalid-query})))

(defmethod sql.qp/date [:snowflake :day-of-week]
  [_driver _unit expr]
  (extract :dayofweek expr))

(defmethod sql.qp/date [:snowflake :day-of-week-iso]
  [_driver _unit expr]
  (extract :dayofweekiso expr))

(defn- time-zoned-datediff
  "Same as snowflake's `datediff` but converts the args to the results time zone
   before calculating date boundaries. This is needed when an argument could be of
   timestamptz type and the unit is day, week, month, quarter or year."
  [unit x y]
  (let [x (if (h2x/is-of-type? x "timestamptz")
            [:convert_timezone (driver-api/results-timezone-id) x]
            x)
        y (if (h2x/is-of-type? y "timestamptz")
            [:convert_timezone (driver-api/results-timezone-id) y]
            y)]
    [:datediff [:raw (snowflake-date-part unit)] x y]))

(defn- time-zoned-extract
  "Same as `extract` but converts the arg to the results time zone if it's a timestamptz."
  [unit x]
  (let [x (if (h2x/is-of-type? x "timestamptz")
            [:convert_timezone (driver-api/results-timezone-id) x]
            x)]
    (extract unit x)))

(defn- sub-day-datediff
  "Same as snowflake's `datediff`, but accurate to the millisecond for sub-day units."
  [unit x y]
  (let [milliseconds [:datediff [:raw "milliseconds"] x y]]
    ;; milliseconds needs to be cast to float because division rounds incorrectly with large integers
    [:trunc (h2x// (h2x/cast :float milliseconds)
                   (case unit :hour 3600000 :minute 60000 :second 1000))]))

(defmethod sql.qp/datetime-diff [:snowflake :year]
  [driver _unit x y]
  [:trunc (h2x// (sql.qp/datetime-diff driver :month x y) 12)])

(defmethod sql.qp/datetime-diff [:snowflake :quarter]
  [driver _unit x y]
  [:trunc (h2x// (sql.qp/datetime-diff driver :month x y) 3)])

(defmethod sql.qp/datetime-diff [:snowflake :month]
  [_driver _unit x y]
  (h2x/+ (time-zoned-datediff :month x y)
         ;; datediff counts month boundaries not whole months, so we need to adjust
         ;; if x<y but x>y in the month calendar then subtract one month
         ;; if x>y but x<y in the month calendar then add one month
         [:case
          [:and
           [:< x y]
           [:> (time-zoned-extract :day x) (time-zoned-extract :day y)]]
          -1
          [:and
           [:> x y]
           [:< (time-zoned-extract :day x) (time-zoned-extract :day y)]]
          1
          :else
          0]))

(defmethod sql.qp/datetime-diff [:snowflake :week]
  [_driver _unit x y]
  [:trunc (h2x// (time-zoned-datediff :day x y) 7)])

(defmethod sql.qp/datetime-diff [:snowflake :day]
  [_driver _unit x y]
  (time-zoned-datediff :day x y))

(defmethod sql.qp/datetime-diff [:snowflake :hour] [_driver _unit x y] (sub-day-datediff :hour x y))
(defmethod sql.qp/datetime-diff [:snowflake :minute] [_driver _unit x y] (sub-day-datediff :minute x y))
(defmethod sql.qp/datetime-diff [:snowflake :second] [_driver _unit x y] (sub-day-datediff :second x y))

(defmethod sql.qp/cast-temporal-string [:snowflake :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _coercion-strategy expr]
  (h2x/with-database-type-info [:to_timestamp expr (h2x/literal "YYYYMMDDHH24MISS")] "timestamp"))

(defmethod sql.qp/->honeysql [:snowflake :regex-match-first]
  [driver [_ _opts arg pattern]]
  [:regexp_substr (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver pattern)])

(defmethod sql.qp/->honeysql [:snowflake :median]
  [driver [_ opts arg]]
  (sql.qp/->honeysql driver [:percentile opts arg 0.5]))

(defmethod sql.qp/->honeysql [:snowflake :split-part]
  [driver [_ _opts text divider position]]
  (let [position (sql.qp/->honeysql driver position)]
    [:case
     [:< position 1]
     ""
     :else
     [:split_part (sql.qp/->honeysql driver text) (sql.qp/->honeysql driver divider) position]]))

(defmethod sql.qp/->honeysql [:snowflake :text]
  [driver [_ _opts value]]
  [:to_char (sql.qp/->honeysql driver value)])

(defmethod sql.qp/->honeysql [:snowflake :collate]
  [driver [_ _opts arg collation]]
  [:collate (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver collation)])

(defn- db-name
  "As mentioned above, old versions of the Snowflake driver used `details.dbname` to specify the physical database, but
  tests (and Snowflake itself) expected `details.db`. This has since been fixed, but for legacy support we'll still
  accept either. Throw an Exception if neither key can be found."
  {:arglists '([database])}
  [database]
  (let [details (driver.conn/effective-details database)]
    (or (m/find-first (every-pred string? (complement str/blank?))
                      ((juxt :db :dbname) details))
        (throw (Exception. (tru "Invalid Snowflake connection details: missing DB name."))))))

(defn- query-db-name []
  ;; the store is always initialized when running QP queries; for some stuff like the test extensions DDL statements
  ;; it won't be, *but* they should already be qualified by database name anyway
  (when (driver-api/initialized?)
    (db-name (driver-api/database (driver-api/metadata-provider)))))

;; unless we're currently using a table alias, we need to prepend Table and Field identifiers with the DB name for the
;; query
;;
;; Table & Field identifiers (usually) need to be qualified with the current database name; this needs to be part of the
;; table e.g.
;;
;;    "table"."field" -> "database"."table"."field"

;; This takes care of Table identifiers. We handle Field identifiers in the [[sql.qp/->honeysql]] method for `[:sql
;; :field]` below.
(defn- qualify-identifier [[_identifier identifier-type components, :as identifier]]
  {:pre [(h2x/identifier? identifier)]}
  (apply h2x/identifier identifier-type components))

(defmethod sql.qp/->honeysql [:snowflake ::h2x/identifier]
  [_driver [_identifier identifier-type :as identifier]]
  (let [qualify? (and (seq (query-db-name))
                      (= identifier-type :table))]
    (cond-> identifier
      qualify? qualify-identifier)))

;;; TODO -- I don't think these actually ever get qualified since the parent method returns things wrapped
;;; in [[h2x/with-database-type-info]] thus nothing will ever be an identifier.
(defmethod sql.qp/->honeysql [:snowflake :field]
  [driver [_ opts _ :as field-clause]]
  (let [source-table (get opts driver-api/qp.add.source-table)
        parent-method (get-method sql.qp/->honeysql [:sql :field])
        qualify?      (and
                       ;; `query-db-name` is not currently set, e.g. because we're generating DDL statements for tests
                       (seq (query-db-name))
                       ;; Only Qualify Field identifiers that are qualified by a Table. (e.g. don't qualify stuff
                       ;; inside `CREATE TABLE` DDL statements)
                       (integer? source-table))
        identifier (parent-method driver field-clause)]
    (cond-> identifier
      (and qualify? (h2x/identifier? identifier))
      qualify-identifier)))

(defmethod sql.qp/->honeysql [:snowflake :time]
  [driver [_ _opts value _unit]]
  (h2x/->time (sql.qp/->honeysql driver value)))

(defmethod sql.qp/->honeysql [:snowflake :convert-timezone]
  [driver [_ _opts arg target-timezone source-timezone]]
  (let [hsql-form    (sql.qp/->honeysql driver arg)
        timestamptz? (or (sql.qp.u/field-with-tz? arg)
                         (h2x/is-of-type? hsql-form "timestamptz"))]
    (sql.u/validate-convert-timezone-args timestamptz? target-timezone source-timezone)
    (-> (if timestamptz?
          [:to_timestamp_ntz
           [:convert_timezone (sql.qp/->honeysql driver target-timezone) hsql-form]]
          [:to_timestamp_ntz
           [:convert_timezone (sql.qp/->honeysql driver (or source-timezone (driver-api/results-timezone-id)))
            (sql.qp/->honeysql driver target-timezone) hsql-form]])
        (h2x/with-database-type-info "timestampntz"))))

(defmethod sql.qp/->honeysql [:snowflake :relative-datetime]
  [driver [_ _opts amount unit]]
  (driver-api/maybe-cacheable-relative-datetime-honeysql
   driver unit amount
   sql.qp/*parent-honeysql-col-type-info*))

(defmethod sql.qp/->honeysql [:snowflake LocalDate]
  [_driver t]
  (-> [:raw (format "'%s'::date" (u.date/format t))]
      (h2x/with-database-type-info "date")))

(defmethod sql.qp/->honeysql [:snowflake LocalTime]
  [_driver t]
  (-> [:raw (format "'%s'::time" (u.date/format "HH:mm:ss.SSS" t))]
      (h2x/with-database-type-info "time")))

;;; Snowflake doesn't have `timetz`, so just convert to an equivalent local time.
(defmethod sql.qp/->honeysql [:snowflake OffsetTime]
  [driver t]
  (sql.qp/->honeysql driver (t/local-time (t/with-offset-same-instant t (t/zone-offset 0)))))

(defmethod sql.qp/->honeysql [:snowflake LocalDateTime]
  [_driver t]
  (-> [:raw (format "'%s'::timestamp_ntz" (u.date/format "yyyy-MM-dd HH:mm:ss.SSS" t))]
      (h2x/with-database-type-info "timestampntz")))

(defmethod sql.qp/->honeysql [:snowflake OffsetDateTime]
  [_driver t]
  (-> [:raw (format "'%s'::timestamp_tz" (u.date/format "yyyy-MM-dd HH:mm:ss.SSS xx" t))]
      (h2x/with-database-type-info "timestamptz")))

(defmethod sql.qp/->honeysql [:snowflake ZonedDateTime]
  [driver t]
  (sql.qp/->honeysql driver (t/offset-date-time t)))

;;; Snowflake treats `\` inside a string literal as an escape introducer -- `\'` is an escaped single quote and `\\`
;;; an escaped backslash (https://docs.snowflake.com/en/sql-reference/data-types-text). The generic `[:sql String]`
;;; implementation only doubles the single quotes, which leaves a value containing `\'` (or ending in `\`) free to
;;; terminate the literal one quote early. Snowflake accepts both escape forms, so use `:ansi+backslashes`: doubling
;;; the backslash means it can never escape our closing quote.
(defmethod sql.qp/inline-value [:snowflake String]
  [_driver ^String s]
  (sql.u/quote-literal s :ansi+backslashes))

(defmethod driver/table-rows-seq :snowflake
  [driver database table]
  (driver-api/with-metadata-provider (u/the-id database)
    (let [table-metadata   (driver-api/table (driver-api/metadata-provider) (:id table))
          table-identifier (sql.qp/->honeysql driver table-metadata)
          query            {:select [:*]
                            :from   [[table-identifier]]}]
      (sql-jdbc/query driver database query))))

(defn parse-snowflake-clustering-key
  "Parse a Snowflake `INFORMATION_SCHEMA.TABLES.CLUSTERING_KEY` string such as `LINEAR(col_a, TO_DATE(col_b))` into a
  vector of top-level clustering column or expression strings, or `nil` when blank."
  [raw]
  (when (and (string? raw) (not (str/blank? raw)))
    (let [trimmed  (str/trim raw)
          unwrapped (if-let [[_ inner] (re-matches #"(?is)(?:LINEAR\s*)?\((.*)\)" trimmed)]
                      inner
                      trimmed)
          parts    (loop [chars (seq unwrapped)
                          depth 0
                          in-q? false
                          cur   (StringBuilder.)
                          acc   []]
                     (if-not chars
                       (conj acc (.toString cur))
                       (let [ch (first chars)]
                         (cond
                           (= ch \")
                           (recur (next chars) depth (not in-q?) (.append cur ch) acc)

                           (and (not in-q?) (= ch \())
                           (recur (next chars) (inc depth) in-q? (.append cur ch) acc)

                           (and (not in-q?) (= ch \)))
                           (recur (next chars) (max 0 (dec depth)) in-q? (.append cur ch) acc)

                           (and (not in-q?) (zero? depth) (= ch \,))
                           (recur (next chars) depth in-q? (StringBuilder.) (conj acc (.toString cur)))

                           :else
                           (recur (next chars) depth in-q? (.append cur ch) acc)))))
          cleaned  (->> parts
                        (map (fn [part]
                               (let [s (str/trim part)]
                                 (if (and (>= (count s) 2)
                                          (str/starts-with? s "\"")
                                          (str/ends-with? s "\""))
                                   (subs s 1 (dec (count s)))
                                   s))))
                        (remove str/blank?)
                        vec)]
      (not-empty cleaned))))

(defn merge-snowflake-catalog-info
  "Pure helper merging Snowflake `INFORMATION_SCHEMA.TABLES` and `INFORMATION_SCHEMA.VIEWS` rows onto `tables`."
  [tables info-table-rows info-view-rows]
  (let [tables-by-key (into {}
                            (map (fn [{:keys [table_schema table_name table_type row_count bytes clustering_key last_altered]}]
                                   [[table_schema table_name]
                                    (cond-> {}
                                      (driver.s/normalize-table-type table_type)
                                      (assoc :table_type (driver.s/normalize-table-type table_type))

                                      (some? bytes)
                                      (assoc :estimated_bytes (long bytes))

                                      (some? row_count)
                                      (assoc :estimated_row_count (long row_count))

                                      (parse-snowflake-clustering-key clustering_key)
                                      (assoc :clustering_columns (parse-snowflake-clustering-key clustering_key))

                                      (driver.s/->offset-datetime last_altered)
                                      (assoc :table_last_altered_at (driver.s/->offset-datetime last_altered)))]))
                            info-table-rows)
        views-by-key  (into {}
                            (keep (fn [{:keys [table_schema table_name view_definition]}]
                                    (when-not (str/blank? view_definition)
                                      [[table_schema table_name] (str/trim view_definition)])))
                            info-view-rows)]
    (into #{}
          (map (fn [{:keys [schema name] :as table}]
                 (let [k          [schema name]
                       extra      (get tables-by-key k)
                       view-def   (get views-by-key k)
                       merged-row (cond-> table
                                    (:table_type extra)            (assoc :table_type (:table_type extra))
                                    (some? (:estimated_bytes extra)) (assoc :estimated_bytes (:estimated_bytes extra))
                                    (and (nil? (:estimated_row_count table))
                                         (some? (:estimated_row_count extra)))
                                    (assoc :estimated_row_count (:estimated_row_count extra))
                                    (:clustering_columns extra)    (assoc :clustering_columns (:clustering_columns extra))
                                    (:table_last_altered_at extra) (assoc :table_last_altered_at (:table_last_altered_at extra))
                                    view-def                       (assoc :view_definition view-def))]
                   merged-row)))
          tables)))

(defn- fetch-snowflake-catalog-rows
  [^Connection conn ^String db-name schemas]
  (if (or (str/blank? db-name) (empty? schemas))
    [[] []]
    (let [quoted-db    (quote-schema db-name)
          placeholders (str/join ", " (repeat (count schemas) "?"))
          schema-vec   (vec schemas)
          table-rows   (try
                         (jdbc/query {:connection conn}
                                     (into [(format (str "SELECT table_schema, table_name, table_type, row_count, bytes,"
                                                         " clustering_key, last_altered"
                                                         " FROM %s.information_schema.tables"
                                                         " WHERE table_schema IN (%s)")
                                                    quoted-db placeholders)]
                                           schema-vec))
                         (catch Throwable e
                           (log/debugf e "Could not read Snowflake INFORMATION_SCHEMA.TABLES for %s" db-name)
                           []))
          view-rows    (try
                         (jdbc/query {:connection conn}
                                     (into [(format (str "SELECT table_schema, table_name, view_definition"
                                                         " FROM %s.information_schema.views"
                                                         " WHERE table_schema IN (%s)")
                                                    quoted-db placeholders)]
                                           schema-vec))
                         (catch Throwable e
                           (log/debugf e "Could not read Snowflake INFORMATION_SCHEMA.VIEWS for %s" db-name)
                           []))]
      [table-rows view-rows])))

(defn- parse-snowflake-rely
  [v]
  (cond
    (boolean? v) v
    (string? v)  (case (u/lower-case-en (str/trim v))
                   "true"  true
                   "false" false
                   nil)
    :else        nil))

(defn snowflake-show-keys->constraints
  "Pure helper converting Snowflake `SHOW PRIMARY KEYS`, `SHOW UNIQUE KEYS`, and `SHOW IMPORTED KEYS` rows into
  `::sync.schema/table-constraint-entry` maps. Snowflake table constraints are informational (`:is-enforced false`) and
  carry an optional `:is-rely` optimizer hint."
  [pk-rows uk-rows fk-rows]
  (let [key-seq      (fn [row] (long (or (:key_sequence row) 0)))
        group-uk-pk  (fn [constraint-type rows]
                       (->> rows
                            (filter #(and (not (str/blank? (:table_name %)))
                                          (not (str/blank? (:column_name %)))))
                            (group-by (juxt :schema_name :table_name :constraint_name))
                            (map (fn [[[schema table cname] grp]]
                                   (let [ordered (sort-by key-seq grp)
                                         rely    (parse-snowflake-rely (:rely (first ordered)))]
                                     (cond-> {:table-schema    (not-empty schema)
                                              :table-name      table
                                              :constraint-type constraint-type
                                              :columns         (into [] (map :column_name) ordered)
                                              :is-enforced     false}
                                       (not (str/blank? cname)) (assoc :name cname)
                                       (some? rely)             (assoc :is-rely rely)))))))
        grouped-fks  (->> fk-rows
                          (filter #(and (not (str/blank? (:fk_table_name %)))
                                        (not (str/blank? (:fk_column_name %)))
                                        (not (str/blank? (:pk_table_name %)))
                                        (not (str/blank? (:pk_column_name %)))))
                          (group-by (juxt :fk_schema_name :fk_table_name :fk_name))
                          (map (fn [[[fk-schema fk-table fk-name] grp]]
                                 (let [ordered   (sort-by key-seq grp)
                                       first-row (first ordered)
                                       rely      (parse-snowflake-rely (:rely first-row))]
                                   (cond-> {:table-schema    (not-empty fk-schema)
                                            :table-name      fk-table
                                            :constraint-type "foreign_key"
                                            :columns         (into [] (map :fk_column_name) ordered)
                                            :target-schema   (not-empty (:pk_schema_name first-row))
                                            :target-table    (:pk_table_name first-row)
                                            :target-columns  (into [] (map :pk_column_name) ordered)
                                            :is-enforced     false}
                                     (not (str/blank? fk-name)) (assoc :name fk-name)
                                     (some? rely)               (assoc :is-rely rely))))))]
    (vec (concat (group-uk-pk "primary_key" pk-rows)
                 (group-uk-pk "unique" uk-rows)
                 grouped-fks))))

(defmethod driver/describe-table-constraints :snowflake
  [driver database & {:keys [schema-names table-names]}]
  (let [db-nm        (db-name database)
        schema-allow (when (some? schema-names) (set schema-names))
        table-allow  (when (some? table-names) (set table-names))]
    (when-not (str/blank? db-nm)
      (sql-jdbc.execute/do-with-connection-with-options
       driver
       database
       nil
       (fn [^Connection conn]
         (let [quoted-db (quote-schema db-nm)
               run-show  (fn [sql]
                           (try
                             (jdbc/query {:connection conn} [sql])
                             (catch Throwable e
                               (log/debugf e "Could not run Snowflake constraint introspection query: %s" sql)
                               [])))
               pk-rows   (run-show (format "SHOW PRIMARY KEYS IN DATABASE %s" quoted-db))
               uk-rows   (run-show (format "SHOW UNIQUE KEYS IN DATABASE %s" quoted-db))
               fk-rows   (run-show (format "SHOW IMPORTED KEYS IN DATABASE %s" quoted-db))]
           (->> (snowflake-show-keys->constraints pk-rows uk-rows fk-rows)
                (filter (fn [{:keys [table-schema table-name]}]
                          (and (or (nil? schema-allow) (contains? schema-allow table-schema))
                               (or (nil? table-allow) (contains? table-allow table-name)))))
                vec)))))))

(defmethod driver/describe-database* :snowflake
  [driver database]
  (let [db-name          (db-name database)
        excluded-schemas (set (sql-jdbc.sync/excluded-schemas driver))]
    (driver-api/with-metadata-provider (u/the-id database)
      (let [schema-patterns (driver.s/db-details->schema-filter-patterns "schema-filters" database)
            [inclusion-patterns exclusion-patterns] schema-patterns]
        (sql-jdbc.execute/do-with-connection-with-options
         driver
         database
         nil
         ;; you know what, if we really wanted to make this efficient we would do
         ;;
         ;;    SHOW SCHEMAS IN DATABASE <db>
         ;;
         ;; first, and filter out the ones we're not interested in, and THEN do
         ;;
         ;;    SHOW OBJECTS IN SCHEMA <schema>
         ;;
         ;; for each of the schemas we wanted to sync. Right now we're fetching EVERY table, including ones from schemas
         ;; we aren't interested in.
         (fn [^Connection conn]
           (let [base-tables (into #{}
                                   (comp (filter (fn [{schema :schema table-name :name}]
                                                   (and (not (contains? excluded-schemas schema))
                                                        (sql-jdbc.describe-database/include-schema-logging-exclusion inclusion-patterns
                                                                                                                     exclusion-patterns
                                                                                                                     schema)
                                                        (sql-jdbc.sync/have-select-privilege? driver conn schema table-name))))
                                         (map driver.s/with-normalized-table-type))
                                   ;; The Snowflake JDBC drivers is dumb and broken, it will narrow the results to the current
                                   ;; session schema pass in `nil` for `schema-or-nil` to `getTables()`... `%` seems to fix it.
                                   ;; See [[metabase.driver.snowflake/describe-database-default-schema-test]] and
                                   ;; https://metaboat.slack.com/archives/C04DN5VRQM6/p1706220295862639?thread_ts=1706156558.940489&cid=C04DN5VRQM6
                                   ;; for more info.
                                   (vec (sql-jdbc.sync.interface/db-tables driver (.getMetaData conn) "%" db-name)))
                 schemas     (into #{} (keep :schema) base-tables)
                 [table-rows view-rows] (fetch-snowflake-catalog-rows conn db-name schemas)]
             {:tables (merge-snowflake-catalog-info base-tables table-rows view-rows)})))))))

(defn- fallback-fields-metadata
  "When JDBC DatabaseMetaData.getColumns() fails (e.g. due to unsupported column types like UUID),
  fall back to using SELECT * to get field metadata from ResultSetMetaData."
  [driver ^java.sql.Connection conn table ^String db-name-or-nil]
  (let [{:keys [schema name]} table
        [sql & params] (sql-jdbc.sync.interface/fallback-metadata-query driver db-name-or-nil schema name)]
    (with-open [stmt (sql-jdbc.sync.common/prepare-statement driver conn sql params)
                rs   (.executeQuery stmt)]
      (let [rsmeta (.getMetaData rs)]
        (into #{}
              (sql-jdbc.describe-table/describe-table-fields-xf driver table)
              (for [i (range 1 (inc (.getColumnCount rsmeta)))]
                {:name                       (.getColumnName rsmeta (int i))
                 :database-type              (.getColumnTypeName rsmeta (int i))
                 :database-is-auto-increment (.isAutoIncrement rsmeta (int i))}))))))

(defmethod sql-jdbc.sync/describe-table-fields :snowflake
  [driver conn table database]
  ;; The default implementation of [[sql-jdbc.sync/describe-table-fields]] doesn't use both Database Type (`NUMBER`)
  ;; and JDBC Type (`Types/BIGINT`) to determine base type, so update the ones from the default implementation using
  ;; our own logic.
  (letfn [(fix-base-type [col]
            (assoc col :base-type (database-type->base-type (:database-type col) (:jdbc-type col))))]
    (try
      (mapv fix-base-type
            ((get-method sql-jdbc.sync/describe-table-fields :sql-jdbc) driver conn table database))
      (catch Exception e
        ;; The Snowflake JDBC driver may throw for unsupported column types (e.g. UUID) during
        ;; DatabaseMetaData.getColumns() iteration. Fall back to SELECT * metadata which doesn't
        ;; hit the same code path. See #71595.
        (log/warnf "Error reading JDBC metadata for table %s, falling back to SELECT * metadata: %s" (:name table) (ex-message e))
        (mapv fix-base-type
              (fallback-fields-metadata driver conn table database))))))

(defmethod driver/describe-table :snowflake
  [driver database table]
  (sql-jdbc.execute/do-with-connection-with-options
   driver
   database
   nil
   (fn [^Connection conn]
     (->> (assoc (select-keys table [:name :schema])
                 :fields (sql-jdbc.sync/describe-table-fields driver conn table (db-name database)))
          ;; find PKs and mark them
          (sql-jdbc.sync/add-table-pks driver conn (db-name database))))))

(defn- escape-name-for-metadata [entity-name]
  (when entity-name
    (str/replace entity-name "_" "\\_")))

(defmethod driver/escape-entity-name-for-metadata :snowflake
  [_ entity-name]
  (escape-name-for-metadata entity-name))

(defn- show-dynamic-tables-sql
  "Takes raw, unescaped names. Only the LIKE argument is a pattern, where `_` is a wildcard; the IN SCHEMA
  names are plain identifiers and must not be escaped (#78541)."
  [db-name schema-name table-name]
  (format "SHOW DYNAMIC TABLES LIKE '%s' IN SCHEMA %s.%s;"
          (escape-name-for-metadata table-name) (quote-schema db-name) (quote-schema schema-name)))

(mu/defn- dynamic-table?
  "Check if the table is a dynamic table. Takes raw, unescaped names.

  You can't rely on :table_type from INFORMATION_SCHEMA.TABLES or :type from getTables because in
  both cases it returns `Table` for dynamic tables."
  [^Connection conn    :- (lib.schema.common/instance-of-class Connection)
   ^String db-name     :- :string
   ^String schema-name :- :string
   ^String table-name  :- :string]
  (try
    ;; there is another way of checking this by using SHOW TABLES command and check `is_dynamic` column.
    ;; But this column is not documented on https://docs.snowflake.com/en/sql-reference/sql/show-tables (2024/05/07),
    ;; So we avoid using it here.
    (-> (jdbc/query {:connection conn} [(show-dynamic-tables-sql db-name schema-name table-name)])
        first
        some?)
    (catch SnowflakeSQLException e
      ;; query will fail if schema doesn't exist. This runs once per table, so skip the stack trace.
      (log/warnf "Failed to check if table %s.%s.%s is dynamic: %s"
                 db-name schema-name table-name (ex-message e))
      false)))

(defn- table->db-name
  [table]
  (driver-api/with-metadata-provider (:db_id table)
    (-> (driver-api/metadata-provider)
        driver-api/database
        db-name)))

;; The Snowflake JDBC driver is buggy: schema and table name are interpreted as patterns in getPrimaryKeys and
;; getImportedKeys calls. When this bug gets fixed, the [[sql-jdbc.describe-table/get-table-pks]] method can be
;; dropped and the the [[reducible-table-fks-from-jdbc-metadata]] function can be simplified. See #26054 for more
;; context.
(defmethod sql-jdbc.describe-table/get-table-pks :snowflake
  [_driver ^Connection conn db-name-or-nil table]
  (let [^DatabaseMetaData metadata (.getMetaData conn)
        schema-name                (-> table :schema escape-name-for-metadata)
        table-name                 (-> table :name escape-name-for-metadata)]
    (try
      (into [] (sql-jdbc.sync.common/reducible-results
                #(.getPrimaryKeys metadata db-name-or-nil
                                  schema-name
                                  table-name)
                (fn [^ResultSet rs] #(.getString rs "COLUMN_NAME"))))
      (catch SnowflakeSQLException e
        ;; dynamic tables doesn't support pks so it's fine to suppress the exception
        (if (dynamic-table? conn (or db-name-or-nil (table->db-name table)) (:schema table) (:name table))
          []
          (throw e))))))

(mu/defn- reducible-table-fks-from-jdbc-metadata :- ::driver/describe-fks.result
  "Wrapper around [[metabase.driver.sql-jdbc.sync/reducible-table-fks-from-jdbc-metadata]].
  The only changes are that it escapes `schema` and `table-name`, and catches errors when trying to get FKs for
  dynamic tables."
  [^Connection       conn       :- (lib.schema.common/instance-of-class Connection)
   ^DatabaseMetaData metadata   :- (lib.schema.common/instance-of-class DatabaseMetaData)
   ^String           db-name    :- [:maybe :string]
   ^String           schema     :- [:maybe :string]
   ^String           table-name :- :string]
  (when-not (dynamic-table? conn db-name schema table-name)
    ;; Snowflake bug: schema and table name are interpreted as patterns
    (sql-jdbc.sync/reducible-table-fks-from-jdbc-metadata metadata db-name
                                                          (escape-name-for-metadata schema)
                                                          (escape-name-for-metadata table-name))))

(mu/defmethod driver/describe-fks :snowflake :- ::driver/describe-fks.result
  [driver          :- :keyword
   database        :- ::lib.schema.metadata/database
   & {:as options} :- ::driver/describe-fks.options]
  (let [db-name (db-name database)
        f       (fn f [^Connection conn table]
                  (let [metadata (.getMetaData conn)]
                    (reducible-table-fks-from-jdbc-metadata conn metadata db-name (:schema table) (:name table))))]
    (sql-jdbc.sync/reducible-fks-for-tables-matching-options driver database options f)))

(defmethod sql.qp/current-datetime-honeysql-form :snowflake [_] :%current_timestamp)

(defmethod sql-jdbc.execute/set-timezone-sql :snowflake [_] "ALTER SESSION SET TIMEZONE = %s;")

(defmethod driver/db-default-timezone :snowflake
  [driver database]
  (sql-jdbc.execute/do-with-connection-with-options
   driver database nil
   (fn [^java.sql.Connection conn]
     (with-open [stmt (.prepareStatement conn "show parameters like 'TIMEZONE' in user;")
                 rset (.executeQuery stmt)]
       (when (.next rset)
         (.getString rset "value"))))))

(defmethod sql-jdbc.sync/excluded-schemas :snowflake
  [_]
  #{"INFORMATION_SCHEMA"})

(defn- adjust-host-and-port
  [{:keys [account host port] :as db-details}]
  (cond-> db-details
    (not host) (assoc :host (str account ".snowflakecomputing.com"))
    (not port) (assoc :port 443)))

(defmethod driver/incorporate-ssh-tunnel-details :snowflake
  [_driver db-details]
  (let [details (adjust-host-and-port db-details)]
    (driver/incorporate-ssh-tunnel-details :sql-jdbc details)))

(defmethod driver/can-connect? :snowflake
  [driver {:keys [db], :as details}]
  (let [details (adjust-host-and-port details)]
    (and ((get-method driver/can-connect? :sql-jdbc) driver details)
         (sql-jdbc.conn/with-connection-spec-for-testing-connection [spec [driver details]]
           ;; jdbc/query is used to see if we throw, we want to ignore the results
           (jdbc/query spec (format "SHOW SCHEMAS IN DATABASE %s;" (quote-schema db)))
           true))))

(defn- normalize-details
  "Normalize a Snowflake details map: merge regionid into account, infer use-password and auth-mode.
  Given nil, returns nil."
  [details]
  (cond-> details
    (not (str/blank? (:regionid details)))
    (-> (update :account #(str/join "." [% (:regionid details)]))
        (dissoc :regionid))

    (and (not (contains? details :use-password))
         (:password details)
         (nil? (:private-key-id details))
         (nil? (:private-key-path details))
         (nil? (:private-key-value details)))
    (assoc :use-password true)

    ;; Skip when nothing implies a mode — overlay maps (:write_data_details / :admin_details)
    ;; that only tweak account/warehouse must not gain an :auth-mode, which would override
    ;; :details' :auth-mode during the merge in effective-details.
    (and (not (contains? details :auth-mode))
         (some? (infer-auth-mode details)))
    (as-> d (assoc d :auth-mode (infer-auth-mode d)))

    ;; Keep `:use-password` in sync with an explicit `:auth-mode`
    (#{"password" "key-pair"} (:auth-mode details))
    (assoc :use-password (= "password" (:auth-mode details)))))

(defmethod driver/normalize-db-details :snowflake
  [_ database]
  (-> database
      (m/update-existing :details normalize-details)
      (m/update-existing :write_data_details normalize-details)
      (m/update-existing :admin_details normalize-details)))

;;; If you try to read a Snowflake `timestamptz` as a String with `.getString` it always comes back in
;;; `America/Los_Angeles` for some reason I cannot figure out. Let's just read them out as UTC, which is what they're
;;; stored as internally anyway, and let the format-rows middleware adjust the timezone as needed
(defmethod sql-jdbc.execute/read-column-thunk [:snowflake Types/TIMESTAMP_WITH_TIMEZONE]
  [_driver ^ResultSet rs _rsmeta ^Integer i]
  ;; if we don't explicitly specify the Calendar then it looks like it defaults to the system timezone, we don't really
  ;; want that now do we.
  (let [utc-calendar (java.util.Calendar/getInstance (java.util.TimeZone/getTimeZone "UTC"))]
    (fn []
      (some-> (.getTimestamp rs i utc-calendar)
              t/instant
              (t/offset-date-time (t/zone-offset 0))))))

;;; --------------------------------------------------- Query remarks ---------------------------------------------------

;; Snowflake strips comments prepended to the SQL statement (default remark injection behavior). We should append the
;; remark instead.
(defmethod sql-jdbc.execute/inject-remark :snowflake
  [_ sql remark]
  (str sql "\n\n-- " remark))

(defmethod driver-api/query->remark :snowflake
  [_ query]
  (let [{:keys [context user-id pulse-id card-id dashboard-id database-id query-hash account-id]}
        (driver-api/query->remark-data query)
        ;; `query` is a native-only MBQL 5 query; it has `:qp/original-stages` if it was compiled from MBQL
        query-type (if (:qp/original-stages query) :query :native)]
    (json/encode {:client      "Metabase"
                  :context     context
                  :queryType   query-type
                  :userId      user-id
                  :pulseId     pulse-id
                  :cardId      card-id
                  :dashboardId dashboard-id
                  :databaseId  database-id
                  :queryHash   query-hash
                  :serverId    account-id})))

;;; ------------------------------------------------- User Impersonation --------------------------------------------------

(defmethod sql-jdbc/set-role-statement :snowflake
  [_driver _conn role]
  ;; Apparently `identifier(?)` still parses the identifier string as an unquoted identifier, so we still need to
  ;; manually wrap it in double quotes and manually escape doubles quotes inside `role` itself :unamused: ...
  ;; see (#73788)
  (let [special-chars-pattern #"[^a-zA-Z0-9_]"
        needs-quote?          (re-find special-chars-pattern role)
        quoted-role           (if needs-quote?
                                (-> role
                                    (str/replace #"\"" "\"\"")
                                    (as-> $role (str \" $role \")))
                                role)]
    ["USE ROLE identifier(?);" quoted-role]))

(defmethod driver.sql/default-database-role :snowflake
  [_ database]
  (:role (driver.conn/effective-details database)))

(defmethod sql-jdbc/impl-query-canceled? :snowflake [_ e]
  (= (sql-jdbc/get-sql-state e) "57014"))

(defmethod sql-jdbc/impl-table-known-to-not-exist? :snowflake
  [_ e]
  (= (sql-jdbc/get-sql-state e) "42S02"))

(defmethod driver/table-exists? :snowflake
  [driver database {:keys [schema name]}]
  (let [db-name (db-name database)]
    (sql-jdbc.execute/do-with-connection-with-options
     driver
     database
     nil
     (fn [^Connection conn]
       (let [^DatabaseMetaData metadata (.getMetaData conn)
             schema-name (escape-name-for-metadata schema)
             table-name (escape-name-for-metadata name)]
         (with-open [rs (.getTables metadata db-name schema-name table-name nil)]
           (.next rs)))))))

(defmethod driver/create-schema-if-needed! :snowflake
  [driver conn-spec schema]
  (let [sql [[(format "CREATE SCHEMA IF NOT EXISTS %s;" (quote-schema schema))]]]
    (driver/execute-raw-queries! driver conn-spec sql)))

(defmethod driver/rename-table! :snowflake
  [driver db-id from-table to-table]
  (let [sql (first (sql/format {:alter-table (keyword from-table)
                                :rename-table (keyword to-table)}
                               :quoted true
                               :dialect (sql.qp/quote-style driver)))]
    (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))]
      (jdbc/execute! conn sql))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Indexes (Index Manager)                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

;; Snowflake's only physical "index" is the table's single clustering key (`CLUSTER BY`); there are no secondary
;; indexes, so it's a standalone `:clustering` kind. The `:name` is Metabase-side only: the warehouse keeps clustering
;; keys unnamed, so fetch reports `:name nil` and reconcile matches by kind + columns.

(defmethod driver/supported-index-methods :snowflake
  [_driver _database]
  {:clustering {:lifecycle    :standalone
                :display-name (deferred-tru "Clustering key")
                :fields       [driver.common/index-name-field driver.common/index-columns-field]}})

(defmethod driver/compile-create-index :snowflake
  [driver schema table {:keys [columns]}]
  ;; Re-issuing the same CLUSTER BY is a no-op, so no IF NOT EXISTS needed.
  (let [target (apply sql.u/quote-name driver :table (if (not-empty schema) [schema table] [table]))
        cols   (str/join ", " (map #(sql.u/quote-name driver :field (:name %)) columns))]
    [[(format "ALTER TABLE %s CLUSTER BY (%s)" target cols)]]))

(defn- parse-clustering-key
  "Parse a Snowflake `CLUSTERING_KEY` string like `LINEAR(category, price)` into its top-level column names/expressions
  in order. Returns nil for a table with no clustering key."
  [clustering-key]
  (when-let [s (not-empty (some-> clustering-key str/trim))]
    (let [inner (or (second (re-matches #"(?is)\s*LINEAR\s*\((.*)\)\s*" s)) s)]
      (->> (driver.common/split-top-level-commas inner)
           (map #(driver.common/unquote-ident (str/trim %) \"))
           (remove str/blank?)
           vec))))

;; `CLUSTERING_KEY` lives in the current database's INFORMATION_SCHEMA; a blank schema falls back to `current_schema()`.
(defmethod driver/fetch-table-indexes :snowflake
  [_driver database schema table]
  (let [clustering-key (-> (jdbc/query
                            (sql-jdbc.conn/db->pooled-connection-spec database)
                            [(str "SELECT clustering_key FROM information_schema.tables "
                                  "WHERE table_schema = COALESCE(?, current_schema()) AND table_name = ?")
                             (not-empty schema) table])
                           first :clustering_key)]
    (if-let [columns (not-empty (parse-clustering-key clustering-key))]
      [{:name              nil
        :kind              :clustering
        :access-method     nil
        :is-unique         false
        :is-primary        false
        :is-valid          true
        :key-columns       columns
        :include-columns   []
        :partial-predicate nil
        :definition        (format "CLUSTER BY (%s)" (str/join ", " columns))}]
      [])))

(defmethod driver/table-name-length-limit :snowflake
  [_driver]
  ;; https://docs.snowflake.com/en/sql-reference/identifiers
  255)

(defn get-string-filter-arg
  "Generate the argument to match in the string filters. It's based on sql.qp/generate-pattern.

  Unlike `sql.qp/generate-pattern` this does no escaping: these filters compile to Snowflake's native scalar
  functions rather than `LIKE`, so there is no pattern to escape, and the value has to stay verbatim to bind
  correctly as a `?` parameter. Escaping the value for an inline compile is [[sql.qp/inline-value]]'s job."
  [driver
   [type opts val :as arg]
   {:keys [case-sensitive] :or {case-sensitive true} :as _options}]
  (if case-sensitive
    (sql.qp/->honeysql driver arg)
    (if (= :value type)
      (sql.qp/->honeysql driver [type opts (u/lower-case-en val)])
      [:lower (sql.qp/->honeysql driver arg)])))

(defn- string-filter
  [driver str-filter field arg {:keys [case-sensitive] :or {case-sensitive true} :as options}]
  (let [casted-field (sql.qp/->honeysql driver (sql.qp/maybe-cast-uuid-for-text-compare driver field))]
    [str-filter
     (if case-sensitive casted-field [:lower casted-field])
     (get-string-filter-arg driver arg options)]))

(defmethod sql.qp/->honeysql [:snowflake :contains]
  [driver [_ opts field arg]]
  (string-filter driver :contains field arg opts))

(defmethod sql.qp/->honeysql [:snowflake :starts-with]
  [driver [_ opts field arg]]
  (string-filter driver :startswith field arg opts))

(defmethod sql.qp/->honeysql [:snowflake :ends-with]
  [driver [_ opts field arg]]
  (string-filter driver :endswith field arg opts))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         Workspace Isolation                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- isolation-role-name
  "Generate role name for workspace isolation."
  [workspace]
  (format "MB_ISOLATION_ROLE_%s" (:id workspace)))

(defmethod driver/workspace-isolation-details :snowflake
  [driver database workspace]
  (-> ((get-method driver/workspace-isolation-details :sql-jdbc) driver database workspace)
      (update :database_details assoc
              :role         (isolation-role-name workspace)
              :use-password true)))

(defmethod driver/init-workspace-isolation! :snowflake
  [driver database workspace]
  (let [details          (driver.conn/effective-details (driver.u/ensure-lib-database database))
        schema-name      (:schema workspace)
        db-name          (:db details)
        warehouse        (:warehouse details)
        role-name        (-> workspace :database_details :role)
        read-user        (select-keys (:database_details workspace) [:user :password])
        escaped-password (sql.u/escape-sql (:password read-user) :ansi)]
    (when-not db-name
      (throw (ex-info (tru "Cannot initialize workspace. Snowflake connection details must include a ''db'' (database name). Set it in the database connection and retry.")
                      {:database-id (:id database) :step :init})))
    (when-not warehouse
      (throw (ex-info (tru "Cannot initialize workspace. Snowflake connection details must include a ''warehouse''. Set it in the database connection and retry.")
                      {:database-id (:id database) :step :init})))
    (let [quoted-db        (quote-schema db-name)
          quoted-warehouse (quote-field warehouse)
          quoted-schema    (quote-schema schema-name)
          qualified-schema (str quoted-db "." quoted-schema)
          quoted-role      (quote-field role-name)
          quoted-user      (quote-field (:user read-user))]
      ;; Snowflake RBAC: create schema -> create role -> grant privileges to role -> create user -> grant role to user
      (try
        (sql-jdbc.execute/do-with-connection-with-options
         driver (driver.u/ensure-lib-database database) {:write? true}
         (fn [^Connection conn]
           (with-open [^Statement stmt (.createStatement conn)]
             (doseq [sql [(format "CREATE SCHEMA IF NOT EXISTS %s" qualified-schema)
                          (format "CREATE ROLE IF NOT EXISTS %s" quoted-role)
                          (format "GRANT USAGE ON DATABASE %s TO ROLE %s" quoted-db quoted-role)
                          (format "GRANT USAGE ON WAREHOUSE %s TO ROLE %s" quoted-warehouse quoted-role)
                          (format "GRANT USAGE ON SCHEMA %s TO ROLE %s" qualified-schema quoted-role)
                          (format "GRANT ALL PRIVILEGES ON SCHEMA %s TO ROLE %s" qualified-schema quoted-role)
                          (format "GRANT ALL ON FUTURE TABLES IN SCHEMA %s TO ROLE %s" qualified-schema quoted-role)
                          (format "CREATE USER IF NOT EXISTS %s PASSWORD = '%s' MUST_CHANGE_PASSWORD = FALSE DEFAULT_ROLE = %s"
                                  quoted-user escaped-password quoted-role)
                          ;; the user may survive a failed teardown; without this it would keep
                          ;; its old password while the new one gets persisted
                          (format "ALTER USER %s SET PASSWORD = '%s'"
                                  quoted-user escaped-password)
                          (format "GRANT ROLE %s TO USER %s" quoted-role quoted-user)]]
               (.addBatch ^Statement stmt ^String sql))
             (.executeBatch ^Statement stmt))))
        (catch Throwable t
          (throw (driver.u/scrub-exceptions (driver.u/batch-exception t) [(:password read-user) escaped-password])))))
    nil))

(defmethod driver/destroy-workspace-isolation! :snowflake
  [driver database workspace]
  (let [details     (driver.conn/effective-details (driver.u/ensure-lib-database database))
        schema-name (:schema workspace)
        db-name     (:db details)
        role-name   (-> workspace :database_details :role)
        username    (-> workspace :database_details :user)]
    (when-not db-name
      (throw (ex-info (tru "Cannot destroy workspace. Snowflake connection details must include a ''db'' (database name). Set it in the database connection and retry.")
                      {:database-id (:id database) :step :destroy})))
    (let [qualified-schema (str (quote-schema db-name) "." (quote-schema schema-name))
          quoted-user      (quote-field username)
          quoted-role      (quote-field role-name)]
      ;; Drop in reverse order of creation: schema (CASCADE handles tables) -> user -> role
      (sql-jdbc.execute/do-with-connection-with-options
       driver (driver.u/ensure-lib-database database) {:write? true}
       (fn [^Connection conn]
         (with-open [^Statement stmt (.createStatement conn)]
           (doseq [sql [(format "DROP SCHEMA IF EXISTS %s CASCADE" qualified-schema)
                        (format "DROP USER IF EXISTS %s" quoted-user)
                        (format "DROP ROLE IF EXISTS %s" quoted-role)]]
             (.addBatch ^Statement stmt ^String sql))
           (try
             (.executeBatch ^Statement stmt)
             (catch Throwable t
               (throw (driver.u/batch-exception t))))))))))

(defmethod driver/grant-workspace-read-access! :snowflake
  [driver database workspace schemas]
  (let [db-name   (:db (driver.conn/effective-details (driver.u/ensure-lib-database database)))
        role-name (-> workspace :database_details :role)]
    (when-not role-name
      (throw (ex-info (tru "Cannot grant workspace read access. Workspace details have no role — initialization may have failed. Re-run workspace initialization and retry.")
                      {:workspace-id (:id workspace) :step :grant})))
    (when (str/blank? db-name)
      (throw (ex-info (tru "Cannot grant workspace read access. Snowflake connection details must include a ''db'' (database name). Set it in the database connection and retry.")
                      {:database-id (:id database) :step :grant})))
    ;; Each entry in `schemas` is a Snowflake schema in the bound database. The
    ;; catalog (`:db`) comes from connection details rather than per-input — a
    ;; Metabase `Database` row binds to one Snowflake database.
    (let [quoted-role (quote-field role-name)
          quoted-db   (quote-schema db-name)]
      (doseq [schema schemas]
        (when (str/blank? schema)
          (throw (ex-info (tru "Cannot grant workspace read access. Input schema name is blank. Remove the blank entry from the workspace input schemas and retry.")
                          {:database-id (:id database) :step :grant}))))
      (sql-jdbc.execute/do-with-connection-with-options
       driver (driver.u/ensure-lib-database database) {:write? true}
       (fn [^Connection conn]
         (with-open [^Statement stmt (.createStatement conn)]
           (doseq [schema schemas
                   :let [qualified-schema (str quoted-db "." (quote-schema schema))]
                   sql [(format "GRANT USAGE ON DATABASE %s TO ROLE %s" quoted-db quoted-role)
                        (format "GRANT USAGE ON SCHEMA %s TO ROLE %s" qualified-schema quoted-role)
                        (format "GRANT SELECT ON ALL TABLES IN SCHEMA %s TO ROLE %s"
                                qualified-schema quoted-role)
                        (format "GRANT SELECT ON FUTURE TABLES IN SCHEMA %s TO ROLE %s"
                                qualified-schema quoted-role)]]
             (.addBatch ^Statement stmt ^String sql))
           (try
             (.executeBatch ^Statement stmt)
             (catch Throwable t
               (throw (driver.u/batch-exception t))))))))))

(defmethod driver/llm-sql-dialect-resource :snowflake [_]
  "metabot/prompts/dialects/snowflake.md")

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Stage 1B Zero-Data-Scan Engine Internals                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn snowflake-column-stats-rows->entries
  "Pure helper converting Snowflake `INFORMATION_SCHEMA.COLUMNS` and `INFORMATION_SCHEMA.TABLES` rows into Stage 1B
  `:columns` and `:tables` entries."
  [column-rows table-rows]
  {:columns (->> column-rows
                 (keep (fn [{:keys [table_schema table_name column_name column_default]}]
                         (when (and (not (str/blank? table_name))
                                    (not (str/blank? column_name))
                                    (not (str/blank? column_default)))
                           {:table-schema       (not-empty table_schema)
                            :table-name         table_name
                            :column-name        column_name
                            :default-expression (str/trim column_default)})))
                 vec)
   :tables  (->> table-rows
                 (keep (fn [{:keys [table_schema table_name clustering_key auto_clustering_on]}]
                         (when (and (not (str/blank? table_name))
                                    (or (not (str/blank? clustering_key))
                                        (not (str/blank? (str auto_clustering_on)))))
                           (let [stats (cond-> {}
                                         (not (str/blank? clustering_key))
                                         (assoc :clustering_key (str/trim clustering_key))

                                         (not (str/blank? (str auto_clustering_on)))
                                         (assoc :auto_clustering_on
                                                (= "YES" (u/upper-case-en (str/trim (str auto_clustering_on))))))]
                             (when (seq stats)
                               {:table-schema (not-empty table_schema)
                                :table-name   table_name
                                :table-stats  stats})))))
                 vec)})

(defmethod driver/describe-column-stats :snowflake
  [driver database & {:keys [schema-names table-names]}]
  (let [db-nm        (db-name database)
        non-nil-schs (vec (remove nil? schema-names))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))]
    (when-not (str/blank? db-nm)
      (sql-jdbc.execute/do-with-connection-with-options
       driver database nil
       (fn [^Connection conn]
         (let [quoted-db    (quote-schema db-nm)
               sch-clause   (when (seq non-nil-schs)
                              (str " AND table_schema IN (" (str/join ", " (repeat (count non-nil-schs) "?")) ")"))
               col-res      (driver.s/collect-capability
                             "INFORMATION_SCHEMA.COLUMNS"
                             #(jdbc/query
                               {:connection conn}
                               (into [(format (str "SELECT table_schema, table_name, column_name, column_default"
                                                   " FROM %s.information_schema.columns"
                                                   " WHERE column_default IS NOT NULL"
                                                   "%s")
                                              quoted-db (or sch-clause ""))]
                                     non-nil-schs)))
               tbl-res      (driver.s/collect-capability
                             "INFORMATION_SCHEMA.TABLES"
                             #(jdbc/query
                               {:connection conn}
                               (into [(format (str "SELECT table_schema, table_name, clustering_key, auto_clustering_on"
                                                   " FROM %s.information_schema.tables"
                                                   " WHERE clustering_key IS NOT NULL"
                                                   "%s")
                                              quoted-db (or sch-clause ""))]
                                     non-nil-schs)))
               filter-tbl   (fn [rows]
                              (if table-allow
                                (filter #(contains? table-allow (:table_name %)) rows)
                                rows))
               {:keys [columns tables]} (snowflake-column-stats-rows->entries
                                         (filter-tbl (:rows col-res))
                                         (filter-tbl (:rows tbl-res)))]
           {:capabilities {"column_defaults"     (:capability col-res)
                           "clustering_metadata" (:capability tbl-res)}
            :columns      columns
            :tables       tables}))))))

(defn- parse-snowflake-json-array
  [v]
  (cond
    (sequential? v) v
    (string? v)     (when-not (str/blank? v)
                      (try
                        (let [decoded (json/decode+kw v)]
                          (when (sequential? decoded) decoded))
                        (catch Throwable _ nil)))
    :else           nil))

(defn- parse-snowflake-object-name
  "Parse a 3-part Snowflake `DB.SCHEMA.TABLE` objectName string, returning `[schema table]` when `db` matches
  `target-db` (case-insensitively), or `nil` otherwise."
  [target-db raw-name]
  (when (and (string? raw-name) (not (str/blank? raw-name)))
    (let [parts (->> (str/split raw-name #"\.")
                     (map #(str/replace (str/trim %) #"^\"+|\"+$" ""))
                     vec)]
      (when (and (= 3 (count parts))
                 (= (u/upper-case-en (or target-db "")) (u/upper-case-en (nth parts 0))))
        [(nth parts 1) (nth parts 2)]))))

(defn snowflake-usage-and-lineage-rows->entries
  "Pure helper converting Snowflake `ACCOUNT_USAGE.ACCESS_HISTORY` and optional `QUERY_HISTORY` rows into Stage 1B
  `:tables` usage and table-to-table lineage entries for `target-db`."
  [target-db access-history-rows query-history-rows]
  (let [global-users (some-> (first query-history-rows) :distinct_users)
        acc-state
        (reduce
         (fn [acc {:keys [direct_objects_accessed base_objects_accessed objects_modified user_name query_start_time]}]
           (let [direct-objs (parse-snowflake-json-array direct_objects_accessed)
                 base-objs   (parse-snowflake-json-array base_objects_accessed)
                 mod-objs    (parse-snowflake-json-array objects_modified)
                 extract-refs (fn [objs]
                                (->> objs
                                     (keep (fn [obj]
                                             (let [oname (or (:objectName obj) (:object_name obj))
                                                   odom  (u/upper-case-en (str (or (:objectDomain obj) (:object_domain obj) "TABLE")))]
                                               (when (contains? #{"TABLE" "VIEW" "MATERIALIZED VIEW" "DYNAMIC TABLE" "EXTERNAL TABLE"} odom)
                                                 (when-let [[sch tbl] (parse-snowflake-object-name target-db oname)]
                                                   {:key     [sch tbl]
                                                    :columns (->> (:columns obj)
                                                                  (keep #(or (:columnName %) (:column_name %)))
                                                                  (remove str/blank?)
                                                                  vec)})))))
                                     vec))
                 read-refs    (vec (concat (extract-refs direct-objs) (extract-refs base-objs)))
                 read-keys    (vec (distinct (map :key read-refs)))
                 write-keys   (vec (distinct (map :key (extract-refs mod-objs))))
                 ts           (driver.s/->offset-datetime query_start_time)
                 acc-reads    (reduce
                               (fn [m {:keys [key columns]}]
                                 (-> m
                                     (update-in [key :reads] (fnil inc 0))
                                     (cond-> (not (str/blank? user_name))
                                       (update-in [key :users] (fnil conj #{}) user_name))
                                     (cond-> ts
                                       (update-in [key :last_ts]
                                                  (fn [^OffsetDateTime prev]
                                                    (if (or (nil? prev) (.isAfter ^OffsetDateTime ts prev))
                                                      ts
                                                      prev))))
                                     (update-in [key :cols]
                                                (fn [cmap]
                                                  (reduce (fn [cm col] (update cm col (fnil inc 0)))
                                                          (or cmap {})
                                                          columns)))))
                               acc
                               ;; count at most 1 read per table per query while preserving column frequencies
                               (vals (reduce (fn [by-k {:keys [key columns]}]
                                               (update by-k key
                                                       (fn [prev]
                                                         {:key     key
                                                          :columns (into (or (:columns prev) []) (distinct columns))})))
                                             {}
                                             read-refs)))]
             ;; Record table-to-table write lineage when a query reads source table(s) and modifies target table(s)
             (if (and (seq read-keys) (seq write-keys))
               (reduce (fn [m wkey]
                         (reduce (fn [m2 rkey]
                                   (if (= rkey wkey)
                                     m2
                                     (-> m2
                                         (update-in [wkey :upstream] (fnil conj #{}) (str (first rkey) "." (second rkey)))
                                         (update-in [rkey :downstream] (fnil conj #{}) (str (first wkey) "." (second wkey))))))
                                 m
                                 read-keys))
                       acc-reads
                       write-keys)
               acc-reads)))
         {}
         access-history-rows)]
    (->> acc-state
         (sort-by first)
         (clojure.core/mapv
          (fn [[[schema table-name] {:keys [reads users last_ts cols upstream downstream]}]]
            (let [user-cnt (cond
                             (seq users)           (count users)
                             (some? global-users)  (long global-users)
                             :else                 nil)]
              (cond-> {:table-schema (not-empty schema)
                       :table-name   table-name}
                (or reads user-cnt last_ts (seq cols))
                (assoc :usage (cond-> {:external_read_count_30d (long (or reads 0))}
                                (some? user-cnt) (assoc :distinct_query_users_30d (long user-cnt))
                                last_ts          (assoc :last_queried_at last_ts)
                                (seq cols)       (assoc :observed_read_columns cols)))

                (or (seq upstream) (seq downstream))
                (assoc :lineage {:upstream_tables   (vec (sort upstream))
                                 :downstream_tables (vec (sort downstream))}))))))))

(defn- with-snowflake-statement-timeout
  [^Connection conn seconds thunk]
  (try
    (with-open [^Statement stmt (.createStatement conn)]
      (.execute stmt (format "ALTER SESSION SET STATEMENT_TIMEOUT_IN_SECONDS = %d" (long seconds))))
    (catch Throwable _ nil))
  (try
    (thunk)
    (finally
      (try
        (with-open [^Statement stmt (.createStatement conn)]
          (.execute stmt "ALTER SESSION UNSET STATEMENT_TIMEOUT_IN_SECONDS"))
        (catch Throwable _ nil)))))

(defmethod driver/describe-usage-and-lineage :snowflake
  [driver database & {:keys [schema-names table-names]}]
  (let [db-nm        (db-name database)
        schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))]
    (when-not (str/blank? db-nm)
      (sql-jdbc.execute/do-with-connection-with-options
       driver database nil
       (fn [^Connection conn]
         (with-snowflake-statement-timeout
           conn 15
           (fn []
             (let [access-res (driver.s/collect-capability
                               "SNOWFLAKE.ACCOUNT_USAGE.ACCESS_HISTORY"
                               #(jdbc/query
                                 {:connection conn}
                                 [(str "SELECT user_name, query_start_time,"
                                       " TO_VARCHAR(direct_objects_accessed) AS direct_objects_accessed,"
                                       " TO_VARCHAR(base_objects_accessed) AS base_objects_accessed,"
                                       " TO_VARCHAR(objects_modified) AS objects_modified"
                                       " FROM snowflake.account_usage.access_history"
                                       " WHERE query_start_time >= DATEADD('day', -30, CURRENT_TIMESTAMP())"
                                       " ORDER BY query_start_time DESC"
                                       " LIMIT 5000")]))
                   qhist-res  (driver.s/collect-capability
                               "SNOWFLAKE.ACCOUNT_USAGE.QUERY_HISTORY"
                               #(jdbc/query
                                 {:connection conn}
                                 [(str "SELECT COUNT(DISTINCT user_name) AS distinct_users"
                                       " FROM snowflake.account_usage.query_history"
                                       " WHERE start_time >= DATEADD('day', -30, CURRENT_TIMESTAMP())"
                                       "   AND UPPER(database_name) = UPPER(?)"
                                       "   AND execution_status = 'SUCCESS'")
                                  db-nm]))
                   entries    (->> (snowflake-usage-and-lineage-rows->entries db-nm (:rows access-res) (:rows qhist-res))
                                   (filter (fn [{:keys [table-schema table-name]}]
                                             (and (or (nil? schema-allow) (contains? schema-allow table-schema))
                                                  (or (nil? table-allow) (contains? table-allow table-name)))))
                                   vec)]
               {:capabilities {"access_history" (:capability access-res)
                               "query_history"  (:capability qhist-res)}
                :tables       entries}))))))))

(defn snowflake-governance-rows->entries
  "Pure helper converting Snowflake `ACCOUNT_USAGE.TAG_REFERENCES` and `POLICY_REFERENCES` rows into Stage 1B `:tables`
  and `:columns` governance entries."
  [tag-rows policy-rows]
  (let [tbl-acc (as-> {} acc
                  (reduce (fn [m {:keys [domain object_schema object_name tag_name tag_value]}]
                            (if (and (= "TABLE" (some-> domain str str/upper-case))
                                     (not (str/blank? object_name))
                                     (not (str/blank? tag_name)))
                              (update-in m [[object_schema object_name] :tags] (fnil conj [])
                                         {:key tag_name, :value tag_value})
                              m))
                          acc
                          tag-rows)
                  (reduce (fn [m {:keys [policy_kind ref_schema_name ref_entity_name policy_name]}]
                            (if (and (= "ROW_ACCESS_POLICY" (some-> policy_kind str str/upper-case))
                                     (not (str/blank? ref_entity_name))
                                     (not (str/blank? policy_name)))
                              (-> m
                                  (assoc-in [[ref_schema_name ref_entity_name] :has_row_access_policy] true)
                                  (update-in [[ref_schema_name ref_entity_name] :policy_names] (fnil conj []) policy_name))
                              m))
                          acc
                          policy-rows))
        col-acc (as-> {} acc
                  (reduce (fn [m {:keys [domain object_schema object_name column_name tag_name tag_value]}]
                            (if (and (= "COLUMN" (some-> domain str str/upper-case))
                                     (not (str/blank? object_name))
                                     (not (str/blank? column_name))
                                     (not (str/blank? tag_name)))
                              (update-in m [[object_schema object_name column_name] :tags] (fnil conj [])
                                         {:key tag_name, :value tag_value})
                              m))
                          acc
                          tag-rows)
                  (reduce (fn [m {:keys [policy_kind ref_schema_name ref_entity_name ref_column_name policy_name]}]
                            (if (and (= "MASKING_POLICY" (some-> policy_kind str str/upper-case))
                                     (not (str/blank? ref_entity_name))
                                     (not (str/blank? ref_column_name))
                                     (not (str/blank? policy_name)))
                              (-> m
                                  (assoc-in [[ref_schema_name ref_entity_name ref_column_name] :is_masked] true)
                                  (assoc-in [[ref_schema_name ref_entity_name ref_column_name] :policy_name] policy_name))
                              m))
                          acc
                          policy-rows))]
    {:tables  (->> (sort-by first tbl-acc)
                   (clojure.core/mapv (fn [[[schema table-name] gov]]
                                        {:table-schema (not-empty schema)
                                         :table-name   table-name
                                         :governance   (cond-> gov
                                                         (:policy_names gov)
                                                         (update :policy_names #(vec (sort (distinct %)))))})))
     :columns (->> (sort-by first col-acc)
                   (clojure.core/mapv (fn [[[schema table-name col-name] gov]]
                                        {:table-schema (not-empty schema)
                                         :table-name   table-name
                                         :column-name  col-name
                                         :governance   gov})))}))

(defmethod driver/describe-governance :snowflake
  [driver database & {:keys [schema-names table-names]}]
  (let [db-nm        (db-name database)
        schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))]
    (when-not (str/blank? db-nm)
      (sql-jdbc.execute/do-with-connection-with-options
       driver database nil
       (fn [^Connection conn]
         (with-snowflake-statement-timeout
           conn 15
           (fn []
             (let [tags-res (driver.s/collect-capability
                             "SNOWFLAKE.ACCOUNT_USAGE.TAG_REFERENCES"
                             #(jdbc/query
                               {:connection conn}
                               [(str "SELECT domain, object_schema, object_name, column_name, tag_name, tag_value"
                                     " FROM snowflake.account_usage.tag_references"
                                     " WHERE UPPER(object_database) = UPPER(?)"
                                     "   AND deleted IS NULL")
                                db-nm]))
                   pols-res (driver.s/collect-capability
                             "SNOWFLAKE.ACCOUNT_USAGE.POLICY_REFERENCES"
                             #(jdbc/query
                               {:connection conn}
                               [(str "SELECT policy_kind, policy_name, ref_schema_name, ref_entity_name, ref_column_name"
                                     " FROM snowflake.account_usage.policy_references"
                                     " WHERE UPPER(ref_database_name) = UPPER(?)"
                                     "   AND UPPER(COALESCE(policy_status, 'ACTIVE')) = 'ACTIVE'")
                                db-nm]))
                   {:keys [tables columns]} (snowflake-governance-rows->entries (:rows tags-res) (:rows pols-res))
                   allow?   (fn [{:keys [table-schema table-name]}]
                              (and (or (nil? schema-allow) (contains? schema-allow table-schema))
                                   (or (nil? table-allow) (contains? table-allow table-name))))]
               {:capabilities {"tag_references"    (:capability tags-res)
                               "policy_references" (:capability pols-res)}
                :tables       (vec (filter allow? tables))
                :columns      (vec (filter allow? columns))}))))))))
