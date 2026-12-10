(ns metabase.server.middleware.security-test
  (:require
   [clj-http.client :as http]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [environ.core :as env]
   [metabase.config.core :as config]
   [metabase.server.instance :as server.instance]
   [metabase.server.middleware.isolated-origin :as mw.isolated-origin]
   [metabase.server.middleware.security :as mw.security]
   [metabase.server.settings :as server.settings]
   [metabase.test :as mt]
   [metabase.test.data.users :as test.users]
   [metabase.util :as u]
   [stencil.core :as stencil]
   [toucan2.core :as t2]))

(defn- header->directive
  [csp-header directive]
  (-> csp-header
      (str/split #"; *")
      (as-> xs (filter #(str/starts-with? % (str directive " ")) xs))
      first))

(defn- csp-directive
  [directive]
  (-> (mw.security/security-headers)
      (get "Content-Security-Policy")
      (header->directive directive)))

(defn- csp-directive-from-response
  [response directive]
  (-> (get-in response [:headers "Content-Security-Policy"])
      (str/split #"; *")
      (as-> xs (filter #(str/starts-with? % (str directive " ")) xs))
      first))

(defn- x-frame-options-header
  []
  (get (mw.security/security-headers) "X-Frame-Options"))

(deftest csp-header-script-src-tests
  (testing "Inline scripts use hash-based allowlist in prod environment"
    (with-redefs [config/is-dev? false]
      (is (str/includes? (csp-directive "script-src") "sha256"))
      (is (not (str/includes? (csp-directive "script-src") "'unsafe-inline'")))))
  (testing "Any inline scripts are allowed in dev environment (#16375)"
    (with-redefs [config/is-dev? true]
      (is (not (str/includes? (csp-directive "script-src") "sha256")))
      (is (str/includes? (csp-directive "script-src") "'unsafe-inline'")))))

(deftest csp-header-frame-ancestor-tests
  (mt/with-premium-features #{:embedding}
    (testing "Frame ancestors from `embedding-app-origin` setting"
      (let [multiple-ancestors "https://*.metabase.com http://metabase.internal"]
        (mt/with-temporary-setting-values [enable-embedding-interactive true
                                           embedding-app-origins-interactive multiple-ancestors]
          (is (= (str "frame-ancestors " multiple-ancestors)
                 (csp-directive "frame-ancestors"))))))
    (testing "Frame ancestors is 'none' for nil `embedding-app-origin`"
      (mt/with-temporary-setting-values [enable-embedding-interactive true
                                         embedding-app-origins-interactive nil
                                         embedding-app-origin nil]
        (is (= "frame-ancestors 'none'"
               (csp-directive "frame-ancestors")))))
    (testing "Frame ancestors is 'none' if embedding is disabled"
      (mt/with-temporary-setting-values [enable-embedding-interactive false
                                         embedding-app-origin "https: http:"]
        (is (= "frame-ancestors 'none'"
               (csp-directive "frame-ancestors")))))))

(deftest interactive-embedding-origins-cannot-inject-csp-directives-test
  ;; `embedding-app-origins-interactive` is admin-writable and, when interactive embedding is
  ;; on, its value becomes ordinary pages' `frame-ancestors`. It must stay confined to that
  ;; directive: a `;` in the value must not break out and append further CSP directives. The
  ;; worst is `script-src-elem` — the base policy omits it, so an injected one is honored and
  ;; overrides the hash-based `script-src` allowlist the app relies on to block XSS.
  (mt/with-premium-features #{:embedding}
    (let [csp-directive-names
          (fn [origins]
            (mt/with-temporary-setting-values [enable-embedding-interactive      true
                                               embedding-app-origins-interactive origins]
              (->> (str/split (get (mw.security/security-headers) "Content-Security-Policy") #";\s*")
                   (map str/trim)
                   (remove str/blank?)
                   (map #(first (str/split % #"\s+")))
                   set)))
          injection "https://ok.example; script-src-elem https://evil.example"]
      (testing "a `;` in the setting cannot change which CSP directives are present"
        (is (= (csp-directive-names "https://ok.example")
               (csp-directive-names injection))))
      (testing "and script-src-elem specifically is never introduced"
        (is (not (contains? (csp-directive-names injection) "script-src-elem")))))))

(deftest csp-header-analytics-collectors-test
  (testing "the analytics collectors are in connect-src so the browser legs can post to them"
    (mt/with-temporary-setting-values [anon-tracking-enabled true
                                       metaplow-url          "https://product-analytics-ingestion.metabase.com/api/send"
                                       snowplow-url          "https://sp.metabase.com"]
      (let [connect-src (csp-directive "connect-src")]
        (is (str/includes? connect-src "https://product-analytics-ingestion.metabase.com/api/send"))
        (is (str/includes? connect-src "https://sp.metabase.com")))))
  (testing "and neither is listed when anonymous tracking is off"
    (mt/with-temporary-setting-values [anon-tracking-enabled false
                                       metaplow-url          "https://product-analytics-ingestion.metabase.com/api/send"
                                       snowplow-url          "https://sp.metabase.com"]
      (let [connect-src (csp-directive "connect-src")]
        (is (not (str/includes? connect-src "product-analytics-ingestion.metabase.com")))
        (is (not (str/includes? connect-src "sp.metabase.com")))))))

(deftest csp-header-iframe-hosts-tests
  (testing "Allowed iframe hosts setting is used in the CSP frame-src directive."
    (mt/with-temporary-setting-values [allowed-iframe-hosts "https://www.wikipedia.org, https://www.typescriptlang.org/   https://clojure.org"]
      (is (= (str "frame-src 'self' https://www.metabase.com/ https://metabase.com/ "
                  "https://wikipedia.org https://*.wikipedia.org https://www.wikipedia.org "
                  "https://typescriptlang.org https://*.typescriptlang.org https://www.typescriptlang.org "
                  "https://clojure.org https://*.clojure.org")
             (csp-directive "frame-src")))))
  (testing "Includes 'self' so embed previews work (#49142)"
    (let [hosts (-> (csp-directive "frame-src") (str/split #"\s+") set)]
      (is (contains? hosts "'self'") "frame-src hosts does not include 'self'"))))

(deftest csp-www-strip-keeps-the-admins-registrable-domain-test
  ;; `add-wildcard-entries` strips a leading `www.` label with a regex whose `.` is unescaped,
  ;; so it eats `www` + the next character instead of the literal `www.`. An entry of
  ;; `https://wwwacme.com` must keep the admin's actual domain — not become a different
  ;; registrable domain (`cme.com`) plus a `*.cme.com` wildcard the admin never entered.
  (testing "a www<char> host is not rewritten to a different registrable domain + wildcard"
    (mt/with-temporary-setting-values [allowed-iframe-hosts "https://wwwacme.com"]
      (let [hosts (-> (csp-directive "frame-src") (str/split #"\s+") set)]
        (is (contains? hosts "https://wwwacme.com")
            "the admin's actual domain must be present")
        (is (not (contains? hosts "https://cme.com"))
            "a different registrable domain must not appear")
        (is (not (contains? hosts "https://*.cme.com"))
            "a wildcard over a domain the admin never entered must not appear"))))
  (testing "a legitimate www2 host is not silently dropped"
    (mt/with-temporary-setting-values [allowed-iframe-hosts "https://www2.example.com"]
      (let [hosts (-> (csp-directive "frame-src") (str/split #"\s+") set)]
        (is (contains? hosts "https://www2.example.com")
            "a www2.* entry must survive, not vanish")))))

(deftest xframeoptions-header-tests
  (mt/with-premium-features #{:embedding}
    (testing "`DENY` when embedding is disabled"
      (mt/with-temporary-setting-values [enable-embedding-interactive false
                                         embedding-app-origin "https://somesite.metabase.com"]
        (is (= "DENY" (x-frame-options-header)))))
    (testing "Only the first of multiple embedding origins are used in `X-Frame-Options`"
      (let [embedding-app-origins ["https://site1.metabase.com" "https://our_metabase.internal"]]
        (mt/with-temporary-setting-values [enable-embedding-interactive true
                                           embedding-app-origins-interactive (str/join " " embedding-app-origins)]
          (is (= (str "ALLOW-FROM " (first embedding-app-origins))
                 (x-frame-options-header))))))))

(defn- headers-for-request
  "Run the security-headers middleware for `request` and return its headers."
  [request]
  (let [handler (mw.security/add-security-headers
                 (fn [_request respond _raise] (respond {:status 200 :headers {} :body "ok"})))]
    (:headers (handler (merge {:headers {}} request) identity identity))))

(defn- headers-for-uri
  "Run the security-headers middleware for a signed-in request to `uri` and return its headers."
  [uri]
  (headers-for-request {:uri uri :metabase-user-id 1}))

(defn- frame-ancestors-for [uri]
  (->> (str/split (get (headers-for-uri uri) "Content-Security-Policy") #"; *")
       (filter #(str/starts-with? % "frame-ancestors "))
       first))

(defn- isolated-origin-headers-for-uri
  "Like [[headers-for-uri]], for a request the isolated-origin middleware marked as reaching the isolated origin."
  [uri]
  (headers-for-request {:uri uri :metabase.server.middleware.isolated-origin/isolated-origin? true}))

(defn- isolated-origin-frame-ancestors-for [uri]
  (->> (str/split (get (isolated-origin-headers-for-uri uri) "Content-Security-Policy") #"; *")
       (filter #(str/starts-with? % "frame-ancestors "))
       first))

(deftest data-app-frame-ancestors-test
  (testing "the internal data-app iframe is framable only by the same-origin host"
    (is (= "frame-ancestors 'self'" (frame-ancestors-for "/embed/apps/sales")))
    (is (= "frame-ancestors 'self'" (frame-ancestors-for "/embed/apps/sales/sub/route")))
    (is (= "SAMEORIGIN" (get (headers-for-uri "/embed/apps/sales") "X-Frame-Options"))))
  (testing "other /embed and /public pages keep open framing (unchanged)"
    (doseq [uri ["/embed/dashboard/abc" "/public/question/abc"]]
      (is (= "frame-ancestors *" (frame-ancestors-for uri)))
      (is (nil? (get (headers-for-uri uri) "X-Frame-Options")))))
  (testing "the top-level /apps page itself is not framable"
    (mt/with-temporary-setting-values [enable-embedding-interactive false]
      (is (= "frame-ancestors 'none'" (frame-ancestors-for "/apps/sales")))
      (is (= "DENY" (get (headers-for-uri "/apps/sales") "X-Frame-Options"))))))

(defn- csp-directive-for [uri directive]
  (->> (str/split (get (headers-for-uri uri) "Content-Security-Policy") #"; *")
       (filter #(str/starts-with? % (str directive " ")))
       first))

(def ^:private permission-preview-uri "/embed/permission-preview-content/question/12")

(defn- csp-sources
  "The sources of the `directive` of the Content-Security-Policy of the signed-in request to `uri`, in order."
  [uri directive]
  (vec (rest (str/split (csp-directive-for uri directive) #" "))))

(deftest permission-preview-content-framing-test
  (testing "the content document is framed by the main origin only"
    (is (= "frame-ancestors 'self'" (frame-ancestors-for permission-preview-uri)))
    (is (= "SAMEORIGIN" (get (headers-for-uri permission-preview-uri) "X-Frame-Options"))))
  (testing "guard: other embed pages keep their open framing"
    (is (= "frame-ancestors *" (frame-ancestors-for "/embed/dashboard/abc")))
    (is (nil? (get (headers-for-uri "/embed/dashboard/abc") "X-Frame-Options")))))

(deftest permission-preview-content-frame-src-test
  (testing "frame-src is master's list without `'self'`, with the isolated-origin entry master adds kept"
    (mt/with-dynamic-fn-redefs [server.settings/isolated-origin (constantly "https://apps.example.com")]
      (mt/with-temporary-setting-values [allowed-iframe-hosts "https://www.youtube.com"]
        (is (= (remove #{"'self'"} (csp-sources "/embed/dashboard/abc" "frame-src"))
               (csp-sources permission-preview-uri "frame-src")))
        (is (= ["https://youtube.com" "https://*.youtube.com" "https://www.youtube.com" "https://apps.example.com"]
               (take-last 4 (csp-sources permission-preview-uri "frame-src")))))))
  (testing "guard: another page's frame-src keeps `'self'`"
    (is (some #{"'self'"} (csp-sources "/somepage" "frame-src")))))

(deftest permission-preview-frame-src-leaves-out-this-instance-test
  (mt/with-temporary-setting-values [site-url "https://mb.example.com"]
    (doseq [[allowed-hosts instance-entries]
            [["https://mb.example.com http://mb.example.com https://MB.example.com https://www.youtube.com"
              #{"https://mb.example.com" "http://mb.example.com" "https://MB.example.com"}]
             ["* https://www.youtube.com" #{"*"}]
             ["*.example.com https://www.youtube.com" #{"*.example.com"}]]]
      (testing (str "with Allowed iframe hosts " (pr-str allowed-hosts))
        (mt/with-temporary-setting-values [allowed-iframe-hosts allowed-hosts]
          (mt/with-log-messages-for-level [messages [metabase.server.middleware.security :error]]
            (let [preview-sources (set (csp-sources permission-preview-uri "frame-src"))
                  other-sources   (set (csp-sources "/somepage" "frame-src"))]
              (testing "the preview's frame-src leaves out every entry that matches this instance"
                (is (= #{} (set/intersection instance-entries preview-sources))))
              (testing "and keeps the other hosts"
                (is (contains? preview-sources "https://www.youtube.com")))
              (testing "guard: another page's frame-src still lists them"
                (is (set/subset? instance-entries other-sources)))
              (testing "no entry is logged as an invalid URL"
                (is (empty? (messages)))))))))))

(deftest data-app-cross-origin-csp-test
  (testing "when MB_ISOLATED_ORIGIN is set, data apps are served from a separate origin"
    (mt/with-dynamic-fn-redefs [server.settings/isolated-origin (constantly "https://apps.example.com")]
      (mt/with-temporary-setting-values [site-url "https://mb.example.com"]
        (testing "the isolated-origin document may be framed only by the site URL"
          (is (= "frame-ancestors https://mb.example.com"
                 (isolated-origin-frame-ancestors-for "/embed/apps/sales")))
          (testing "and omits X-Frame-Options, which can't express cross-origin framing"
            (is (nil? (get (isolated-origin-headers-for-uri "/embed/apps/sales") "X-Frame-Options")))))
        (testing "the main app document may frame the isolated origin"
          (is (str/includes? (csp-directive-for "/somepage" "frame-src")
                             "https://apps.example.com")))
        (testing "the data-app top page can frame the isolated origin even with no allowed_hosts"
          ;; /apps/<slug> carries a (possibly empty) per-app `data-app-connect-hosts`, so its
          ;; `frame-src` takes the per-app branch, which must still include the isolated origin.
          (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly [])]
            (is (str/includes? (csp-directive-for "/apps/sales" "frame-src")
                               "https://apps.example.com"))))))))

(deftest data-app-frame-ancestors-is-site-url-origin-test
  (testing "on a subpath deployment, the apps document's frame-ancestors is the site URL's origin, without the path"
    (mt/with-temp-env-var-value! [mb-isolated-origin "https://apps.example.com"]
      (mt/with-temporary-setting-values [site-url "https://mb.example.com/metabase"]
        (is (= "frame-ancestors https://mb.example.com"
               (isolated-origin-frame-ancestors-for "/embed/apps/sales")))))))

(deftest isolated-origin-request-cannot-act-with-main-host-session-test
  (testing "a cookie-authenticated form POST from the isolated origin cannot create a user on the main host"
    (mt/with-temp-env-var-value! [mb-isolated-origin "https://apps.example.com"]
      (mt/with-temporary-setting-values [site-url "https://mb.example.com"]
        (let [cookie (str "metabase.SESSION=" (test.users/username->token :crowberto))
              email  "isolated-origin-user@example.com"]
          (testing "the session cookie authenticates, so a refusal is about where the request comes from"
            (is (= "crowberto@metabase.com"
                   (:email (mt/client :get 200 "user/current" {:request-options {:headers {"cookie" cookie}}})))))
          (mt/with-model-cleanup [:model/User]
            (let [response (mt/client-full-response
                            :post "user"
                            {:request-options {:headers {"host"           "mb.example.com"
                                                         "origin"         "https://apps.example.com"
                                                         "sec-fetch-site" "same-site"
                                                         "content-type"   "application/x-www-form-urlencoded"
                                                         "cookie"         cookie}}}
                            {:first_name "Apps"
                             :last_name  "Origin"
                             :email      email
                             :password   "Isolated-origin-pass-12345"})]
              (testing "is refused"
                (is (= 403 (:status response))))
              (testing "and creates no user"
                (is (not (t2/exists? :model/User :email email)))))))))))

;; `form-action` is the SOLE barrier (no JS backstop) against a hostile bundle
;; native-submitting a HOST `<form action="/api/user">` to provision an admin — the
;; backend takes `:form-params` before the JSON body and a normal-cookie session
;; needs no anti-CSRF token. So on a data-app iframe document it must ALWAYS be set,
;; and must never resolve to a value that reaches the instance origin.
(deftest data-app-form-action-test
  (testing "form-action is ALWAYS set on a data-app iframe document (its absence = admin provisioning)"
    (doseq [hosts [[] ["https://api.example.com"]]]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly hosts)]
        (is (some? (csp-directive-for "/embed/apps/sales" "form-action"))))))
  (testing "with no allowed_hosts, native <form action> submits are blocked (client-side onSubmit still works)"
    (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly [])]
      (is (= "form-action 'none'" (csp-directive-for "/embed/apps/sales" "form-action")))
      (is (= "form-action 'none'"
             (csp-directive-for "/embed/apps/sales/sub/route" "form-action")))))
  (testing "form-action mirrors the app's allowed_hosts (like connect-src)"
    (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts
                                (constantly ["https://api.example.com" "https://*.trusted.test"])]
      (is (= "form-action https://api.example.com https://*.trusted.test"
             (csp-directive-for "/embed/apps/sales" "form-action")))))
  (testing "other documents leave form-action unset (falls through to no restriction)"
    (doseq [uri ["/embed/dashboard/abc" "/public/question/abc" "/apps/sales"]]
      (is (nil? (csp-directive-for uri "form-action"))))))

(defn- isolated-origin-csp-directive-for [uri directive]
  (->> (str/split (get (isolated-origin-headers-for-uri uri) "Content-Security-Policy") #"; *")
       (filter #(str/starts-with? % (str directive " ")))
       first))

(deftest data-app-unsafe-eval-test
  ;; Why only the isolated-origin document gets 'unsafe-eval': see `:allow-eval?` in `add-security-headers*`.
  (testing "same-origin: no data-app document or other embed page gets 'unsafe-eval'"
    (with-redefs [config/is-dev?                  false
                  server.settings/isolated-origin  (constantly nil)]
      (doseq [uri ["/embed/apps/sales" "/embed/apps/sales/sub/route" "/apps/sales"
                   "/embed/embedded-apps/sales" "/embed/dashboard/abc"]]
        (is (not (str/includes? (csp-directive-for uri "script-src") "'unsafe-eval'"))
            (str uri " should not grant 'unsafe-eval'")))))
  (testing "cross-origin (MB_ISOLATED_ORIGIN): the app document on the isolated origin DOES get 'unsafe-eval'"
    (with-redefs [config/is-dev?                  false
                  server.settings/isolated-origin  (constantly "https://apps.example.com")]
      (is (str/includes? (isolated-origin-csp-directive-for "/embed/apps/sales" "script-src") "'unsafe-eval'"))
      (is (str/includes? (isolated-origin-csp-directive-for "/embed/apps/sales/sub/route" "script-src")
                         "'unsafe-eval'"))
      (testing "but no document on the main host does, an embedded data app's included"
        (doseq [uri ["/apps/sales" "/embed/apps/sales" "/embed/embedded-apps/sales" "/embed/dashboard/abc"
                     "/somepage"]]
          (is (not (str/includes? (csp-directive-for uri "script-src") "'unsafe-eval'"))
              (str uri " should not grant 'unsafe-eval'")))))))

(deftest data-app-frame-src-test
  (testing "a data app's frame-src is a per-app allowlist: only 'self' + its allowed_hosts"
    ;; A global iframe host (wikipedia) is configured but must NOT leak into a data
    ;; app's frame-src — the app can only frame what it declares.
    (mt/with-temporary-setting-values [allowed-iframe-hosts "https://www.wikipedia.org"]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly ["https://example.com"])]
        ;; Both the top page and the iframe doc: the top page's `frame-src` gates
        ;; what the iframe below it may navigate to.
        (doseq [uri ["/apps/sales" "/embed/apps/sales"]]
          (let [frame-src (csp-directive-for uri "frame-src")]
            (is (str/includes? frame-src "'self'") uri)
            (is (str/includes? frame-src "https://example.com") uri)
            (is (not (str/includes? frame-src "wikipedia"))
                (str uri " must not include the instance-wide iframe hosts")))))))
  (testing "with no allowed_hosts, a data app can only frame 'self'"
    (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly [])]
      (is (= "frame-src 'self'" (csp-directive-for "/embed/apps/sales" "frame-src")))))
  (testing "non-data-app documents keep the instance-wide iframe hosts, not app hosts"
    (mt/with-temporary-setting-values [allowed-iframe-hosts "https://www.wikipedia.org"]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly ["https://example.com"])]
        (let [frame-src (csp-directive-for "/embed/dashboard/abc" "frame-src")]
          (is (str/includes? frame-src "wikipedia"))
          (is (not (str/includes? frame-src "https://example.com"))))))))

(deftest data-app-hosts-only-for-signed-in-users-test
  (testing "a signed-out request never sees an app's allowed_hosts in its CSP, and never triggers the lookup"
    (let [lookups (atom 0)]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (fn [_slug] (swap! lookups inc) ["https://example.com"])]
        (doseq [uri ["/embed/apps/sales" "/embed/apps/sales/sub/route" "/apps/sales"]]
          (let [csp (get (headers-for-request {:uri uri}) "Content-Security-Policy")]
            (is (not (str/includes? csp "https://example.com")) uri)))
        (is (= "form-action 'none'"
               (-> (headers-for-request {:uri "/embed/apps/sales"})
                   (get "Content-Security-Policy")
                   (header->directive "form-action"))))
        (is (zero? @lookups)))))
  (testing "a signed-out request keeps the data-app policy with an empty allowlist rather than the instance-wide one"
    (mt/with-temporary-setting-values [allowed-iframe-hosts "https://widgets.example"]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly ["https://example.com"])]
        (doseq [uri ["/embed/apps/sales" "/apps/sales"]]
          (is (= "frame-src 'self'"
                 (-> (headers-for-request {:uri uri})
                     (get "Content-Security-Policy")
                     (header->directive "frame-src")))
              uri)))))
  (testing "a signed-in request gets them"
    (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly ["https://example.com"])]
      (doseq [uri ["/embed/apps/sales" "/apps/sales"]]
        (is (str/includes? (get (headers-for-request {:uri uri :metabase-user-id 1}) "Content-Security-Policy")
                           "https://example.com")
            uri))))
  (testing "the app document on the isolated origin, which no signed-in request reaches, gets `*` in their place and
            never looks them up: the runtime narrows it with the app's own policy from the bundle response"
    (mt/with-dynamic-fn-redefs [server.settings/isolated-origin (constantly "https://apps.example.com")]
      (let [lookups (atom 0)]
        (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts
                                    (fn [_slug] (swap! lookups inc) ["https://example.com"])]
          (let [csp (get (headers-for-request {:uri "/embed/apps/sales" ::mw.isolated-origin/isolated-origin? true})
                         "Content-Security-Policy")]
            (is (not (str/includes? csp "https://example.com")))
            (doseq [directive ["connect-src" "img-src" "form-action"]]
              (is (some #{"*"} (str/split (header->directive csp directive) #" ")) directive))
            (is (zero? @lookups))))))))

(deftest data-app-instance-origin-excluded-test
  (testing "the Metabase instance origin is dropped from a data app's allowlist even if listed"
    (mt/with-temporary-setting-values [site-url "https://mymetabase.example"]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts
                                  (constantly ["https://mymetabase.example" "https://api.allowed.test"])]
        (let [form-action (csp-directive-for "/embed/apps/sales" "form-action")
              frame-src   (csp-directive-for "/embed/apps/sales" "frame-src")
              connect-src (csp-directive-for "/embed/apps/sales" "connect-src")]
          (testing "the genuinely-external host survives"
            (is (str/includes? form-action "https://api.allowed.test"))
            (is (str/includes? frame-src "https://api.allowed.test"))
            (is (str/includes? connect-src "https://api.allowed.test")))
          (testing "the instance origin is filtered out (no native form/frame/fetch to Metabase)"
            (is (not (str/includes? form-action "mymetabase.example")))
            (is (not (str/includes? frame-src "https://mymetabase.example")))
            (is (not (str/includes? connect-src "https://mymetabase.example")))))))))

(deftest data-app-instance-origin-wildcard-excluded-test
  (testing "a wildcard allowed_hosts entry covering the instance origin is dropped from the app allowlist"
    ;; The instance is hosted on a subdomain that a broad wildcard would cover. Left in
    ;; place, `form-action https://*.company.com` matches `mb.company.com`, letting a
    ;; hostile bundle native-submit a `<form action="…/api/user">` and provision an admin.
    (mt/with-temporary-setting-values [site-url "https://mb.company.com"]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts
                                  (constantly ["https://*.company.com"    ; covers mb.company.com -> must be dropped
                                               "https://*.othercdn.com"   ; unrelated wildcard  -> must survive
                                               "https://api.allowed.test"])]
        (let [form-action (csp-directive-for "/embed/apps/sales" "form-action")
              frame-src   (csp-directive-for "/embed/apps/sales" "frame-src")
              connect-src (csp-directive-for "/embed/apps/sales" "connect-src")]
          (testing "the wildcard covering the instance origin is stripped from every directive"
            (doseq [[directive value] {"form-action" form-action
                                       "frame-src"   frame-src
                                       "connect-src" connect-src}]
              (is (not (str/includes? value "*.company.com"))
                  (str directive " must not admit a wildcard covering the instance origin"))))
          (testing "an unrelated wildcard and a genuinely-external host are preserved"
            (doseq [[directive value] {"form-action" form-action
                                       "frame-src"   frame-src
                                       "connect-src" connect-src}]
              (is (str/includes? value "https://*.othercdn.com")
                  (str directive " must keep an unrelated wildcard"))
              (is (str/includes? value "https://api.allowed.test")
                  (str directive " must keep an external host")))))))))

(deftest data-app-instance-origin-default-port-and-case-excluded-test
  ;; `drop-instance-origin` must be at least as permissive as the browser's CSP matcher,
  ;; or an entry it fails to recognize as the instance survives into `form-action` and the
  ;; browser still treats it as the instance origin — reopening native `<form>` submits to
  ;; `/api/user`. The browser applies CSP default-port equivalence (`https://h:443` matches
  ;; a submit to `https://h/...`) and case-insensitive host matching, so an `allowed_hosts`
  ;; entry the bundle spells with the default port or different case must be dropped too.
  (testing "the instance origin spelled with its default port is dropped when site-url is portless"
    (mt/with-temporary-setting-values [site-url "https://mb.company.com"]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts
                                  (constantly ["https://mb.company.com:443"   ; the instance, default port -> must be dropped
                                               "https://api.allowed.test"])]  ; unrelated external host    -> must survive
        (let [form-action (csp-directive-for "/embed/apps/sales" "form-action")
              frame-src   (csp-directive-for "/embed/apps/sales" "frame-src")
              connect-src (csp-directive-for "/embed/apps/sales" "connect-src")]
          (doseq [[directive value] {"form-action" form-action
                                     "frame-src"   frame-src
                                     "connect-src" connect-src}]
            (is (not (str/includes? value "mb.company.com"))
                (str directive " must not admit the instance origin spelled with its default port"))
            (is (str/includes? value "https://api.allowed.test")
                (str directive " must keep an external host")))))))
  (testing "the instance origin in a different host case is dropped (DNS/CSP host matching is case-insensitive)"
    (mt/with-temporary-setting-values [site-url "https://MB.Company.COM"]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts
                                  (constantly ["https://mb.company.com"       ; the instance, lower-cased -> must be dropped
                                               "https://api.allowed.test"])]  ; unrelated external host    -> must survive
        (let [form-action (csp-directive-for "/embed/apps/sales" "form-action")
              frame-src   (csp-directive-for "/embed/apps/sales" "frame-src")
              connect-src (csp-directive-for "/embed/apps/sales" "connect-src")]
          (doseq [[directive value] {"form-action" form-action
                                     "frame-src"   frame-src
                                     "connect-src" connect-src}]
            (is (not (str/includes? (u/lower-case-en value) "mb.company.com"))
                (str directive " must not admit the instance origin in a different case"))
            (is (str/includes? value "https://api.allowed.test")
                (str directive " must keep an external host"))))))))

(deftest data-app-instance-origin-http-scheme-excluded-test
  ;; The browser's CSP matcher applies the http→https scheme upgrade: a `form-action`
  ;; source of `http://h` matches a native submit to `https://h/api/user`. The import gate
  ;; (`allowed-host-re` is `https?://…`) admits an `http://` entry, so one naming the
  ;; instance host over http must be dropped for an https instance too — otherwise it
  ;; re-opens the admin-provisioning submit the barrier exists to block.
  (testing "an http entry covering an https instance is dropped (CSP http→https upgrade)"
    (mt/with-temporary-setting-values [site-url "https://mb.company.com"]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts
                                  (constantly ["http://mb.company.com"        ; the instance over http -> must be dropped
                                               "https://api.allowed.test"])]  ; unrelated external host  -> must survive
        (let [form-action (csp-directive-for "/embed/apps/sales" "form-action")
              frame-src   (csp-directive-for "/embed/apps/sales" "frame-src")
              connect-src (csp-directive-for "/embed/apps/sales" "connect-src")]
          (doseq [[directive value] {"form-action" form-action
                                     "frame-src"   frame-src
                                     "connect-src" connect-src}]
            (is (not (str/includes? value "mb.company.com"))
                (str directive " must not admit the instance host spelled with http://"))
            (is (str/includes? value "https://api.allowed.test")
                (str directive " must keep an external host")))))))
  (testing "the reverse (https entry, http instance) is left in place — the browser has no https→http upgrade"
    (mt/with-temporary-setting-values [site-url "http://mb.company.com"]
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts
                                  (constantly ["https://mb.company.com"])]
        (is (str/includes? (csp-directive-for "/embed/apps/sales" "form-action")
                           "https://mb.company.com")
            "an https entry does not cover an http instance, so it must not be over-dropped")))))

(deftest data-app-connect-src-test
  (testing "a data app's allowed_hosts are added to the iframe document's connect-src"
    (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly ["https://api.example.com"])]
      (is (str/includes? (csp-directive-for "/embed/apps/sales" "connect-src")
                         "https://api.example.com"))))
  (testing "with no allowed_hosts, the iframe connect-src has no app hosts (same as any doc)"
    (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly [])]
      (is (= (csp-directive-for "/embed/apps/sales" "connect-src")
             (csp-directive-for "/embed/dashboard/abc" "connect-src")))))
  (testing "the top-level /data-app page keeps a tight connect-src — hosts go to the iframe doc, not here"
    (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly ["https://api.example.com"])]
      (is (not (str/includes? (csp-directive-for "/apps/sales" "connect-src")
                              "https://api.example.com")))
      ;; ...but the top page still gets them in frame-src (it gates the iframe's nav).
      (is (str/includes? (csp-directive-for "/apps/sales" "frame-src")
                         "https://api.example.com"))))
  (testing "non-data-app documents don't get app hosts in connect-src"
    (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly ["https://api.example.com"])]
      (is (not (str/includes? (csp-directive-for "/embed/dashboard/abc" "connect-src")
                              "https://api.example.com"))))))

(deftest nonce-test
  (mt/initialize-if-needed! :web-server)
  (testing "The nonce in the CSP header should match the nonce in the HTML from a index.html request"
    (let [template-nonce (atom nil)
          render-file    (mt/original-fn #'stencil/render-file)]
      ;; http/get hits a real Jetty server; handler thread doesn't inherit *local-redefs*.
      (with-redefs [stencil/render-file (fn [path variables]
                                          (reset! template-nonce (:nonce variables))
                                          ;; Use index_template.html instead of index.html so the frontend doesn't
                                          ;; have to be built to run the test. The only difference between them
                                          ;; should be the script tags for the webpack bundles
                                          (assert (= path "frontend_client/index.html"))
                                          (render-file "frontend_client/index_template.html" variables))]
        (let [response   (http/get (str "http://localhost:" (server.instance/server-port)))
              nonce      @template-nonce
              csp        (get-in response [:headers "Content-Security-Policy"])
              style-src  (header->directive csp "style-src")
              script-src (header->directive csp "script-src")]
          (testing "The nonce is 10 characters long and alphanumeric"
            (is (re-matches #"^[a-zA-Z0-9]{10}$" nonce)))
          (testing "The same nonce is in the CSP header"
            (is (str/includes? style-src (str "nonce-" nonce))))
          (testing "The app document does not get a script-src nonce"
            (is (not (str/includes? script-src "'nonce-"))))
          (testing "The nonce reaches the page only as a script attribute, which the browser then blanks"
            (is (str/includes? (:body response) (format "nonce=\"%s\"" nonce)))
            (is (not (str/includes? (:body response) "_metabaseNonce")))
            (is (= 1 (count (re-seq (re-pattern nonce) (:body response))))
                "the nonce appears exactly once, on the bootstrap script tag")))))))

(deftest script-src-nonce-opt-in-test
  (testing "script-src only carries a nonce for responses that opt in"
    (with-redefs [config/is-dev? false]
      (let [script-src-for  (fn [response-extras]
                              (-> ((mw.security/add-security-headers
                                    (fn [_request respond _raise]
                                      (respond (merge {:status 200 :headers {} :body "ok"} response-extras))))
                                   {:uri "/" :headers {}} identity identity)
                                  (csp-directive-from-response "script-src")))]
        (is (not (str/includes? (script-src-for {}) "'nonce-")))
        (is (str/includes? (script-src-for {mw.security/script-nonce-response-key true}) "'nonce-"))))))

(deftest data-app-inline-style-csp-test
  (testing "Only data-app iframe responses allow inline styles"
    (with-redefs [config/is-dev? false]
      (let [wrapped-handler (mw.security/add-security-headers
                             (fn [_request respond _raise]
                               (respond {:status 200 :headers {} :body "ok"})))
            app-response    (wrapped-handler {:uri "/"
                                              :headers {}}
                                             identity
                                             identity)
            data-response   (wrapped-handler {:uri "/embed/apps/boba"
                                              :headers {}}
                                             identity
                                             identity)
            app-style-src   (csp-directive-from-response app-response "style-src")
            data-style-src  (csp-directive-from-response data-response "style-src")
            data-script-src (csp-directive-from-response data-response "script-src")]
        (is (str/includes? app-style-src "'nonce-"))
        (is (not (str/includes? app-style-src "'unsafe-inline'")))
        (is (str/includes? data-style-src "'unsafe-inline'"))
        (is (not (str/includes? data-style-src "'nonce-")))
        (is (not (str/includes? data-script-src "'nonce-")))
        (is (not (str/includes? data-script-src "'unsafe-inline'")))))))

;; NOTE: `unsafe-eval` was removed from the data-app iframe document (it now lives
;; only in the sandbox-host realm's own CSP). `data-app-unsafe-eval-test` above
;; asserts the data-app document does NOT get it; the old contradicting test that
;; expected it here was removed.

(deftest data-app-blob-img-csp-test
  (testing "Only data-app iframe responses allow the blob: scheme in img-src"
    (with-redefs [config/is-dev? false]
      (let [wrapped-handler (mw.security/add-security-headers
                             (fn [_request respond _raise]
                               (respond {:status 200 :headers {} :body "ok"})))
            img-src-for     (fn [uri]
                              (-> (wrapped-handler {:uri uri :headers {}} identity identity)
                                  (csp-directive-from-response "img-src")))]
        (is (not (str/includes? (img-src-for "/") "blob:")))
        (is (str/includes? (img-src-for "/embed/apps/boba") "blob:"))
        (is (str/includes? (img-src-for "/embed/apps/boba/sub/route") "blob:"))))))

;; A sandboxed data-app document must never get `img-src *`: the `img` tag can't be
;; blocked (the SDK renders images), and `new Image()`/`<img>` under `*` would beacon
;; the viewing user's data off-origin. It uses the restricted allowlist regardless of
;; `csp-img-enabled`, still respecting the admin's "Allowed domains for images".
(deftest data-app-img-src-no-wildcard-test
  (mt/with-temporary-setting-values [csp-img-enabled false]
    ;; Check the standalone `*` token, not the substring — a map-tile host like
    ;; `*.tile.openstreetmap.org` legitimately contains `*`.
    (let [wildcard? (fn [uri] (contains? (set (str/split (csp-directive-for uri "img-src") #" +")) "*"))]
      (testing "with csp-img-enabled off, a data-app img-src drops the `*` the rest of the app gets"
        (is (wildcard? "/embed/dashboard/abc"))
        (is (not (wildcard? "/embed/apps/sales")) "data-app img-src must not contain the bare wildcard")
        (let [img-src (csp-directive-for "/embed/apps/sales" "img-src")]
          (is (str/includes? img-src "'self'"))
          (is (str/includes? img-src "blob:")))))
    (testing "and it still honors the admin's Allowed domains for images (csp-img-allowed-hosts)"
      (mt/with-temporary-setting-values [csp-img-allowed-hosts "https://cdn.example.com"]
        (is (str/includes? (csp-directive-for "/embed/apps/sales" "img-src")
                           "https://cdn.example.com"))))
    (testing "and the app's own allowed_hosts (mirroring connect-src/frame-src), plus 'self'"
      (mt/with-dynamic-fn-redefs [mw.security/data-app-connect-src-hosts (constantly ["https://api.myapp.com"])]
        (let [img-src (csp-directive-for "/embed/apps/sales" "img-src")]
          (is (str/includes? img-src "https://api.myapp.com"))
          (is (str/includes? img-src "'self'")))))))

(deftest ^:parallel test-parse-url
  (testing "Should parse valid urls"
    (are [url expected] (= expected
                           (mw.security/parse-url url))
      "http://example.com"      {:protocol "http" :domain "example.com" :port nil}
      "https://example.com"     {:protocol "https" :domain "example.com" :port nil}
      "http://example.com:8080" {:protocol "http" :domain "example.com" :port "8080"}
      "example.com:80"          {:protocol nil :domain "example.com" :port "80"}
      "example.com:*"           {:protocol nil :domain "example.com" :port "*"}
      "app://localhost"         {:protocol "app" :domain "localhost" :port nil}
      "capacitor://localhost"   {:protocol "capacitor" :domain "localhost" :port nil}))
  (testing "Should parse arbitrary schemes, not just a closed allowlist (MCP clients use e.g. vscode-webview, electron, chrome-extension)"
    (are [url expected] (= expected
                           (mw.security/parse-url url))
      "electron://example.com"         {:protocol "electron" :domain "example.com" :port nil}
      "vscode-webview://abc123"        {:protocol "vscode-webview" :domain "abc123" :port nil}
      "chrome-extension://abc123"      {:protocol "chrome-extension" :domain "abc123" :port nil}
      "ftp://example.com"              {:protocol "ftp" :domain "example.com" :port nil}))
  (testing "Should return nil for invalid urls"
    (are [url] (nil? (mw.security/parse-url url))
      "://example.com"
      "example:com"
      ;; scheme must start with a letter (RFC 3986)
      "1abc://example.com"
      ;; domain may not contain characters outside hostname/IPv4/wildcard syntax
      "http://exa mple.com"
      "http://exa@mple.com")))

(deftest ^:parallel test-parse-approved-origins
  (testing "Should not break on multiple spaces in a row"
    (is (= 2 (count (mw.security/parse-approved-origins "example.com      example.org"))))
    (is (= 2 (count (mw.security/parse-approved-origins "   example.com      example.org   ")))))
  (testing "Should filter out invalid origins without throwing"
    (is (= 1 (count (mw.security/parse-approved-origins "example.org ://example.com"))))
    (is (= 1 (count (mw.security/parse-approved-origins "example.org http:/example.com")))))
  (testing "A trailing slash or path should have no effect (#75839)"
    (is (= [{:protocol "http" :domain "localhost" :port "6274"}]
           (mw.security/parse-approved-origins "http://localhost:6274/")))
    (is (= (mw.security/parse-approved-origins "http://localhost:6274")
           (mw.security/parse-approved-origins "http://localhost:6274/")
           (mw.security/parse-approved-origins "http://localhost:6274/some/path")))))

(deftest ^:parallel test-approved-domain?
  (testing "Exact match"
    (is (mw.security/approved-domain? "example.com" "example.com"))
    (is (not (mw.security/approved-domain? "example.com" "example.org"))))
  (testing "Should support wildcards for subdomains"
    (is (mw.security/approved-domain? "sub.example.com" "*.example.com"))
    (is (not (mw.security/approved-domain? "example.com" "*.example.com")))
    (is (not (mw.security/approved-domain? "sub.example.org" "*.example.com"))))
  (testing "Should not allow subdomains if no wildcard is present"
    (is (not (mw.security/approved-domain? "sub.example.com" "example.com")))))

(deftest ^:parallel test-approved-protocol?
  (testing "Exact protocol match"
    (is (mw.security/approved-protocol? "http" "http"))
    (is (mw.security/approved-protocol? "https" "https"))
    (is (not (mw.security/approved-protocol? "http" "https"))))
  (testing "Nil reference should allow only http/https"
    (is (mw.security/approved-protocol? "http" nil))
    (is (mw.security/approved-protocol? "https" nil))
    (is (not (mw.security/approved-protocol? "app" nil)))
    (is (not (mw.security/approved-protocol? "capacitor" nil)))))

(deftest ^:parallel test-approved-port?
  (testing "Exact port match"
    (is (mw.security/approved-port? "80" "80"))
    (is (not (mw.security/approved-port? "80" "8080"))))
  (testing "Wildcard port match"
    (is (mw.security/approved-port? "80" "*"))
    (is (mw.security/approved-port? "8080" "*"))))

(deftest ^:parallel test-localhost-origin?
  (testing "Should identify loopback origins correctly"
    (doseq [host @#'mw.security/loopback-hosts]
      (is (#'mw.security/localhost-origin? (str "http://" host)))
      (is (#'mw.security/localhost-origin? (str "https://" host)))
      (is (#'mw.security/localhost-origin? (str "http://" host ":3000")))
      (is (#'mw.security/localhost-origin? (str host ":8080")))
      (is (#'mw.security/localhost-origin? host))))
  (testing "Should not identify non-loopback origins as localhost"
    (is (not (#'mw.security/localhost-origin? "http://example.com")))
    (is (not (#'mw.security/localhost-origin? "http://sub.localhost.com")))
    (is (not (#'mw.security/localhost-origin? nil)))
    (is (not (#'mw.security/localhost-origin? "")))))

(deftest ^:parallel test-approved-origin?
  (testing "Should return false if parameters are nil"
    (is (not (mw.security/approved-origin? nil "example.com")))
    (is (not (mw.security/approved-origin? "example.com" nil))))
  (testing "Should always approve loopback origins regardless of approved list"
    (doseq [host @#'mw.security/loopback-hosts]
      (is (mw.security/approved-origin? (str "http://" host) ""))
      (is (mw.security/approved-origin? (str "http://" host ":3000") ""))
      (is (mw.security/approved-origin? (str "https://" host ":8080") nil))
      (is (mw.security/approved-origin? (str host ":3000") "example.com"))))
  (testing "Approved origins with exact protocol and port match"
    (let [approved "http://example1.com http://example2.com:3000 https://example3.com"]
      (is (mw.security/approved-origin? "http://example1.com" approved))
      (is (mw.security/approved-origin? "http://example2.com:3000" approved))
      (is (mw.security/approved-origin? "https://example3.com" approved))))
  (testing "Different protocol should fail"
    (is (not (mw.security/approved-origin? "https://example1.com" "http://example1.com"))))
  (testing "Should allow custom schemes used by MCP clients, not just a closed allowlist"
    (is (mw.security/approved-origin? "electron://example.com" "electron://example.com"))
    (is (mw.security/approved-origin? "chrome-extension://abc123" "chrome-extension://abc123"))
    (is (not (mw.security/approved-origin? "electron://example.com" "app://example.com"))))
  (testing "A trailing slash on an approved origin should have no effect (#75839)"
    (is (mw.security/approved-origin? "http://localhost:6274" "http://localhost:6274/")))
  (testing "Origins without protocol should accept only http and https"
    (let [approved "example.com"]
      (is (mw.security/approved-origin? "http://example.com" approved))
      (is (mw.security/approved-origin? "https://example.com" approved))
      (is (not (mw.security/approved-origin? "app://example.com" approved)))))
  (testing "Different ports should fail"
    (is (not (mw.security/approved-origin? "http://example.com:3000" "http://example.com:3003"))))
  (testing "Should allow anything with *"
    (is (mw.security/approved-origin? "http://example.com" "*"))
    (is (mw.security/approved-origin? "http://example.com" "http://somethingelse.com *")))
  (testing "Should allow subdomains when *.example.com"
    (is (mw.security/approved-origin? "http://subdomain.example.com" "*.example.com"))
    (is (not (mw.security/approved-origin? "http://subdomain.example.com" "*.somethingelse.com"))))
  (testing "Should allow any port with example.com:*"
    (is (mw.security/approved-origin? "http://example.com" "example.com:*"))
    (is (mw.security/approved-origin? "http://example.com:8080" "example.com:*")))
  (testing "Should handle invalid origins"
    (is (mw.security/approved-origin? "http://example.com" "  fpt://something ://123 4 http://example.com"))))

(deftest approved-origin-does-not-log-on-malformed-origin-test
  (testing "an unparsable client Origin is handled silently, not logged at ERROR"
    ;; the CORS check runs on every request's raw Origin header, so a malformed value must not reach
    ;; the logging parse-url variant and fill the operator's error log
    (mt/with-log-messages-for-level [messages [metabase.server.middleware.security :error]]
      (doseq [bad ["https://foo_bar.com" "not a url" "" "https://has/a/path"]]
        (mw.security/approved-origin? bad "http://example.com"))
      (is (empty? (messages))))))

(deftest test-disable-cors-on-localhost-approved-origin
  (testing "Should approve loopback origins when disable-cors-on-localhost is false"
    (mt/with-temporary-setting-values [disable-cors-on-localhost false]
      (doseq [host @#'mw.security/loopback-hosts]
        (is (mw.security/approved-origin? (str "http://" host) ""))
        (is (mw.security/approved-origin? (str "http://" host ":3000") "")))))
  (testing "Should reject loopback origins when disable-cors-on-localhost is true"
    (mt/with-temporary-setting-values [disable-cors-on-localhost true]
      (doseq [host @#'mw.security/loopback-hosts]
        (is (not (mw.security/approved-origin? (str "http://" host) "")))
        (is (not (mw.security/approved-origin? (str "http://" host ":3000") ""))))))
  (testing "Should allow loopback origins when explicitly added to approved origins even with disable-cors-on-localhost true"
    (mt/with-temporary-setting-values [disable-cors-on-localhost true]
      (doseq [host @#'mw.security/loopback-hosts]
        (is (mw.security/approved-origin? (str "http://" host) host))
        (is (mw.security/approved-origin? (str "http://" host ":3000") (str host ":*")))))))

(deftest test-disable-cors-on-localhost-access-control-headers
  (testing "Should allow CORS headers for localhost when disable-cors-on-localhost is false"
    (mt/with-temporary-setting-values [disable-cors-on-localhost false]
      (is (= "http://localhost:8080" (get (mw.security/access-control-headers
                                           "http://localhost:8080"
                                           "")
                                          "Access-Control-Allow-Origin")))))
  (testing "Should block CORS headers for localhost when disable-cors-on-localhost is true and no origins configured"
    (mt/with-temporary-setting-values [disable-cors-on-localhost true]
      (is (= nil (get (mw.security/access-control-headers
                       "http://localhost:8080"
                       "")
                      "Access-Control-Allow-Origin"))))))

(deftest test-access-control-headers
  (testing "Should allow localhost even when no origins are configured"
    (is (= "http://localhost:8080" (get (mw.security/access-control-headers
                                         "http://localhost:8080"
                                         "")
                                        "Access-Control-Allow-Origin"))
        "Localhost should always be permitted even with no configured origins."))
  (testing "Non-localhost origins should be blocked when not in approved origins"
    (is (= nil (get (mw.security/access-control-headers
                     "http://1.2.3.4:5555"
                     "localhost:*")
                    "Access-Control-Allow-Origin"))))
  (testing "Should work with configured origins"
    (is (= "https://example.com"
           (get (mw.security/access-control-headers "https://example.com"
                                                    "https://example.com")
                "Access-Control-Allow-Origin"))))
  (testing "Should set Access-Control-Max-Age to 60"
    (let [headers (mw.security/access-control-headers "https://example.com"
                                                      "https://example.com")]
      (is (= "60" (get headers "Access-Control-Max-Age"))
          "Expected Access-Control-Max-Age header to be set to 60")))
  (testing "CORS should be enabled when origins are configured regardless of embedding flags"
    (mt/with-temporary-setting-values [enable-embedding-modular false
                                       enable-embedding-sdk     false]
      (let [headers (mw.security/access-control-headers "https://example.com"
                                                        "https://example.com")]
        (is (= "https://example.com"
               (get headers "Access-Control-Allow-Origin"))
            "CORS is driven by configured origins, not embedding flags"))))
  (testing "CORS should return nil when no origins configured and origin is not localhost"
    (let [headers (mw.security/access-control-headers "https://example.com"
                                                      "")]
      (is (= nil (get headers "Access-Control-Allow-Origin"))))))

(deftest workspaces-version-header-exposed-test
  (testing "X-Metabase-Workspaces-Version is in Access-Control-Expose-Headers, so a cross-origin browser client can read it"
    (let [headers (mw.security/access-control-headers "https://example.com" "https://example.com")]
      (is (contains? (set (str/split (get headers "Access-Control-Expose-Headers") #",\s*"))
                     "X-Metabase-Workspaces-Version")))))

(deftest test-cors-enabled-when-origins-configured-without-embedding-features
  (testing "CORS headers should be sent when origins are configured even if embedding features are disabled"
    (mt/with-temporary-setting-values [enable-embedding-sdk      false
                                       enable-embedding-modular  false
                                       embedding-app-origins-sdk "https://example.com"]
      (let [wrapped-handler (mw.security/add-security-headers
                             (fn [_request respond _raise]
                               (respond {:status 200 :headers {} :body "ok"})))
            response        (wrapped-handler {:headers {"origin" "https://example.com"}
                                              :uri     "/api/dashboard/1"}
                                             identity identity)]
        (is (= "https://example.com"
               (get-in response [:headers "Access-Control-Allow-Origin"]))
            "CORS should be enabled when origins are configured, even without embedding features")))))

(deftest ^:parallel allowed-iframe-hosts-test
  (testing "The allowed iframe hosts parse in the expected way."
    (let [default-hosts @#'server.settings/default-allowed-iframe-hosts]
      (testing "The defaults hosts parse correctly"
        (is (= (concat @#'mw.security/always-allowed-iframe-hosts
                       ["youtube.com"
                        "*.youtube.com"
                        "youtu.be"
                        "*.youtu.be"
                        "loom.com"
                        "*.loom.com"
                        "vimeo.com"
                        "*.vimeo.com"
                        "docs.google.com"
                        "calendar.google.com"
                        "airtable.com"
                        "*.airtable.com"
                        "typeform.com"
                        "*.typeform.com"
                        "canva.com"
                        "*.canva.com"
                        "codepen.io"
                        "*.codepen.io"
                        "figma.com"
                        "*.figma.com"
                        "grafana.com"
                        "*.grafana.com"
                        "miro.com"
                        "*.miro.com"
                        "excalidraw.com"
                        "*.excalidraw.com"
                        "notion.com"
                        "*.notion.com"
                        "atlassian.com"
                        "*.atlassian.com"
                        "trello.com"
                        "*.trello.com"
                        "asana.com"
                        "*.asana.com"
                        "gist.github.com"
                        "linkedin.com"
                        "*.linkedin.com"
                        "twitter.com"
                        "*.twitter.com"
                        "x.com"
                        "*.x.com"])
               (mw.security/parse-allowed-iframe-hosts default-hosts))))
      (testing "Additional hosts a user may configure will parse correctly as well"
        (is (= (concat @#'mw.security/always-allowed-iframe-hosts
                       ["localhost"
                        "http://localhost:8000"
                        "my.domain.local:9876"
                        "*"
                        "mysite.com"
                        "*.mysite.com"
                        "www.mysite.com"
                        "mysite.cool.com"
                        "www.mysite.cool.com"])
               (mw.security/parse-allowed-iframe-hosts "localhost, http://localhost:8000,    my.domain.local:9876, *, www.mysite.com/, www.mysite.cool.com"))))
      (testing "invalid hosts are not included"
        (is (= @#'mw.security/always-allowed-iframe-hosts
               (mw.security/parse-allowed-iframe-hosts "asdf/wasd/:8000 */localhost:*")))))))

(defn- run-add-security-headers-mw-test! [embedding-app-origins-sdk-value
                                          request-origin-header
                                          request-uri
                                          access-control-allow-origin-header-value]
  (mt/with-temporary-setting-values [embedding-app-origins-sdk embedding-app-origins-sdk-value]
    (let [wrapped-handler (mw.security/add-security-headers
                           (fn [_request respond _raise]
                             (respond {:status 200 :headers {"response" "ok"} :body "ok"})))
          response (wrapped-handler {:headers {"origin" request-origin-header} :uri request-uri}
                                    identity
                                    identity)]
      (is (= access-control-allow-origin-header-value
             (-> response :headers (get "Access-Control-Allow-Origin")))))))

(deftest add-security-headers-mw-test
  (doseq [[idx [embedding-app-origins-sdk request-origin request-uri access-control-allow-origin-header-value]]
          [;; No CORS origins configured = only localhost passthrough
           [1 ["" "http://localhost:1234" "http://public.metabase.com" "http://localhost:1234"]]
           [2 ["" "http://localhost:1234" "http://www.a-site.com" "http://localhost:1234"]]
           [3 ["" "http://my-site.com" "http://public.metabase.com" nil]]
           [4 ["" "http://my-site.com" "http://www.a-site.com" nil]]
           ;; CORS origins configured = CORS enabled via origins
           [5  ["localhost:1234" "http://localhost:1234" "http://public.metabase.com" "http://localhost:1234"]]
           [6  ["localhost:1234" "http://localhost:1234" "http://www.a-site.com" "http://localhost:1234"]]
           [7  ["localhost:1234" "http://my-site.com" "http://public.metabase.com" nil]]
           [8  ["localhost:1234" "http://my-site.com" "http://www.a-site.com" nil]]
           [9  ["http://my-site.com" "http://localhost:1234" "http://public.metabase.com" "http://localhost:1234"]]
           [10 ["http://my-site.com" "http://localhost:1234" "http://www.a-site.com" "http://localhost:1234"]]
           [11 ["http://my-site.com" "http://my-site.com" "http://public.metabase.com" "http://my-site.com"]]
           [12 ["http://my-site.com" "http://my-site.com" "http://www.a-site.com" "http://my-site.com"]]
           [13 ["http://my-site.com:80" "http://localhost:1234" "http://public.metabase.com" "http://localhost:1234"]]
           [14 ["http://my-site.com:80" "http://localhost:1234" "http://www.a-site.com" "http://localhost:1234"]]
           [15 ["http://my-site.com:80" "http://my-site.com" "http://public.metabase.com" nil]]
           [16 ["http://my-site.com:80" "http://my-site.com" "http://www.a-site.com" nil]]
           [17 ["https://my-site-1:1234 http://my-other-site:8080" "http://localhost:1234" "http://public.metabase.com" "http://localhost:1234"]]
           [18 ["https://my-site-1:1234 http://my-other-site:8080" "http://localhost:1234" "http://www.a-site.com" "http://localhost:1234"]]
           [19 ["https://my-site-1:1234 http://my-other-site:8080" "http://my-site.com" "http://public.metabase.com" nil]]
           [20 ["https://my-site-1:1234 http://my-other-site:8080" "http://my-site.com" "http://www.a-site.com" nil]]]]
    (testing (str "add security headers mw test, index: " idx)
      (run-add-security-headers-mw-test!
       embedding-app-origins-sdk
       request-origin
       request-uri
       access-control-allow-origin-header-value))))

(comment

  ;; Generate security headers mw cases

  (mapv (fn [idx values] [(inc idx) [values]])
        (range)
        (for [enable-embedding-sdk [true false]
              embedding-app-origins-sdk [""
                                         "localhost:1234"
                                         "http://my-site.com"
                                         "http://my-site.com:80"
                                         "https://my-site-1:1234 http://my-other-site:8080"]
              request-origin ["http://localhost:1234"
                              "http://my-site.com"]
              request-uri ["http://public.metabase.com"
                           "http://www.a-site.com"]]
          (mt/with-temporary-setting-values [embedding-app-origins-sdk embedding-app-origins-sdk
                                             enable-embedding-sdk enable-embedding-sdk]
            (let [wrapped-handler (mw.security/add-security-headers
                                   (fn [_request respond _raise]
                                     (respond {:status 200 :headers {"Response-Header" "ok"} :body "ok"})))
                  response (wrapped-handler {:headers {"origin" request-origin} :uri request-uri} identity identity)]
              [enable-embedding-sdk embedding-app-origins-sdk request-origin request-uri (-> response :headers (get "Access-Control-Allow-Origin"))])))))

(deftest ^:parallel add-cors-headers-for-auth-sso-test
  (testing "Should add CORS headers for /auth/sso endpoint with 402 status (embedding disabled errors)"
    (let [wrapped-handler (mw.security/add-security-headers
                           (fn [_request respond _raise]
                             (respond {:status 402
                                       :headers {"Content-Type" "application/json"}
                                       :body "{\"status\": \"error-embedding-sdk-disabled\"}"})))
          response (wrapped-handler {:uri "/auth/sso" :headers {"origin" "https://example.com"}}
                                    identity
                                    identity)]
      (is (= "*" (get-in response [:headers "Access-Control-Allow-Origin"]))
          "Should set Access-Control-Allow-Origin to * for /auth/sso with 402 status")
      (is (= "*" (get-in response [:headers "Access-Control-Allow-Headers"]))
          "Should set Access-Control-Allow-Headers to * for /auth/sso with 402 status")
      (is (= "*" (get-in response [:headers "Access-Control-Allow-Methods"]))
          "Should set Access-Control-Allow-Methods to * for /auth/sso with 402 status"))))

(deftest ^:parallel add-cors-headers-for-auth-sso-test-2
  (testing "Should add CORS headers for /auth/sso endpoint with 400 status (client errors)"
    (let [wrapped-handler (mw.security/add-security-headers
                           (fn [_request respond _raise]
                             (respond {:status 400
                                       :headers {"Content-Type" "application/json"}
                                       :body "{\"status\": \"error-sso-disabled\"}"})))
          response (wrapped-handler {:uri "/auth/sso" :headers {"origin" "https://example.com"}}
                                    identity
                                    identity)]
      (is (= "*" (get-in response [:headers "Access-Control-Allow-Origin"]))
          "Should set Access-Control-Allow-Origin to * for /auth/sso with 400 status")
      (is (= "*" (get-in response [:headers "Access-Control-Allow-Headers"]))
          "Should set Access-Control-Allow-Headers to * for /auth/sso with 400 status")
      (is (= "*" (get-in response [:headers "Access-Control-Allow-Methods"]))
          "Should set Access-Control-Allow-Methods to * for /auth/sso with 400 status"))))

(deftest ^:parallel add-cors-headers-for-auth-sso-test-3
  (testing "Should add CORS headers for /auth/sso OPTIONS requests (preflight)"
    (let [wrapped-handler (mw.security/add-security-headers
                           (fn [_request respond _raise]
                             (respond {:status 200
                                       :headers {}
                                       :body ""})))
          response (wrapped-handler {:request-method :options
                                     :uri "/auth/sso"
                                     :headers {"origin" "https://example.com"}}
                                    identity
                                    identity)]
      (is (= "*" (get-in response [:headers "Access-Control-Allow-Origin"]))
          "Should set Access-Control-Allow-Origin to * for OPTIONS /auth/sso")
      (is (= "*" (get-in response [:headers "Access-Control-Allow-Headers"]))
          "Should set Access-Control-Allow-Headers to * for OPTIONS /auth/sso")
      (is (= "*" (get-in response [:headers "Access-Control-Allow-Methods"]))
          "Should set Access-Control-Allow-Methods to * for OPTIONS /auth/sso"))))

(deftest ^:parallel add-cors-headers-for-auth-sso-test-4
  (testing "Should not add CORS headers for /auth/sso endpoint with other status codes"
    (doseq [status [200 201 500 503]]
      (let [wrapped-handler (mw.security/add-security-headers
                             (fn [_request respond _raise]
                               (respond {:status status
                                         :headers {"Content-Type" "application/json"}
                                         :body "{\"status\": \"ok\"}"})))
            response (wrapped-handler {:uri "/auth/sso" :headers {"origin" "https://example.com"}}
                                      identity
                                      identity)]
        (is (nil? (get-in response [:headers "Access-Control-Allow-Origin"]))
            (format "Should not set CORS headers for /auth/sso with %d status" status))))))

(deftest cross-origin-headers-test
  (testing "Cross-Origin-Resource-Policy header from environment variable"
    (testing "Should add header when MB_CROSS_ORIGIN_RESOURCE_POLICY is set"
      (with-redefs [env/env {:mb-cross-origin-resource-policy "cross-origin"}]
        (let [headers (mw.security/security-headers)]
          (is (= "cross-origin" (get headers "Cross-Origin-Resource-Policy"))
              "Should include Cross-Origin-Resource-Policy header when env var is set"))))
    (testing "Should not add header when MB_CROSS_ORIGIN_RESOURCE_POLICY is not set"
      (with-redefs [env/env {}]
        (let [headers (mw.security/security-headers)]
          (is (nil? (get headers "Cross-Origin-Resource-Policy"))
              "Should not include Cross-Origin-Resource-Policy header when env var is not set")))))
  (testing "Cross-Origin-Embedder-Policy header from environment variable"
    (testing "Should add header when MB_CROSS_ORIGIN_EMBEDDER_POLICY is set"
      (with-redefs [env/env {:mb-cross-origin-embedder-policy "require-corp"}]
        (let [headers (mw.security/security-headers)]
          (is (= "require-corp" (get headers "Cross-Origin-Embedder-Policy"))
              "Should include Cross-Origin-Embedder-Policy header when env var is set"))))
    (testing "Should not add header when MB_CROSS_ORIGIN_EMBEDDER_POLICY is not set"
      (with-redefs [env/env {}]
        (let [headers (mw.security/security-headers)]
          (is (nil? (get headers "Cross-Origin-Embedder-Policy"))
              "Should not include Cross-Origin-Embedder-Policy header when env var is not set")))))
  (testing "Both Cross-Origin headers can be set independently"
    (testing "Only CORP set"
      (with-redefs [env/env {:mb-cross-origin-resource-policy "same-origin"}]
        (let [headers (mw.security/security-headers)]
          (is (= "same-origin" (get headers "Cross-Origin-Resource-Policy")))
          (is (nil? (get headers "Cross-Origin-Embedder-Policy"))))))
    (testing "Only COEP set"
      (with-redefs [env/env {:mb-cross-origin-embedder-policy "credentialless"}]
        (let [headers (mw.security/security-headers)]
          (is (nil? (get headers "Cross-Origin-Resource-Policy")))
          (is (= "credentialless" (get headers "Cross-Origin-Embedder-Policy"))))))
    (testing "Both set"
      (with-redefs [env/env {:mb-cross-origin-resource-policy "same-site"
                             :mb-cross-origin-embedder-policy "require-corp"}]
        (let [headers (mw.security/security-headers)]
          (is (= "same-site" (get headers "Cross-Origin-Resource-Policy")))
          (is (= "require-corp" (get headers "Cross-Origin-Embedder-Policy")))))))
  (testing "Cross-Origin headers are included in middleware response"
    (testing "Headers are present in actual HTTP response"
      (with-redefs [env/env {:mb-cross-origin-resource-policy "cross-origin"
                             :mb-cross-origin-embedder-policy "require-corp"}]
        (let [wrapped-handler (mw.security/add-security-headers
                               (fn [_request respond _raise]
                                 (respond {:status 200 :headers {} :body "ok"})))
              response (wrapped-handler {:headers {} :uri "/"}
                                        identity
                                        identity)]
          (is (= "cross-origin" (get-in response [:headers "Cross-Origin-Resource-Policy"]))
              "Cross-Origin-Resource-Policy should be in the response")
          (is (= "require-corp" (get-in response [:headers "Cross-Origin-Embedder-Policy"]))
              "Cross-Origin-Embedder-Policy should be in the response"))))))

(deftest csp-header-img-src-tests
  (testing "img-src defaults to permissive wildcard, data, self when csp-img-enabled is false"
    (mt/with-temporary-setting-values [csp-img-enabled false
                                       csp-img-allowed-hosts "example.com"]
      (is (= "img-src * 'self' data:" (csp-directive "img-src")))))
  (testing "with csp-img-enabled, img-src is restricted to 'self', data: and the tile server by default"
    (mt/with-temporary-setting-values [csp-img-enabled true
                                       csp-img-allowed-hosts ""
                                       map-tile-server-url "https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png"]
      (is (= "img-src 'self' data: https://*.tile.openstreetmap.org" (csp-directive "img-src")))))
  (testing "nil csp-img-allowed-hosts behaves like empty input"
    (mt/with-temporary-setting-values [csp-img-enabled true
                                       csp-img-allowed-hosts nil
                                       map-tile-server-url "https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png"]
      (is (= "img-src 'self' data: https://*.tile.openstreetmap.org" (csp-directive "img-src")))))
  (testing "csp-img-allowed-hosts widens img-src (with wildcard expansion)"
    (mt/with-temporary-setting-values [csp-img-enabled true
                                       csp-img-allowed-hosts "example.com, https://cdn.foo.com/"
                                       map-tile-server-url "https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png"]
      (is (= "img-src 'self' data: example.com *.example.com https://cdn.foo.com https://*.tile.openstreetmap.org"
             (csp-directive "img-src"))))))

(deftest csp-header-img-src-tile-server-tests
  (testing "img-src always allows the configured map tile server"
    (mt/with-temporary-setting-values [csp-img-enabled true
                                       csp-img-allowed-hosts ""]
      (testing "{s} subdomain placeholder is replaced with wildcard"
        (mt/with-temporary-setting-values [map-tile-server-url "https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png"]
          (is (= "img-src 'self' data: https://*.tile.openstreetmap.org"
                 (csp-directive "img-src")))))
      (testing "custom tile server host and port are allowed; path and query (e.g. api keys) are dropped"
        (mt/with-temporary-setting-values [map-tile-server-url "https://example.com:8443/{z}/{x}/{y}.png?apikey=SECRET"]
          (is (= "img-src 'self' data: https://example.com:8443"
                 (csp-directive "img-src")))))
      (testing "a relative tile template contributes no host"
        (mt/with-temporary-setting-values [map-tile-server-url "/local/{z}/{x}/{y}.png"]
          (is (= "img-src 'self' data:" (csp-directive "img-src"))))))))

(defn- csp-directive-for-uri
  "Runs the full security middleware for a request to `uri` and returns its CSP `directive`."
  [uri directive]
  (let [wrapped-handler (mw.security/add-security-headers
                         (fn [_request respond _raise]
                           (respond {:status 200 :headers {} :body "ok"})))
        response        (wrapped-handler {:headers {} :uri uri} identity identity)]
    (header->directive (get-in response [:headers "Content-Security-Policy"]) directive)))

(deftest csp-header-img-src-blob-eajs-embed-tests
  (testing "the EAJS embed page (/embed/sdk/v1) allows blob: in img-src for custom viz icons"
    (is (str/includes? (csp-directive-for-uri "/embed/sdk/v1" "img-src") "blob:")))
  (testing "a future versioned entrypoint is covered on purpose"
    (is (str/includes? (csp-directive-for-uri "/embed/sdk/v2" "img-src") "blob:")))
  (testing "a normal app request does not allow blob: in img-src"
    (is (not (str/includes? (csp-directive-for-uri "/" "img-src") "blob:"))))
  (testing "other /embed/sdk/* URIs are served the static embed page and do not allow blob:"
    (is (not (str/includes? (csp-directive-for-uri "/embed/sdk/foo" "img-src") "blob:"))))
  (testing "a static/public embed request does not allow blob: in img-src"
    (is (not (str/includes? (csp-directive-for-uri "/embed/question/abc" "img-src") "blob:")))))

(deftest csp-header-font-src-tests
  (testing "font-src is restricted to 'self' and data: when no custom fonts are configured"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [application-font-files nil]
        (is (= "font-src 'self' data:" (csp-directive "font-src"))))))
  (testing "font-src dynamically includes the origin of each custom font file"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [application-font-files [{:src "https://fonts.example.com/a.woff2" :fontFormat "woff2" :fontWeight 400}
                                                                 {:src "https://fonts.example.com/b.woff2" :fontFormat "woff2" :fontWeight 700}
                                                                 {:src "https://cdn.other.com:8443/c.ttf" :fontFormat "ttf" :fontWeight 400}]]
        (is (= "font-src 'self' data: https://fonts.example.com https://cdn.other.com:8443"
               (csp-directive "font-src"))
            "duplicate origins are de-duplicated and ports preserved"))))
  (testing "font-src keeps IPv6 hosts bracketed"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [application-font-files [{:src "https://[2001:db8::1]:8443/c.ttf" :fontFormat "ttf" :fontWeight 400}]]
        (is (= "font-src 'self' data: https://[2001:db8::1]:8443"
               (csp-directive "font-src"))))))
  (testing "malformed / relative / missing font srcs are skipped without error"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [application-font-files [{:src "/relative/font.woff"}
                                                                 {:src nil}
                                                                 {:fontWeight 400}
                                                                 {:src "https://ok.example.com/d.woff2"}]]
        (is (= "font-src 'self' data: https://ok.example.com"
               (csp-directive "font-src")))))))

(deftest csp-header-dev-asset-host-tests
  (testing "in dev, the webpack dev server origin is allowed for img-src and font-src (assets like logos load from there)"
    (mt/with-temporary-setting-values [csp-img-enabled true]
      (with-redefs [config/is-dev? true]
        (is (str/includes? (csp-directive "img-src") @#'mw.security/frontend-address))
        (is (str/includes? (csp-directive "font-src") @#'mw.security/frontend-address)))))
  (testing "in prod the dev server origin is not added"
    (mt/with-temporary-setting-values [csp-img-enabled true
                                       map-tile-server-url "https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png"]
      (with-redefs [config/is-dev? false]
        (is (= "img-src 'self' data: https://*.tile.openstreetmap.org" (csp-directive "img-src")))
        (is (= "font-src 'self' data:" (csp-directive "font-src")))))))

(deftest ^:parallel parse-allowed-resource-hosts-test
  (testing "parses like the iframe parser, seeded with the always-allowed resource hosts"
    (is (= (concat @#'mw.security/always-allowed-resource-hosts
                   ["mysite.com" "*.mysite.com" "http://localhost:8000" "cdn.deep.example.com"])
           (mw.security/parse-allowed-resource-hosts "mysite.com, http://localhost:8000, cdn.deep.example.com"))))
  (testing "empty / blank input yields just the seed hosts"
    (is (= @#'mw.security/always-allowed-resource-hosts (mw.security/parse-allowed-resource-hosts nil)))
    (is (= @#'mw.security/always-allowed-resource-hosts (mw.security/parse-allowed-resource-hosts "")))
    (is (= @#'mw.security/always-allowed-resource-hosts (mw.security/parse-allowed-resource-hosts "   "))))
  (testing "invalid hosts are dropped"
    (is (= @#'mw.security/always-allowed-resource-hosts
           (mw.security/parse-allowed-resource-hosts "asdf/wasd/:8000 */localhost:*")))))

(deftest csp-img-enabled-setter-oss-test
  (testing "csp-img-enabled can be turned on/off freely when no enterprise custom-viz setter is loaded"
    (mt/with-temporary-setting-values [csp-img-enabled false]
      (server.settings/csp-img-enabled! true)
      (is (true? (server.settings/csp-img-enabled)))
      (server.settings/csp-img-enabled! false)
      (is (false? (server.settings/csp-img-enabled))))))

(defn- cache-control-for
  "Run `response` through [[mw.security/add-security-headers]] for a request of `uri`, a GET unless `request-method` says otherwise."
  ([uri response]
   (cache-control-for :get uri response))
  ([request-method uri response]
   (let [handler (mw.security/add-security-headers (fn [_req respond _raise] (respond response)))
         result  (promise)]
     (handler {:request-method request-method :uri uri} #(deliver result %) #(deliver result %))
     (get-in @result [:headers "Cache-Control"]))))

(deftest far-future-cache-only-for-successful-responses-test
  (testing "a hashed asset that exists is cached for a long time"
    (is (= "public, max-age=31536000"
           (cache-control-for "/app/dist/abc123def456.png" {:status 200 :body "x"}))))
  (testing "a 304 keeps the freshness information the browser already stored"
    (is (= "public, max-age=31536000"
           (cache-control-for "/app/dist/abc123def456.png" {:status 304}))))
  (testing "a 404 for a hashed asset is never cached: during a rolling deploy a client can reach
            an instance that does not have the file yet, and caching that leaves the asset broken"
    (doseq [status [404 500 302]]
      (is (= "max-age=0, no-cache, must-revalidate, proxy-revalidate"
             (cache-control-for "/app/dist/abc123def456.png" {:status status :body "nope"}))
          (str "status " status))))
  (testing "a missing font is not cached either"
    (is (= "max-age=0, no-cache, must-revalidate, proxy-revalidate"
           (cache-control-for "/app/dist/fonts/Lato/lato-v16-latin-regular.cc2c3b4a.woff2" {:status 404})))))

(deftest hashed-asset-head-request-gets-same-cache-control-as-get-test
  (doseq [request-method [:get :head]]
    (is (= "public, max-age=31536000"
           (cache-control-for request-method "/app/dist/vendor.abc123def456.js" {:status 200 :body "x"})))))

(deftest embedded-data-app-has-content-security-policy-test
  (mt/with-temporary-setting-values [site-url "https://instance.example.com"]
    (let [policy (mw.security/embedded-data-app-content-security-policy
                  ["https://api.example.com" "https://instance.example.com" "https://*.example.com"])]
      (is (str/includes? policy "form-action https://api.example.com;"))
      (is (nil? (header->directive policy "frame-ancestors")))
      (is (str/includes? policy "frame-src 'self' https://api.example.com;"))
      (is (not (str/includes? policy "https://instance.example.com")))
      (is (not (str/includes? policy "https://*.example.com"))))))

(deftest embedded-data-app-policy-blocks-forms-without-allowed-hosts-test
  (is (= "form-action 'none'"
         (header->directive (mw.security/embedded-data-app-content-security-policy []) "form-action"))))

(deftest embedded-data-app-policy-allows-eval-only-on-the-isolated-origin-test
  (testing "same-origin, the bundle runs in the realm host, so the app's policy grants no eval"
    (mt/with-dynamic-fn-redefs [server.settings/isolated-origin (constantly nil)]
      (is (not (str/includes? (header->directive (mw.security/embedded-data-app-content-security-policy []) "script-src")
                              "'unsafe-eval'")))))
  (testing "on the isolated origin the bundle runs in an about:blank realm, which inherits the app's policy, so it
            grants eval"
    (mt/with-dynamic-fn-redefs [server.settings/isolated-origin (constantly "https://apps.example.com")]
      (is (str/includes? (header->directive (mw.security/embedded-data-app-content-security-policy []) "script-src")
                         "'unsafe-eval'")))))
