(ns ^:mb/driver-tests metabase.driver.bigquery-cloud-sdk.aws-web-identity-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.bigquery-cloud-sdk.aws-web-identity :as bigquery.aws]
   [metabase.driver.bigquery-cloud-sdk.common :as bigquery.common]
   [metabase.test :as mt]
   [metabase.util.json :as json])
  (:import
   (com.google.auth.oauth2 AwsCredentials AwsSecurityCredentials)
   (java.net URLDecoder)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:private aws-config
  "What `gcloud iam workload-identity-pools create-cred-config --aws` writes, as decoded JSON."
  {"universe_domain"                   "googleapis.com"
   "type"                              "external_account"
   "audience"                          (str "//iam.googleapis.com/projects/123456/locations/global/"
                                            "workloadIdentityPools/metabase/providers/eks")
   "subject_token_type"                "urn:ietf:params:aws:token-type:aws4_request"
   "token_url"                         "https://sts.googleapis.com/v1/token"
   "service_account_impersonation_url" (str "https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/"
                                            "metabase@my-project.iam.gserviceaccount.com:generateAccessToken")
   "credential_source"                 {"environment_id"                 "aws1"
                                        "region_url"                     (str "http://169.254.169.254/latest/meta-data/"
                                                                              "placement/availability-zone")
                                        "url"                            (str "http://169.254.169.254/latest/meta-data/"
                                                                              "iam/security-credentials")
                                        "regional_cred_verification_url" (str "https://sts.{region}.amazonaws.com"
                                                                              "?Action=GetCallerIdentity"
                                                                              "&Version=2011-06-15")}})

(def ^:private irsa-env
  {"AWS_WEB_IDENTITY_TOKEN_FILE" "/var/run/secrets/eks.amazonaws.com/serviceaccount/token"
   "AWS_ROLE_ARN"                "arn:aws:iam::111122223333:role/metabase"})

(defmacro ^:private with-env [env & body]
  `(mt/with-dynamic-fn-redefs [bigquery.aws/getenv (fn [k#] (get ~env k#))]
     ~@body))

(deftest ^:parallel aws-credential-config?-test
  (is (bigquery.aws/aws-credential-config? aws-config))
  (is (not (bigquery.aws/aws-credential-config? (assoc aws-config "credential_source" {"file" "/token"}))))
  (is (not (bigquery.aws/aws-credential-config? {}))))

(deftest applies?-test
  (testing "the web identity role is used when the server has one"
    (with-env irsa-env
      (is (bigquery.aws/applies? aws-config))))
  (testing "static access keys take precedence, as they do in the AWS SDK"
    (with-env (assoc irsa-env "AWS_ACCESS_KEY_ID" "AKIA" "AWS_SECRET_ACCESS_KEY" "secret")
      (is (not (bigquery.aws/applies? aws-config)))))
  (testing "an access key id without a secret doesn't count as static keys"
    (with-env (assoc irsa-env "AWS_ACCESS_KEY_ID" "AKIA")
      (is (bigquery.aws/applies? aws-config))))
  (testing "both the token file and the role are needed"
    (with-env (dissoc irsa-env "AWS_ROLE_ARN")
      (is (not (bigquery.aws/applies? aws-config))))
    (with-env (dissoc irsa-env "AWS_WEB_IDENTITY_TOKEN_FILE")
      (is (not (bigquery.aws/applies? aws-config)))))
  (testing "only AWS credential configuration files"
    (with-env irsa-env
      (is (not (bigquery.aws/applies? (assoc aws-config "credential_source" {"file" "/token"})))))))

(defn- decode-subject-token [^String token]
  (json/decode (URLDecoder/decode token StandardCharsets/UTF_8)))

(deftest credentials-test
  (testing "with a web identity role, the subject token is signed with the role's credentials"
    (with-env irsa-env
      (mt/with-dynamic-fn-redefs [bigquery.aws/region               (constantly "eu-central-1")
                                  bigquery.aws/security-credentials (constantly (AwsSecurityCredentials.
                                                                                 "ASIAWEBIDENTITY" "secret" "session"))]
        (let [creds   (bigquery.common/credential-config-json->credentials (json/encode aws-config))
              request (decode-subject-token (.retrieveSubjectToken ^AwsCredentials creds))
              headers (into {} (map (juxt #(get % "key") #(get % "value"))) (get request "headers"))]
          (is (instance? AwsCredentials creds))
          (is (= "https://sts.eu-central-1.amazonaws.com?Action=GetCallerIdentity&Version=2011-06-15"
                 (get request "url")))
          (is (re-find #"Credential=ASIAWEBIDENTITY/\d{8}/eu-central-1/sts/aws4_request" (get headers "Authorization")))
          (is (= "session" (get headers "x-amz-security-token")))
          (is (= (get aws-config "audience") (get headers "x-goog-cloud-target-resource")))
          (is (= (get aws-config "service_account_impersonation_url")
                 (.getServiceAccountImpersonationUrl ^AwsCredentials creds)))))))
  (testing "without one, Google's library takes the AWS credentials from wherever it would on its own"
    (with-env {}
      (mt/with-dynamic-fn-redefs [bigquery.aws/security-credentials (fn [& _] (throw (ex-info "not called" {})))]
        (is (instance? AwsCredentials
                       (bigquery.common/credential-config-json->credentials (json/encode aws-config))))))))

(deftest ^:parallel aws-credential-config-validation-test
  (testing "the signed request may only go to Google's token exchange"
    (doseq [token-url ["https://sts.evil.example/v1/token"
                       "http://sts.googleapis.com/v1/token"
                       "https://sts.googleapis.com:8443/v1/token"
                       "https://user@sts.googleapis.com/v1/token"
                       "https://sts.googleapis.com.evil.example/v1/token"
                       nil]]
      (testing token-url
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"must exchange its token at https://sts.googleapis.com"
             (bigquery.common/credential-config-json->credentials
              (json/encode (assoc aws-config "token_url" token-url))))))))
  (testing "a different universe domain has its own token exchange"
    (is (instance? AwsCredentials
                   (bigquery.common/credential-config-json->credentials
                    (json/encode (assoc aws-config
                                        "universe_domain" "s3nsapis.fr"
                                        "token_url" "https://sts.s3nsapis.fr/v1/token"))))))
  (testing "the request must be signed for AWS's GetCallerIdentity"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"must verify credentials at"
         (bigquery.common/credential-config-json->credentials
          (json/encode (assoc-in aws-config ["credential_source" "regional_cred_verification_url"]
                                 "https://evil.example/{region}")))))))

(deftest connection-hosts-test
  (let [details {:auth-mode "credential-config", :credential-config-json (json/encode aws-config)}]
    (testing "with a web identity role, the metadata server in the file is never contacted, so it isn't reported"
      (with-env irsa-env
        (is (= #{"bigquery.googleapis.com" "sts.googleapis.com" "iamcredentials.googleapis.com"}
               (set (driver/connection-hosts :bigquery-cloud-sdk details))))))
    (testing "without one, it is"
      (with-env {}
        (is (= #{"bigquery.googleapis.com" "sts.googleapis.com" "iamcredentials.googleapis.com" "169.254.169.254"}
               (set (driver/connection-hosts :bigquery-cloud-sdk details))))))))
