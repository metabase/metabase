(ns metabase.driver.util
  "Utility functions for common operations on drivers."
  (:refer-clojure :exclude [mapv empty? not-empty some])
  (:require
   [clj-http.client :as http]
   [clojure.core.memoize :as memoize]
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.app-db.core :as mdb]
   [metabase.auth-provider.core :as auth-provider]
   [metabase.config.core :as config]
   [metabase.database-routing.core :as database-routing]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.error-type :as qp.error-type]
   ;; the legacy QP pipeline still conveys the metadata provider via the ambient store; no MBQL 5 path yet
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.http :as u.http]
   [metabase.util.i18n :refer [deferred-tru trs tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [mapv empty? not-empty some]]
   [metabase.warehouses.schema :as warehouses.schema]
   [ring.util.codec :as codec])
  (:import
   (java.io ByteArrayInputStream)
   (java.net MalformedURLException URL URLDecoder)
   (java.nio.file InvalidPathException)
   (java.security KeyFactory KeyStore PrivateKey SecureRandom)
   (java.security.cert Certificate CertificateFactory X509Certificate)
   (java.security.spec PKCS8EncodedKeySpec)
   (java.util ArrayList Collections)
   (java.util.regex Pattern)
   (javax.net SocketFactory)
   (javax.net.ssl KeyManagerFactory SSLContext TrustManagerFactory X509TrustManager)))

(set! *warn-on-reflection* true)

(defn jwt-claims
  "Parse `jwt`'s payload as JSON and return the decoded claims. Throws on malformed input."
  [^String jwt]
  (let [^String payload (second (str/split jwt #"\." 3))
        json-str        (String. (.decode (java.util.Base64/getUrlDecoder) payload) "UTF-8")]
    (json/decode+kw json-str)))

(defn jwt-expiry-ms
  "The `exp` claim from `jwt`, in ms since epoch.

  Returns nil when `exp` is missing or non-numeric. Throws on malformed JWT; see [[jwt-claims]]."
  [^String jwt]
  (let [exp (:exp (jwt-claims jwt))]
    (when (number? exp)
      (long (* exp 1000)))))

(defn- http-get-with-one-retry [url opts]
  (try (http/get url opts)
       (catch Exception _ (http/get url opts))))

(defn- fetch-gcp-identity-token [audience]
  (let [url (format "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/identity?audience=%s"
                    (codec/url-encode audience))
        {:keys [status body]} (http-get-with-one-retry url {:headers          {"Metadata-Flavor" "Google"}
                                                            :socket-timeout   3000
                                                            :conn-timeout     3000
                                                            :throw-exceptions false})]
    (if (= 200 status)
      (or (not-empty body)
          (throw (ex-info "GCP metadata server returned 200 with no body"
                          {:provider "GCP" :status status})))
      (throw (ex-info (format "GCP metadata server returned status %d" status)
                      {:provider "GCP" :status status})))))

(defn wif-ambient-token-http
  "Trimmed token minted by the local cloud metadata server for WIF `provider` with the given
  `audience`.

  Throws for an unsupported provider, a blank audience, or a non-200 metadata-server response.
  Retries once on exception (metadata endpoints occasionally blip); does not retry non-200 status codes."
  [provider audience]
  (case provider
    "GCP" (do
            (when (str/blank? audience)
              (throw (ex-info "WIF GCP requires an audience" {:provider provider})))
            (-> (fetch-gcp-identity-token audience) str/trim))
    (throw (ex-info (format "Unsupported WIF provider for HTTP-based acquisition: %s"
                            (pr-str provider))
                    {:provider provider}))))

(def ^:private connection-error-messages
  "Generic error messages that drivers should return in their implementation
  of [[metabase.driver/humanize-connection-error-message]]."
  {:cannot-connect-check-host-and-port
   {:message (deferred-tru
              (str "Hmm, we couldn''t connect to the database."
                   " "
                   "Make sure your Host and Port settings are correct."))
    :errors  {:host (deferred-tru "check your host settings")
              :port (deferred-tru "check your port settings")}}

   :ssh-tunnel-auth-fail
   {:message (deferred-tru
              (str "We couldn''t connect to the SSH tunnel host."
                   " "
                   "Check the Username and Password."))
    :errors  {:tunnel-user (deferred-tru "check your username")
              :tunnel-pass (deferred-tru "check your password")}}

   :ssh-tunnel-connection-fail
   {:message (deferred-tru
              (str "We couldn''t connect to the SSH tunnel host."
                   " "
                   "Check the Host and Port."))
    :errors  {:tunnel-host (deferred-tru "check your host settings")
              :tunnel-port (deferred-tru "check your port settings")}}

   :database-name-incorrect
   {:message (deferred-tru "Looks like the Database name is incorrect.")
    :errors  {:dbname (deferred-tru "check your database name settings")}}

   :invalid-hostname
   {:message (deferred-tru
              (str "It looks like your Host is invalid."
                   " "
                   "Please double-check it and try again."))
    :errors  {:host (deferred-tru "check your host settings")}}

   :password-incorrect
   {:message (deferred-tru "Looks like your Password is incorrect.")
    :errors  {:password (deferred-tru "check your password")}}

   :password-required
   {:message (deferred-tru "Looks like you forgot to enter your Password.")
    :errors  {:password (deferred-tru "check your password")}}

   :username-incorrect
   {:message (deferred-tru "Looks like your Username is incorrect.")
    :errors  {:user (deferred-tru "check your username")}}

   :username-or-password-incorrect
   {:message (deferred-tru "Looks like the Username or Password is incorrect.")
    :errors  {:user     (deferred-tru "check your username")
              :password (deferred-tru "check your password")}}

   :certificate-not-trusted
   {:message (deferred-tru "Server certificate not trusted - did you specify the correct SSL certificate chain?")}

   :unsupported-ssl-key-type
   {:message (deferred-tru "Unsupported client SSL key type - are you using an RSA key?")}

   :invalid-key-format
   {:message (deferred-tru "Invalid client SSL key - did you select the correct file?")}

   :requires-ssl
   {:message (deferred-tru "Server appears to require SSL - please enable SSL below")
    :errors  {:ssl (deferred-tru "please enable SSL")}}

   :implicitly-relative-db-file-path
   {:message (deferred-tru "Implicitly relative file paths are not allowed.")
    :errors  {:db (deferred-tru "check your connection string")}}

   :db-file-not-found
   {:message (deferred-tru "Database cannot be found.")
    :errors  {:db (deferred-tru "check your connection string")}}})

(defn- tr-connection-error-messages [error-type-kw]
  (when-let [message (connection-error-messages error-type-kw)]
    (cond-> message
      (contains? message :message) (update :message str)
      (contains? message :errors)  (update :errors update-vals str))))

(defn- connection-error? [^Throwable throwable]
  (and (some? throwable)
       (or (instance? java.net.ConnectException throwable)
           (recur (.getCause throwable)))))

(def ^:private auth-provider-url-detail-keys
  "Detail keys holding a URL that Metabase fetches over plain HTTP -- not through the warehouse connection and not
  through the SSH tunnel -- while resolving an auth provider (see [[fetch-and-incorporate-auth-provider-details]])."
  [:http-auth-url :oauth-token-url])

(defn- hosts-metabase-will-connect-to
  "The hosts Metabase itself resolves and connects to for `details`. With an SSH tunnel enabled Metabase connects to
  the tunnel server and the tunnel server resolves the warehouse host on the far side, so `:host` is (legitimately)
  often `localhost` there and only `:tunnel-host` is ours to check. That only holds for a driver that actually routes
  its connection through the tunnel -- details are an open map, and for a driver that ignores the `:tunnel-*` keys
  (BigQuery) believing them would leave the host it really connects to unchecked.

  Eager on purpose: [[validate-connection-hosts!]] turns a failure to extract the hosts into a refusal, which it can
  only do if the failure happens at the call and not later, when a lazy sequence is walked."
  [driver details]
  (into []
        cat
        [(if (and (:tunnel-enabled details)
                  (driver/routes-connection-through-ssh-tunnel? driver))
           (driver/hosts-from-details details [:tunnel-host])
           ;; Fail closed if loading the driver or extracting its hosts fails. Falling back to generic keys here could
           ;; turn a bug in a driver's implementation into an unchecked connection.
           (vec (driver/connection-hosts driver details)))
         ;; deliberately outside the tunnel branch: a tunnel rewrites the host detail, but the client still honors a
         ;; host named in its connection parameters, so those are checked either way
         (driver/connection-parameter-hosts driver details)
         (when (:use-auth-provider details)
           (driver/hosts-from-details details auth-provider-url-detail-keys))]))

(defn- blocked-network-address-exception []
  (let [message (str (deferred-tru "Cannot connect to a private or internal network address."))]
    (ex-info message
             {:status-code 400
              :message     message
              :errors      {:host (str (deferred-tru "check your host settings"))}})))

(defn- unknown-connection-hosts-exception [cause]
  (let [message (str (deferred-tru "Error resolving hosts: could not apply security policy."))]
    (ex-info message
             {:status-code 400
              :message     message
              :errors      {:host (str (deferred-tru "check your host settings"))}}
             cause)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *allow-private-connection-hosts*
  "When true, an `:external-only` [[driver.settings/warehouse-allowed-networks]] policy is enforced as
  `:allow-private`. Bound only by [[do-with-database-network-policy]]."
  false)

(defn- effective-warehouse-allowed-networks
  "[[driver.settings/warehouse-allowed-networks]] as it applies to the connection being validated right now:
  [[*allow-private-connection-hosts*]] relaxes `:external-only` to `:allow-private`."
  []
  (let [policy (driver.settings/warehouse-allowed-networks)]
    (if (and *allow-private-connection-hosts* (= policy :external-only))
      :allow-private
      policy)))

(defn network-exempt-warehouse?
  "Whether `database` may sit on a private network under an `:external-only`
  [[driver.settings/warehouse-allowed-networks]] policy: today only the attached DWH, and only when the token also
  carries the `:attached-dwh` feature. The flag alone is not enough -- serialization import can set it -- so the
  exemption is confined to instances whose token vouches that a DWH really was attached.

  `database` may be a Toucan row or a config-file entry (`:is_attached_dwh`) or a Lib metadata
  database (`:is-attached-dwh` -- and a map that throws on `:snake_case` lookups outside prod, which is why the two
  shapes are told apart rather than the keys tried in turn)."
  [database]
  (boolean (and (if (= (:lib/type database) :metadata/database)
                  (:is-attached-dwh database)
                  (:is_attached_dwh database))
                (premium-features/has-attached-dwh?))))

(defn do-with-database-network-policy
  "Impl for [[with-database-network-policy]]."
  [database thunk]
  (binding [*allow-private-connection-hosts* (network-exempt-warehouse? database)]
    (thunk)))

(defmacro with-database-network-policy
  "Run `body` with [[driver.settings/warehouse-allowed-networks]] enforced the way it applies to `database`: a
  network-exempt warehouse (see [[network-exempt-warehouse?]]) gets `:external-only` relaxed to `:allow-private`,
  any other database the policy as configured. Wrap this around anything that validates connection hosts on
  `database`'s behalf."
  {:style/indent 1}
  [database & body]
  `(do-with-database-network-policy ~database (^:once fn* [] ~@body)))

(defn validate-resolved-addresses!
  "Throw when any of the already-resolved `addresses` is disallowed by [[driver.settings/warehouse-allowed-networks]].
  Used by connection transports, such as Mongo's `InetAddressResolver`, that can enforce the policy on the exact
  addresses used to open a socket."
  [addresses]
  (let [policy (effective-warehouse-allowed-networks)]
    (when (some #(not (u.http/address-allowed-for-network-policy? policy %)) addresses)
      (throw (blocked-network-address-exception)))))

(defn validate-connection-hosts!
  "Throw a 400 if `details` would have Metabase open a connection to an address disallowed by
  [[driver.settings/warehouse-allowed-networks]]. Returns nil when the details are acceptable."
  [driver details]
  (let [policy (effective-warehouse-allowed-networks)]
    (when (not= policy :allow-all)
      (let [hosts (try
                    (hosts-metabase-will-connect-to driver details)
                    (catch Throwable e
                      (log/error e "Could not determine the hosts a connection to this database would open")
                      (throw (unknown-connection-hosts-exception e))))]
        (when (some #(not (u.http/host-allowed-for-network-policy? policy %)) hosts)
          (throw (blocked-network-address-exception)))))))

(defn- fold-case
  "`s` with each code point folded the way `String/equalsIgnoreCase` compares it: upper case, then lower case."
  ^String [^String s]
  (-> (String/.codePoints s)
      (.map ^[int] Character/toUpperCase)
      (.map ^[int] Character/toLowerCase)
      (.collect ^[] StringBuilder/new
                ^[int] StringBuilder/.appendCodePoint
                ^[StringBuffer] StringBuilder/.append)
      (str)))

(defn normalize-connection-parameter
  "Normalize `s` for matching against [[driver/disallowed-connection-parameters]]: percent escapes decoded once, case
  folded the way `equalsIgnoreCase` does, and `_ . - +` and whitespace removed."
  [s]
  ;; (?U) makes \s match Unicode whitespace too
  (-> (codec/percent-decode (str s)) fold-case (str/replace #"(?U)[_.\-+\s]" "")))

(def ^:private additional-options-readers
  "For each separator a client may split `:additional-options` on, a pattern that splits on it and a pattern that reads
  its brace-quoted entries. Clients disagree on the separator (pgjdbc `&`, mssql-jdbc and the Simba clients `;`,
  Redshift both), so the options are read with each of them."
  (into []
        (for [separator ["&" ";" ","]
              :let      [quoted (Pattern/quote separator)]]
          ;; mssql-jdbc and the Simba-based clients let a value be wrapped in braces, where `{...}` holds the separator
          ;; literally and `}}` is an escaped `}`: `name={/a;/b}` is one entry whose value is `/a;/b`. The possessive
          ;; quantifiers keep a long braced value from overflowing the stack.
          {:split  (re-pattern quoted)
           :braced (re-pattern (str "([^=" quoted "]+)=\\s*(?:\\{((?:[^}]++|\\}\\})*+)\\}?|([^" quoted "]*))"))})))

(defn- additional-options-entries
  "The `[name value]` entries of `options` every way a client might read them: split on each of `&`, `;` and `,`, with
  and without brace quoting, from the string as written and from it percent-decoded whole. Whichever reading the
  client acts on has been seen; extra readings only add checks."
  [options]
  ;; presto-jdbc decodes the query string before splitting it, so `%26` is a `&` to it, and what is one entry to us is
  ;; two to the client
  (for [reading                 (remove nil? [options (u.http/percent-decoded options)])
        {:keys [split braced]} additional-options-readers
        entry                   (concat (for [entry (str/split reading split)
                                              :let  [[k v] (str/split entry #"=" 2)]
                                              :when v]
                                          [k v])
                                        (for [[_ k braced-value plain] (re-seq braced reading)]
                                          [k (if braced-value (str/replace braced-value "}}" "}") plain)]))]
    entry))

(defn- supplied-connection-parameters
  "Every `[name value]` an admin supplies to `driver`'s client in `details`: each string detail, and each entry of the
  driver's [[driver/additional-options-detail-key]], every occurrence of a repeated name."
  [driver details]
  (let [options (get details (driver/additional-options-detail-key driver))]
    (concat
     (for [[k v] details
           :when (string? v)]
       [(name k) v])
     (when (and (string? options) (not (str/blank? options)))
       (additional-options-entries options)))))

(defn url-local-path
  "The local path a `file:` URL reads, or nil if `url` reads from somewhere else. A `file:` URL naming any host but
  `localhost` is fetched over FTP."
  [^URL url]
  (when (and (= "file" (.getProtocol url))
             (#{"" "localhost"} (u/lower-case-en (.getHost url))))
    ;; the URL path is percent-encoded, but a `+` in it is a literal `+`
    (URLDecoder/decode (str/replace (.getPath url) "+" "%2B") "UTF-8")))

(defn- entry-path
  "The path a client reads for one entry of a value. A value that parses as a URL is read the way `java.net.URL` reads
  it, which is how mariadb-java-client opens a keystore: its local path for a local `file:` URL, and `/` for any other
  URL (`jar:`, `http:`, `file://host/`), which reads from outside the allowlist unless every path is allowed."
  [^String entry]
  (if-let [url (try (URL. entry) (catch MalformedURLException _ nil))]
    (or (url-local-path url) "/")
    entry))

(def ^:private brace-quoted-value
  #"^\{((?:[^}]++|\}\})*+)")

(defn- brace-unquoted
  "The content of the braces `s` starts with, as mssql-jdbc and the Simba-based clients read it, else `s`."
  [^String s]
  ;; anything after the closing brace belongs to the next entry for such a client. A client that knows no braces reads
  ;; the whole value as a path under a directory named `{...` in the working directory, which would have to exist.
  (if-let [[_ content] (re-find brace-quoted-value s)]
    (str/replace content "}}" "}")
    s))

(defn- path-readings
  "The paths a client might take `value` to name: as written and percent-decoded (with and without `+` read as a
  space), the content of a brace-quoted value, and each entry of a comma-separated list, all trimmed."
  [^String value]
  ;; pgjdbc, Trino and Snowflake decode a URL parameter before using it, so `..%2F` is a `../` to them
  (into #{}
        (comp (map (comp str/trim brace-unquoted str/trim))
              (mapcat #(cons % (str/split % #",")))
              (map str/trim)
              (remove str/blank?)
              (map entry-path))
        (distinct (remove nil? [value (u.http/percent-decoded value) (codec/percent-decode value)]))))

(defn- ensure-path-allowed!
  "Throw a 400 unless `access` to `path` is allowed. A value no path can be made of, such as one holding a NUL, is
  refused the same way."
  [access path]
  (try
    (when (#{:read :read-write} access)
      (system/ensure-readable-path! path))
    (when (#{:write :read-write} access)
      (system/ensure-writable-path! path))
    (catch InvalidPathException e
      (throw (ex-info (tru "Not a valid path: {0}" path)
                      {:file-path path, :access access, :status-code 400}
                      e)))))

(defn validate-connection-file-paths!
  "Throw a 400 if `details` hand `driver`'s client a local file path, through a parameter it declares in
  [[driver/file-path-parameters]], that is outside the readable paths (for a file it reads) or the writable paths (for
  one it writes). Names are matched as [[normalize-connection-parameter]] normalizes them. Returns nil when the
  details are acceptable.

  Reads what an admin supplied, detail keys and the driver's [[driver/additional-options-detail-key]], not the
  connection spec built from them, since the spec also carries paths Metabase sets itself (an uploaded secret written
  to a temp file), which are checked where Metabase reads them."
  [driver details]
  ;; with nothing to refuse, skip the driver too: asking it loads it, which a Database save should not need
  (when-not (and (system/every-path-readable?) (system/every-path-writable?))
    (let [declared (transduce (map (fn [[param access]] {(normalize-connection-parameter param) access}))
                              (partial merge-with #(if (= %1 %2) %1 :read-write))
                              {}
                              (driver/file-path-parameters driver))]
      (when (seq declared)
        (doseq [[k v]  (supplied-connection-parameters driver details)
                :let   [access (declared (normalize-connection-parameter k))]
                :when  access
                path   (path-readings v)]
          (ensure-path-allowed! access path))))))

(defn disallowed-connection-parameter
  "The first name in [[driver/disallowed-connection-parameters]] that the string `s` contains, after both are
  normalized by [[normalize-connection-parameter]], or nil when it contains none."
  [driver s]
  (let [s (normalize-connection-parameter s)]
    (some #(when (str/includes? s (normalize-connection-parameter %)) %)
          (driver/disallowed-connection-parameters driver))))

(def ^:private url-separators
  "Characters that end a URL-building detail's part of a connection URL and start a client parameter."
  [\? \& \; \#])

(defn- validate-url-building-details!
  [driver details]
  (doseq [k     (driver/url-building-detail-keys driver)
          :let  [v (get details k)]
          ;; some clients percent-decode the URL once before splitting off its parameters, so an encoded separator is
          ;; refused too
          :when (and (some? v) (some (set url-separators) (codec/percent-decode (str v))))]
    (throw (ex-info (str "Connection detail " (name k) " may not contain " (str/join " " url-separators))
                    {:status-code 400, :detail k}))))

(defn validate-connection-parameters!
  "Throw a 400 if `details` set a connection parameter named in [[driver/disallowed-connection-parameters]], either in
  `:additional-options` or as a detail key, if a value of one of the [[driver/url-building-detail-keys]] contains a
  URL separator, or if they hand the client a file path outside the allowed paths (see
  [[validate-connection-file-paths!]]). Returns nil when the details are acceptable.

  Reads the details a user supplied rather than the connection spec built from them: the spec also carries properties
  Metabase sets itself, which are not the user's to have chosen. An auth provider's response is merged into the details
  as well (see [[driver/incorporate-auth-provider-details]]), so check the details again once it has been."
  [driver details]
  (letfn [(refuse! [where match]
            (throw (ex-info (str "Potentially dangerous keys in " where) {:status-code 400, :disallowed-key match})))]
    (when-let [match (some->> (:additional-options details) (disallowed-connection-parameter driver))]
      (refuse! "additional options" match))
    (when-let [match (some #(disallowed-connection-parameter driver (if (keyword? %) (name %) %)) (keys details))]
      (refuse! "connection details" match)))
  (validate-url-building-details! driver details)
  (validate-connection-file-paths! driver details))

(defn can-connect-with-details?
  "Check whether we can connect to a database with `driver` and `details-map` and perform a basic query such as `SELECT
  1`. Specify optional param `throw-exceptions` if you want to handle any exceptions thrown yourself (e.g., so you
  can pass the exception message along to the user); otherwise defaults to returning `false` if a connection cannot be
  established.

     (can-connect-with-details? :postgres {:host \"localhost\", :port 5432, ...})"
  ^Boolean [driver details-map & [throw-exceptions]]
  {:pre [(keyword? driver) (map? details-map)]}
  (if throw-exceptions
    (do
      ;; deliberately outside the `try` below: this error is already the message we want the caller to see, and
      ;; running it through `humanize-connection-error-message` would let a driver turn it into something more
      ;; revealing. The boolean arity reaches it through its own `try`, so that one still answers `false`.
      (validate-connection-hosts! driver details-map)
      (validate-connection-file-paths! driver details-map)
      (try
        (u/with-timeout (driver.settings/db-connection-timeout-ms)
          (or (driver/can-connect? driver details-map)
              (throw (Exception. "Failed to connect to Database"))))
        ;; actually if we are going to `throw-exceptions` we'll rethrow the original but attempt to humanize the
        ;; message first
        (catch Throwable e
          (log/errorf "Failed to connect to Database: %s" (ex-message e))
          (throw (if-let [humanized-message (some->> (u/all-ex-messages e)
                                                     (driver/humanize-connection-error-message driver))]
                   (let [error-data (cond
                                      (keyword? humanized-message)
                                      (tr-connection-error-messages humanized-message)

                                      (connection-error? e)
                                      (tr-connection-error-messages :cannot-connect-check-host-and-port)

                                      :else
                                      {:message humanized-message})]
                     (ex-info (str (:message error-data)) error-data e))
                   e)))))
    (try
      (can-connect-with-details? driver details-map :throw-exceptions)
      (catch Throwable e
        (log/errorf "Failed to connect to database: %s" (ex-message e))
        false))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               Driver Resolution                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private ^{:arglists '([db-id])} database->driver*
  (memoize/ttl
   (-> (mu/fn :- :keyword
         [db-id :- ::lib.schema.id/database]
         (qp.store/with-metadata-provider db-id
           (:engine (lib.metadata.protocols/database (qp.store/metadata-provider)))))
       (vary-meta assoc ::memoize/args-fn (fn [[db-id]]
                                            [(mdb/unique-identifier) db-id])))
   :ttl/threshold 1000))

(mu/defn database->driver :- :keyword
  "Look up the driver that should be used for a Database. Lightly cached.

  (This is cached for a second, so as to avoid repeated application DB calls if this function is called several times
  over the duration of a single API request or sync operation.)"
  [database-or-id :- [:maybe [:or
                              {:error/message "Database or ID"}
                              ::lib.schema.id/database
                              ::warehouses.schema/database-or-metadata]]]
  (if-let [driver (:engine database-or-id)]
    ;; ensure we get the driver as a keyword (sometimes it's a String)
    (keyword driver)
    (if (qp.store/initialized?)
      (:engine (lib.metadata/database (qp.store/metadata-provider)))
      (database->driver* (u/the-id database-or-id)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             Available Drivers Info                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(def supports?-timeout-ms
  "The maximum time in milliseconds that [[supports?]] should take to execute. This should be enough for a driver to
   query the database and check if it supports a feature under normal circumstances, but not so high that it delays
   critical metabase features that use this check."
  5000)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *memoize-supports?*
  "If true, [[supports?]] is memoized for the application DB. Memoization is disabled in dev and test mode by default to avoid
   accidental coupling between tests."
  (not (or config/is-test? config/is-dev?)))

(defn- check-feature
  "Ask `driver` whether it supports one feature, degrading to false (with a log line) if it throws. Puts no bound on
  how long the driver may take -- callers bound it at whatever granularity suits them."
  [driver feature database]
  (try
    (database-routing/with-anonymous-router-access
      (driver/database-supports? driver feature database))
    (catch Throwable e
      (log/error (u/format-color 'red "Failed to check feature '%s' for database %s: %s" (u/qualified-name feature) (:id database) (ex-message e)))
      false)))

(defn- supports?* [driver feature database]
  (try
    (u/with-timeout supports?-timeout-ms
      (check-feature driver feature database))
    (catch Throwable e
      (log/error (u/format-color 'red "Failed to check feature '%s' for database %s: %s" (u/qualified-name feature) (:id database) (ex-message e)))
      false)))

(def ^:private memoized-supports?*
  (memoize/memo
   (-> supports?*
       (vary-meta assoc ::memoize/args-fn
                  (fn [[driver feature database]]
                    [driver feature (mdb/unique-identifier) (:id database) (:updated-at database)])))))

;;; this can get called in post-select which doesn't always have ID
(mu/defn ensure-lib-database :- [:map [:lib/type [:= :metadata/database]]]
  "Ensures the database is in Lib metadata format (SnakeHatingMap with kebab-case keys).
   If passed a Toucan2 instance, converts it. If already Lib metadata, returns as-is."
  [database :- ::warehouses.schema/database-or-metadata]
  (if-not (:lib/type database)
    (lib-be/instance->metadata database :metadata/database)
    database))

(mu/defn lib-database :- ::lib.schema.metadata/database
  "The Database with `database-id` from the application database, as the Lib metadata that connections take."
  [database-id :- ::lib.schema.id/database]
  (lib.metadata/database (lib-be/application-database-metadata-provider database-id)))

(mu/defn supports?
  "A defensive wrapper around [[metabase.driver/database-supports?]]. It adds logging, caching, and error handling to
  avoid crashing the app if this method takes a long time to execute or throws an exception. This is useful because
  `supports?` is used in so many critical places in the app, and we don't want a single driver to crash the app if it
  throws an exception, or delay the user if it takes a long time to execute.

  TODO -- this is only supposed to be called with a Lib-style Database metadata; if this is called with a Toucan
  instance that is incorrect. I don't have the time to fix every single incorrect usage, so we'll just log an error
  and move on for now."
  [driver   :- :keyword
   feature  :- ::driver/feature
   database :- [:maybe ::warehouses.schema/database-or-metadata]]
  (let [database (some-> database ensure-lib-database)
        f        (if *memoize-supports?* memoized-supports?* supports?*)]
    (f driver feature database)))

(def ^:private skip-internal-features
  #{;; used intenrally during the sync process, does not really need to be hydrated
    :metadata/table-writable-check})

(defn- feature-set
  "The set of features for which `supported?` returns truthy, minus the ones we never hydrate."
  [supported?]
  (set (for [feature driver/features
             :when (and (not (skip-internal-features feature)) (supported? feature))]
         feature)))

(defn- features* [driver database]
  (feature-set #(supports? driver % database)))

(defn- features-timeout-ms
  "Budget for one batched scan of every feature. Read per call so that rebinding [[supports?-timeout-ms]] moves it too."
  []
  (* 4 supports?-timeout-ms))

(defn- features-batched*
  "Like [[features*]], but bounds the whole scan with a single timeout instead of giving each of the ~90 checks its
  own. A per-check timeout costs a thread handoff that the check itself does not, and that handoff dominates the scan.

  Only used while [[*memoize-supports?*]] is off. With memoization on, [[memoized-supports?*]] already absorbs the
  repeat cost, and going around it would change what that cache ends up holding."
  [driver database]
  (try
    (u/with-timeout (features-timeout-ms)
      (feature-set #(check-feature driver % database)))
    (catch Throwable _
      ;; Budget blown, so fall back to the per-feature path: it bounds each check separately and therefore yields
      ;; exactly what this call would have yielded had it never been batched.
      (features* driver database))))

(def ^:private memoized-features*
  (memoize/memo
   (-> features*
       (vary-meta assoc ::memoize/args-fn
                  (fn [[driver database]]
                    [driver (mdb/unique-identifier) (:id database) (:updated-at database)])))))

(mu/defn features
  "Return a set of all features supported by `driver` with respect to `database`."
  [driver   :- :keyword
   database :- ::warehouses.schema/database-or-metadata]
  (let [database (ensure-lib-database database)]
    (if *memoize-supports?*
      (memoized-features* driver database)
      (features-batched* driver database))))

(defn available-drivers
  "Return a set of all currently available drivers."
  []
  (into #{}
        (filter driver/available?)
        (descendants driver/hierarchy :metabase.driver/driver)))

(mu/defn semantic-version-gte :- :boolean
  "Returns true if xv is greater than or equal to yv according to semantic versioning.
   xv and yv are sequences of integers of the form `[major minor ...]`, where only
   major is obligatory.
   Examples:
   (semantic-version-gte [4 1] [4 1]) => true
   (semantic-version-gte [4 0 1] [4 1]) => false
   (semantic-version-gte [4 1] [4]) => true
   (semantic-version-gte [3 1] [4]) => false"
  [xv :- [:maybe [:sequential nat-int?]]
   yv :- [:maybe [:sequential nat-int?]]]
  (loop [xv (seq xv), yv (seq yv)]
    (or (nil? yv)
        (let [[x & xs] xv
              [y & ys] yv
              x (if (nil? x) 0 x)
              y (if (nil? y) 0 y)]
          (or (> x y)
              (and (>= x y) (recur xs ys)))))))

(defn- file-upload-props [{prop-name :name, visible-if :visible-if, disp-nm :display-name, :as conn-prop}]
  (if (premium-features/is-hosted?)
    [(-> (assoc conn-prop
                :name (str prop-name "-value")
                :type "textFile"
                :treat-before-posting "base64")
         (dissoc :secret-kind))]
    [(cond-> {:name (str prop-name "-options")
              :display-name disp-nm
              :type "select"
              :options [{:name (trs "Local file path")
                         :value "local"}
                        {:name (trs "Uploaded file path")
                         :value "uploaded"}]
              :default "local"}
       visible-if (assoc :visible-if visible-if))
     (-> {:name (str prop-name "-value")
          :type "textFile"
          :treat-before-posting "base64"
          :visible-if {(str prop-name "-options") "uploaded"}}
         (dissoc :secret-kind))
     {:name (str prop-name "-path")
      :type "string"
      :display-name (trs "File path")
      :placeholder (:placeholder conn-prop)
      :visible-if {(str prop-name "-options") "local"}}]))

(defn- ->str
  "Turns `x` into a String. If `x` a keyword, then `name` is used. Otherwise, `str` is called on it."
  [k]
  (if (keyword? k)
    (name k)
    (str k)))

(defn expand-secret-conn-prop
  "Expands a connection-property into multiple fields based on :secret-kind."
  [{prop-name :name, :as conn-prop}]
  (case (->str (:secret-kind conn-prop))
    "password"    [(-> conn-prop
                       (assoc :type "password")
                       (assoc :name (str prop-name "-value"))
                       (dissoc :secret-kind))]
    "keystore"    (file-upload-props conn-prop)
    ;; this may not necessarily be a keystore (could be a standalone PKCS-8 or PKCS-12 file)
    "binary-blob" (file-upload-props conn-prop)
    ;; PEM is a plaintext format
    ;; TODO: do we need to also allow a textarea type paste for this?  would require another special case
    "pem-cert"    (file-upload-props conn-prop)
    [conn-prop]))

(defn- resolve-info-conn-prop
  "Invokes the getter function on a info type connection property and adds it to the connection property map as its
  placeholder value. Returns nil if no placeholder value or getter is provided, or if the getter returns a non-string
  value or throws an exception."
  [{getter :getter, placeholder :placeholder, :as conn-prop}]
  (let [content (or placeholder
                    (try (getter)
                         (catch Throwable e
                           (log/errorf "Error invoking getter for connection property %s: %s" (:name conn-prop) (ex-message e)))))]
    (when (string? content)
      (-> conn-prop
          (assoc :placeholder content)
          (dissoc :getter)))))

(defn- resolve-checked-section-conn-prop
  "Invokes the check function on a checked-section connection property and if truthy adds it to the connection property map."
  [{:keys [check] :as conn-prop}]
  (if (try (check)
           (catch Throwable e
             (log/errorf "Error invoking getter for connection property %s: %s" (:name conn-prop) (ex-message e))))
    [(-> conn-prop
         (assoc :type "section")
         (dissoc :check))]
    []))

(defn- expand-schema-filters-prop [prop]
  (let [prop-name (:name prop)
        disp-name (or (:display-name prop) "")
        visible-if (:visible-if prop)
        placeholder (or (:placeholder prop) "E.x. public,auth*")
        type-prop-nm (str prop-name "-type")]
    [(merge {:name type-prop-nm
             :display-name disp-name
             :type "select"
             :options [{:name (trs "All")
                        :value "all"}
                       {:name (trs "Only these...")
                        :value "inclusion"}
                       {:name (trs "All except...")
                        :value "exclusion"}]
             :default "all"}
            {:visible-if visible-if})
     {:name (str prop-name "-patterns")
      :type "text"
      :placeholder placeholder
      :description (trs "Comma separated names of {0} that should appear in Metabase" (u/lower-case-en disp-name))
      :visible-if  {type-prop-nm "inclusion"}
      :helper-text (trs "You can use patterns like \"auth*\" to match multiple {0}" (u/lower-case-en disp-name))
      :required true}
     {:name (str prop-name "-patterns")
      :type "text"
      :placeholder placeholder
      :description (trs "Comma separated names of {0} that should NOT appear in Metabase" (u/lower-case-en disp-name))
      :visible-if  {type-prop-nm "exclusion"}
      :helper-text (trs "You can use patterns like \"auth*\" to match multiple {0}" (u/lower-case-en disp-name))
      :required true}]))

(defn find-schema-filters-prop
  "Finds the first property of type `:schema-filters` for the given `driver` connection properties. Returns `nil`
  if the driver has no property of that type."
  [driver]
  (first (filter (fn [conn-prop]
                   (= :schema-filters (keyword (:type conn-prop))))
                 (driver/connection-properties driver))))

(defn collect-all-props-by-name
  "Recursively collect all properties into a flat map by name, including nested group fields.
  This creates a complete lookup map keyed by property name.

  Groups have :type :group and contain a :fields array with nested properties. This function
  flattens the structure to make all properties available for lookups and filtering.

  Properties without a :name are skipped."
  [props]
  (reduce (fn [acc prop]
            (cond
              ;; Group with nested fields - recursively collect from nested fields
              (= :group (:type prop))
              (merge acc (collect-all-props-by-name (:fields prop)))

              ;; Regular fields
              (:name prop)
              (assoc acc (:name prop) prop)

              ;; This should not happen but let's leave it as a fallback
              :else
              acc))
          {}
          props))

(defn- resolve-transitive-visible-if
  "Resolves transitive visible-if dependencies for a property.

  If property x depends on y having a value, but y itself depends on z having a value,
  then x should be hidden if y is. This function computes the full transitive closure
  of visible-if dependencies.

  Throws an exception if a cycle is detected in the dependency graph."
  [prop props-by-name driver]
  (let [v-ifs*
        (loop [props* [prop]
               acc    {}]
          (if (seq props*)
            (let [all-visible-ifs  (reduce
                                    #(reduce-kv (fn [acc prop-name v]
                                                  (if (or (contains? props-by-name (->str prop-name))
                                                          ;; If v is false then this depended on a removed :checked-section
                                                          ;; and the dependency should be dropped.
                                                          (not (false? v)))
                                                    (assoc acc prop-name v)
                                                    acc))
                                                %1 (:visible-if %2))
                                    {} props*)
                  visible-keys     (keys all-visible-ifs)
                  transitive-props (mapv (comp (partial get props-by-name) ->str) visible-keys)
                  next-acc         (into acc all-visible-ifs)]
              (if-not (some #(contains? acc %) visible-keys)
                (recur transitive-props next-acc)
                (let [cyclic-props (set/intersection (set visible-keys)
                                                     (set (keys acc)))]
                  (-> (trs "Cycle detected resolving dependent visible-if properties for driver {0}: {1}"
                           driver cyclic-props)
                      (ex-info {:type               qp.error-type/driver
                                :driver             driver
                                :cyclic-visible-ifs cyclic-props})
                      throw))))
            acc))]
    (cond-> prop
      (seq v-ifs*) (assoc :visible-if v-ifs*)
      (empty? v-ifs*) (dissoc :visible-if))))

(defn- resolve-transitive-visible-if-recursive
  "Recursively resolve transitive visible-if for properties, including nested groups.

  Groups are processed recursively to maintain their structure while resolving dependencies
  for all nested fields. This allows dependencies to cross group boundaries - top-level fields
  can depend on nested fields and vice versa."
  [prop props-by-name driver]
  (cond
    ;; If it's a group, recursively process its nested fields while preserving group structure
    (= :group (:type prop))
    (update prop :fields
            (fn [fields]
              (mapv #(resolve-transitive-visible-if-recursive % props-by-name driver)
                    fields)))

    ;; Regular property - resolve its transitive visible-if dependencies
    :else
    (resolve-transitive-visible-if prop props-by-name driver)))

(defn- process-connection-prop
  "Recursively processes a single connection property, handling special types like :secret, :info, :group, etc.

  For :group types, this function:
  - Flattens any vectors in the :fields array (e.g., ssh-tunnel-preferences)
  - Recursively processes each nested field

  Returns a vector of processed properties (most types return a single property, some like :secret may expand to multiple)."
  [conn-prop]
  (case (keyword (:type conn-prop))
    :secret
    (expand-secret-conn-prop conn-prop)

    :info
    (if-let [conn-prop' (resolve-info-conn-prop conn-prop)]
      [conn-prop']
      [])

    :checked-section
    (resolve-checked-section-conn-prop conn-prop)

    :schema-filters
    (expand-schema-filters-prop conn-prop)

    :group
    (let [processed-fields (into []
                                 (comp (mapcat u/one-or-many)
                                       (mapcat process-connection-prop))
                                 (:fields conn-prop))]
      [(assoc conn-prop :fields processed-fields)])

    [conn-prop]))

(defn- strip-hidden-when-hosted
  "Return `prop` with any option tagged `:hidden-when-hosted` removed. Recurses into group fields."
  [prop]
  (cond
    (= :group (:type prop))
    (update prop :fields #(mapv strip-hidden-when-hosted %))

    (seq (:options prop))
    (update prop :options #(filterv (complement :hidden-when-hosted) %))

    :else
    prop))

(defn connection-props-server->client
  "Transforms `conn-props` for the given `driver` from their server side definition into a client side definition.

  This transforms :type :secret properties from the server side definition into other types for client
  display/editing. For example, a :secret-kind :keystore turns into a bunch of different properties, to encapsulate
  all the different options that might be available on the client side for populating the value.

  This also resolves the :getter function on :type :info properties and the :check function on :type :checked-sections,
   if one was provided."
  {:added "0.42.0"}
  [driver conn-props]
  (let [hosted-filter (if (premium-features/is-hosted?) strip-hidden-when-hosted identity)
        final-props   (into [] (comp (mapcat process-connection-prop) (map hosted-filter)) conn-props)
        ;; Build complete props-by-name map including nested fields from groups
        props-by-name (collect-all-props-by-name final-props)]
    ;; now, traverse the visible-if-edges and update all visible-if entries with their full set of "transitive"
    ;; dependencies (if property x depends on y having a value, but y itself depends on z having a value, then x
    ;; should be hidden if y is). This works recursively to handle nested groups.
    (mapv #(resolve-transitive-visible-if-recursive % props-by-name driver) final-props)))

(def data-url-pattern
  "A regex to match data-URL-encoded files uploaded via the frontend"
  #"^data:[^;]+;base64,")

(def official-drivers
  "The set of all official drivers"
  #{"athena"
    "bigquery-cloud-sdk"
    "clickhouse"
    "databricks"
    "druid"
    "druid-jdbc"
    "h2"
    "mongo"
    "motherduck"
    "mysql"
    "oracle"
    "postgres"
    "presto-jdbc"
    "redshift"
    "snowflake"
    "sparksql"
    "sqlite"
    "sqlserver"
    "starburst"
    "vertica"})

(defn driver-source
  "Return the source type of the driver: official or community"
  [driver-name]
  (if (contains? official-drivers driver-name)
    "official"
    "community"))

(defn- creatable?
  "Whether users may select this driver to create a new data warehouse connection, given `context` -- a map describing
  the environment, currently `{:hosted? <boolean>}`. Defaults to true. A driver registered only to power an
  internal/bundled database -- e.g. SQLite, which backs the bundled Sample Database but is not offered to Cloud users
  as a warehouse -- returns false in the contexts where it is not user-creatable, so it is omitted from the
  add-database engine list there. Affects only the engine list shown to users; the driver stays registered and
  `available?` for internal use."
  [driver {:keys [hosted?]}]
  (not (and
        (= driver :sqlite)
        hosted?)))

(defn available-drivers-info
  "Return info about all currently available drivers, including their connection properties fields and supported
  features. The output of `driver/connection-properties` is passed through `connection-props-server->client` before
  being returned, to handle any transformation between the server side and client side representation."
  []
  (let [context {:hosted? (premium-features/is-hosted?)}]
    (persistent!
     (reduce (fn [acc driver]
               (if-some [props (try
                                 (->> (driver/connection-properties driver)
                                      (connection-props-server->client driver))
                                 (catch Throwable e
                                   (log/errorf "Unable to determine connection properties for driver %s: %s" driver (ex-message e))))]
                 ;; TODO - maybe we should rename `details-fields` -> `connection-properties` on the FE as well?
                 (assoc! acc driver {:source         {:type    (driver-source (name driver))
                                                      :contact (driver/contact-info driver)}
                                     :details-fields props
                                     :driver-name    (driver/display-name driver)
                                     :superseded-by  (driver/superseded-by driver)
                                     :creatable?     (creatable? driver context)
                                     :extra-info     (driver/extra-info driver)})
                 acc))
             (transient {}) (available-drivers)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             TLS Helpers                                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- dn-for-cert
  [^X509Certificate cert]
  (.. cert getSubjectX500Principal getName))

(defn- key-type [key-string]
  (when-let [m (re-find #"^-----BEGIN (?:(\p{Alnum}+) )?PRIVATE KEY-----\n" key-string)]
    (m 1)))

(defn- parse-rsa-key
  "Parses an RSA private key from the PEM string `key-string`."
  ^PrivateKey [key-string]
  (let [algorithm (or (key-type key-string) "RSA")
        key-base64 (-> key-string
                       (str/replace #"^-----BEGIN (?:(\p{Alnum}+) )?PRIVATE KEY-----\n" "")
                       (str/replace #"\n-----END (?:(\p{Alnum}+) )?PRIVATE KEY-----\s*$" "")
                       (str/replace #"\s" ""))
        decoded (u/decode-base64-to-bytes key-base64)
        key-factory (KeyFactory/getInstance algorithm)] ; TODO support other algorithms
    (.generatePrivate key-factory (PKCS8EncodedKeySpec. decoded))))

(defn- parse-certificates
  "Parses a collection of X509 certificates from the string `cert-string`."
  [^String cert-string]
  (let [cert-factory (CertificateFactory/getInstance "X.509")
        cert-stream (ByteArrayInputStream. (.getBytes cert-string "UTF-8"))]
    (.generateCertificates cert-factory cert-stream)))

(defn generate-identity-store
  "Generates a `KeyStore` for the identity with key parsed from `key-string` protected by `password`
  and the certificate parsed from `cert-string` ."
  ^KeyStore [key-string password cert-string]
  (let [private-key (parse-rsa-key key-string)
        certificates (parse-certificates cert-string)]
    (doto (KeyStore/getInstance (KeyStore/getDefaultType))
      (.load nil nil)
      (.setKeyEntry (dn-for-cert (first certificates))
                    private-key
                    (char-array password)
                    (into-array Certificate certificates)))))

(defn generate-trust-store
  "Generates a `KeyStore` with built-in and custom certificates. The custom certificates are parsed from
  `cert-store`."
  ^KeyStore [cert-string]
  (let [certs (parse-certificates cert-string)
        keystore (doto (KeyStore/getInstance (KeyStore/getDefaultType))
                   (.load nil nil))
        ;; this TrustManagerFactory is used for cloning the default certs into the new TrustManagerFactory
        base-trust-manager-factory (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm))
                                     (.init ^KeyStore (cast KeyStore nil)))]
    (doseq [cert certs]
      (.setCertificateEntry keystore (dn-for-cert cert) cert))
    (doseq [^X509TrustManager trust-mgr (.getTrustManagers base-trust-manager-factory)]
      (when (instance? X509TrustManager trust-mgr)
        (doseq [issuer (.getAcceptedIssuers trust-mgr)]
          (.setCertificateEntry keystore (dn-for-cert issuer) issuer))))
    keystore))

(defn- key-managers [private-key password own-cert]
  (let [key-store (generate-identity-store private-key password own-cert)
        key-manager-factory (KeyManagerFactory/getInstance (KeyManagerFactory/getDefaultAlgorithm))]
    (.init key-manager-factory key-store (char-array password))
    (.getKeyManagers key-manager-factory)))

(defn- trust-managers [trust-cert]
  (let [trust-store (generate-trust-store trust-cert)
        trust-manager-factory (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm))]
    (.init trust-manager-factory trust-store)
    (.getTrustManagers trust-manager-factory)))

(defn ssl-context
  "Generates a `SSLContext` with the custom certificates added."
  ^javax.net.ssl.SSLContext [& {:keys [private-key own-cert trust-cert]}]
  (let [ssl-context (SSLContext/getInstance "TLS")]
    (.init ssl-context
           (when (and private-key own-cert) (key-managers private-key (str (random-uuid)) own-cert))
           (when trust-cert (trust-managers trust-cert))
           nil)
    ssl-context))

(defn ssl-socket-factory
  "Generates a `SocketFactory` with the custom certificates added."
  ^SocketFactory [& {:keys [_private-key _own-cert _trust-cert] :as args}]
  (.getSocketFactory (ssl-context args)))

(def default-sensitive-fields
  "Set of fields that should always be obfuscated in API responses, as they contain sensitive data."
  #{:password :pass :tunnel-pass :tunnel-private-key :tunnel-private-key-passphrase :access-token :refresh-token
    :service-account-json})

(defn sensitive-fields
  "Returns all sensitive fields that should be redacted in API responses for a given database. Calls get-sensitive-fields
  using the given database's driver, if that driver is valid and registered. Refer to get-sensitive-fields docstring
  for full details."
  [driver]
  (if-some [conn-prop-fn (get-method driver/connection-properties driver)]
    (let [all-fields      (conn-prop-fn driver)
          password-fields (filter #(contains? #{:password :secret} (keyword (get % :type))) all-fields)]
      (into default-sensitive-fields (map (comp keyword :name) password-fields)))
    default-sensitive-fields))

(defn- fields-hidden-by-form-marker
  "Returns the set of field names (strings) whose resolved `visible-if` includes `marker false`,
   meaning they are hidden when the named form marker is set on the connection-edit form."
  [driver marker]
  (when-some [conn-prop-fn (get-method driver/connection-properties driver)]
    (let [all-props     (conn-prop-fn driver)
          resolved      (connection-props-server->client driver all-props)
          props-by-name (collect-all-props-by-name resolved)]
      (into #{}
            (keep (fn [[field-name {:keys [visible-if]}]]
                    (when (false? (get visible-if marker))
                      field-name)))
            props-by-name))))

(defn fields-hidden-for-write-data-connection
  "Returns the set of field names (strings) that should NOT appear in `write_data_details` for the given `driver`.
   These are fields whose resolved `visible-if` includes `\"write-data-connection\" false`, meaning they are hidden
   when the write-data-connection form marker is true."
  [driver]
  (fields-hidden-by-form-marker driver "write-data-connection"))

(defn fields-hidden-for-admin-connection
  "Returns the set of field names (strings) that should NOT appear in `admin_details` for the given `driver`.
   These are fields whose resolved `visible-if` includes `\"admin-connection\" false`, meaning they are hidden
   when the admin-connection form marker is true."
  [driver]
  (fields-hidden-by-form-marker driver "admin-connection"))

(defn fetch-and-incorporate-auth-provider-details
  "Incorporates auth-provider responses with db-details.

  If you have a database you need to pass the database-id as some providers will need to save the response (e.g. refresh-tokens)."
  ([driver db-details]
   (fetch-and-incorporate-auth-provider-details driver nil db-details))
  ([driver database-id {:keys [use-auth-provider auth-provider] :as db-details}]
   (if use-auth-provider
     (let [auth-provider (keyword auth-provider)]
       (driver/incorporate-auth-provider-details
        driver
        auth-provider
        (auth-provider/fetch-auth auth-provider database-id db-details)
        db-details))
     db-details)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        Workspace Isolation Utilities                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- instance-uuid-slug
  "Create a slug from the site UUID, taking the first character of each section."
  [site-uuid-string]
  (->> (str/split site-uuid-string #"-")
       (map first)
       (apply str)))

;; WARNING: Do NOT change this prefix. It is baked into existing workspace schemas in production databases.
;; Changing it would require extreme care for backwards compatibility. If you need to match against this
;; prefix, use [[workspace-isolated-schema?]] or [[workspace-isolated-schema-clause]] rather than hardcoding it.
(def ^:private workspace-isolated-prefix "mb__isolation_")
;; Escaped for SQL LIKE: underscores are wildcards, so we escape them with backslash.
;; The default escape character works across all supported app-database engines (H2, Postgres, MySQL, MariaDB),
;; so an explicit ESCAPE clause is not necessary.
(def ^:private workspace-isolated-like-pattern
  (str (str/replace workspace-isolated-prefix "_" "\\_") "%"))

(defn workspace-isolated-schema?
  "Returns true if the given schema name belongs to a workspace isolation namespace."
  [schema-name]
  (and (some? schema-name)
       (str/starts-with? schema-name workspace-isolated-prefix)))

(defn workspace-isolated-schema-clause
  "Returns a HoneySQL [:like column pattern] clause that matches workspace isolation schemas.
   `column` is typically `:schema`."
  [column]
  [:like column workspace-isolated-like-pattern])

(defn workspace-isolation-namespace-name
  "Generate namespace/database name for workspace isolation following mb__isolation_<slug>_<workspace-id> pattern.
  Uses 'namespace' as the generic term that maps to 'schema' in Postgres, 'database' in ClickHouse, etc."
  [workspace]
  (assert (some? (:id workspace)) "Workspace must have an :id")
  (let [instance-slug      (instance-uuid-slug (str (system/site-uuid)))
        clean-workspace-id (str/replace (str (:id workspace)) #"[^a-zA-Z0-9]" "_")]
    (format "%s%s_%s" workspace-isolated-prefix instance-slug clean-workspace-id)))

(defn workspace-isolation-user-name
  "Generate username for workspace isolation."
  [workspace]
  (let [instance-slug (instance-uuid-slug (str (system/site-uuid)))]
    (format "%s%s_%s" workspace-isolated-prefix instance-slug (:id workspace))))

(def ^:private workspace-password-char-sets
  "Character sets for password generation. Cycles through these to ensure representation from each."
  ["ABCDEFGHJKLMNPQRSTUVWXYZ"
   "abcdefghjkmnpqrstuvwxyz"
   "123456789"
   "!#$%&*+-="])

(defn random-workspace-password
  "Generate a random password suitable for most database engines.
   Ensures the password contains characters from all sets (uppercase, lowercase, digits, special)
   by cycling through the character sets. Result is shuffled for randomness.
   Every random draw comes from `SecureRandom`, since the password guards a database login."
  []
  (let [rng   (SecureRandom.)
        chars (ArrayList. ^java.util.Collection
               (map (fn [^String char-set] (.charAt char-set (.nextInt rng (count char-set))))
                    (take (+ 32 (.nextInt rng 32)) (cycle workspace-password-char-sets))))]
    (Collections/shuffle chars rng)
    (apply str chars)))

(defn- redact-msg
  "Replace all `secrets` in `msg` with `****`."
  [msg secrets]
  (reduce (fn [s secret] (str/replace s secret "****")) (or msg "") secrets))

(defn batch-exception
  "The per-statement exception hiding inside a `java.sql.BatchUpdateException`,
   or `t` itself for any other throwable. Rethrow this instead of the raw batch
   exception so failures read as the plain server error rather than `Batch
   entry N ... was aborted: ... Call getNextException to see other errors in
   the batch.`

   Connectors chain the underlying exception differently: pgjdbc (and its
   Redshift fork) via `.getNextException`, the MariaDB connector via
   `.getCause`. Connectors that chain nothing (e.g. mssql-jdbc) don't wrap the
   message in the first place, so the batch exception is returned as is."
  ^Throwable [^Throwable t]
  (if (instance? java.sql.BatchUpdateException t)
    (let [^java.sql.BatchUpdateException bue t]
      (or (.getNextException bue)
          (.getCause bue)
          bue))
    t))

(defn scrub-exceptions
  "Scrub `secrets` from the exception message and cause chain of `t`. Returns a new
   exception with every occurrence of each secret replaced by `****`. Use this to prevent
   credentials embedded in DDL SQL from leaking into logs via exception messages."
  [^Throwable t secrets]
  (let [msg   (redact-msg (ex-message t) secrets)
        cause (some-> (.getCause t) (scrub-exceptions secrets))]
    (cond
      (instance? clojure.lang.ExceptionInfo t)
      (ex-info msg (ex-data t) cause)

      (instance? java.sql.SQLException t)
      (let [^java.sql.SQLException sql-ex t
            next-ex (some-> (.getNextException sql-ex) (scrub-exceptions secrets))]
        (doto (java.sql.SQLException. msg (.getSQLState sql-ex) (.getErrorCode sql-ex) cause)
          (.setStackTrace (.getStackTrace t))
          (cond-> next-ex (.setNextException next-ex))))

      :else
      (doto (Exception. msg cause)
        (.setStackTrace (.getStackTrace t))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           Macaw parsing helpers                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

;; At some point, we may want a way for 3rd party drivers to opt in, but a public API deserves some hammock time.
(def trusted-for-table-permissions?
  "Do we trust that Macaw will not give us false negatives for tables referenced by a given query?"
  #{:h2 :mysql :postgres})

(def ^:const transform-temp-table-prefix
  "Prefix used for temporary tables created during transform execution."
  "mb_transform_temp_table")

(defn temp-table-name
  "Generate a temporary table name with a random suffix for uniqueness.

   Takes a `table` keyword like `:schema/table_name` where the namespace is the schema.

   Format: <prefix>_<random_suffix>"
  [_driver table]
  (let [schema (some-> table namespace)
        rand   (subs (str (random-uuid)) 0 8)]
    (keyword schema (str transform-temp-table-prefix "_" rand))))
