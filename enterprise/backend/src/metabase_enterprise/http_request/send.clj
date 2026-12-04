(ns metabase-enterprise.http-request.send
  "Sending a rendered request to a 3rd-party service: within the network policy, with each secret only to its
  origins, under a total deadline, and reading at most 1 MB of the response."
  (:require
   [clj-http.client :as http]
   [clj-http.conn-mgr :as conn-mgr]
   [clojure.string :as str]
   [metabase-enterprise.http-request.mask :as mask]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.settings :as http-request.settings]
   [metabase.util :as u]
   [metabase.util.http :as u.http]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr])
  (:import
   (java.io InputStream InterruptedIOException)
   (java.net MalformedURLException URL)
   (java.util Arrays)
   (java.util.concurrent TimeoutException)
   (org.apache.http.impl.conn BasicHttpClientConnectionManager)))

(set! *warn-on-reflection* true)

(def ^:private max-response-bytes 1048576)

(def ^:private identity-header-name "X-Metabase-Identity")

(def ^:private sender-headers
  "Lower-cased names of the headers only the sender sets. A `Host` header would send the request to another site on the
  server the URL names, past the origin a secret is bound to."
  #{"host" (u/lower-case-en identity-header-name)})

(defn origin
  "The `[scheme host port]` of `url`, lower-cased, with the scheme's default port when it names none; nil unless it is
  an http or https URL with a host. `java.net.URL` reads it, as clj-http does to pick the host it connects to, and it
  reads a host with an underscore (`crm_backend`), which `java.net.URI` doesn't."
  [url]
  (try
    (let [parsed (URL. ^String url)
          scheme (u/lower-case-en (.getProtocol parsed))
          host   (u/lower-case-en (.getHost parsed))]
      (when (and (#{"http" "https"} scheme) (not (str/blank? host)))
        [scheme host (let [port (.getPort parsed)]
                       (if (neg? port) (.getDefaultPort parsed) port))]))
    (catch MalformedURLException _
      nil)))

(defn origin-string
  "`scheme://host[:port]` for an [[origin]], without the port when it is the scheme's default."
  [[scheme host port]]
  (str scheme "://" host (when-not (= port ({"http" 80 "https" 443} scheme)) (str ":" port))))

(defn allowed-origin?
  "Whether `request-origin`, an [[origin]], is one of `allowed`, origins as typed (`scheme://host[:port]`), each parsed
  by [[origin]] before comparing. An entry that isn't an origin, as one with a path, or that doesn't parse matches
  nothing, and neither does a nil `request-origin`."
  [request-origin allowed]
  (boolean
   (and request-origin
        (some #(and (mr/validate ::http-request.schema/origin %)
                    (when-let [allowed-origin (origin %)]
                      (= request-origin allowed-origin)))
              allowed))))

(defn- failure
  "An error with `message`, every value of `secret-values` masked in it."
  [status-code error-code message secret-values]
  (ex-info (mask/mask message secret-values) {:status-code status-code :error-code error-code}))

(defn- check-secret-origins
  "Throws a 400 `not-configured` unless each secret of `secret-names` is among `secrets` and has `request-origin` among
  its `allowed_hosts`, compared as parsed origins. An allowed host that isn't an origin, as one with a path, matches
  nothing."
  [request-origin secret-names secrets secret-values]
  (doseq [secret-name (sort secret-names)]
    (let [{:keys [allowed_hosts] :as secret} (get secrets secret-name)]
      (when-not secret
        (throw (failure 400 "not-configured" (tru "{0} is not set." (str "{{secrets." secret-name "}}")) secret-values)))
      (when-not (allowed-origin? request-origin allowed_hosts)
        (throw (failure 400 "not-configured"
                        (tru "The secret {0} can''t be sent to {1}." secret-name (origin-string request-origin))
                        secret-values))))))

(defn- checked-origin
  "The [[origin]] of `url`. Throws a 400 `host-not-allowed` unless it is an http or https URL with a host."
  [url secret-values]
  (or (origin url)
      (throw (failure 400 "host-not-allowed" (tru "The URL must be an http or https URL with a host.") secret-values))))

(defn check-secret-origins!
  "Throws what [[send!]] throws for `rendered` before it connects, `secrets` being its `:secrets`: a 400
  `host-not-allowed` for a URL that isn't http or https with a host, and a 400 `not-configured` for a secret the
  request uses that isn't among `secrets` or isn't bound to the URL's origin. Every secret value of `secrets` is masked
  in the message."
  [{:keys [url secret-names]} secrets]
  (let [secret-values (keep :value (vals secrets))]
    (check-secret-origins (checked-origin url secret-values) secret-names secrets secret-values)))

(defn- host-not-allowed [policy host secret-values]
  (failure 400 "host-not-allowed"
           (tru "The host {0} is on a network that HTTP requests may not reach under the {1} network policy."
                host (name policy))
           secret-values))

(defn- seconds [timeout-ms]
  (.toPlainString (.stripTrailingZeros (BigDecimal/valueOf (long timeout-ms) 3))))

(defn- upstream-timeout [timeout-ms secret-values]
  (failure 504 "upstream-timeout" (tru "The request timed out after {0} s." (seconds timeout-ms)) secret-values))

(defn request-headers
  "The headers [[send!]] sends for `rendered`: its headers, without those only the sender sets, plus its content type
  and `identity-value`, the value of the `X-Metabase-Identity` header, or nil for none."
  [{:keys [headers content-type]} identity-value]
  (cond-> (into {} (remove #(sender-headers (u/lower-case-en (key %)))) headers)
    content-type   (assoc "Content-Type" content-type)
    identity-value (assoc identity-header-name identity-value)))

(defn- read-capped
  "Up to [[max-response-bytes]] of `in`, and whether it held more. Never reads past one byte beyond the cap."
  [^InputStream in]
  (let [^bytes body (if in (.readNBytes in (int (inc max-response-bytes))) (byte-array 0))]
    (if (> (alength body) max-response-bytes)
      {:body-bytes (Arrays/copyOf body (int max-response-bytes)) :truncated? true}
      {:body-bytes body :truncated? false})))

(defn- fetch
  "Send `rendered` through `connection-manager` and read the response."
  [{:keys [method url body-bytes] :as rendered} {:keys [timeout-ms identity-header]} connection-manager]
  (let [response (http/request {:method                       method
                                :url                          url
                                :headers                      (request-headers rendered identity-header)
                                :body                         body-bytes
                                :as                           :stream
                                :throw-exceptions             false
                                :redirect-strategy            :none
                                :use-header-maps-in-response? false
                                :connection-manager           connection-manager
                                :connection-timeout           timeout-ms
                                :socket-timeout               timeout-ms})]
    ;; the stream is never closed here: closing it reads the rest of a length-delimited or chunked body first, so the
    ;; connection manager is shut down instead, which drops the connection
    (merge (select-keys response [:status :headers])
           (read-capped (:body response)))))

(defn- deadline-error
  "The error to throw for `e`, what sending threw before the deadline."
  [^Throwable e {:keys [timeout-ms]} policy request-origin secret-values]
  (cond
    (:ssrf (u/all-ex-data e))
    (let [host (second request-origin)]
      ;; the only trace a host that rebinds to a refused address leaves
      (log/warnf "Refused an HTTP request to %s: it resolves to an address the %s network policy does not permit"
                 (mask/mask host secret-values) (name policy))
      (host-not-allowed policy host secret-values))

    (some #(instance? InterruptedIOException %) (take-while some? (iterate ex-cause e)))
    (upstream-timeout timeout-ms secret-values)

    :else
    (do
      ;; not the exception itself: its message and causes can hold the URL, and a secret in it
      (log/infof "An HTTP request to %s failed: %s"
                 (mask/mask (origin-string request-origin) secret-values)
                 (mask/mask (str (.getName (class e)) ": " (ex-message e)) secret-values))
      (failure 502 "upstream-unavailable" (tru "The request failed before a response arrived.") secret-values))))

(mu/defn send! :- [:map {:closed true}
                   [:status     :int]
                   [:headers    [:map-of :string :any]]
                   [:body-bytes bytes?]
                   [:truncated? :boolean]]
  "Send `rendered`, a request [[metabase-enterprise.http-request.render/render-request]] returns, and return the raw response: its
  status, headers as their names came, but for `Set-Cookie`, which the HTTP client takes out, at most 1048576 bytes of
  its body, and whether the body held more.

  `opts`:
  - `:timeout-ms`, the total deadline, from before connecting to the last byte read
  - `:secrets`, each secret by name as `{:value :allowed_hosts}`: every secret the request uses (`:secret-names`) must
    be here with the request's origin among its `allowed_hosts`, which are origins compared parsed, with the default
    ports filled in
  - `:identity-header`, the value of the `X-Metabase-Identity` header, or nil for none

  Redirects are never followed, and a `Host` or `X-Metabase-Identity` header of `rendered` is dropped.

  Throws an `ex-info` with `{:status-code :error-code}`: 400 `not-configured` for a secret that isn't given or isn't
  bound to the origin, 400 `host-not-allowed` for a URL that isn't http or https with a host or a host the
  `http-request-allowed-networks` policy refuses, 504 `upstream-timeout` at the deadline, and 502
  `upstream-unavailable` when no response arrives. Every secret value of `:secrets` is masked in its message, which
  for those of 400 names the secret or host, and logs never hold one."
  [{:keys [url secret-names] :as rendered} :- [:map
                                               [:method       :keyword]
                                               [:url          :string]
                                               [:headers      [:map-of :string :string]]
                                               [:body-bytes   [:maybe bytes?]]
                                               [:content-type [:maybe :string]]
                                               [:secret-names [:set :string]]]
   {:keys [timeout-ms secrets] :as opts} :- [:map {:closed true}
                                             [:timeout-ms      [:int {:min 1 :max 30000}]]
                                             [:secrets         {:optional true}
                                              [:map-of :string [:map
                                                                [:value         :string]
                                                                [:allowed_hosts [:sequential :string]]]]]
                                             [:identity-header {:optional true} [:maybe :string]]]]
  (let [secret-values  (keep :value (vals secrets))
        policy         (http-request.settings/http-request-allowed-networks)
        request-origin (checked-origin url secret-values)
        host           (second request-origin)
        proxied?       (u.http/jvm-proxied-url? url)]
    (check-secret-origins request-origin secret-names secrets secret-values)
    ;; Behind a JVM proxy a resolver only sees the proxy, which the operator put there on purpose and which is trusted,
    ;; so the target is checked here instead; the proxy resolves it on its own. Otherwise the resolver checks every
    ;; address at connect time, which a rebinding host can't get past.
    (when (and proxied? (not (u.http/host-allowed-for-network-policy? policy host)))
      (throw (host-not-allowed policy host secret-values)))
    (let [^BasicHttpClientConnectionManager connection-manager
          (conn-mgr/make-regular-conn-manager {:dns-resolver   (when-not proxied?
                                                                 (u.http/network-policy-dns-resolver policy))
                                               :socket-timeout timeout-ms})]
      (try
        (u/with-timeout timeout-ms
          (fetch rendered opts connection-manager))
        (catch TimeoutException _
          (throw (upstream-timeout timeout-ms secret-values)))
        (catch Throwable e
          (throw (deadline-error e opts policy request-origin secret-values)))
        (finally
          ;; cancelling the future doesn't end a read still waiting for bytes; closing the connection does
          (.shutdown connection-manager))))))
