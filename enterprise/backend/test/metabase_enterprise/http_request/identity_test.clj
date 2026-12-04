(ns metabase-enterprise.http-request.identity-test
  (:require
   [buddy.sign.jwt :as jwt]
   [buddy.sign.util :as buddy-util]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.test-util :refer [thrown]]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.sso.test-setup :as sso.test-setup]
   [metabase.driver.util :as driver.util]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(def ^:private secret sso.test-setup/default-jwt-secret)

(defn- identity-request [& {:as overrides}]
  (merge {:user       {:id         42
                       :email      "ada@example.com"
                       :first_name "Ada"
                       :last_name  "Lovelace"
                       :groups     ["All Users" "Sales"]}
          :method     :post
          :url        "https://crm.acme.com:8443/deals/7?x=1"
          :app        "sales-app"
          :action     "dPCALbW7ub8tq-aDkqBEh"
          :request-id "3f2b1d9e-7c55-3b0a-9a43-6f3c5b8e2d10"}
         overrides))

(defn- do-with-identity-setup! [allowed-origins thunk]
  ;; the allowed origins read as none without the data apps feature
  (mt/with-additional-premium-features #{:sso-jwt :data-apps}
    (mt/with-temporary-setting-values [jwt-shared-secret                     secret
                                       site-url                              "https://metabase.example.com"
                                       http-request-identity-allowed-origins allowed-origins]
      (thunk))))

(defmacro ^:private with-identity-setup!
  "Run `body` with the JWT shared secret set, a site URL, and `allowed-origins` allowed to receive identity."
  [allowed-origins & body]
  `(do-with-identity-setup! ~allowed-origins (fn [] ~@body)))

(defn- claims [token]
  (jwt/unsign token secret {:alg :hs256}))

(deftest claims-test
  (with-identity-setup! ["https://crm.acme.com:8443"]
    (let [before (buddy-util/now)
          token  (http-request/sign-identity (identity-request))
          after  (buddy-util/now)
          {:keys [iat exp] :as decoded} (claims token)]
      (is (= {:email              "ada@example.com"
              :first_name         "Ada"
              :last_name          "Lovelace"
              :groups             ["All Users" "Sales"]
              :sub                "42"
              :iss                "https://metabase.example.com"
              :aud                "crm.acme.com"
              :htm                "POST"
              :htu                "https://crm.acme.com:8443/deals/7"
              :app                "sales-app"
              :action             "dPCALbW7ub8tq-aDkqBEh"
              :jti                "3f2b1d9e-7c55-3b0a-9a43-6f3c5b8e2d10"
              :metabase/token_use "http-action-identity"}
             (dissoc decoded :iat :exp)))
      (is (<= before iat after))
      (is (= 60 (- exp iat)))
      (testing "the marker is the top-level JSON claim \"metabase/token_use\", which buddy decodes as :metabase/token_use"
        (is (= "http-action-identity" (:metabase/token_use (driver.util/jwt-claims token)))))
      (testing "HS256"
        (is (= :hs256 (:alg (jwt/decode-header token)))))
      (testing "a name the user doesn't have is left out"
        (is (= #{:email :first_name :groups}
               (-> (identity-request :user {:id 42 :email "ada@example.com" :first_name "Ada" :last_name nil
                                            :groups ["All Users"]})
                   http-request/sign-identity
                   claims
                   (select-keys [:email :first_name :last_name :groups])
                   keys
                   set)))))))

(deftest htu-test
  (testing "htu is the URL without its query, fragment and userinfo, as RFC 9449 defines it"
    (with-identity-setup! ["https://crm.acme.com"]
      (doseq [[url htu] [["https://crm.acme.com/deals/7?token=s3cr3t" "https://crm.acme.com/deals/7"]
                         ["https://crm.acme.com/deals/7#section"      "https://crm.acme.com/deals/7"]
                         ["https://u:p@crm.acme.com/x"                "https://crm.acme.com/x"]
                         ["https://crm.acme.com:443/x?y=1#z"          "https://crm.acme.com/x"]
                         ["https://crm.acme.com"                      "https://crm.acme.com"]]]
        (testing url
          (is (= htu (:htu (claims (http-request/sign-identity (identity-request :url url)))))))))))

(deftest attribute-names-test
  (with-identity-setup! ["https://crm.acme.com:8443"]
    (testing "the user's claims are named by the JWT SSO attribute settings"
      (mt/with-temporary-setting-values [jwt-attribute-email     "mail"
                                         jwt-attribute-firstname "given_name"
                                         jwt-attribute-lastname  "family_name"
                                         jwt-attribute-groups    "roles"]
        (let [decoded (claims (http-request/sign-identity (identity-request)))]
          (is (= {:mail "ada@example.com" :given_name "Ada" :family_name "Lovelace" :roles ["All Users" "Sales"]}
                 (select-keys decoded [:mail :given_name :family_name :roles])))
          (is (not-any? #(contains? decoded %) [:email :first_name :last_name :groups])))))
    (testing "an attribute named like a claim the token binds doesn't replace it"
      (mt/with-temporary-setting-values [jwt-attribute-email  "aud"
                                         jwt-attribute-groups "metabase/token_use"]
        (is (=? {:aud "crm.acme.com" :metabase/token_use "http-action-identity"}
                (claims (http-request/sign-identity (identity-request)))))))))

(deftest tenant-claim-test
  (with-identity-setup! ["https://crm.acme.com:8443"]
    (mt/with-additional-premium-features #{:tenants}
      (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Acme" :slug "acme"}
                     :model/User   user           {:email "tenant-identity@example.com" :tenant_id tenant-id}]
        (let [signed-claims (fn []
                              (claims (http-request/sign-identity
                                       (identity-request :user (-> (select-keys user [:id :email :first_name :last_name])
                                                                   (assoc :groups ["All tenant users"]))))))]
          (testing "with tenants off, no tenant"
            (is (not (contains? (signed-claims) (keyword "@tenant")))))
          (testing "with tenants on, the tenant of the user with that id, read from the app DB, under the
                    jwt-attribute-tenant name"
            (mt/with-temporary-setting-values [use-tenants true]
              (is (= "acme" (get (signed-claims) (keyword "@tenant"))))
              (mt/with-temporary-setting-values [jwt-attribute-tenant "org"]
                (is (= "acme" (:org (signed-claims))))))))))))

(deftest origin-not-allowed-test
  (testing "an empty allowed list gives not-configured"
    (with-identity-setup! []
      (is (=? {:status-code 400 :error-code "not-configured"}
              (thrown #(http-request/sign-identity (identity-request)))))))
  (testing "the request URL's origin is compared with each allowed origin, as for a secret"
    (with-identity-setup! ["HTTPS://CRM.acme.com"]
      (is (string? (http-request/sign-identity (identity-request :url "https://crm.acme.com:443/x"))))
      (is (=? {:status-code 400 :error-code "not-configured"}
              (thrown #(http-request/sign-identity (identity-request :url "https://crm.acme.com.evil.com/x"))))))))

(deftest not-configured-test
  (with-identity-setup! ["https://crm.acme.com:8443"]
    (testing "without the JWT shared secret"
      (mt/with-temporary-setting-values [jwt-shared-secret nil]
        (is (=? {:status-code 400 :error-code "not-configured"}
                (thrown #(http-request/sign-identity (identity-request)))))))
    (testing "without the sso-jwt feature"
      (mt/with-premium-features #{}
        (is (=? {:status-code 400 :error-code "not-configured"}
                (thrown #(http-request/sign-identity (identity-request)))))))))

(deftest identity-setup-errors-test
  (testing "with the shared secret and an origin allowed to receive identity, nothing is missing"
    (with-identity-setup! ["https://crm.acme.com"]
      (is (= [] (http-request/identity-setup-errors)))
      (testing "without the shared secret, what signing refuses with"
        (mt/with-temporary-setting-values [jwt-shared-secret nil]
          (is (= ["Sending the user's identity requires the JWT SSO secret, which isn't set."]
                 [(:message (thrown #(http-request/sign-identity (identity-request :url "https://crm.acme.com/x"))))]
                 (http-request/identity-setup-errors)))))
      (testing "without the sso-jwt feature"
        (mt/with-premium-features #{}
          (is (= ["Sending the user's identity requires JWT SSO, which isn't available on your plan."]
                 (http-request/identity-setup-errors)))))))
  (testing "without an origin allowed to receive identity"
    (with-identity-setup! []
      (is (= [(str "No origin is allowed to receive the user's identity: add one to Origins that receive the identity, "
                   "on the Secrets tab.")]
             (http-request/identity-setup-errors))))))
