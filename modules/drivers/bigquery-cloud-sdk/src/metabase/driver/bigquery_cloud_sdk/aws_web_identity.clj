(ns metabase.driver.bigquery-cloud-sdk.aws-web-identity
  "Signs the subject token of an AWS credential configuration file with the IAM role that EKS IAM Roles for Service
  Accounts injects through `AWS_WEB_IDENTITY_TOKEN_FILE` and `AWS_ROLE_ARN`."
  (:require
   [clojure.string :as str]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.performance :as perf])
  (:import
   (com.google.auth.oauth2 AwsCredentialSource AwsCredentials AwsSecurityCredentials AwsSecurityCredentialsSupplier)
   (java.io IOException)
   (software.amazon.awssdk.auth.credentials
    AwsCredentialsProvider
    AwsSessionCredentials
    WebIdentityTokenFileCredentialsProvider)
   (software.amazon.awssdk.regions.providers DefaultAwsRegionProviderChain)))

(set! *warn-on-reflection* true)

(defn- getenv
  ^String [^String var-name]
  (System/getenv var-name))

(defn aws-credential-config?
  "Whether decoded credential configuration `config` (string keys) has an AWS credential source."
  [config]
  (let [environment-id (perf/get-in config ["credential_source" "environment_id"])]
    (and (string? environment-id) (str/starts-with? environment-id "aws"))))

(defn applies?
  "Whether the AWS credential configuration `config` gets its AWS credentials from the web identity role: the server
  has one, and no static access keys that would take precedence."
  [config]
  (and (aws-credential-config? config)
       (not (and (not (str/blank? (getenv "AWS_ACCESS_KEY_ID")))
                 (not (str/blank? (getenv "AWS_SECRET_ACCESS_KEY")))))
       (not (str/blank? (getenv "AWS_WEB_IDENTITY_TOKEN_FILE")))
       (not (str/blank? (getenv "AWS_ROLE_ARN")))))

(def ^:private credentials-provider
  (delay (WebIdentityTokenFileCredentialsProvider/create)))

(defn- region
  ^String []
  (.id (.getRegion (DefaultAwsRegionProviderChain.))))

(defn- security-credentials
  ^AwsSecurityCredentials [^AwsCredentialsProvider provider]
  (let [creds (.resolveCredentials provider)]
    (AwsSecurityCredentials. (.accessKeyId creds)
                             (.secretAccessKey creds)
                             (when (instance? AwsSessionCredentials creds)
                               (.sessionToken ^AwsSessionCredentials creds)))))

(defn- supplier
  ^AwsSecurityCredentialsSupplier [provider-delay]
  (reify AwsSecurityCredentialsSupplier
    (getRegion [_ _context]
      (try
        (region)
        (catch Exception e
          (throw (IOException. (tru "Could not determine the AWS region: {0}" (ex-message e)) e)))))
    (getCredentials [_ _context]
      (try
        (security-credentials @provider-delay)
        (catch Exception e
          (throw (IOException. (tru "Could not assume the AWS role {0} with the web identity token: {1}"
                                    (getenv "AWS_ROLE_ARN") (ex-message e))
                               e)))))))

(defn with-web-identity-role
  "`creds`, parsed from the AWS credential configuration `config`, changed to sign with the web identity role."
  ^AwsCredentials [^AwsCredentials creds config]
  (let [^AwsCredentialSource no-credential-source nil]
    (-> (AwsCredentials/newBuilder creds)
        (.setCredentialSource no-credential-source)
        (.setAwsSecurityCredentialsSupplier (supplier credentials-provider))
        (.setRegionalCredentialVerificationUrlOverride
         (perf/get-in config ["credential_source" "regional_cred_verification_url"]))
        (.build))))
