(ns metabase.sso.ldap
  (:require
   [clj-ldap.client :as ldap]
   [diehard.core :as dh]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.sso.ldap.default-implementation :as default-impl]
   [metabase.sso.settings :as sso.settings]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (com.unboundid.ldap.sdk LDAPConnection LDAPConnectionOptions LDAPConnectionPool LDAPException
                           SimpleBindRequest StartTLSPostConnectProcessor)
   (com.unboundid.ldap.sdk.extensions StartTLSExtendedRequest)
   (com.unboundid.util.ssl HostNameSSLSocketVerifier SSLUtil TrustStoreTrustManager)
   (java.security KeyStore)
   (javax.net.ssl TrustManagerFactory X509TrustManager)))

(set! *warn-on-reflection* true)

(def mb-settings->ldap-details
  "Mappings from Metabase setting names to keys to use for LDAP connections"
  {:ldap-host                :host
   :ldap-port                :port
   :ldap-bind-dn             :bind-dn
   :ldap-password            :password
   :ldap-security            :security
   :ldap-user-base           :user-base
   :ldap-user-filter         :user-filter
   :ldap-attribute-email     :attribute-email
   :ldap-attribute-firstname :attribute-firstname
   :ldap-attribute-lastname  :attribute-lastname
   :ldap-group-sync          :group-sync
   :ldap-group-base          :group-base})

(defn- details->ldap-options [{:keys [host port bind-dn password security]}]
  (let [security (keyword security)
        port     (if (string? port)
                   (Integer/parseInt port)
                   port)
        tls?     (contains? #{:ssl :starttls} security)]
    ;; Connecting via IPv6 requires us to use this form for :host, otherwise
    ;; clj-ldap will find the first : and treat it as an IPv4 and port number
    (cond-> {:host      {:address host
                         :port    port}
             :bind-dn   bind-dn
             :password  password
             :ssl?      (= security :ssl)
             :startTLS? (= security :starttls)}
      ;; Validate the server certificate against the operator-configured CA
      ;; store when set, otherwise the JVM default trust store.
      tls? (assoc :trust-store (sso.settings/ldap-trust-store)))))

(defn- settings->ldap-options []
  (setting/with-grouped-read
    (details->ldap-options {:host      (sso.settings/ldap-host)
                            :port      (sso.settings/ldap-port)
                            :bind-dn   (sso.settings/ldap-bind-dn)
                            :password  (sso.settings/ldap-password)
                            :security  (sso.settings/ldap-security)})))

(defn- jvm-trust-manager
  "The JVM's default trust manager, configured by the `javax.net.ssl.trustStore*` system properties."
  ^X509TrustManager []
  (let [factory (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm))
                  (.init ^KeyStore (cast KeyStore nil)))]
    (some #(when (instance? X509TrustManager %) %) (.getTrustManagers factory))))

(defn- trust-manager
  ^X509TrustManager [trust-store]
  (if trust-store
    (TrustStoreTrustManager. ^String trust-store)
    (jvm-trust-manager)))

(defn- ldap-connection-options
  "`LDAPConnectionOptions` configured to verify that the server certificate matches the host we
   connected to."
  ^LDAPConnectionOptions []
  (doto (LDAPConnectionOptions.)
    (.setSSLSocketVerifier (HostNameSSLSocketVerifier. true))))

(defn- connect-tls
  "Build a single-connection `LDAPConnectionPool` over SSL or StartTLS. Sets a hostname-verifying
   connection option so the server certificate is checked against the connected host in addition to
   being validated against the trust store."
  ^LDAPConnectionPool [{:keys [host bind-dn password ssl? startTLS? trust-store]}]
  (let [{:keys [address port]} host
        opt      (ldap-connection-options)
        conn     (if ssl?
                   (LDAPConnection. (.createSSLSocketFactory (SSLUtil. (trust-manager trust-store)))
                                    opt ^String address (int (or port 636)))
                   (doto (LDAPConnection. opt ^String address (int (or port 389)))
                     (.processExtendedOperation
                      (StartTLSExtendedRequest. (.createSSLContext (SSLUtil. (trust-manager trust-store)))))))
        bind-req (if bind-dn
                   (SimpleBindRequest. ^String bind-dn ^String password)
                   (SimpleBindRequest.))
        pcp      (when startTLS?
                   (StartTLSPostConnectProcessor. (.createSSLContext (SSLUtil. (trust-manager trust-store)))))]
    (.bind conn bind-req)
    (LDAPConnectionPool. conn 1 1 pcp)))

(defn- connect
  "Open an `LDAPConnectionPool` from an options map. TLS connections are built here so the server
   hostname is verified; plaintext connections are delegated to clj-ldap unchanged."
  ^LDAPConnectionPool [{:keys [ssl? startTLS?] :as options}]
  (if (or ssl? startTLS?)
    (connect-tls options)
    (ldap/connect options)))

(defn- get-connection
  "Connects to LDAP with `options`, by default those of the current settings, and returns the connection."
  (^LDAPConnectionPool []
   (get-connection (settings->ldap-options)))
  (^LDAPConnectionPool [options]
   (log/debug "Opening LDAP connection")
   (try
     (connect options)
     (catch LDAPException e
       (log/errorf "Failed to obtain LDAP connection: %s" (.getMessage e))
       (throw e)))))

(defn do-with-ldap-connection
  "Calls `f` with a connection made with `options`, then closes it."
  [options f]
  (with-open [conn (get-connection options)]
    (f conn)))

;; TODO -- the usage of `:ERROR` and `:STATUS` like this is weird. Just do something like {::error nil} for success and
;; {::error exception} for an error
(def ^:private user-base-error  {:status :ERROR, :message "User search base does not exist or is unreadable"})
(def ^:private group-base-error {:status :ERROR, :message "Group search base does not exist or is unreadable"})

(defn test-ldap-connection
  "Test the connection to an LDAP server to determine if we can find the search base.

  Takes in a dictionary of properties such as:

    {:host       \"localhost\"
     :port       389
     :bind-dn    \"cn=Directory Manager\"
     :password   \"password\"
     :security   \"none\"
     :user-base  \"ou=Birds,dc=metabase,dc=com\"
     :group-base \"ou=Groups,dc=metabase,dc=com\"}"
  [{:keys [user-base group-base], :as details}]
  (try
    (with-open [^LDAPConnectionPool conn (connect (details->ldap-options details))]
      (or
       (try
         (when-not (ldap/get conn user-base)
           user-base-error)
         (catch Exception _e
           user-base-error))
       (when group-base
         (try
           (when-not (ldap/get conn group-base)
             group-base-error)
           (catch Exception _e
             group-base-error)))
       (log/debug "LDAP connection test successful")
       {:status :SUCCESS}))
    (catch LDAPException e
      (log/debug "LDAP connection test failed: " (.getMessage e))
      {:status :ERROR, :message (.getMessage e), :code (.getResultCode e)})
    (catch Exception e
      (log/debug "LDAP connection test failed: " (.getMessage e))
      {:status :ERROR, :message (.getMessage e)})))

(defn test-current-ldap-details
  "Tests the connection to an LDAP server using the currently set settings."
  []
  ;; details->ldap-options also reads the configured trust store for TLS.
  (setting/with-grouped-read
    (test-ldap-connection (into {} (for [[k v] mb-settings->ldap-details]
                                     [v (setting/get k)])))))

(defn verify-password
  "Verifies if the supplied password is valid for the `user-info` (from `find-user`) or DN.
  A `user-info` is checked on the server that `find-user` found it on, also when the settings have changed since."
  ([user-info password]
   (let [connection-options (or (::connection-options (meta user-info)) settings->ldap-options)]
     (do-with-ldap-connection (connection-options) #(verify-password % user-info password))))

  ([conn user-info password]
   (let [dn      (if (string? user-info) user-info (:dn user-info))
         timeout (or (::timeout-seconds (meta user-info)) (sso.settings/ldap-timeout-seconds))]
     (dh/with-timeout {:timeout-ms (int (* 1000 timeout))
                       :interrupt? true}
       (ldap/bind? conn dn password)))))

(defn ldap-settings
  "A map of all ldap settings"
  []
  (setting/with-grouped-read
    {:timeout-seconds      (sso.settings/ldap-timeout-seconds)
     :first-name-attribute (sso.settings/ldap-attribute-firstname)
     :last-name-attribute  (sso.settings/ldap-attribute-lastname)
     :email-attribute      (sso.settings/ldap-attribute-email)
     :sync-groups?         (sso.settings/ldap-group-sync)
     :user-base            (sso.settings/ldap-user-base)
     :user-filter          (sso.settings/ldap-user-filter)
     :group-base           (sso.settings/ldap-group-base)
     :membership-filter    (default-impl/group-membership-filter)
     :sync-attributes      (default-impl/sync-attribute-names)
     :group-mappings       (sso.settings/ldap-group-mappings)}))

(mu/defn find-user :- [:maybe default-impl/UserInfo]
  "Get user information for the supplied username."
  ([username :- ms/NonBlankString]
   ;; the server and where to search on it have to come from the same configuration
   (premium-features/do-with-current-features
    (fn []
      (let [[options settings] (setting/with-grouped-read
                                 [(settings->ldap-options) (ldap-settings)])]
        ;; Keep the bind password out of printed metadata.
        (some-> (do-with-ldap-connection options #(find-user % username settings))
                (vary-meta assoc
                           ::connection-options (constantly options)
                           ::timeout-seconds (:timeout-seconds settings)))))))

  ([ldap-connection :- (ms/InstanceOfClass LDAPConnectionPool)
    username        :- ms/NonBlankString]
   (find-user ldap-connection username (ldap-settings)))

  ([ldap-connection :- (ms/InstanceOfClass LDAPConnectionPool)
    username        :- ms/NonBlankString
    settings        :- default-impl/LDAPSettings]
   (dh/with-timeout {:timeout-ms (int (* 1000 (or (:timeout-seconds settings) (sso.settings/ldap-timeout-seconds))))
                     :interrupt? true}
     (default-impl/find-user ldap-connection username settings))))

(defn humanize-error-messages
  "Convert raw error message responses from our LDAP tests into our normal api error response structure."
  [{:keys [status message]}]
  (when (not= :SUCCESS status)
    (log/warn "Problem connecting to LDAP server:" message)
    (let [conn-error     {:errors {:ldap-host "Wrong host or port"
                                   :ldap-port "Wrong host or port"}}
          security-error {:errors {:ldap-port     "Wrong port or security setting"
                                   :ldap-security "Wrong port or security setting"}}
          bind-dn-error  {:errors {:ldap-bind-dn "Wrong bind DN"}}
          creds-error    {:errors {:ldap-bind-dn  "Wrong bind DN or password"
                                   :ldap-password "Wrong bind DN or password"}}]
      (condp re-matches message
        #".*UnknownHostException.*"
        conn-error

        #".*ConnectException.*"
        conn-error

        #".*SocketException.*"
        security-error

        #".*SSLException.*"
        security-error

        #"^For input string.*"
        {:errors {:ldap-host "Invalid hostname, do not add the 'ldap://' or 'ldaps://' prefix"}}

        #".*password was incorrect.*"
        {:errors {:ldap-password "Password was incorrect"}}

        #"^Unable to bind as user.*"
        bind-dn-error

        #"^Unable to parse bind DN.*"
        {:errors {:ldap-bind-dn "Invalid bind DN"}}

        #".*AcceptSecurityContext error, data 525,.*"
        bind-dn-error

        #".*AcceptSecurityContext error, data 52e,.*"
        creds-error

        #".*AcceptSecurityContext error, data 532,.*"
        {:errors {:ldap-password "Password is expired"}}

        #".*AcceptSecurityContext error, data 533,.*"
        {:errors {:ldap-bind-dn "Account is disabled"}}

        #".*AcceptSecurityContext error, data 701,.*"
        {:errors {:ldap-bind-dn "Account is expired"}}

        #"^User search base does not exist .*"
        {:errors {:ldap-user-base "User search base does not exist or is unreadable"}}

        #"^Group search base does not exist .*"
        {:errors {:ldap-group-base "Group search base does not exist or is unreadable"}}

        ;; everything else :(
        #"(?s).*"
        {:message message}))))
