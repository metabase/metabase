(ns metabase-enterprise.workspaces.login
  "The connection details with which a workspace's own warehouse login connects to one Database."
  (:require
   [clojure.string :as str]
   [metabase.driver.util :as driver.u]
   [ring.util.codec :as codec]))

(set! *warn-on-reflection* true)

(def ^:private parent-login-keys
  "Connection properties of the eligible engines that pick or carry the Database's own warehouse login. The workspace
  user logs in with the `:user`/`:password` in `:database_details`, so neither a child's config nor a worktree's
  connection may carry any of these: each one makes the connection use something other than that login, or leaks a
  credential of the Database's own login. Logins written into `:additional-options` are refused instead
  ([[additional-options-login]]). Engines that can't be a workspace database, such as Snowflake and BigQuery, have
  credentials this list does not name.

  - Auth provider ([[metabase.driver.common/auth-provider-options]]): with `:use-auth-provider` still set, the
    child replaces the password with a token from the provider: for OAuth, fetched with the parent's client
    settings (`:oauth-token-headers` can carry a client secret); for Azure managed identity, from the child's host
    with the parent's client ID; for AWS IAM, with the child host's credentials.
  - `:auth-mode` selects the login on SQL Server and Snowflake. Without it, SQL Server falls back to SQL login
    (`:user`/`:password`).
  - SQL Server's Azure AD logins (`ad-*`): the service-principal client ID/secret, the certificate and key
    secrets (every secret sub-key), and the managed-identity client ID."
  [:use-auth-provider :auth-provider :azure-managed-identity-client-id :oauth-token-url :oauth-token-headers
   :auth-mode
   :ad-client-id :ad-client-secret :ad-managed-identity-client-id
   :ad-client-certificate :ad-client-certificate-value :ad-client-certificate-path :ad-client-certificate-options
   :ad-client-certificate-id :ad-client-certificate-source :ad-client-certificate-kind
   :ad-client-certificate-creator-id :ad-client-certificate-created-at
   :ad-client-certificate-password :ad-client-certificate-password-value :ad-client-certificate-password-path
   :ad-client-certificate-password-options :ad-client-certificate-password-id
   :ad-client-certificate-password-source :ad-client-certificate-password-kind
   :ad-client-certificate-password-creator-id :ad-client-certificate-password-created-at
   :ad-client-key :ad-client-key-value :ad-client-key-path :ad-client-key-options
   :ad-client-key-id :ad-client-key-source :ad-client-key-kind
   :ad-client-key-creator-id :ad-client-key-created-at
   :ad-client-key-password :ad-client-key-password-value :ad-client-key-password-path
   :ad-client-key-password-options :ad-client-key-password-id
   :ad-client-key-password-source :ad-client-key-password-kind
   :ad-client-key-password-creator-id :ad-client-key-password-created-at])

(def ^:private tunnel-secret-keys-by-auth-option
  "The tunnel credentials each `:tunnel-auth-option` uses."
  {"password" #{:tunnel-pass}
   "ssh-key"  #{:tunnel-private-key :tunnel-private-key-passphrase}})

(defn- drop-unused-tunnel-secrets
  "Remove the SSH-tunnel credentials that the tunnel of `details` does not use, so that no config download carries
   them. They are plain `:password`/`:string` connection properties, so unlike `:secret` properties (stored in the
   Secret table, only their `-id` in `:details`) they sit in `:details` verbatim.

   - `:tunnel-enabled` falsey: all of them; the driver only opens the tunnel when it is set.
   - `:tunnel-auth-option` set: those of the other option. The driver offers every credential present, so this
     follows what the admin chose rather than what the driver would try. `:tunnel-auth-option` is a UI flag that
     the driver never reads, so this trusts it to match the credentials the tunnel uses. Without the option
     (details created through the API) both stay, since nothing says which one is in use."
  [details]
  (let [all-keys (reduce into #{} (vals tunnel-secret-keys-by-auth-option))]
    (cond
      (not (:tunnel-enabled details))
      (apply dissoc details all-keys)

      (contains? tunnel-secret-keys-by-auth-option (:tunnel-auth-option details))
      (apply dissoc details (remove (tunnel-secret-keys-by-auth-option (:tunnel-auth-option details)) all-keys))

      :else
      details)))

(def ^:private login-option-name
  "Names of JDBC options that set a login or carry a credential, matched against option names normalized by
   [[driver.u/normalize-connection-parameter]] (case-folded, `_ . - +` and whitespace removed): the exact login names,
   the names that pick how SQL Server logs in, or any name containing a credential word (`SecretAccessKey`,
   `SessionToken`, `sslpassword`). Redshift's `TokenType` names no credential and is let through."
  #"(?x) (?!tokentype$)
         (?:user|username|uid|sslkey|accesskeyid|aadsecureprincipalid|integratedsecurity|authentication
           |.*(?:password|pwd|secret|token).*)")

(def ^:private login-option-assignment
  "An exact login name set anywhere in a normalized `:additional-options` string, after any non-word character. A
   backstop for separators other than `&` and `;`."
  #"(?U)(?:^|\W)(user|username|uid|sslkey|accesskeyid|aadsecureprincipalid|integratedsecurity|authentication)=")

(def ^:private max-percent-decode-rounds
  "How many times an `:additional-options` string may be percent-encoded before it is refused outright."
  5)

(defn- percent-decode-fully
  "`s` percent-decoded until it stops changing, or nil when it still changes after [[max-percent-decode-rounds]]
   rounds. Drivers may decode option names more than once, and an encoded `&` or `;` can hide a name."
  [s]
  (loop [s (str s), rounds 0]
    (let [decoded (codec/percent-decode s)]
      (cond
        (= decoded s)                       s
        (< rounds max-percent-decode-rounds) (recur decoded (inc rounds))
        :else                               nil))))

(defn- additional-option-names
  "The option names in an `:additional-options` string: `name=value` pairs separated by `&` (Postgres, Redshift,
   ClickHouse) or `;` (SQL Server), with an optional leading `?`."
  [additional-options]
  (for [part  (str/split (str additional-options) #"[&;]")
        :let  [option-name (-> part (str/split #"=" 2) first str/trim (str/replace #"^\?" ""))]
        :when (seq option-name)]
    option-name))

(defn- login-option
  "What in the `additional-options` string sets a login or carries a credential, as text for an error message, or
   nil. The string is percent-decoded fully before it is split, so encoded names and separators are seen."
  [additional-options]
  (if-let [decoded (percent-decode-fully additional-options)]
    (or (some #(when (re-matches login-option-name (driver.u/normalize-connection-parameter %)) %)
              (additional-option-names decoded))
        (second (re-find login-option-assignment (driver.u/normalize-connection-parameter decoded))))
    (format "an option percent-encoded more than %d times" max-percent-decode-rounds)))

(defn additional-options-login
  "What the `:additional-options` of `details`, a Database's connection details, set that picks a login or carries a
  credential, as text for an error message, or nil. Drivers such as pgjdbc let such an option override the `:user` and
  `:password` of the details, so a connection with the workspace login would connect with the Database's own."
  [details]
  (some-> (:additional-options details) login-option))

(defn login-details
  "The connection details of the workspace login of a Database whose own details are `db-details`: those details without
  the keys that pick or carry the Database's own login ([[parent-login-keys]]), with `database-details`, the
  `:database_details` of the workspace's WorkspaceDatabase, merged over them, and without the SSH-tunnel secrets that
  the tunnel does not use. A parent builds the config of a child from them, and a remote sync worktree connects with
  them."
  [db-details database-details]
  (drop-unused-tunnel-secrets (merge (apply dissoc db-details parent-login-keys) database-details)))
