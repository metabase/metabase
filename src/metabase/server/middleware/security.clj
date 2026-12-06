(ns metabase.server.middleware.security
  "Ring middleware for adding security-related headers to API responses."
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [environ.core :as env]
   [java-time.api :as t]
   [metabase.analytics.core :as analytics]
   [metabase.config.core :as config]
   [metabase.embedding.settings :as embedding.settings]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.request.core :as request]
   [metabase.server.middleware.isolated-origin :as mw.isolated-origin]
   [metabase.server.settings :as server.settings]
   [metabase.settings.core :as setting]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [ring.util.codec :refer [base64-encode]])
  (:import
   (java.net URI)
   (java.security MessageDigest SecureRandom)))

(set! *warn-on-reflection* true)

(def script-nonce-response-key
  "Response key that opts a response into a `script-src` nonce. Set it on server-rendered documents whose
  inline script body varies per request, so no build-time hash can cover them. Everything else is expected
  to use the hashes in [[inline-js-hashes]]."
  ::script-nonce?)

(defn- generate-nonce
  "Generates a random nonce of 10 characters to add to the `Content-Security-Policy` header so that only
   style elements with the same nonce will be allowed to apply. The app document hands this value to page
   JS, which needs it to inject styles at runtime (global style sheets, CodeMirror, ECharts). The server generates a
   unique nonce value each time it sends a response. `script-src` only carries the nonce for responses that
   set [[script-nonce-response-key]]. For more information see
   https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Content-Security-Policy/style-src."
  []
  (let [chars         "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        secure-random (SecureRandom.)]
    (apply str (repeatedly 10 #(get chars (.nextInt secure-random (count chars)))))))

(defonce ^:private ^:const inline-js-hashes
  (letfn [(file-hash [resource-filename]
            (base64-encode
             (.digest (doto (MessageDigest/getInstance "SHA-256")
                        (.update (.getBytes (slurp (io/resource resource-filename))))))))]
    (mapv file-hash [;; inline script in index.html that sets `MetabaseBootstrap` and the like
                     "frontend_client/inline_js/index_bootstrap.js"
                     ;; inline script in init.html
                     "frontend_client/inline_js/init.js"
                     ;; inline script in init.html to handle errors when grabbing app scripts
                     "frontend_client/inline_js/asset_loading_error.js"])))

(defn- cache-prevention-headers
  "Headers that tell browsers not to cache a response."
  []
  {"Cache-Control" "max-age=0, no-cache, must-revalidate, proxy-revalidate"
   "Expires"        "Tue, 03 Jul 2001 06:00:00 GMT"
   "Last-Modified"  (t/format :rfc-1123-date-time (t/zoned-date-time))})

(def cache-far-future-headers
  "Headers that tell browsers to cache a static resource for a long time."
  {"Cache-Control" "public, max-age=31536000"})

(def ^:private ^:const strict-transport-security-header
  "Tell browsers to only access this resource over HTTPS for the next year (prevent MTM attacks). (This only applies if
  the original request was HTTPS; if sent in response to an HTTP request, this is simply ignored)"
  {"Strict-Transport-Security" "max-age=31536000"})

(def ^:private url-scheme-pattern
  "RFC 3986 generic URI scheme syntax: a letter followed by any number of letters, digits, `+`, `-`,
   or `.`. We don't restrict this to a closed set of known schemes (`http`, `app`, ...) since MCP
   clients are free to register arbitrary custom schemes (e.g. `vscode-webview`, `chrome-extension`,
   `electron`). Schemes are case-insensitive; callers that need case-insensitive matching normalize
   case themselves."
  "[a-zA-Z][a-zA-Z0-9+.\\-]*")

(def ^:private url-domain-pattern
  "Valid characters for a CORS origin's domain: standard hostname/IPv4 labels (letters, digits,
   hyphens, separated by dots), plus `*` so wildcard entries like `*.example.com` are still accepted."
  "[a-zA-Z0-9*](?:[a-zA-Z0-9*-]*[a-zA-Z0-9*])?(?:\\.[a-zA-Z0-9*](?:[a-zA-Z0-9*-]*[a-zA-Z0-9*])?)*")

(def ^:private url-host-pattern
  "Bracketed IPv6 literal (e.g. `[::1]`) or a hostname/IPv4/wildcard domain."
  (str "\\[[^\\]]+\\]|" url-domain-pattern))

(def ^:private url-pattern
  (re-pattern (str "^(?:(" url-scheme-pattern ")://)?(" url-host-pattern ")(?::(\\d+|\\*))?$")))

(defn try-parse-url
  "Like `parse-url` but returns nil silently on unparsable input. Use this when the caller is parsing
   client-controlled data (e.g. `Origin`/`Host` headers) where bad input is expected and shouldn't
   fill the error logs."
  [url]
  (if (= url "*")
    {:protocol nil :domain "*" :port "*"}
    (let [[_ protocol domain port] (re-matches url-pattern url)]
      (when domain
        {:protocol protocol :domain domain :port port}))))

(defn parse-url
  "Returns an object with protocol, domain and port for the given url. Logs an error when the input
   doesn't parse — appropriate for server-side config (where bad input indicates a misconfiguration).
   For client-controlled input prefer [[try-parse-url]]."
  [url]
  (or (try-parse-url url)
      (do (log/errorf "Invalid URL: %s" url) nil)))

(def ^:private url-authority-pattern
  ;;                  _________________________________$1_____________________________________
  (re-pattern (str "^((?:" url-scheme-pattern "://)?(?:" url-host-pattern ")(?::(?:\\d+|\\*))?)(?:/.*)?$")))

(defn- strip-origin-path
  "Strips a trailing `/path` from a URL. Used both for admin-entered CORS origin entries and for deriving
   the map tile server origin. Origins have no path component by definition (just scheme + host + port),
   so a bare trailing slash pasted into an allowlist setting (e.g. `http://localhost:6274/`) shouldn't
   silently make that entry fail to parse and drop out of the allowlist. Entries with a real path are
   rejected at save time (see the setting's `:setter`); this only needs to normalize bare trailing
   slashes and any non-trivial paths saved before that validation existed."
  [url]
  (str/replace url url-authority-pattern "$1"))

(defn- add-wildcard-entries
  "Adds a wildcard prefix `.*` to the domain part of the given `domain-or-url` string.

  Only adds the wildcard entry when the given domain does not have a subdomain already,
  with the exception of single name domains like 'localhost' which should not have the wildcard prefix.

  This is done because we won't know if the typical iframe src URL will include a www or not.

  For example,
  youtube.com typically won't work because the iframe src is https://www.youtube.com/whatever. So we add *.youtube.com to cover this case.
  But, *.twitter.com won't work for the inverse reason; the iframe src is https://twitter.com/whatever and adding the wildcard fails to match.

  So, we'll double things up and include both the wildcard and non-wildcard entry. We still keep the logic of not adding a wildcard when a
  subdomain is already specified because we want to treat this case as the user being more specific and thus intentionally less permissive."
  [domain-or-url]
  (let [{:keys [protocol domain port]} (parse-url (str/replace domain-or-url #"/$" ""))
        ;; Strip only a *leading* `www.` label (anchored, escaped dot). An unescaped, unanchored
        ;; `#"www."` ate `www` + the next char — mangling `wwwevil.com` and dropping `www2.*` hosts.
        base-domain (some-> domain (str/replace #"^www\." ""))]
    (when base-domain
      (let [split-domain (str/split base-domain #"\.")
            new-domains  (cond-> (if (= (count split-domain) 2)
                                   [base-domain (format "*.%s" base-domain)]
                                   [base-domain])
                           (str/starts-with? domain "www.") (conj (format "www.%s" base-domain)))]
        (for [new-domain new-domains]
          (str (when protocol (format "%s://" protocol))
               new-domain
               (when (and port (not= base-domain "*")) (format ":%s" port))))))))

(def ^:private always-allowed-iframe-hosts
  ["'self'"
   "https://www.metabase.com/"
   "https://metabase.com/"])

(def ^:private always-allowed-resource-hosts
  "Implicitly-allowed `img-src`/`font-src` hosts: our own origin and `data:` URIs."
  ["'self'" "data:"])

(defn- parse-hosts-string
  "Split a comma/whitespace-separated `hosts-string` into individual hosts, adding wildcard prefixes as needed."
  [hosts-string]
  (->> (str/split (or hosts-string "") #"[ ,\s\r\n]+")
       (remove str/blank?)
       (mapcat add-wildcard-entries)))

(defn- parse-allowed-iframe-hosts*
  [hosts-string]
  (into always-allowed-iframe-hosts (parse-hosts-string hosts-string)))

(def ^{:doc "Parse the string of allowed iframe hosts, adding wildcard prefixes as needed."}
  parse-allowed-iframe-hosts
  (memoize parse-allowed-iframe-hosts*))

(defn- parse-allowed-resource-hosts*
  [hosts-string]
  (into always-allowed-resource-hosts (parse-hosts-string hosts-string)))

(def ^{:doc "Parse a string of allowed resource hosts (e.g. for `img-src`), adding wildcard prefixes as needed."}
  parse-allowed-resource-hosts
  (memoize parse-allowed-resource-hosts*))

(defn- bracket-ipv6-host
  "`URI#getHost` returns IPv6 literals unbracketed, but CSP origins require the brackets."
  [host]
  (if (and (str/includes? host ":") (not (str/starts-with? host "[")))
    (str "[" host "]")
    host))

(defn- font-file-src->origin
  "Extract the `scheme://host[:port]` origin from a custom font file `src` URL, or nil if it is
  blank, relative, or unparseable."
  [src]
  (when (and (string? src) (not (str/blank? src)))
    (try
      (let [uri    (URI. src)
            scheme (.getScheme uri)
            host   (some-> uri .getHost bracket-ipv6-host)
            port   (.getPort uri)]
        (when (and scheme host)
          (str scheme "://" host (when (pos? port) (str ":" port)))))
      (catch Exception _ nil))))

(defn- application-font-files->hosts
  "Origins of any custom font files configured via the `application-font-files` setting, so that
  `font-src` allows the fonts an admin has explicitly opted into without a separate setting."
  []
  (->> (setting/get-value-of-type :json :application-font-files)
       (keep (comp font-file-src->origin :src))
       distinct
       vec))

(defn- map-tile-server->hosts
  "Origin of the configured `map-tile-server-url` (OpenStreetMap or a custom server), so that `img-src`
  allows map visualizations to load their tiles. The `{s}` subdomain placeholder becomes a `*` wildcard
  and the `{z}/{x}/{y}` path is dropped; blank or relative templates yield no host."
  []
  (let [origin (some-> (setting/get-value-of-type :string :map-tile-server-url)
                       not-empty
                       (str/replace "{s}" "*")
                       strip-origin-path)]
    (if (and origin (try-parse-url origin))
      [origin]
      [])))

(def ^:private frontend-dev-port (or (env/env :mb-frontend-dev-port) "8080"))
(def ^:private frontend-address (str "http://localhost:" frontend-dev-port))
(def ^:private cljs-dev-port (or (env/env :mb-cljs-dev-port) "9630"))

(defenterprise data-app-connect-src-hosts
  "Origins the data app identified by `slug` may reach (its `allowed_hosts`),
   added to the data-app iframe document's CSP `connect-src` so the sandboxed
   bundle can `fetch`/XHR them. Returns `[]` in OSS, when the `:data-apps`
   feature is absent, or when there's no enabled app for `slug`. EE
   implementation: [[metabase-enterprise.data-apps.csp]]."
  metabase-enterprise.data-apps.csp
  [_slug]
  [])

(declare drop-instance-origin)

(defn- content-security-policy-header
  "`Content-Security-Policy` header. See https://content-security-policy.com for more details."
  [{:keys [nonce script-nonce? data-app-iframe? data-app-connect-hosts allow-blob-img? allow-eval?
           permission-preview?]}]
  {"Content-Security-Policy"
   (str/join
    (for [[k vs] {:default-src  ["'none'"]
                  :script-src   (concat
                                 ["'self'"
                                  ;; Only responses that set [[script-nonce-response-key]] get a nonce here.
                                  ;; The app document deliberately does not: its inline scripts are covered by
                                  ;; the hashes below, and it hands the nonce to page JS so styles can be
                                  ;; injected at runtime, which would make a `script-src` nonce reachable by
                                  ;; anything that can read the page.
                                  ;; In dev mode 'unsafe-inline' covers this; adding a nonce there would
                                  ;; cause the browser to ignore 'unsafe-inline' per the CSP spec.
                                  (when (and nonce script-nonce? (not config/is-dev?))
                                    (format "'nonce-%s'" nonce))
                                  "https://maps.google.com"
                                  "https://accounts.google.com"
                                  (when (analytics/anon-tracking-enabled)
                                    "https://www.google-analytics.com")
                                  ;; for webpack hot reloading
                                  (when config/is-dev?
                                    frontend-address)
                                  ;; for react dev tools to work in Firefox until resolution of
                                  ;; https://github.com/facebook/react/issues/17997
                                  (when config/is-dev?
                                    "'unsafe-inline'")]
                                 ;; CLJS REPL
                                 (when config/is-dev?
                                   ["'unsafe-eval'"
                                    (str "http://localhost:" cljs-dev-port)])
                                 ;; Near-Membrane needs `eval`. Same-origin, the realm host
                                 ;; (`/api/ee/browser-sandboxing/sandbox-host`) holds that grant so the cookie-bearing
                                 ;; document doesn't. On the isolated origin there is no session cookie and no realm
                                 ;; host, so the membrane uses an `about:blank` realm that inherits this CSP (the
                                 ;; frontend picks it: `realmHostUrl` in the data-app runtime's `loader.ts`).
                                 (when allow-eval?
                                   ["'unsafe-eval'"])
                                 (when-not config/is-dev?
                                   (map (partial format "'sha256-%s'") inline-js-hashes)))
                  :child-src    ["'self'"
                                 "https://accounts.google.com"]
                  :style-src    ["'self'"
                                 ;; See [[generate-nonce]].
                                 (when (and nonce (not data-app-iframe?))
                                   (format "'nonce-%s'" nonce))
                                 ;; Custom data apps render into an isolated iframe whose outer document only owns
                                 ;; the iframe boundary. Allowing inline styles here lets single-file uploaded apps
                                 ;; style their own sandboxed document without relaxing the main app CSP.
                                 (when data-app-iframe?
                                   "'unsafe-inline'")
                                 ;; for webpack hot reloading
                                 (when config/is-dev?
                                   frontend-address)
                                 ;; CLJS REPL
                                 (when config/is-dev?
                                   (str "http://localhost:" cljs-dev-port))
                                 "https://accounts.google.com"]
                  :style-src-attr ["'self'"]
                  :frame-src    (into (if (some? data-app-connect-hosts)
                                        ;; Internal data-app docs can frame `'self'` and the app's
                                        ;; `allowed_hosts`, not the instance-wide iframe hosts. The
                                        ;; external bootstrap shell allows HTTP(S) until the authorized
                                        ;; app policy is installed before bundle evaluation.
                                        (into ["'self'"] data-app-connect-hosts)
                                        ;; No `'self'` for the permission preview: a page of this Metabase
                                        ;; framed in it would send the admin's cookie, not the preview token,
                                        ;; so it would run as the admin and outside the preview's read-only rule.
                                        ;; Nor this instance under another spelling, for the same reason. Only the
                                        ;; admin's hosts are checked: the origin check logs `'self'` and
                                        ;; `https://www.metabase.com/` as invalid URLs.
                                        (if permission-preview?
                                          (into (filterv (complement #{"'self'"}) always-allowed-iframe-hosts)
                                                (drop-instance-origin
                                                 (parse-hosts-string (server.settings/allowed-iframe-hosts))))
                                          (parse-allowed-iframe-hosts (server.settings/allowed-iframe-hosts))))
                                      ;; Every page needs it: the main app opens `/apps/<slug>` without a reload, under
                                      ;; the policy of the page it loaded first.
                                      (some-> (server.settings/isolated-origin) vector))
                  :font-src     (into (cond-> always-allowed-resource-hosts
                                        config/is-dev? (conj frontend-address))
                                      (application-font-files->hosts))
                  :img-src      (let [restricted (cond-> (into (parse-allowed-resource-hosts (server.settings/csp-img-allowed-hosts))
                                                               (map-tile-server->hosts))
                                                   config/is-dev? (conj frontend-address))]
                                  (cond-> (cond
                                            ;; Internal data-app docs avoid `*`: an ungated image could
                                            ;; send the user's data off-origin. Use `'self'`, the admin's
                                            ;; "Allowed domains for images", blob:, and the app's
                                            ;; `allowed_hosts`. The external bootstrap shell allows
                                            ;; HTTP(S) until the authorized app policy is installed. On
                                            ;; the isolated origin those hosts are `*` until the app's own
                                            ;; policy narrows them: see `:data-app-connect-hosts` in
                                            ;; [[add-security-headers*]].
                                            data-app-iframe?                  (into restricted data-app-connect-hosts)
                                            (server.settings/csp-img-enabled) restricted
                                            :else                             (into ["*"] always-allowed-resource-hosts))
                                    ;; Data apps and the EAJS embed page both load custom viz icons
                                    ;; as blob: <img> URLs (see the callers of `:allow-blob-img?`).
                                    ;; `*` does not cover the blob: scheme, so it is listed either way.
                                    allow-blob-img? (conj "blob:")))
                  :connect-src  (into
                                 ["'self'"
                                  ;; Google Identity Services
                                  "https://accounts.google.com"
                                  ;; MailChimp. So people can sign up for the Metabase mailing list in the sign up process
                                  "metabase.us10.list-manage.com"
                                  ;; Snowplow analytics
                                  (when (analytics/anon-tracking-enabled)
                                    (setting/get-value-of-type :string :snowplow-url))
                                  (when (analytics/anon-tracking-enabled)
                                    (analytics/metaplow-url))
                                  ;; Webpack dev server
                                  (when config/is-dev?
                                    (str "*:" frontend-dev-port " ws://*:" frontend-dev-port))
                                  ;; CLJS REPL
                                  (when config/is-dev?
                                    (str "ws://*:" cljs-dev-port))]
                                 ;; Internal data-app docs use per-app `allowed_hosts` for
                                 ;; sandbox fetch/XHR. The external bootstrap shell allows HTTP(S) until
                                 ;; the authorized app policy is installed. `'self'` remains for
                                 ;; host-side SDK calls.
                                 (when data-app-iframe? data-app-connect-hosts))
                  :manifest-src ["'self'"]
                  :media-src    ["www.metabase.com"]
                  :form-action  (when data-app-iframe?
                                  ;; Restrict HTML form submissions to allowed hosts, so data apps
                                  ;; can't submit forms to Metabase APIs using the user's session.
                                  (if (seq data-app-connect-hosts)
                                    data-app-connect-hosts
                                    ["'none'"]))}
          :when vs]
      (format "%s %s; " (name k) (str/join " " vs))))})

(def ^:private csp-unsafe-char-re
  "Chars that let an embedding-origin token escape the `frame-ancestors` directive: `;` (starts a
   directive), `,` (starts a policy), and control chars (CR/LF header injection). Ordinary
   whitespace is already removed by tokenizing on it."
  #"[;,\p{Cntrl}]")

(defn- valid-embedding-origins
  "Drop any embedding-origin token with a CSP-structural char, so the rest can be spliced into
   `frame-ancestors`/`X-Frame-Options` without injecting a directive. nil if none remain."
  [raw]
  (some->> (str/split (or raw "") #"\s+")
           (remove str/blank?)
           (remove #(re-find csp-unsafe-char-re %))
           seq
           (str/join " ")))

(defn- interactive-embedding-origins
  "The configured interactive-embedding app origins (validated to structurally-safe origins),
   when interactive embedding is enabled; otherwise nil."
  []
  (and (setting/get-value-of-type :boolean :enable-embedding-interactive)
       (valid-embedding-origins
        (setting/get-value-of-type :string :embedding-app-origins-interactive))))

(declare site-origin)

(defn- frame-ancestors-value
  "The `frame-ancestors` CSP source-list for a given framing `mode`:
   `:any` (open embedding), `:self` (same-origin only, e.g. the internal data-app
   iframe), `:main-app` (the site URL's origin, for the data-app iframe on the isolated origin),
   or `:none` (no framing, unless interactive embedding is configured)."
  [mode]
  (case mode
    :any      "*"
    :self     "'self'"
    ;; The site URL's origin: a source with a path matches no framing page.
    :main-app (if-let [{:keys [protocol domain port]} (site-origin)]
                (str protocol "://" domain (some->> port (str ":")))
                "'self'")
    (or (interactive-embedding-origins) "'none'")))

(defn- content-security-policy-header-with-frame-ancestors
  [{:keys [frame-ancestors-mode] :as options}]
  (update (content-security-policy-header (dissoc options :frame-ancestors-mode))
          "Content-Security-Policy"
          #(format "%s frame-ancestors %s;" % (frame-ancestors-value frame-ancestors-mode))))

(defn- x-frame-options-header
  "Legacy `X-Frame-Options` companion to the CSP `frame-ancestors` (for browsers
   that don't honor the latter). Omitted for `:any` (open embedding)."
  [mode]
  (case mode
    :any  nil
    ;; X-Frame-Options can't allow another origin (browsers ignore ALLOW-FROM), so only
    ;; `frame-ancestors` restricts it.
    :main-app nil
    :self {"X-Frame-Options" "SAMEORIGIN"}
    {"X-Frame-Options" (if-let [eao (interactive-embedding-origins)]
                         (format "ALLOW-FROM %s" (-> eao (str/split #" ") first))
                         "DENY")}))

(defn approved-domain?
  "Checks if the domain is compatible with the reference one"
  [domain reference-domain]
  (or (= reference-domain "*")
      (if (str/starts-with? reference-domain "*.")
        (str/ends-with? domain (str/replace-first reference-domain "*." "."))
        (= domain reference-domain))))

(defn approved-protocol?
  "Checks if the protocol is compatible with the reference one"
  [protocol reference-protocol]
  (if (nil? reference-protocol)
    ;; When the approved origin has no protocol (e.g., "localhost"),
    ;; treat it as allowing only HTTP or HTTPS. Custom schemes like
    ;; app:// must be explicitly specified in the approved origins.
    (contains? #{"http" "https"} protocol)
    (= protocol reference-protocol)))

(defn approved-port?
  "Checks if the port is compatible with the reference one"
  [port reference-port]
  (or
   (= reference-port "*")
   (= port reference-port)))

(defn- parse-approved-origins*
  [approved-origins-raw]
  (let [urls (str/split approved-origins-raw #" +")]
    (keep (comp parse-url strip-origin-path) urls)))

;; [[parse-approved-origins]] runs on essentially every API response via [[approved-origin?]]. Cache the parse (and
;; its `Invalid URL` logging) against the origins string, which is a slow-moving global. A small LRU bound fits the few
;; distinct strings callers pass -- the merged SDK+MCP allowlist and the MCP-only one -- without either evicting the
;; other.
(def ^{:arglists '([approved-origins-raw])}
  parse-approved-origins
  "Parses the space separated string of approved origins. Result is LRU-cached against the string."
  (memoize/lru parse-approved-origins* :lru/threshold 4))

(def ^:private loopback-hosts
  "Set of hostnames/IPs that represent loopback addresses.
   Note: IPv6 addresses come from parse-url with brackets, e.g. [::1]"
  #{"localhost" "127.0.0.1" "[::1]"})

(defn- localhost-origin?
  "Returns true if the origin is a loopback address (localhost, 127.0.0.1, or ::1) on any port"
  [raw-origin]
  (when raw-origin
    (let [origin (try-parse-url raw-origin)]
      (and origin
           (contains? loopback-hosts (u/lower-case-en (:domain origin)))))))

(mu/defn approved-origin?
  "Returns true if `origin` should be allowed for CORS based on the `approved-origins`"
  [raw-origin :- [:maybe :string]
   approved-origins-raw :- [:maybe :string]]
  (boolean
   (or
    ;; Allow localhost origins unless explicitly disallowed
    (and (localhost-origin? raw-origin)
         (not (server.settings/disable-cors-on-localhost)))
    ;; Check against approved origins list
    (when (and (seq raw-origin) (seq approved-origins-raw))
      (let [approved-list (parse-approved-origins approved-origins-raw)
            origin        (try-parse-url raw-origin)]
        (when origin
          (some (fn [approved-origin]
                  (and
                   (approved-domain? (:domain origin) (:domain approved-origin))
                   (approved-protocol? (:protocol origin) (:protocol approved-origin))
                   (approved-port? (:port origin) (:port approved-origin))))
                approved-list)))))))

(defn access-control-headers
  "Returns headers for CORS requests. `cors` can supply an `:origins-fn` and a
  `:sandbox-origin?-fn` for origins owned by a higher-level module."
  ([origin approved-origins]
   (access-control-headers origin approved-origins nil))
  ([origin approved-origins {:keys [origins-fn sandbox-origin?-fn]}]
   (let [extra-origins      (when origins-fn (origins-fn))
         all-origins        (str/trim (str approved-origins " " extra-origins))
         localhost-allowed? (and (localhost-origin? origin) (not (server.settings/disable-cors-on-localhost)))
         sandbox-origin?    (boolean (and sandbox-origin?-fn (sandbox-origin?-fn origin)))]
     (when (or (seq all-origins) localhost-allowed? sandbox-origin?)
       (merge
        (when (or (approved-origin? origin all-origins) sandbox-origin?)
          {"Access-Control-Allow-Origin" origin
           "Vary"                        "Origin"})
        {"Access-Control-Allow-Headers"  "*"
         "Access-Control-Allow-Methods"  "*"
         "Access-Control-Expose-Headers" (str "Content-Disposition, X-Metabase-Anti-CSRF-Token, X-Metabase-Version, "
                                              "X-Metabase-Workspaces-Version, Mcp-Session-Id, X-Metabase-Result-Age, "
                                              "X-Metabase-Result-TTL, Cache-Status, Retry-After")
         ;; Needed for Embedding SDK. Should cache preflight requests for the specified number of seconds.
         "Access-Control-Max-Age"  "60"})))))

(defn security-headers
  "Fetch a map of security headers that should be added to a response based on the passed options.
   `:frame-ancestors` controls clickjacking protection: `:any` (open embedding),
   `:self` (same-origin only), `:main-app` (the site URL's origin), or `:none` (default — no framing unless
   interactive embedding is configured). `:script-nonce?` adds the nonce to `script-src`, see
   [[script-nonce-response-key]]. `:allow-eval?` adds `'unsafe-eval'` to `script-src`."
  [& {:keys [origin nonce script-nonce? frame-ancestors allow-cache? data-app-iframe? data-app-connect-hosts
             allow-blob-img? allow-eval? permission-preview? cors]
      :or   {frame-ancestors :none, allow-cache? false, script-nonce? false, data-app-iframe? false,
             allow-blob-img? false, allow-eval? false, permission-preview? false}}]
  (merge
   (if allow-cache? cache-far-future-headers (cache-prevention-headers))
   strict-transport-security-header
   (content-security-policy-header-with-frame-ancestors {:frame-ancestors-mode   frame-ancestors
                                                         :nonce                  nonce
                                                         :script-nonce?          script-nonce?
                                                         :data-app-iframe?       data-app-iframe?
                                                         :data-app-connect-hosts data-app-connect-hosts
                                                         :allow-blob-img?        allow-blob-img?
                                                         :allow-eval?            allow-eval?
                                                         :permission-preview?    permission-preview?})
   (access-control-headers origin (embedding.settings/embedding-app-origins-sdk) cors)
   ;; Tell browsers not to render our site as an iframe (prevent clickjacking)
   (x-frame-options-header frame-ancestors)
   {;; Prevent Flash / PDF files from including content from site.
    "X-Permitted-Cross-Domain-Policies" "none"
    ;; Tell browser not to use MIME sniffing to guess types of files -- protect against MIME type confusion attacks
    "X-Content-Type-Options"            "nosniff"}
   ;; Add Cross-Origin headers from environment variables if set
   (when-let [corp (env/env :mb-cross-origin-resource-policy)]
     {"Cross-Origin-Resource-Policy" corp})
   (when-let [coep (env/env :mb-cross-origin-embedder-policy)]
     {"Cross-Origin-Embedder-Policy" coep})))

(defn- always-allow-cors?
  "Returns true if the request/response should have CORS headers added."
  [request response]
  ;; Needed for showing errors in the SDK when embedding or SSO is disabled.
  (and (= (:uri request) "/auth/sso")
       (or (= (:request-method request) :options)
           (contains? #{400 402} (:status response)))))

(defn- data-app-iframe-request?
  [request]
  (boolean (request/data-app? request)))

(defn- permission-preview-content?
  "Is this ring request for the permission preview's content document, the page the Preview access page frames?"
  [{:keys [uri]}]
  (boolean (and uri (str/starts-with? uri "/embed/permission-preview-content/"))))

(def ^:private data-app-slug-regex
  (re-pattern (str "(?:/" request/data-app-url-segment "|" request/data-app-embed-prefix "|" request/embedded-data-app-prefix ")/([^/]+).*")))

(defn- data-app-slug
  "Slug of the data-app document being served, parsed from the top-level
   `/apps/<slug>` page or the internal `/embed/apps/<slug>` iframe (and
   any deeper sub-route), or nil. The top page needs it too: its `frame-src`
   governs what the iframe below it may navigate to."
  [request]
  (second (re-matches data-app-slug-regex (:uri request))))

(defn site-origin
  "This Metabase instance's origin as `{:protocol :domain :port}` (parsed from
   `site-url`), or nil. Matches the shape [[parse-url]] returns so origins compare
   with `=`."
  []
  (when-let [url (not-empty (system/site-url))]
    (try
      (let [^URI uri (URI. ^String url)]
        (when-let [host (.getHost uri)]
          {:protocol (.getScheme uri)
           :domain   host
           :port     (let [p (.getPort uri)] (when-not (neg? p) (str p)))}))
      (catch Exception _ nil))))

(def ^:private default-ports
  "Default port per scheme, so `https://h` and `https://h:443` compare equal — the browser's
   CSP matcher treats them as one origin, and this filter must too or the entry leaks through."
  {"http" "80" "https" "443"})

(defn- scheme-covers-instance?
  "Does the entry's scheme cover the instance's, like the browser's CSP matcher:
   case-insensitive, a scheme-less entry covers http/https, and `http` also covers `https`."
  [self-scheme entry-scheme]
  (let [self  (some-> self-scheme u/lower-case-en)
        entry (some-> entry-scheme u/lower-case-en)]
    (cond
      (nil? entry)                            (contains? #{"http" "https"} self)
      (= entry self)                          true
      (and (= entry "http") (= self "https")) true
      :else                                   false)))

(defn- port-covers-instance?
  "Does the entry's port cover the instance's, like the browser's CSP matcher: `*` covers
   any; an explicit port must equal the instance's port (or its scheme's default); a
   port-less entry covers only a default-port instance. The default follows the instance's
   scheme, not the entry's, so a port-less `http://h` still covers `https://h` on 443."
  [self entry]
  (let [self-default (default-ports (some-> (:protocol self) u/lower-case-en))
        self-port    (or (:port self) self-default)
        entry-port   (:port entry)]
    (cond
      (= entry-port "*") true
      (some? entry-port) (= entry-port self-port)
      :else              (= self-port self-default))))

(defn- covers-instance-origin?
  "True if `allowed_hosts` entry `host` (maybe a `*.company.com` wildcard) matches the
   instance origin `self`. Must match at least what the browser's CSP matcher does —
   case-insensitive host, http→https upgrade, default-port equivalence — or an unrecognized
   spelling of the instance survives into `form-action` and re-opens a native submit to it."
  [self host]
  (when-let [entry (parse-url host)]
    (and (approved-domain? (u/lower-case-en (:domain self))
                           (u/lower-case-en (:domain entry)))
         (scheme-covers-instance? (:protocol self) (:protocol entry))
         (port-covers-instance? self entry))))

(defn- drop-instance-origin
  "Removes any `allowed_hosts` entry that would match this instance's own origin (exact or
   wildcard). A native `<form>`/frame to the instance carries the user's session cookies, so
   the instance is kept out of the app's `form-action`/`frame-src`/`connect-src`."
  [hosts]
  (if-let [self (site-origin)]
    (remove #(covers-instance-origin? self %) hosts)
    hosts))

(defn embedded-data-app-content-security-policy
  "CSP for embedded data apps to be installed inside the data app iframe."
  [allowed-hosts]
  (get (content-security-policy-header
        {:data-app-iframe?       true
         :data-app-connect-hosts (drop-instance-origin allowed-hosts)
         :allow-blob-img?        true
         ;; The isolated-origin document installs this policy too, and its `about:blank` realm needs `eval`. A
         ;; same-origin document's own header keeps `eval` out whatever this policy allows.
         :allow-eval?            (some? (server.settings/isolated-origin))})
       "Content-Security-Policy"))

(defn- cacheable-status?
  "Whether a response with this status may carry a far-future cache header. A 404 for a hashed
  asset is transient: during a rolling deploy a client can ask an instance that does not have the
  file yet. Caching that answer for a year leaves the asset unreachable long after the deploy."
  [status]
  (boolean (and status
                (or (<= 200 status 299)
                    (= status 304)))))

(defn- frame-ancestors-mode
  "Who may frame the response to `request`: see [[frame-ancestors-value]]. Only the Metabase app frames the internal
  data-app iframe: `'self'` when same-origin, the site URL when served from the isolated origin."
  [request]
  (cond
    ;; Before the broader `embed?`, which `/embed/...` also matches: only pages of this origin may frame it (the
    ;; Preview access page does).
    (permission-preview-content? request)
    :self

    ;; Both before the broader `embed?`, which `/embed/...` also matches.
    (request/embedded-data-app? request)
    :any

    (request/internal-data-app? request)
    (if (mw.isolated-origin/isolated-origin-request? request) :main-app :self)

    ((some-fn request/public? request/embed?) request)
    :any

    :else
    :none))

(defn- add-security-headers* [cors request response]
  ;; merge is other way around so that handler can override headers
  (let [headers (security-headers
                 :origin                      (get (:headers request) "origin")
                 :cors                        cors
                 :nonce                       (:nonce request)
                 :script-nonce?               (boolean (get response script-nonce-response-key))
                 :frame-ancestors             (frame-ancestors-mode request)
                 :allow-cache?                (and (request/cacheable? request)
                                                   (cacheable-status? (:status response)))
                 :data-app-iframe?            (data-app-iframe-request? request)
                 ;; Only the app document on the isolated origin: an embedded app's document stays on the main host,
                 ;; with the session its SDK holds, and keeps using the realm host.
                 :allow-eval?                 (and (data-app-iframe-request? request)
                                                   (mw.isolated-origin/isolated-origin-request? request))
                 ;; The external bootstrap shell uses HTTP(S) scheme sources without looking up the app. Its authorized
                 ;; app policy is installed before bundle evaluation. Per-app `allowed_hosts` go into
                 ;; `connect-src`/`form-action` (internal iframe doc) and `frame-src` (both the iframe doc and the top
                 ;; page, whose `frame-src` gates the iframe's own navigations). On the main host the hosts are looked
                 ;; up only for a signed-in user: the header would otherwise hand an app's `allowed_hosts` to anyone
                 ;; who can guess its slug, and let them probe which slugs exist. The isolated origin never has a
                 ;; signed-in user, so its document gets `*` in their place, the same for every slug: the runtime
                 ;; installs the app's own policy from the bundle response, which narrows them (see
                 ;; [[embedded-data-app-content-security-policy]]). A signed-out main-host request still gets the
                 ;; data-app policy with an empty allowlist, not the broader instance-wide one.
                 :data-app-connect-hosts      (if (request/embedded-data-app? request)
                                                ["http:" "https:"]
                                                (when-let [slug (data-app-slug request)]
                                                  (cond
                                                    (mw.isolated-origin/isolated-origin-request? request)
                                                    ["*"]

                                                    (:metabase-user-id request)
                                                    (drop-instance-origin (data-app-connect-src-hosts slug))

                                                    :else
                                                    [])))
                 ;; Data apps and the EAJS embed page both render custom viz icons as blob: <img> URLs
                 :allow-blob-img?             (or (data-app-iframe-request? request)
                                                  (request/embed-sdk-eajs-entrypoint? request))
                 :permission-preview?         (permission-preview-content? request))
        cors-headers (when (always-allow-cors? request response)
                       {"Access-Control-Allow-Origin" "*"
                        "Access-Control-Allow-Headers" "*"
                        "Access-Control-Allow-Methods" "*"})]
    (update response :headers #(merge %2 %1 cors-headers) headers)))

(defn add-security-headers
  "Middleware that adds HTTP security and cache-busting headers. `cors` contains optional callbacks supplied by the
  application when it constructs the handler."
  ([handler]
   (add-security-headers handler nil))
  ([handler cors]
   (fn [request respond raise]
     (let [request (assoc request :nonce (generate-nonce))]
       (handler
        request
        (comp respond (partial add-security-headers* cors request))
        raise)))))
