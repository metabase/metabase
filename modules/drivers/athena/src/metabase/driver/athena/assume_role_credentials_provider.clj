(ns metabase.driver.athena.assume-role-credentials-provider
  "An AWS credentials provider for the Athena JDBC driver's `CredentialsProvider` property. It assumes an IAM role with
  Metabase's own default-chain credentials, and refreshes the role's session before it expires.

  The JDBC driver instantiates it by class name, with the strings in `CredentialsProviderArguments`: the role ARN, the
  region whose STS endpoint to call, and optionally an external ID. It only exists in the AOT-compiled driver jar."
  (:gen-class
   :name         metabase.driver.athena.AssumeRoleCredentialsProvider
   ;; IdentityProvider listed too: gen-class's super calls to its default methods must target a direct superinterface,
   ;; or the JVM rejects the class with a VerifyError
   :implements   [software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
                  software.amazon.awssdk.identity.spi.IdentityProvider]
   :init         init
   :state        state
   :constructors {[String String]        []
                  [String String String] []})
  (:import
   (java.util.function Consumer)
   (software.amazon.awssdk.auth.credentials AwsCredentialsProvider DefaultCredentialsProvider)
   (software.amazon.awssdk.identity.spi AwsCredentialsIdentity ResolveIdentityRequest)
   (software.amazon.awssdk.regions Region)
   (software.amazon.awssdk.services.sts StsClient)
   (software.amazon.awssdk.services.sts.auth StsAssumeRoleCredentialsProvider)
   (software.amazon.awssdk.services.sts.model AssumeRoleRequest)))

(set! *warn-on-reflection* true)

(def ^:private sts-provider
  ;; one provider, and so one STS client, per role: the driver builds a provider for every pooled connection, and
  ;; nothing closes them
  (memoize
   (fn [role-arn region external-id]
     (let [^AwsCredentialsProvider source (.build (DefaultCredentialsProvider/builder))
           ^StsClient sts                 (.build (doto (StsClient/builder)
                                                    (.region (Region/of region))
                                                    (.credentialsProvider source)))
           ^AssumeRoleRequest request     (.build (doto (AssumeRoleRequest/builder)
                                                    (.roleArn role-arn)
                                                    (.roleSessionName "metabase")
                                                    ;; nil leaves it unset
                                                    (.externalId external-id)))]
       (.build (doto (StsAssumeRoleCredentialsProvider/builder)
                 (.stsClient sts)
                 (.refreshRequest request)))))))

(defn -init
  "Constructor: assume `role-arn` through the STS endpoint of `region`, passing `external-id` when given."
  ([role-arn region]
   (-init role-arn region nil))
  ([role-arn region external-id]
   [[] (sts-provider role-arn region external-id)]))

(defn- delegate
  ^AwsCredentialsProvider [this]
  ;; the generated class does not exist when this file is loaded from source, so `.state` cannot be type-hinted
  (clojure.lang.Reflector/getInstanceField this "state"))

;; gen-class makes every interface method, defaults included, throw unless it has a fn here
(defn -resolveCredentials
  "Implements `AwsCredentialsProvider.resolveCredentials`."
  [this]
  (.resolveCredentials (delegate this)))

(defn -identityType
  "Implements `IdentityProvider.identityType`."
  [_this]
  AwsCredentialsIdentity)

(defn -resolveIdentity
  "Implements the `IdentityProvider.resolveIdentity` overloads."
  ([this]
   (.resolveIdentity (delegate this)))
  ([this request-or-consumer]
   (if (instance? Consumer request-or-consumer)
     (.resolveIdentity (delegate this) ^Consumer request-or-consumer)
     (.resolveIdentity (delegate this) ^ResolveIdentityRequest request-or-consumer))))
