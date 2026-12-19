(ns metabase.oauth-server.consent-page-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase.oauth-server.consent-page :as consent-page]
   [metabase.oauth-server.display :as display]
   [metabase.test :as mt]
   [metabase.util.fonts :as u.fonts]))

(set! *warn-on-reflection* true)

(defn- render!
  "Render the consent page with default params."
  []
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (consent-page/render-consent-page
     {:client-name  "Test App"
      :oauth-params {:response_type "code" :client_id "abc123"}
      :nonce        "test-nonce"
      :csrf-token   "test-csrf"})))

(deftest consent-page-heading-test
  (testing "heading includes client name with question mark"
    (let [html (render!)]
      (is (re-find #"Authorize Test App\?" html)))))

(deftest consent-page-buttons-test
  (testing "buttons say Cancel and Authorize"
    (let [html (render!)]
      (is (re-find #">Cancel<" html))
      (is (re-find #">Authorize<" html)))))

(deftest default-logo-inlined-with-brand-color-test
  (testing "default logo is inlined as SVG with brand color replacing currentColor"
    (let [html (render!)]
      (is (re-find #"<svg" html) "should contain inline SVG")
      (is (not (re-find #"currentColor" html)) "should not contain currentColor")
      (is (re-find #"#509ee3" html) "should contain the default brand color"))))

(deftest custom-logo-data-uri-test
  (testing "data URI logo is preserved verbatim in img src"
    (mt/with-premium-features #{:whitelabel}
      (let [data-uri "data:image/svg+xml;base64,PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciPjwvc3ZnPg=="
            html     (mt/with-temporary-setting-values [site-url               "http://localhost:3000"
                                                        application-logo-url   data-uri]
                       (consent-page/render-consent-page
                        {:client-name  "Test App"
                         :oauth-params {:response_type "code" :client_id "abc123"}
                         :nonce        "test-nonce"
                         :csrf-token   "test-csrf"}))]
        (is (re-find (re-pattern (java.util.regex.Pattern/quote data-uri)) html)
            "data URI should appear verbatim in img src")
        (is (not (re-find #"localhost:3000/data:" html))
            "data URI should not be prefixed with site URL")))))

(deftest custom-logo-external-url-test
  (testing "external URL logo is passed through unchanged"
    (mt/with-premium-features #{:whitelabel}
      (let [logo-url "https://example.com/logo.png"
            html     (mt/with-temporary-setting-values [site-url               "http://localhost:3000"
                                                        application-logo-url   logo-url]
                       (consent-page/render-consent-page
                        {:client-name  "Test App"
                         :oauth-params {:response_type "code" :client_id "abc123"}
                         :nonce        "test-nonce"
                         :csrf-token   "test-csrf"}))]
        (is (re-find #"https://example\.com/logo\.png" html)
            "external URL should appear unchanged in img src")))))

(deftest custom-logo-relative-path-test
  (testing "relative path logo gets site URL prepended"
    (mt/with-premium-features #{:whitelabel}
      (let [html (mt/with-temporary-setting-values [site-url               "http://localhost:3000"
                                                    application-logo-url   "app/assets/img/custom.png"]
                   (consent-page/render-consent-page
                    {:client-name  "Test App"
                     :oauth-params {:response_type "code" :client_id "abc123"}
                     :nonce        "test-nonce"
                     :csrf-token   "test-csrf"}))]
        (is (re-find #"http://localhost:3000/app/assets/img/custom\.png" html)
            "relative path should be resolved to absolute URL")))))

(deftest consent-page-subpath-form-action-test
  (testing "form action is absolute so it survives hosting under a subpath (GIT-10551)"
    (let [html (mt/with-temporary-setting-values [site-url "https://example.com/metabase"]
                 (consent-page/render-consent-page
                  {:client-name  "Test App"
                   :oauth-params {:response_type "code" :client_id "abc123"}
                   :nonce        "test-nonce"
                   :csrf-token   "test-csrf"}))]
      (is (re-find #"action=\"https://example\.com/metabase/oauth/authorize/decision\"" html))
      (testing "bundled fonts are also loaded from under the subpath"
        ;; The face URLs carry a content hash, so they only exist once the frontend has been built.
        (when (u.fonts/bundled-fonts-available?)
          (is (re-find #"url\('https://example\.com/metabase/app/dist/fonts/" html))))))
  (testing "at the domain root the action still targets /oauth/authorize/decision"
    (let [html (render!)]
      (is (re-find #"action=\"http://localhost:3000/oauth/authorize/decision\"" html)))))

(deftest consent-page-declares-every-font-chunk-test
  (testing "a bundled font split by unicode-range is declared whole, so non-latin text renders in it"
    (mt/with-premium-features #{:whitelabel}
      (with-redefs [u.fonts/emitted-filenames (delay {"Roboto" ["Roboto-Regular.a1b2c3d4.woff2"
                                                                "Roboto-Regular.rest.e5f6a7b8.woff2"
                                                                "Roboto-Bold.c3d4e5f6.woff2"
                                                                "Roboto-Bold.rest.a7b8c9d0.woff2"]})
                    u.fonts/unicode-ranges    (delay {"latin" "U+20-FF" "rest" "U+100-10FFFF"})]
        (let [html (mt/with-temporary-setting-values [application-font "Roboto"]
                     (render!))]
          (doseq [[file unicode-range] [["Roboto-Regular.a1b2c3d4.woff2"      "U+20-FF"]
                                        ["Roboto-Regular.rest.e5f6a7b8.woff2" "U+100-10FFFF"]
                                        ["Roboto-Bold.c3d4e5f6.woff2"         "U+20-FF"]
                                        ["Roboto-Bold.rest.a7b8c9d0.woff2"    "U+100-10FFFF"]]]
            (is (str/includes? html (str "/app/dist/fonts/Roboto/" file "') format('woff2'); unicode-range: "
                                         unicode-range ";")))))))))

(defn- render-with-scopes! [scopes]
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (consent-page/render-consent-page
     {:client-name  "Test App"
      :oauth-params {:response_type "code" :client_id "abc123" :scope "mb:full"}
      :nonce        "test-nonce"
      :csrf-token   "test-csrf"
      :scopes       scopes})))

(deftest consent-page-shows-requested-scopes-test
  (testing "each requested scope's human description is shown so a broad grant is not approved blindly"
    (let [html (render-with-scopes! [{:scope "mb:full" :description "Full access to Metabase as your user account"}
                                     {:scope "agent:query" :description "Construct and execute queries"}])]
      (is (re-find #"Full access to Metabase as your user account" html))
      (is (re-find #"Construct and execute queries" html))
      (testing "the raw scope string is shown alongside the description"
        (is (re-find #"mb:full" html)))))
  (testing "a scope with no human description falls back to the raw string and is not duplicated"
    (let [html (render-with-scopes! [{:scope "weird:unlabeled" :description "weird:unlabeled"}])]
      (is (re-find #"weird:unlabeled" html))
      (is (not (re-find #"raw\">weird:unlabeled" html))
          "should not also render the raw span when description equals the scope")))
  (testing "no scope list is rendered when none were requested"
    (is (not (re-find #"class=\"scopes\"" (render-with-scopes! nil))))))

(defn- render-with-redirect-uri! [redirect-uri]
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (consent-page/render-consent-page
     {:client-name  "Test App"
      :oauth-params (cond-> {:response_type "code" :client_id "abc123"}
                      redirect-uri (assoc :redirect_uri redirect-uri))
      :redirects-to (display/redirect-destinations (some-> redirect-uri vector))
      :nonce        "test-nonce"
      :csrf-token   "test-csrf"})))

(deftest consent-page-redirect-destination-test
  (testing "the destination host the code will be sent to is shown"
    (let [html (render-with-redirect-uri! "https://claude.ai/api/mcp/callback")]
      (is (re-find #"Authorizing grants access to" html))
      (is (re-find #"<strong>claude\.ai</strong>" html))))
  (testing "only the parsed host is shown as the destination — userinfo can't spoof the bold host"
    (let [html (render-with-redirect-uri! "https://evil.example@good.example/cb")]
      (is (re-find #"<strong>good\.example</strong>" html))
      (is (not (re-find #"<strong>evil\.example" html)))))
  (testing "a loopback or private-use scheme redirect is shown as an app on the user's device, as Connected apps shows it"
    (doseq [redirect-uri ["http://127.0.0.1:8765/callback"
                          "http://localhost/callback"
                          "com.example.app:/oauth2redirect"]]
      (is (re-find #"<p class=\"destination\">Authorizing grants access to an app on your device</p>"
                   (render-with-redirect-uri! redirect-uri))
          redirect-uri)))
  (testing "a scheme through which a browser opens a website is shown by its scheme and host, not as an app"
    (doseq [[redirect-uri shown] [["x-safari-https://evil.example/cb"              "x-safari-https://evil.example"]
                                  ["googlechrome://evil.example/cb"                "googlechrome://evil.example"]
                                  ["microsoft-edge-https://evil.example/cb"        "microsoft-edge-https://evil.example"]
                                  ["firefox://open-url?url=https://evil.example"   "firefox://open-url"]
                                  ["intent://evil.example/cb"                      "intent://evil.example"]
                                  ["ftp://evil.example/cb"                         "ftp://evil.example"]
                                  ["cursor://anysphere.cursor-mcp/oauth/callback" "cursor://anysphere.cursor-mcp"]]]
      (is (str/includes? (render-with-redirect-uri! redirect-uri)
                         (str "<p class=\"destination\">Authorizing grants access to <strong>" shown "</strong></p>"))
          redirect-uri)))
  (testing "no destination row when redirect_uri is absent"
    (is (not (re-find #"Authorizing grants access to" (render-with-redirect-uri! nil))))))

(deftest consent-page-full-access-warning-test
  (testing "a full-access scope shows an explicit warning that it grants complete account access"
    (let [html (render-with-scopes! [{:scope        "mb:full"
                                      :description  "Full access to Metabase as your user account"
                                      :full-access? true}])]
      (is (re-find #"complete access to your account" html))
      (is (re-find #"class=\"warning\"" html))))
  (testing "a narrow scope shows no full-access warning"
    (let [html (render-with-scopes! [{:scope        "agent:query"
                                      :description  "Construct and execute queries"
                                      :full-access? false}])]
      (is (not (re-find #"class=\"warning\"" html)))
      (is (not (re-find #"complete access to your account" html))))))

(defn- checkbox-tags
  "The `<input type=\"checkbox\">` tags in `html`, in document order."
  [html]
  (re-seq #"<input[^>]*type=\"checkbox\"[^>]*>" html))

(defn- tag-value [tag]
  (second (re-find #"value=\"([^\"]*)\"" tag)))

(defn- tag-has-attribute? [tag attribute]
  (boolean (re-find (re-pattern (str "\\s" attribute "[\\s=/>]")) tag)))

(def ^:private checkbox-scopes
  [{:scope "agent:content:read" :description "Read content" :locked? true}
   {:scope "agent:sql:run" :description "Run SQL"}
   {:scope        "mb:full"
    :description  "Full access to Metabase as your user account"
    :full-access? true}])

(deftest consent-page-scope-checkboxes-test
  (testing "GHY-4555: every offered scope gets a checkbox named `granted_scope` whose value is the raw scope, in the given order"
    (let [tags (checkbox-tags (render-with-scopes! checkbox-scopes))]
      (is (= ["agent:content:read" "agent:sql:run" "mb:full"] (map tag-value tags)))
      (is (every? #(re-find #"name=\"granted_scope\"" %) tags))))
  (testing "the checkboxes are inside the form, so ticking one is what gets submitted"
    (let [html (render-with-scopes! checkbox-scopes)]
      (is (< (.indexOf ^String html "<form")
             (.indexOf ^String html "type=\"checkbox\"")
             (.indexOf ^String html "</form>"))))))

(deftest consent-page-locked-baseline-checkbox-test
  (testing "GHY-4555: a locked scope is ticked and disabled, and the page says it is always granted"
    (let [html        (render-with-scopes! checkbox-scopes)
          [locked]    (checkbox-tags html)]
      (is (tag-has-attribute? locked "checked"))
      (is (tag-has-attribute? locked "disabled"))
      (is (re-find #"(?s)value=\"agent:content:read\"(?:(?!</li>).)*Always granted" html)
          "the note sits in the locked scope's row")))
  (testing "GHY-4826: every requested scope starts ticked"
    (let [[_ sql full] (checkbox-tags (render-with-scopes! checkbox-scopes))]
      (doseq [tag [sql full]]
        (is (tag-has-attribute? tag "checked") tag)
        (is (not (tag-has-attribute? tag "disabled")) tag))))
  (testing "no always-granted note when nothing is locked"
    (is (not (re-find #"Always granted" (render-with-scopes! (rest checkbox-scopes)))))))

(deftest consent-page-full-access-warning-placement-test
  (testing "GHY-4555: the full-access warning sits in the full-access scope's own row, next to its checkbox"
    (let [html (render-with-scopes! checkbox-scopes)]
      (is (re-find #"(?s)value=\"mb:full\"(?:(?!</li>).)*class=\"warning\"" html))
      (is (not (re-find #"(?s)class=\"warning\".*type=\"checkbox\" value=\"mb:full\"" html))
          "the warning does not precede the checkbox it is about"))))

(deftest consent-page-script-test
  (let [html (render-with-scopes! checkbox-scopes)]
    (testing "GHY-4568: the page's inline script carries the CSP nonce, without which a production CSP blocks it"
      (is (re-find #"<script nonce=\"test-nonce\">" html)))
    (testing "GHY-4568: the script debounces the decision and restores the buttons when the page comes back from the bfcache"
      (let [script (second (re-find #"(?s)<script nonce=\"test-nonce\">(.*?)</script>" html))]
        (is (re-find #"addEventListener\('submit'" script))
        (is (re-find #"addEventListener\('pageshow'" script))
        (testing (str "a disabled button is left out of the submitted form, so the clicked button's `approved` value "
                      "is copied into a hidden input before the buttons are disabled")
          (is (re-find #"(?s)name = 'approved'.*disabled = true" script)))))
    (testing "without the script the buttons still submit their own `approved` value, and Authorize is not disabled"
      (is (re-find #"<button class=\"deny\" name=\"approved\" type=\"submit\" value=\"false\">" html))
      (is (re-find #"<button class=\"allow\" name=\"approved\" type=\"submit\" value=\"true\">" html)))))
