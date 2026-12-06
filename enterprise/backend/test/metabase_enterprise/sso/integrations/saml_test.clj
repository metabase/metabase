(ns metabase-enterprise.sso.integrations.saml-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.sso.integrations.token-utils :as token-utils]
   [metabase-enterprise.sso.models.relay-state :as relay-state]
   [metabase-enterprise.sso.providers.saml :as saml.p]
   [metabase-enterprise.sso.settings :as sso-settings]
   [metabase-enterprise.sso.test-setup :as sso.test-setup]
   [metabase-enterprise.tenants.auth-provider] ;; make sure the auth provider is actually registered
   [metabase.appearance.settings :as appearance.settings]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.premium-features.token-check :as token-check]
   [metabase.request.core :as request]
   [metabase.session.core :as session]
   [metabase.sso.init]
   [metabase.system.core :as system]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [ring.util.codec :as codec]
   [saml20-clj.core :as saml]
   [toucan2.core :as t2])
  (:import
   (java.io ByteArrayInputStream)
   (java.net URI)
   (java.nio.charset StandardCharsets)
   (java.util.zip Inflater InflaterInputStream)
   (org.apache.commons.io IOUtils)
   (org.apache.http.client.utils URLEncodedUtils)
   (org.apache.http.message BasicNameValuePair)))

(set! *warn-on-reflection* true)

(comment metabase.sso.init/keep-me)

(use-fixtures :once (fixtures/initialize :test-users :web-server))

(defn- disable-api-url-prefix
  [thunk]
  (binding [client/*url-prefix* ""]
    (thunk)))

(use-fixtures :each disable-api-url-prefix)

(defn- do-with-other-sso-types-disabled! [thunk]
  (let [current-features (token-check/*token-features*)]
    ;; The :sso-jwt token is needed to set the jwt-enabled setting
    (mt/test-helpers-set-global-values!
      (mt/with-premium-features #{:sso-jwt}
        (mt/with-temporary-setting-values [ldap-enabled false
                                           jwt-enabled  false]
          (mt/with-premium-features current-features
            (thunk)))))))

(defmacro ^:private with-other-sso-types-disabled! [& body]
  `(do-with-other-sso-types-disabled! (fn [] ~@body)))

(def ^:private default-idp-uri            "http://test.idp.metabase.com")
(def ^:private default-redirect-uri       "http://localhost:3000/test")
(def ^:private default-idp-uri-with-param (str default-idp-uri "?someparam=true"))
(def ^:private default-idp-cert           (slurp "test_resources/sso/auth0-public-idp.cert"))
(def ^:private slo-idp-cert               (slurp "test_resources/sso/idp.cert"))

(def call-with-default-saml-config!
  "Execute a function with default SAML configuration set up.
   Delegates to [[sso.test-setup/call-with-default-saml-config!]]."
  sso.test-setup/call-with-default-saml-config!)

(defmacro with-default-saml-config! [& body]
  `(sso.test-setup/call-with-default-saml-config!
    (fn []
      ~@body)))

(defn- byte-inflate
  ^bytes [^bytes comp-bytes]
  (with-open [is (InflaterInputStream. (ByteArrayInputStream. comp-bytes) (Inflater. true) 1024)]
    (IOUtils/toByteArray is)))

(defn- bytes->str
  ^String [^bytes some-bytes]
  (when some-bytes
    (String. some-bytes "UTF-8")))

(def call-with-login-attributes-cleared!
  "If login_attributes remain after these tests run, depending on the order that the tests run, lots of tests will
  fail as the login_attributes data from this tests is unexpected in those other tests.
  Delegates to [[sso.test-setup/call-with-login-attributes-cleared!]]."
  sso.test-setup/call-with-login-attributes-cleared!)

(defmacro with-saml-default-setup!
  "Set up default SAML configuration for tests.
   Delegates to [[sso.test-setup/with-saml-default-setup!]]."
  [& body]
  `(sso.test-setup/with-saml-default-setup! ~@body))

(def successful-login?
  "Return true if the response indicates a successful user login.
  Delegates to [[sso.test-setup/successful-login?]]."
  sso.test-setup/successful-login?)

(defn- do-with-some-validators-disabled!
  "The sample responses all have `InResponseTo=\"_1\"` and invalid assertion signatures (they were edited by hand) so
  manually add `_1` to the state manager and turn off the <Assertion> signature validator so we can actually run
  tests."
  ([thunk]
   (do-with-some-validators-disabled!
    #{:issuer :signature :require-authenticated}
    #{:signature :not-on-or-after :recipient :issuer}
    thunk))

  ([disabled-response-validators disabled-assertion-validators thunk]
   (let [orig              saml/validate-response
         remove-validators (fn [options]
                             (-> options
                                 (update :response-validators #(set/difference (set %) (set disabled-response-validators)))
                                 (update :assertion-validators #(set/difference (set %) (set disabled-assertion-validators)))))]
     (with-redefs [saml/validate-response (fn f
                                            [response options]
                                            (orig response (remove-validators options)))]
       (thunk)))))

(deftest ^:parallel validate-certificate-test
  (testing "make sure our test certificate is actually valid"
    (is (some? (#'sso-settings/validate-saml-idp-cert default-idp-cert)))))

(deftest require-valid-premium-features-token-test
  (testing "SSO requests fail if they don't have a valid premium-features token"
    (with-other-sso-types-disabled!
      (mt/with-premium-features #{}
        (with-default-saml-config!
          (is (partial= {:cause "SSO has not been enabled and/or configured",
                         :data {:status "error-sso-disabled", :status-code 400},
                         :message "SSO has not been enabled and/or configured",
                         :status "error-sso-disabled"}
                        (client/client :get 400 "/auth/sso"))))))))

(deftest require-saml-enabled-test
  (with-other-sso-types-disabled!
    (mt/with-premium-features #{:sso-saml}
      (testing "SSO requests fail if SAML hasn't been configured or enabled"
        (mt/with-temporary-setting-values [saml-enabled                       false
                                           saml-identity-provider-uri         nil
                                           saml-identity-provider-certificate nil]
          (is (some? (client/client :get 400 "/auth/sso")))))
      (testing "SSO requests fail if SAML has been configured but not enabled"
        (mt/with-temporary-setting-values [saml-enabled                       false
                                           saml-identity-provider-uri         default-idp-uri
                                           saml-identity-provider-certificate default-idp-cert]
          (is (some? (client/client :get 400 "/auth/sso")))))
      (testing "SSO requests fail if SAML is enabled but hasn't been configured"
        (mt/with-temporary-setting-values [saml-enabled               true
                                           saml-identity-provider-uri nil]
          (is (some? (client/client :get 400 "/auth/sso")))))
      (testing "The IDP provider certificate must also be included for SSO to be configured"
        (mt/with-temporary-setting-values [saml-enabled                       true
                                           saml-identity-provider-uri         default-idp-uri
                                           saml-identity-provider-certificate nil]
          (is (some? (client/client :get 400 "/auth/sso"))))))))

;; TODO - maybe this belongs in a util namespace?
(defn- uri->params-map
  "Parse the URI string, creating a map from the key/value pairs in the query string"
  [uri-str]
  (assert (string? uri-str))
  (into
   {}
   (for [^BasicNameValuePair pair (-> (URI. uri-str) .getRawQuery (URLEncodedUtils/parse StandardCharsets/UTF_8))]
     [(keyword (.getName pair)) (.getValue pair)])))

(deftest ^:parallel uri->params-map-test
  (is (= {:a "b", :c "d"}
         (uri->params-map "http://localhost?a=b&c=d"))))

(deftest request-xml-test
  (testing "Make sure the requests we generate look correct"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
          (let [orig saml/idp-redirect-response]
            (with-redefs [saml/idp-redirect-response (fn [m]
                                                       (mt/with-clock #t "2020-09-30T17:53:32Z"
                                                         (orig (assoc m :request-id "id-419507d5-1d2a-43c4-bcde-3e5b9746bb47"))))]
              (let [request  (client/client-real-response :get 302 "/auth/sso"
                                                          {:request-options {:redirect-strategy :none}}
                                                          :redirect default-redirect-uri)
                    location (get-in request [:headers "Location"])
                    base-64  (-> location uri->params-map :SAMLRequest)
                    xml      (-> base-64
                                 codec/url-decode
                                 u/decode-base64-to-bytes
                                 byte-inflate
                                 bytes->str
                                 (str/replace #"\n+" "")
                                 (str/replace #">\s+<" "><"))]
                (is (= (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                            "<saml2p:AuthnRequest"
                            " AssertionConsumerServiceURL=\"http://localhost:3000/auth/sso\""
                            " Destination=\"http://test.idp.metabase.com\""
                            " ID=\"id-419507d5-1d2a-43c4-bcde-3e5b9746bb47\""
                            " IsPassive=\"false\""
                            " IssueInstant=\"2020-09-30T17:53:32.000Z\""
                            " ProtocolBinding=\"urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST\""
                            " ProviderName=\"Metabase\""
                            " Version=\"2.0\""
                            " xmlns:saml2p=\"urn:oasis:names:tc:SAML:2.0:protocol\">"
                            "<saml2:Issuer xmlns:saml2=\"urn:oasis:names:tc:SAML:2.0:assertion\">Metabase</saml2:Issuer>"
                            "<saml2p:NameIDPolicy Format=\"urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified\"/>"
                            "</saml2p:AuthnRequest>")
                       xml))))))))))

(deftest redirect-test
  (testing "With SAML configured, a GET request should result in a redirect to the IDP"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (let [result       (client/client-real-response :get 302 "/auth/sso"
                                                        {:request-options {:redirect-strategy :none}}
                                                        :redirect default-redirect-uri)
              redirect-url (get-in result [:headers "Location"])]
          (is (str/starts-with? redirect-url default-idp-uri)))))))

(deftest redirect-append-parameters-test
  (testing (str "When the identity provider already includes a query parameter, the SAML code should spot that and "
                "append more parameters onto the query string (rather than always include a `?newparam=here`).")
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (mt/with-temporary-setting-values [saml-identity-provider-uri default-idp-uri-with-param]
          (let [result       (client/client-real-response :get 302 "/auth/sso"
                                                          {:request-options {:redirect-strategy :none}}
                                                          :redirect default-redirect-uri)
                redirect-url (get-in result [:headers "Location"])]
            (is (= #{:someparam :SAMLRequest :RelayState}
                   (set (keys (uri->params-map redirect-url)))))))))))

;; The RelayState is data we include in the redirect request to the IDP. The IDP will include the RelayState in it's
;; response via the POST. This allows the FE to track what the original route the user was trying to access was and
;; redirect the user back to that original URL after successful authentication
(deftest relay-state-test
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (do-with-some-validators-disabled!
       (fn []
         (let [result       (client/client-real-response :get 302 "/auth/sso"
                                                         {:request-options {:redirect-strategy :none}}
                                                         :redirect default-redirect-uri)
               redirect-url (get-in result [:headers "Location"])
               relay-key    (:RelayState (uri->params-map redirect-url))]
           (testing (format "result = %s" (pr-str result))
             (is (string? redirect-url))
             (testing "RelayState is a short server-side key, not the encoded continue URL"
               (is (relay-state/relay-state-key? relay-key))
               (is (<= (count (.getBytes ^String relay-key "UTF-8")) 80)))
             (testing "the continue URL is persisted server-side, keyed by the RelayState"
               (is (= default-redirect-uri
                      (:continue_url (relay-state/find-unexpired relay-key))))))))))))

(defn- saml-response-from-file [filename]
  (u/encode-base64 (slurp filename)))

(defn- saml-test-response []
  (saml-response-from-file "test_resources/saml-test-response.xml"))

(defn- new-user-saml-test-response []
  (saml-response-from-file "test_resources/saml-test-response-new-user.xml"))

(defn- new-user-no-names-saml-test-response []
  (saml-response-from-file "test_resources/saml-test-response-new-user-no-names.xml"))

(defn- new-user-with-single-group-saml-test-response []
  (saml-response-from-file "test_resources/saml-test-response-new-user-with-single-group.xml"))

(defn- new-user-with-groups-saml-test-response []
  (saml-response-from-file "test_resources/saml-test-response-new-user-with-groups.xml"))

(defn- whitespace-response []
  (str (saml-response-from-file "test_resources/saml-test-response.xml") "\n\n"))

(defn- new-user-with-groups-in-separate-attribute-nodes-saml-test-response []
  (saml-response-from-file "test_resources/saml-test-response-new-user-with-groups-in-separate-attribute-nodes.xml"))

(defn- saml-slo-test-response []
  (saml-response-from-file "test_resources/saml-slo-test-response.xml"))

(defn- saml-post-request-options [saml-response relay-state]
  {:request-options {:content-type     :x-www-form-urlencoded
                     :redirect-strategy :none
                     :form-params      {:SAMLResponse saml-response
                                        :RelayState   (u/encode-base64 relay-state)}}})

(defn- extract-csp-script-nonce
  "Pull the `'nonce-<value>'` out of the Content-Security-Policy `script-src` directive."
  [csp-header]
  (some->> csp-header
           (re-find #"script-src[^;]*'nonce-([^']+)'")
           second))

(defn- extract-script-tag-nonce
  "Pull the nonce attribute out of the first `<script nonce=\"...\">` tag in the popup body."
  [body]
  (some->> body
           (re-find #"<script nonce=\"([^\"]+)\">")
           second))

(defn- saml-post-request-options*
  "POST options where the RelayState is a raw server-side relay-state key. The IdP echoes the RelayState
  back verbatim, so unlike [[saml-post-request-options]] (which Base64-encodes a legacy continue URL) the
  key must be sent as-is."
  [saml-response relay-state-key]
  {:request-options {:content-type      :x-www-form-urlencoded
                     :redirect-strategy :none
                     :form-params       {:SAMLResponse saml-response
                                         :RelayState   relay-state-key}}})

(defn- embedding-relay-state-key!
  "Persist a relay-state entry like the embedding GET flow does, returning its RelayState key."
  [origin]
  (relay-state/create-sso-relay-state! {:id           (relay-state/generate-key)
                                        :continue-url (str (system/site-url) "/auth/sso")
                                        :origin       origin
                                        :embedding?   true}))

(defn- some-saml-attributes [user-nickname]
  {"http://schemas.auth0.com/identities/default/provider"   "auth0"
   "http://schemas.auth0.com/nickname"                      user-nickname
   "http://schemas.auth0.com/identities/default/connection" "Username-Password-Authentication"})

(defn- saml-login-attributes [email]
  (let [attribute-keys (keys (some-saml-attributes nil))]
    (-> (t2/select-one-fn :login_attributes :model/User :email email)
        (select-keys attribute-keys))))

(deftest validate-request-id-test
  (testing "Sample response should fail because _1 isn't a request ID that we issued."
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (testing (str "After a successful login with the identity provider, the SAML provider will POST to the "
                         "`/auth/sso` route.")
             (let [req-options (saml-post-request-options (saml-test-response)
                                                          default-redirect-uri)
                   response    (client/client-real-response :post 302 "/auth/sso" req-options)]
               (is (successful-login? response))
               (is (= default-redirect-uri
                      (get-in response [:headers "Location"])))
               (is (= (some-saml-attributes "rasta")
                      (saml-login-attributes "rasta@metabase.com")))))))))))

(deftest login-records-session-index-test
  (testing "the SessionIndex from the IdP's assertion is stored on the session it creates"
    ;; Single logout sends this back so the IdP knows which session to end (#77837).
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (let [req-options (saml-post-request-options (saml-test-response)
                                                        default-redirect-uri)
                 response    (client/client-real-response :post 302 "/auth/sso" req-options)]
             (is (successful-login? response))
             ;; `rasta` may already own sessions from other fixtures, so look up the one this
             ;; login just created via its session cookie.
             (let [session-key (get-in response [:cookies request/metabase-session-cookie :value])]
               (is (= "_8vKjURdHz4jghbYbj48khvBkLaEeyEqc"
                      (t2/select-one-fn :saml_session_index :model/Session
                                        :key_hashed (session/hash-session-key session-key)))
                   "the SessionIndex in test_resources/saml-test-response.xml")))))))))

(deftest validate-signatures-test
  ;; they were edited by hand I think, so the signatures are now incorrect (?)
  (testing "The sample responses should normally fail because the <Assertion> signatures don't match"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         nil #{:not-on-or-after :recipient :issuer}
         (fn []
           (let [req-options (saml-post-request-options (saml-test-response)
                                                        default-redirect-uri)
                 response    (client/client-real-response :post 401 "/auth/sso" req-options)]
             (testing (format "response =\n%s" (u/pprint-to-str response))
               (is (not (successful-login? response)))))))))))

(deftest validate-not-on-or-after-test
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (testing "The sample responses should normally fail because the <Assertion> NotOnOrAfter has passed"
        (do-with-some-validators-disabled!
         nil #{:signature :recipient}
         (fn []
           (let [req-options (saml-post-request-options (saml-test-response)
                                                        default-redirect-uri)]
             (is (not (successful-login? (client/client-real-response :post 401 "/auth/sso" req-options)))))))))))

(deftest validate-not-on-or-after-test-2
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (testing "If we time-travel then the sample responses *should* work"
        (let [orig saml/validate-response]
          (with-redefs [saml/validate-response
                        (fn [& args]
                          (mt/with-clock #t "2018-07-01T00:00:00.000Z"
                            (apply orig args)))]
            (do-with-some-validators-disabled!
             #{:signature :issuer :require-authenticated} #{:signature :recipient :issuer}
             (fn []
               (let [req-options (saml-post-request-options (saml-test-response)
                                                            default-redirect-uri)]
                 (is (successful-login? (client/client-real-response :post 302 "/auth/sso" req-options))))))))))))

(deftest validate-recipient-test
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (testing (str "The sample responses all have <Recipient> of localhost:3000. "
                    "If (site-url) is set to something different, this should fail.")
        (do-with-some-validators-disabled!
         #{:signature :issuer :require-authenticated} #{:signature :not-on-or-after :issuer}
         (fn []
           (testing "with incorrect acs-url"
             (mt/with-temporary-setting-values [site-url "http://localhost:9876"]
               (let [req-options (saml-post-request-options (saml-test-response)
                                                            default-redirect-uri)]
                 (is (not (successful-login? (client/client-real-response :post 401 "/auth/sso" req-options)))))))
           (testing "with correct acs-url"
             (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
               (let [req-options (saml-post-request-options (saml-test-response)
                                                            default-redirect-uri)]
                 (is (successful-login? (client/client-real-response :post 302 "/auth/sso" req-options))))))))))))

(deftest validate-issuer-test
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (testing "If the `saml-identity-provider-issuer` Setting is set, we should validate <Issuer> in Responses"
        (do-with-some-validators-disabled!
         #{:signature :require-authenticated}
         #{:signature :not-on-or-after :recipient}
         (letfn [(login [expected-status-code]
                   (let [req-options (saml-post-request-options (saml-test-response)
                                                                default-redirect-uri)]
                     (client/client-real-response :post expected-status-code "/auth/sso" req-options)))]
           (fn []
             (testing "<Issuer> matches saml-identity-provider-issuer"
               (mt/with-temporary-setting-values [saml-identity-provider-issuer "urn:saml-metabase-test.auth0.com"]
                 (is (successful-login? (login 302)))))
             (testing "<Issuer> does not match saml-identity-provider-issuer"
               (mt/with-temporary-setting-values [saml-identity-provider-issuer "WRONG"]
                 (is (not (successful-login? (login 401)))))))))))))

;; Part of accepting the POST is validating the response and the relay state so we can redirect the user to their
;; original destination
(deftest login-test
  (testing "After a successful login with the identity provider, the SAML provider will POST to the `/auth/sso` route."
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (let [req-options (saml-post-request-options (saml-test-response)
                                                        default-redirect-uri)
                 response    (client/client-real-response :post 302 "/auth/sso" req-options)]
             (is (successful-login? response))
             (is (= default-redirect-uri
                    (get-in response [:headers "Location"])))
             (is (= (some-saml-attributes "rasta")
                    (saml-login-attributes "rasta@metabase.com"))))))))))

(deftest login-test-2
  (testing "Still works with whitespace in the SAML post response (#23451)"
    (with-saml-default-setup!
      (with-other-sso-types-disabled!
        (do-with-some-validators-disabled!
         (fn []
           (let [req-options (saml-post-request-options (whitespace-response)
                                                        default-redirect-uri)
                 response    (client/client-real-response :post 302 "/auth/sso" req-options)]
             (is (successful-login? response))
             (is (= default-redirect-uri
                    (get-in response [:headers "Location"])))
             (is (= (some-saml-attributes "rasta")
                    (saml-login-attributes "rasta@metabase.com"))))))))))

(deftest jwt-saml-both-enabled-saml-success-test
  (with-other-sso-types-disabled!
    (mt/with-additional-premium-features #{:sso-jwt}
      (testing "with SAML and JWT configured, a GET request without JWT params successfully logins with SAML."
        (with-saml-default-setup!
          (do-with-some-validators-disabled!
           (fn []
             (let [req-options (saml-post-request-options (saml-test-response)
                                                          default-redirect-uri)
                   response    (client/client-real-response :post 302 "/auth/sso" req-options)]
               (is (successful-login? response))
               (is (= default-redirect-uri
                      (get-in response [:headers "Location"])))
               (is (= (some-saml-attributes "rasta")
                      (saml-login-attributes "rasta@metabase.com")))))))))))

(deftest login-invalid-relay-state-test
  (testing (str "if the RelayState is not set or is invalid, you are redirected back to the home page rather than "
                "failing the entire login")
    (with-other-sso-types-disabled!
      (doseq [relay-state ["something-random_#!@__^^"
                           ""
                           "   "
                           "/"
                           "https://badsite.com"
                           "//badsite.com"
                           "https:///badsite.com"]]
        (testing (format "\nRelayState = %s" (pr-str relay-state))
          (with-saml-default-setup!
            (do-with-some-validators-disabled!
             (fn []
               (let [req-options {:request-options {:content-type     :x-www-form-urlencoded
                                                    :redirect-strategy :none
                                                    :form-params      {:SAMLResponse (saml-test-response)
                                                                       :RelayState   relay-state}}}
                     response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                 (is (successful-login? response))
                 (is (= (system/site-url)
                        (get-in response [:headers "Location"])))
                 (is (= (some-saml-attributes "rasta")
                        (saml-login-attributes "rasta@metabase.com"))))))))))))

(deftest login-invalid-relay-state-test-2
  (testing "if the RelayState leads us to the wrong host, avoid the open redirect (boat#160)"
    (with-other-sso-types-disabled!
      (doseq [redirect-url ["https://badsite.com"
                            "//badsite.com"
                            "https:///badsite.com"]]
        (with-saml-default-setup!
          (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
            (do-with-some-validators-disabled!
             (fn []
               (let [get-response (client/client :get 400 "/auth/sso"
                                                 {:request-options {:redirect-strategy :none}}
                                                 :redirect redirect-url)]
                 (testing (format "\n%s should not redirect" redirect-url)
                   ;; The rejection is returned as a plain-text body, so the whole body is the message.
                   (is (= "Invalid redirect URL" get-response))))))))))))

(deftest login-create-account-test
  (testing "A new account will be created for a SAML user we haven't seen before"
    (with-other-sso-types-disabled!
      (mt/with-premium-features #{:audit-app}
        (do-with-some-validators-disabled!
         (fn []
           (with-saml-default-setup!
             (try
               (is (not (t2/exists? :model/User {:where [:= [:lower :email] "newuser@metabase.com"]})))
               (let [req-options (saml-post-request-options (new-user-saml-test-response)
                                                            default-redirect-uri)]
                 (is (successful-login? (client/client-real-response :post 302 "/auth/sso" req-options))))
               (let [new-user (t2/select-one :model/User :email "newuser@metabase.com")]
                 (is (=? {:email        "newuser@metabase.com"
                          :first_name   "New"
                          :is_qbnewb    true
                          :is_superuser false
                          :id           true
                          :last_name    "User"
                          :date_joined  true
                          :common_name  "New User"
                          :tenant_id    false}
                         (-> (mt/boolean-ids-and-timestamps new-user)
                             (dissoc :last_login))))
                 (testing "User Invite Event is logged."
                   (is (= "newuser@metabase.com"
                          (get-in (mt/latest-audit-log-entry :user-invited (:id new-user))
                                  [:details :email])))))
               (testing "attributes"
                 (is (= (some-saml-attributes "newuser")
                        (saml-login-attributes "newuser@metabase.com"))))
               (finally
                 (t2/delete! :model/User {:where [:= [:lower :email] "newuser@metabase.com"]}))))))))))

(deftest login-update-account-test
  (testing "A new 'Unknown' name account will be created for a SAML user with no configured first or last name"
    (with-other-sso-types-disabled!
      (do-with-some-validators-disabled!
       (fn []
         (with-saml-default-setup!
           (try
             (is (not (t2/exists? :model/User {:where [:= [:lower :email] "newuser@metabase.com"]})))
             ;; login with a user with no givenname or surname attributes
             (let [req-options (saml-post-request-options (new-user-no-names-saml-test-response)
                                                          default-redirect-uri)]
               (is (successful-login? (client/client-real-response :post 302 "/auth/sso" req-options)))
               (is (=? [{:email        "newuser@metabase.com"
                         :first_name   nil
                         :is_qbnewb    true
                         :is_superuser false
                         :id           true
                         :last_name    nil
                         :date_joined  true
                         :common_name  "newuser@metabase.com"
                         :tenant_id    false}]
                       (->> (mt/boolean-ids-and-timestamps (t2/select :model/User :email "newuser@metabase.com"))
                            (map #(dissoc % :last_login))))))
             ;; login with the same user, but now givenname and surname attributes exist
             (let [req-options (saml-post-request-options (new-user-saml-test-response)
                                                          default-redirect-uri)]
               (is (successful-login? (client/client-real-response :post 302 "/auth/sso" req-options)))
               (is (=? [{:email        "newuser@metabase.com"
                         :first_name   "New"
                         :is_qbnewb    true
                         :is_superuser false
                         :id           true
                         :last_name    "User"
                         :date_joined  true
                         :common_name  "New User"
                         :tenant_id    false}]
                       (->> (mt/boolean-ids-and-timestamps (t2/select :model/User :email "newuser@metabase.com"))
                            (map #(dissoc % :last_login))))))
             (finally
               (t2/delete! :model/User {:where [:= [:lower :email] "newuser@metabase.com"]})))))))))

(deftest existing-user-reactivated-if-provisioning-is-on
  (testing "An existing user will be reactivated upon login"
    (with-other-sso-types-disabled!
      (do-with-some-validators-disabled!
       (fn []
         (with-saml-default-setup!
           (try
             (is (not (t2/exists? :model/User {:where [:= [:lower :email] "newuser@metabase.com"]})))
             ;; login once to create the user
             (let [req-options (saml-post-request-options (new-user-no-names-saml-test-response)
                                                          default-redirect-uri)]
               (is (successful-login? (client/client-real-response :post 302 "/auth/sso" req-options))))
             ;; deactivate the user
             (t2/update! :model/User :id (t2/select-one-pk :model/User {:where [:= [:lower :email] "newuser@metabase.com"]}) {:is_active false})
             (testing "We can reactivate a user with a new login"
               (let [req-options (saml-post-request-options (new-user-no-names-saml-test-response)
                                                            default-redirect-uri)]
                 (is (successful-login? (client/client-real-response :post 302 "/auth/sso" req-options)))
                 (is (t2/select-one-fn :is_active [:model/User :is_active] :email "newuser@metabase.com"))))
             ;; deactivate the user again
             (t2/update! :model/User :id (t2/select-one-pk :model/User {:where [:= [:lower :email] "newuser@metabase.com"]}) {:is_active false})
             (testing "We can't reactivate the user if user provisioning is disabled."
               ;; with-redefs (cross-thread): /auth/sso runs on Jetty workers that don't inherit *local-redefs*
               ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
               #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
               (with-redefs [sso-settings/saml-user-provisioning-enabled? (constantly false)
                             appearance.settings/site-name (constantly "test")]
                 (let [req-options (saml-post-request-options (new-user-no-names-saml-test-response)
                                                              default-redirect-uri)]
                   ;; we get a `401`
                   (is (client/client-real-response :post 401 "/auth/sso" req-options))
                   (is (not (t2/select-one-fn :is_active [:model/User :is_active] :email "newuser@metabase.com"))))))
             (finally
               (t2/delete! :model/User {:where [:= [:lower :email] "newuser@metabase.com"]})))))))))

(defn- group-memberships [user-or-id]
  (when-let [group-ids (seq (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id (u/the-id user-or-id)))]
    (t2/select-fn-set :name :model/PermissionsGroup :id [:in group-ids])))

(deftest login-should-sync-single-group-membership
  (testing "saml group sync works when there's just a single group, which gets interpreted as a string"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (mt/with-temp [:model/PermissionsGroup group-1 {:name (str ::group-1)}]
             (mt/with-temporary-setting-values [saml-group-sync      true
                                                saml-group-mappings  {"group_1" [(u/the-id group-1)]}
                                                saml-attribute-group "GroupMembership"]
               (try
                 ;; user doesn't exist until SAML request
                 (is (not (t2/select-one-pk :model/User {:where [:= [:lower :email] "newuser@metabase.com"]})))
                 (let [req-options (saml-post-request-options (new-user-with-single-group-saml-test-response)
                                                              default-redirect-uri)
                       response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                   (is (successful-login? response))
                   (is (= #{"All Users"
                            ":metabase-enterprise.sso.integrations.saml-test/group-1"}
                          (group-memberships (t2/select-one-pk :model/User :email "newuser@metabase.com")))))
                 (finally
                   (t2/delete! :model/User {:where [:= [:lower :email] "newuser@metabase.com"]})))))))))))

(deftest login-should-sync-multiple-group-membership
  (testing "saml group sync works when there are multiple groups, which gets interpreted as a list of strings"
    (testing "when only one Attribute node exists"
      (with-other-sso-types-disabled!
        (with-saml-default-setup!
          (do-with-some-validators-disabled!
           (fn []
             (mt/with-temp [:model/PermissionsGroup group-1 {:name (str ::group-1)}
                            :model/PermissionsGroup group-2 {:name (str ::group-2)}]
               (mt/with-temporary-setting-values [saml-group-sync      true
                                                  saml-group-mappings  {"group_1" [(u/the-id group-1)]
                                                                        "group_2" [(u/the-id group-2)]}
                                                  saml-attribute-group "GroupMembership"]
                 (try
                   (testing "user doesn't exist until SAML request"
                     (is (not (t2/select-one-pk :model/User {:where [:= [:lower :email] "newuser@metabase.com"]}))))
                   (let [req-options (saml-post-request-options (new-user-with-groups-saml-test-response)
                                                                default-redirect-uri)
                         response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                     (is (successful-login? response))
                     (is (= #{"All Users"
                              ":metabase-enterprise.sso.integrations.saml-test/group-1"
                              ":metabase-enterprise.sso.integrations.saml-test/group-2"}
                            (group-memberships (t2/select-one-pk :model/User :email "newuser@metabase.com")))))
                   (finally
                     (t2/delete! :model/User {:where [:= [:lower :email] "newuser@metabase.com"]}))))))))))))

(deftest login-should-sync-multiple-group-membership-2
  (testing "saml group sync works when there are multiple groups, which gets interpreted as a list of strings"
    (testing "when several Attribute nodes exist (#20744)"
      (with-other-sso-types-disabled!
        (with-saml-default-setup!
          (do-with-some-validators-disabled!
           (fn []
             (mt/with-temp [:model/PermissionsGroup group-1 {:name (str ::group-1)}
                            :model/PermissionsGroup group-2 {:name (str ::group-2)}]
               (mt/with-temporary-setting-values [saml-group-sync      true
                                                  saml-group-mappings  {"group_1" [(u/the-id group-1)]
                                                                        "group_2" [(u/the-id group-2)]}
                                                  saml-attribute-group "GroupMembership"]
                 (try
                   (testing "user doesn't exist until SAML request"
                     (is (not (t2/select-one-pk :model/User {:where [:= [:lower :email] "newuser@metabase.com"]}))))
                   (let [req-options (saml-post-request-options (new-user-with-groups-in-separate-attribute-nodes-saml-test-response)
                                                                default-redirect-uri)
                         response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                     (is (successful-login? response))
                     (is (= #{"All Users"
                              ":metabase-enterprise.sso.integrations.saml-test/group-1"
                              ":metabase-enterprise.sso.integrations.saml-test/group-2"}
                            (group-memberships (t2/select-one-pk :model/User :email "newuser@metabase.com")))))
                   (finally
                     (t2/delete! :model/User {:where [:= [:lower :email] "newuser@metabase.com"]}))))))))))))

(deftest relay-state-e2e-test
  (testing "Redirect URL (RelayState) should work correctly end-to-end (#13666)"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        ;; The test HTTP client will automatically URL encode these for us.
        (doseq [redirect-url ["http://localhost:3001/collection/root"
                              default-redirect-uri
                              "http://localhost:3001/"]]
          (testing (format "\nredirect URL = %s" redirect-url)
            (let [result     (client/client-real-response :get 302 "/auth/sso"
                                                          {:request-options {:redirect-strategy :none}}
                                                          :redirect redirect-url)
                  location   (get-in result [:headers "Location"])
                  _          (is (string? location))
                  params-map (uri->params-map location)
                  relay-key  (:RelayState params-map)]
              (testing (format "\nresult =\n%s" (u/pprint-to-str params-map))
                (testing "\nRelayState is a short server-side key"
                  (is (relay-state/relay-state-key? relay-key)))
                (testing "\nPOST request should redirect to the original redirect URL"
                  (do-with-some-validators-disabled!
                   (fn []
                     (let [req-options (saml-post-request-options* (saml-test-response) relay-key)
                           response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                       (is (successful-login? response))
                       (is (= redirect-url
                              (get-in response [:headers "Location"])))))))))))))))

(deftest sso-subpath-e2e-test
  (testing "Redirect URL should correctly append the site-url when the redirect is a relative path (#28650)"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (doseq [redirect-url ["/collection/root"
                              "/test"
                              "/"]]
          (testing (format "\nredirect URL = %s" redirect-url)
            (mt/with-temporary-setting-values [site-url "http://localhost:3001/path"]
              (let [result     (client/client-real-response :get 302 "/auth/sso"
                                                            {:request-options {:redirect-strategy :none}}
                                                            :redirect redirect-url)
                    location   (get-in result [:headers "Location"])
                    _          (is (string? location))
                    params-map (uri->params-map location)
                    relay-key  (:RelayState params-map)]
                (testing (format "\nresult =\n%s" (u/pprint-to-str params-map))
                  (testing "\nPOST request should redirect to the original redirect URL with the correct site-url path"
                    (do-with-some-validators-disabled!
                     (fn []
                       (let [req-options (saml-post-request-options* (saml-test-response) relay-key)
                             response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                         (is (successful-login? response))
                         (is (= (str "http://localhost:3001/path" redirect-url)
                                (get-in response [:headers "Location"]))))))))))))))))

(deftest create-new-saml-user-no-user-provisioning-test
  (testing "When user provisioning is disabled, throw an error if we attempt to create a new user."
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        ;; with-redefs (cross-thread): /auth/sso runs on Jetty workers that don't inherit *local-redefs*
        ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
        #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
        (with-redefs [sso-settings/saml-user-provisioning-enabled? (constantly false)
                      appearance.settings/site-name (constantly "test")]
          (let [req-options (saml-post-request-options (new-user-saml-test-response)
                                                       default-redirect-uri)]
            (client/client-real-response :post 401 "/auth/sso" req-options)))))))

(deftest logout-should-end-session-slo-enabled-test
  (testing "Successful SAML SLO logouts should end the user's session, when saml-slo-enabled."
    (with-other-sso-types-disabled!
      (let [session-key (session/generate-session-key)
            session-key-hashed (session/hash-session-key session-key)]
        (mt/with-temp [:model/User user {:email "saml_test@metabase.com" :sso_source "saml"}
                       :model/Session {session-id :id} {:user_id    (:id user)
                                                        :id         (session/generate-session-id)
                                                        :key_hashed session-key-hashed}]
          (with-saml-default-setup!
            (mt/with-temporary-setting-values [saml-slo-enabled true
                                               saml-identity-provider-issuer "http://localhost:9090/realms/master"
                                               saml-identity-provider-certificate slo-idp-cert]
              (is (t2/exists? :model/Session :key_hashed session-key-hashed))
              (let [req-options (-> (saml-post-request-options
                                     (saml-slo-test-response)
                                     default-redirect-uri)
                                    ;; Client sends their session cookie during the SLO request redirect from the IDP.
                                    (assoc-in [:request-options :cookies request/metabase-session-cookie :value] session-key))
                    response    (client/client-real-response :post 302 "/auth/sso/handle_slo" req-options)]
                (is (str/blank? (get-in response [:cookies request/metabase-session-cookie :value]))
                    "After a successful log-out, you don't have a session")
                (is (=? {:end_reason "sso-logout", :ended_by_user_id (:id user), :ended_at some?, :key_hashed nil}
                        (t2/select-one :model/Session :id session-id))
                    "After a successful log-out, the session is ended and its key destroyed")))))))))

(defn- post-logout-response-to-acs-url
  "POST `saml-response` to the ACS URL with the cookie of the session keyed `session-key`, expecting `expected-status`."
  [expected-status saml-response session-key]
  (client/client-real-response :post expected-status "/auth/sso"
                               (-> (saml-post-request-options saml-response default-redirect-uri)
                                   (assoc-in [:request-options :cookies request/metabase-session-cookie :value]
                                             session-key))))

(deftest logout-response-posted-to-acs-url-test
  (testing "IdPs that send every SAML message to the ACS URL post their LogoutResponse there (#75749)"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (mt/with-temporary-setting-values [saml-slo-enabled true
                                           saml-identity-provider-issuer "http://localhost:9090/realms/master"
                                           saml-identity-provider-certificate slo-idp-cert]
          (mt/with-temp [:model/User user {:first_name "Test" :last_name "User" :email "user@example.com" :sso_source "saml"}]
            (testing "a signed LogoutResponse ends the session, as at the SLO URL"
              (let [session-key (session/generate-session-key)]
                (mt/with-temp [:model/Session {session-id :id} {:user_id    (:id user)
                                                                :id         (session/generate-session-id)
                                                                :key_hashed (session/hash-session-key session-key)}]
                  (let [response (post-logout-response-to-acs-url 302 (saml-slo-test-response) session-key)]
                    (is (str/blank? (get-in response [:cookies request/metabase-session-cookie :value])))
                    (is (=? {:end_reason "sso-logout", :ended_by_user_id (:id user), :ended_at some?, :key_hashed nil}
                            (t2/select-one :model/Session :id session-id)))))))
            (testing "a LogoutResponse whose signature does not match its content leaves the session in place"
              (let [session-key (session/generate-session-key)
                    altered     (-> (slurp "test_resources/saml-slo-test-response.xml")
                                    (str/replace "IssueInstant=\"2024-02-22T18:32:52.132Z\""
                                                 "IssueInstant=\"2024-02-22T18:32:53.132Z\"")
                                    u/encode-base64)]
                (mt/with-temp [:model/Session {session-id :id} {:user_id    (:id user)
                                                                :id         (session/generate-session-id)
                                                                :key_hashed (session/hash-session-key session-key)}]
                  (let [response (post-logout-response-to-acs-url 500 altered session-key)]
                    (is (str/includes? (:body response) "log you out"))
                    (is (=? {:ended_at nil, :key_hashed (session/hash-session-key session-key)}
                            (t2/select-one :model/Session :id session-id)))))))))))))

(deftest logout-should-end-session-slo-disabled-test
  (testing "Successful SAML SLO logouts should not end the user's session, when not saml-slo-enabled."
    (with-other-sso-types-disabled!
      (mt/with-temporary-setting-values [saml-slo-enabled false]
        (let [session-key (session/generate-session-key)
              session-key-hashed (session/hash-session-key session-key)]
          (mt/with-temp [:model/User user {:email "saml_test@metabase.com" :sso_source "saml"}
                         :model/Session _ {:user_id (:id user) :id (session/generate-session-id) :key_hashed session-key-hashed}]
            (with-saml-default-setup!
              (is (t2/exists? :model/Session :key_hashed session-key-hashed))
              (let [req-options (-> (saml-post-request-options
                                     (saml-slo-test-response)
                                     default-redirect-uri)
                                    ;; Client sends their session cookie during the SLO request redirect from the IDP.
                                    (assoc-in [:request-options :cookies request/metabase-session-cookie :value] session-key))
                    response    (client/client-real-response :post 403 "/auth/sso/handle_slo" req-options)]
                (is (str/blank? (get-in response [:cookies request/metabase-session-cookie :value]))
                    "After a successful log-out, you don't have a session")
                (is (t2/exists? :model/Session :key_hashed session-key-hashed)
                    "Without SLO the handler leaves the session live")))))))))

(deftest logout-should-end-session-when-idp-slo-conf-missing-test
  (testing "Missing SAML SLO config logouts should still end the user's session."
    (with-other-sso-types-disabled!
      (mt/with-temporary-setting-values [saml-slo-enabled false]
        (let [session-key (session/generate-session-key)
              session-key-hashed (session/hash-session-key session-key)]
          (mt/with-temp [:model/User user {:email "saml_test@metabase.com" :sso_source "saml"}
                         :model/Session {session-id :id} {:user_id    (:id user)
                                                          :id         (session/generate-session-id)
                                                          :key_hashed session-key-hashed}]
            (is (t2/exists? :model/Session :key_hashed session-key-hashed))
            (let [req-options (assoc-in {} [:request-options :cookies request/metabase-session-cookie :value] session-key)]
              (client/client :post "/auth/sso/logout" req-options)
              (is (=? {:end_reason "sso-logout", :ended_by_user_id (:id user), :ended_at some?, :key_hashed nil}
                      (t2/select-one :model/Session :id session-id))
                  "the session is ended, attributed to the user, and its key destroyed"))))))))

(deftest saml-embedding-sdk-integration-returns-idp-url-tests
  (testing "should return IdP URL and method info when embedding SDK header is present"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (let [result (client/client-real-response
                      :get 200 "/auth/sso"
                      {:request-options {:headers {"x-metabase-client" "embedding-sdk-react"
                                                   "origin" "example.com"}}})]
          (is (partial= {:status 200
                         :body {:method "saml"}
                         :headers {"Content-Type" "application/json"}}
                        result))
          (is (= (str (system/site-url) "/auth/sso")
                 (get-in result [:body :saml-popup-url])))
          (is (str/starts-with? (-> result :body :url) default-idp-uri)))))))

(deftest saml-embedding-sdk-integration-includes-origin-tests
  (testing "should persist the popup origin server-side, referenced by the RelayState key"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (let [result    (client/client-real-response
                         :get 200 "/auth/sso"
                         {:request-options {:headers {"x-metabase-client" "embedding-sdk-react"
                                                      "origin" "https://app.example.com"}}})
              relay-key (-> (get-in result [:body :url])
                            uri->params-map
                            :RelayState)]
          (is (relay-state/relay-state-key? relay-key))
          (is (= "https://app.example.com"
                 (:origin (relay-state/find-unexpired relay-key)))))))))

(deftest saml-embedding-relay-state-within-80-bytes-test
  (testing "the embedding RelayState stays within the SAML 80-byte limit, so OpenSAML doesn't warn (UXW-4422)"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (let [result    (client/client-real-response
                         :get 200 "/auth/sso"
                         {:request-options {:headers {"x-metabase-client" "embedding-sdk-react"
                                                      "origin" "https://app.example.com"}}})
              relay-key (-> (get-in result [:body :url])
                            uri->params-map
                            :RelayState)]
          (is (relay-state/relay-state-key? relay-key))
          (is (<= (count (.getBytes ^String relay-key "UTF-8")) 80)))))))

(deftest saml-embedding-sdk-integration-no-embedding-tests
  (testing "should redirect to IdP when no embedding SDK header is present"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (let [result (client/client-real-response
                      :get 302 "/auth/sso"
                      {:request-options {:redirect-strategy :none}})]
          (is (partial= {:status 302}
                        result))
          (is (str/starts-with? (get-in result [:headers "Location"]) default-idp-uri)))))))

(deftest saml-embedding-sdk-post-integration-tests
  (testing "should return the popup token HTML when the RelayState resolves to a persisted embedding entry"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (let [relay-key   (embedding-relay-state-key! "https://app.example.com")
                 req-options (saml-post-request-options*
                              (saml-test-response)
                              relay-key)
                 response (client/client-real-response :post 200 "/auth/sso" req-options)]
             (is (partial= {:status 200
                            :headers {"Content-Type" "text/html"}}
                           response))
             (is (str/includes? (:body response) "SAML_AUTH_COMPLETE"))
             (is (str/includes? (:body response) "authData"))
             (testing "popup posts back to the persisted origin"
               (is (str/includes? (:body response) "https://app.example.com")))
             (testing "the relay-state entry is consumed (single use)"
               (is (nil? (relay-state/find-unexpired relay-key)))))))))))

(deftest saml-embedding-unapproved-origin-rejected-test
  (testing "an embedding login rejects an unapproved popup origin"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (let [relay-key   (embedding-relay-state-key! "https://evil.example")
                 req-options (saml-post-request-options* (saml-test-response) relay-key)
                 response    (client/client-real-response :post 400 "/auth/sso" req-options)]
             (testing "the login is refused with 400"
               (is (= 400 (:status response))))
             (testing "the rejected response does not render the popup"
               (is (not (str/includes? (str (:body response)) "SAML_AUTH_COMPLETE")))
               (is (not (str/includes? (str (:body response)) "authData")))))))))))

(deftest saml-stored-key-survives-failed-login-test
  (testing "a stored RelayState key is consumed only on success — a failed login keeps it so the user can retry"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (let [relay-key (embedding-relay-state-key! "https://app.example.com")]
          (testing "login fails (validators enabled, so the sample assertion is rejected) → 401, key NOT consumed"
            (let [resp (client/client-real-response :post 401 "/auth/sso"
                                                    (saml-post-request-options* (saml-test-response) relay-key))]
              (is (not (successful-login? resp))))
            (is (some? (relay-state/find-unexpired relay-key))))
          (testing "retrying with the same key succeeds, and only then is the key consumed"
            (do-with-some-validators-disabled!
             (fn []
               (let [resp (client/client-real-response :post 200 "/auth/sso"
                                                       (saml-post-request-options* (saml-test-response) relay-key))]
                 (is (str/includes? (:body resp) "SAML_AUTH_COMPLETE"))))))
          (is (nil? (relay-state/find-unexpired relay-key))))))))

(deftest saml-embedding-sdk-post-expired-relay-state-test
  (testing "an embedding RelayState key with no live entry (expired or already used) is rejected"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (let [req-options (saml-post-request-options*
                              (saml-test-response)
                              (str "mbsso_" (random-uuid)))
                 response    (client/client-real-response :post 401 "/auth/sso" req-options)]
             (is (not (successful-login? response))))))))))

(deftest saml-embedding-legacy-token-relay-state-test
  (testing "in-flight logins from a previous version that packed the token+origin into the RelayState still work (upgrade compatibility)"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (let [relay-state (str "http://localhost:3000/"
                                  "?token=" (token-utils/generate-token)
                                  "&origin=" (codec/url-encode "https://app.example.com"))
                 req-options (saml-post-request-options (saml-test-response) relay-state)
                 response    (client/client-real-response :post 200 "/auth/sso" req-options)]
             (is (partial= {:status 200
                            :headers {"Content-Type" "text/html"}}
                           response))
             (is (str/includes? (:body response) "SAML_AUTH_COMPLETE"))
             (testing "popup posts back to the origin carried in the legacy RelayState"
               (is (str/includes? (:body response) "https://app.example.com"))))))))))

(deftest saml-embedding-legacy-invalid-token-relay-state-test
  (testing "a legacy-format RelayState carrying an invalid token is rejected"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (let [relay-state (str "http://localhost:3000/?token=not-a-valid-token"
                                  "&origin=" (codec/url-encode "https://app.example.com"))
                 req-options (saml-post-request-options (saml-test-response) relay-state)
                 response    (client/client-real-response :post 401 "/auth/sso" req-options)]
             (is (not (successful-login? response))))))))))

(deftest non-string-saml-attributes-dropped-test
  (testing "SAML attributes with non-string values are dropped"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           ;; Mock the saml-response->attributes function to return mixed attribute types.
           ;; with-redefs (cross-thread): /auth/sso runs on Jetty workers that don't inherit *local-redefs*
           ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
           #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
           (with-redefs [saml.p/saml-response->attributes
                         (fn [_]
                           {"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress" "rasta@metabase.com"
                            "http://schemas.xmlsoap.org/ws/2005/05/identity/claims/givenname" "Rasta"
                            "http://schemas.xmlsoap.org/ws/2005/05/identity/claims/surname" "Toucan"
                            "string_attr" "valid-string"
                            "number_attr" 42
                            "boolean_attr" true
                            "array_attr" ["item1" "item2"]
                            "object_attr" {:nested "value"}
                            "null_attr" nil})]
             (let [req-options (saml-post-request-options (saml-test-response)
                                                          default-redirect-uri)
                   response    (client/client-real-response :post 302 "/auth/sso" req-options)]
               (is (successful-login? response))
               ;; Doesn't test the warning message because there are issues setting up log capture with client-real-response
               ;; and client-full-response doesn't work with the saml lib

               (testing "only string attributes are saved to login_attributes"
                 (let [user-attrs (t2/select-one-fn :login_attributes :model/User :email "rasta@metabase.com")]
                   (is (=? {"string_attr" "valid-string"
                            "number_attr" "42"
                            "boolean_attr" "true"} user-attrs))))))))))))

;;; ------------------------------------------------ Tenant Tests ----------------------------------------------------

(defn- new-user-with-tenant-saml-test-response []
  (saml-response-from-file "test_resources/saml-test-response-new-user-with-tenant.xml"))

(deftest tenants-can-be-auto-provisioned-via-saml
  (with-other-sso-types-disabled!
    (mt/with-model-cleanup [:model/Tenant]
      (with-saml-default-setup!
        (mt/with-additional-premium-features #{:tenants}
          (mt/with-temporary-setting-values [use-tenants true
                                             saml-attribute-tenant "tenant"]
            (do-with-some-validators-disabled!
             (fn []
               (mt/with-model-cleanup [:model/User :model/Tenant :model/Collection]
                 (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                              default-redirect-uri)
                       response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                   (is (successful-login? response))
                   (is (some? (t2/select-one-fn :tenant_id :model/User :email "newuser@metabase.com")))
                   (is (t2/exists? :model/Tenant :slug "tenant-mctenantson")))
                 (testing "they should be able to log in again"
                   (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                                default-redirect-uri)
                         response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                     (is (successful-login? response)))))))))))))

(deftest new-users-should-be-set-to-the-correct-tenant-via-saml
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (mt/with-additional-premium-features #{:tenants}
        (mt/with-temporary-setting-values [use-tenants true
                                           saml-attribute-tenant "tenant"]
          (mt/with-temp [:model/Tenant {tenant-id :id} {:slug "tenant-mctenantson"
                                                        :name "Tenant McTenantson"}]
            (do-with-some-validators-disabled!
             (fn []
               (mt/with-model-cleanup [:model/User]
                 (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                              default-redirect-uri)
                       response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                   (is (successful-login? response))
                   (is (= tenant-id (t2/select-one-fn :tenant_id :model/User :email "newuser@metabase.com"))))
                 (testing "they should be able to log in again"
                   (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                                default-redirect-uri)
                         response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                     (is (successful-login? response))
                     (is (= tenant-id (t2/select-one-fn :tenant_id :model/User :email "newuser@metabase.com"))))))))))))))

(deftest new-users-are-not-assigned-a-tenant-if-tenants-is-not-enabled-via-saml
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (mt/with-temporary-setting-values [use-tenants true
                                         saml-attribute-tenant "tenant"]
        (mt/with-temp [:model/Tenant _ {:slug "tenant-mctenantson"
                                        :name "Tenant McTenantson"}]
          (do-with-some-validators-disabled!
           (fn []
             (mt/with-model-cleanup [:model/User]
               (mt/with-temporary-setting-values [use-tenants false]
                 (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                              default-redirect-uri)
                       response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                   (testing "They are able to log in"
                     (is (successful-login? response)))
                   (testing "But don't get assigned a tenant"
                     (is (nil? (t2/select-one-fn :tenant_id :model/User :email "newuser@metabase.com"))))))
               (testing "they should be able to log in without the tenant attribute configured"
                 (mt/with-temporary-setting-values [saml-attribute-tenant nil]
                   (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                                default-redirect-uri)
                         response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                     (is (successful-login? response))
                     (is (nil? (t2/select-one-fn :tenant_id :model/User :email "newuser@metabase.com"))))))))))))))

(deftest a-user-can-log-into-deactivated-tenant-via-saml
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (mt/with-additional-premium-features #{:tenants}
        (mt/with-temporary-setting-values [use-tenants true
                                           saml-attribute-tenant "tenant"]
          (mt/with-temp [:model/Tenant {tenant-id :id
                                        collection-id :tenant_collection_id} {:slug "tenant-mctenantson"
                                                                              :name "Tenant McTenantson"}
                         :model/User {existing-email :email} {:tenant_id tenant-id}]
            (do-with-some-validators-disabled!
             (fn []
               (mt/with-model-cleanup [:model/User]
                 (doseq [[user-type email] [["new" "newuser@metabase.com"] ["existing" existing-email]]]
                   (testing (str "a " user-type " user can log into a deactivated tenant")
                     (mt/user-http-request :crowberto :put 200 (str "/api/ee/tenant/" tenant-id) {:is_active false})
                     (is (true? (t2/select-one-fn :archived :model/Collection :id collection-id)))
                     ;; with-redefs (cross-thread): /auth/sso runs on Jetty workers that don't inherit *local-redefs*
                     ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                     #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
                     (with-redefs [saml.p/saml-response->attributes
                                   (fn [_]
                                     {"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress" email
                                      "tenant" "tenant-mctenantson"})]
                       (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                                    default-redirect-uri)
                             response    (client/client-real-response :post 302 "/auth/sso" req-options)]
                         (is (successful-login? response))
                         (is (true? (t2/select-one-fn :is_active :model/Tenant :id tenant-id)))
                         (is (true? (t2/select-one-fn :is_active :model/User :email email)))
                         (is (false? (t2/select-one-fn :archived :model/Collection :id collection-id))))))))))))))))

(deftest a-user-can-not-log-into-deactivated-tenant-via-saml-if-provisioning-is-off
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (mt/with-additional-premium-features #{:tenants}
        (mt/with-temporary-setting-values [use-tenants true
                                           saml-attribute-tenant "tenant"]
          (mt/with-temp [:model/Tenant {tenant-id :id} {:slug "tenant-mctenantson"
                                                        :name "Tenant McTenantson"
                                                        :is_active false}
                         :model/User {existing-email :email} {:tenant_id tenant-id}]
            ;; with-redefs (cross-thread): /auth/sso runs on Jetty workers that don't inherit *local-redefs*
            ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
            #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
            (with-redefs [sso-settings/saml-user-provisioning-enabled? (constantly false)]
              (do-with-some-validators-disabled!
               (fn []
                 (testing "a new user fails to log in"
                   (mt/with-model-cleanup [:model/User]
                     (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                                  default-redirect-uri)
                           response    (client/client-real-response :post 401 "/auth/sso" req-options)]
                       (is (not (successful-login? response))))))
                 (testing "an existing user also fails to log in"
                   ;; with-redefs (cross-thread): /auth/sso runs on Jetty workers that don't inherit *local-redefs*
                   (with-redefs [saml.p/saml-response->attributes
                                 (fn [_]
                                   {"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress" existing-email
                                    "tenant" "tenant-mctenantson"})]
                     (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                                  default-redirect-uri)
                           response    (client/client-real-response :post 401 "/auth/sso" req-options)]
                       (is (not (successful-login? response)))))))))))))))

(deftest a-tenant-cannot-be-changed-once-set-via-saml
  (with-other-sso-types-disabled!
    (with-saml-default-setup!
      (mt/with-additional-premium-features #{:tenants}
        (mt/with-temporary-setting-values [use-tenants true
                                           saml-attribute-tenant "tenant"]
          (mt/with-temp [:model/Tenant {tenant-id :id} {:slug "tenant-mctenantson"
                                                        :name "Tenant McTenantson"}
                         :model/Tenant _ {:slug "other"
                                          :name "Other"}
                         :model/User {email-with-tenant :email} {:tenant_id tenant-id}]
            (do-with-some-validators-disabled!
             (fn []
               (testing "tenant -> other tenant fails with correct error message"
                 ;; with-redefs (cross-thread): /auth/sso runs on Jetty workers that don't inherit *local-redefs*
                 ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                 #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
                 (with-redefs [saml.p/saml-response->attributes
                               (fn [_]
                                 {"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress" email-with-tenant
                                  "tenant" "other"})]
                   (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                                default-redirect-uri)
                         response    (client/client-real-response :post 401 "/auth/sso" req-options)]
                     (is (not (successful-login? response))))))))))))))

(deftest external-user-requires-tenant-claim-via-saml
  (testing "External user must include tenant claim in SAML response"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (mt/with-additional-premium-features #{:tenants}
          (mt/with-temporary-setting-values [use-tenants true
                                             saml-attribute-tenant "tenant"]
            (mt/with-temp [:model/Tenant {tenant-id :id} {:slug "tenant-mctenantson"
                                                          :name "Tenant McTenantson"}
                           :model/User {email-with-tenant :email} {:tenant_id tenant-id}]
              (do-with-some-validators-disabled!
               (fn []
                 ;; Use the regular new-user response which doesn't have tenant attribute.
                 ;; with-redefs (cross-thread): /auth/sso runs on Jetty workers that don't inherit *local-redefs*
                 ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                 #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
                 (with-redefs [saml.p/saml-response->attributes
                               (fn [_]
                                 {"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress" email-with-tenant})]
                   (let [req-options (saml-post-request-options (new-user-saml-test-response)
                                                                default-redirect-uri)
                         response    (client/client-real-response :post 401 "/auth/sso" req-options)]
                     (is (not (successful-login? response))))))))))))))

(deftest internal-user-cannot-have-tenant-claim-via-saml
  (testing "Internal user cannot log in with tenant claim in SAML response"
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (mt/with-additional-premium-features #{:tenants}
          (mt/with-temporary-setting-values [use-tenants true
                                             saml-attribute-tenant "tenant"]
            (mt/with-temp [:model/Tenant _ {:slug "tenant-mctenantson"
                                            :name "Tenant McTenantson"}
                           :model/User {email-without-tenant :email} {:tenant_id nil}]
              (do-with-some-validators-disabled!
               (fn []
                 ;; with-redefs (cross-thread): /auth/sso runs on Jetty workers that don't inherit *local-redefs*
                 ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                 #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
                 (with-redefs [saml.p/saml-response->attributes
                               (fn [_]
                                 {"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress" email-without-tenant
                                  "tenant" "tenant-mctenantson"})]
                   (let [req-options (saml-post-request-options (new-user-with-tenant-saml-test-response)
                                                                default-redirect-uri)
                         response    (client/client-real-response :post 401 "/auth/sso" req-options)]
                     (is (not (successful-login? response))))))))))))))

(deftest popup-csp-nonce-matches-header-test
  (testing "When `/auth/sso` returns the SAML popup HTML, the `<script nonce>` attribute must byte-equal the `'nonce-<X>'` in the response's Content-Security-Policy `script-src` directive."
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (let [relay-key    (embedding-relay-state-key! (system/site-url))
                 req-options  (saml-post-request-options* (saml-test-response) relay-key)
                 response     (client/client-real-response :post 200 "/auth/sso" req-options)
                 header-nonce (extract-csp-script-nonce (get-in response [:headers "Content-Security-Policy"]))
                 body-nonce   (extract-script-tag-nonce (:body response))]
             (testing "CSP header contains a script-src nonce"
               (is (seq header-nonce)))
             (testing "Popup body contains a <script nonce=\"...\"> tag"
               (is (seq body-nonce)))
             (testing "Header nonce matches body script nonce"
               (is (= header-nonce body-nonce))))))))))

(deftest successful-saml-login-does-not-log-pii-test
  (testing "Successful SAML authentication should not log user's first or last name"
    (with-saml-default-setup!
      (mt/with-model-cleanup [:model/User]
        (mt/with-log-messages-for-level [log-messages [metabase-enterprise.sso.providers.saml :info]]
          ;; Mock SAML validation to run in-thread so log capture works (real HTTP calls don't convey dynamic bindings)
          (with-redefs [saml/validate-response (constantly ::mock-response)
                        saml/assertions (constantly [{:attrs {"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress" ["john@example.com"]
                                                              "http://schemas.xmlsoap.org/ws/2005/05/identity/claims/givenname" ["John"]
                                                              "http://schemas.xmlsoap.org/ws/2005/05/identity/claims/surname" ["Doe"]}}])]
            (let [result (auth-identity/authenticate :provider/saml {:request-method :post})]
              (is (:success? result) "Authentication should succeed")
              (is (not-any? #(re-find #"John|Doe" (:message %)) (log-messages))
                  "Log messages should not contain user's first or last name"))))))))

(deftest popup-csp-nonce-per-request-unique-test
  (testing "Each `/auth/sso` popup response carries a freshly generated nonce (no static reuse)."
    (with-other-sso-types-disabled!
      (with-saml-default-setup!
        (do-with-some-validators-disabled!
         (fn []
           (let [response-1 (client/client-real-response
                             :post 200 "/auth/sso"
                             (saml-post-request-options*
                              (saml-test-response)
                              (embedding-relay-state-key! (system/site-url))))
                 response-2 (client/client-real-response
                             :post 200 "/auth/sso"
                             (saml-post-request-options*
                              (saml-test-response)
                              (embedding-relay-state-key! (system/site-url))))
                 nonce-1    (extract-script-tag-nonce (:body response-1))
                 nonce-2    (extract-script-tag-nonce (:body response-2))]
             (testing "Both responses have nonces"
               (is (seq nonce-1))
               (is (seq nonce-2)))
             (testing "Nonces differ between requests"
               (is (not= nonce-1 nonce-2))))))))))
