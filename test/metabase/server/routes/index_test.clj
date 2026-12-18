(ns metabase.server.routes.index-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.server.routes.index :as index]
   [metabase.test :as mt]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]))

(deftest ^:parallel catalogue-locale-test
  (testing "a locale with a catalogue resolves to itself (#9938)"
    (is (= "es" (#'index/catalogue-locale "es")))
    (is (= "pt_BR" (#'index/catalogue-locale "pt-BR"))))
  (testing "a locale without a catalogue falls back to the one its language has"
    (is (= "es" (#'index/catalogue-locale "es-MX"))))
  (testing "english has no catalogue, it is the msgid source"
    (is (= "en" (#'index/catalogue-locale "en"))))
  (testing "an unknown locale falls back to english"
    (is (= "en" (#'index/catalogue-locale "xx"))))
  (testing "no locale at all falls back to english"
    (is (= "en" (#'index/catalogue-locale nil)))))

(deftest ^:parallel locale-scripts-test
  (testing "deferred, so the parser is not blocked and document order still holds"
    (is (= "<script defer src=\"app/dist/locale-es-json.abc123.js\"></script>"
           (#'index/locale-scripts ["app/dist/locale-es-json.abc123.js"]))))
  (testing "english needs none, and neither does a build that has not run"
    (is (= "" (#'index/locale-scripts [])))))

(deftest template-locales-test
  (testing "the document names the catalogues to load rather than carrying them"
    (binding [i18n/*user-locale* "es"]
      (is (= "es" (:userLocale (#'index/template-parameters false {})))))
    (mt/with-temporary-setting-values [site-locale "es"]
      (is (= "es" (:siteLocale (#'index/template-parameters false {}))))))
  (testing "a locale url parameter overrides the user locale, except on static embeds"
    (binding [i18n/*user-locale* "en"]
      (is (= "es"
             (:userLocale (#'index/template-parameters false {:params {:locale "es"}}))))
      (is (= "en"
             (:userLocale (#'index/template-parameters true {:params {:locale "es"}})))))))

(deftest locale-script-emitted-once-when-user-and-site-locale-match-test
  (with-redefs [index/locale-script-urls (constantly {"es" "app/dist/locale-es-json.abc123.js"
                                                      "fr" "app/dist/locale-fr-json.def456.js"})]
    (binding [i18n/*user-locale* "es"]
      (mt/with-temporary-setting-values [site-locale "es"]
        (let [scripts (:localeScripts (#'index/template-parameters false {}))]
          (is (= 1 (count (re-seq #"<script" scripts))))
          (is (str/includes? scripts "locale-es-json.abc123.js")))))))

(deftest load-entrypoint-template-contains-user-locale
  (binding [i18n/*user-locale* "es"]
    (is (= "es" (:language (#'index/template-parameters false {})))))
  (binding [i18n/*user-locale* "en"]
    (is (= "en" (:language (#'index/template-parameters false {})))))
  (mt/with-temporary-setting-values [site-locale "es"]
    ;; site locale is used as the default
    (is (= "es" (:language (#'index/template-parameters false {}))))
    ;; but we can override with the user locale
    (binding [i18n/*user-locale* "fr"]
      (is (= "fr" (:language (#'index/template-parameters false {})))))))

(deftest bootstrap-json-includes-admin-write-public-read-settings-test
  (testing "the entrypoint's bootstrap settings include `:admin-write-public-read` settings, which the login page reads"
    (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"]
      (let [bootstrap (json/decode+kw (:bootstrapJSON (#'index/template-parameters false {})))]
        (is (true? (:enable-password-login bootstrap)))
        (is (= "pretend-client-id.apps.googleusercontent.com" (:google-auth-client-id bootstrap)))))))

(deftest base-href-keeps-the-case-of-the-site-path-test
  (testing "the document's assets, bundled fonts included, load relative to <base href> (#82893)"
    (mt/with-temporary-setting-values [site-url "https://example.com/CAPITALS.Analytics"]
      (let [html (#'index/load-template "frontend_client/index_template.html"
                                        (#'index/template-parameters false {:uri "/"}))]
        (is (str/includes? html "<base href=\"/CAPITALS.Analytics/\" />"))
        (testing "index_bootstrap.js compares this value with the path the browser is on"
          (is (str/includes? html "<meta name=\"base-href\" content=\"/CAPITALS.Analytics/\" />")))))))

(defn- data-app-response
  "What the `/embed/apps` entrypoint responds to `request`."
  [request]
  (let [response (promise)]
    (index/data-app request #(deliver response %) #(throw %))
    @response))

(deftest data-app-entrypoint-test
  (when config/ee-available?
    (testing "a signed-out visitor is sent to log in, then back to the app's page"
      (mt/with-premium-features #{:data-apps}
        (let [{:keys [status headers]} (data-app-response {:uri "/embed/apps/sales/sub" :query-string "x=1"})]
          (is (= 302 status))
          (is (str/ends-with? (get headers "Location") "/auth/login?redirect=%2Fapps%2Fsales%2Fsub%3Fx%3D1"))))))
  (testing "without the feature the request falls through to the generic embed handler"
    (mt/with-premium-features #{}
      (is (nil? (data-app-response {:uri "/embed/apps/sales" :metabase-user-id (mt/user->id :crowberto)}))))))

(defn- permission-preview-content-response
  [request]
  (let [response (promise)]
    (index/permission-preview-content request #(deliver response %) #(throw %))
    @response))

(deftest permission-preview-content-entrypoint-test
  (mt/with-dynamic-fn-redefs [index/embed (fn [_request respond _raise] (respond {:status 200 :body "embed.html"}))]
    (let [uri "/embed/permission-preview-content/question/1"]
      (testing "an admin's session gets the embed document"
        (is (= {:status 200 :body "embed.html"}
               (permission-preview-content-response
                {:uri uri :metabase-user-id 1 :is-superuser? true :metabase/authed-session-key-hash "hash"}))))
      (testing "a signed-in person who isn't an admin is refused"
        (is (= 403 (:status (permission-preview-content-response
                             {:uri                              uri
                              :metabase-user-id                 2
                              :is-superuser?                    false
                              :metabase/authed-session-key-hash "hash"})))))
      (testing "an admin who is signed in by something other than a session, such as an API key, is refused"
        (is (= 403 (:status (permission-preview-content-response
                             {:uri uri :metabase-user-id 1 :is-superuser? true}))))))))
