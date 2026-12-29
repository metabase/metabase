(ns metabase-enterprise.sso.grouped-credentials-test
  "Code that reads the parts of one credential from several Settings reads them all at one moment."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sso.integrations.saml :as integrations.saml]
   [metabase-enterprise.sso.providers.saml :as providers.saml]
   [metabase-enterprise.sso.settings :as ee.sso.settings]
   [metabase.settings.core :as setting]
   [metabase.sso.providers.slack-connect :as slack-connect]
   [metabase.sso.settings :as sso.settings]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(def ^:private features #{:sso-saml})

(defn- save-on-another-thread!
  "Save on a thread outside the caller's transaction and grouped read."
  [settings]
  (let [thunk  #(mt/with-premium-features features
                  (setting/set-many! settings))
        task   (java.util.concurrent.FutureTask. ^java.util.concurrent.Callable thunk)
        worker (Thread. task)]
    (.start worker)
    (try
      (is (map? (.get task 10 java.util.concurrent.TimeUnit/SECONDS)))
      (finally
        ;; A delayed write must finish before the fixtures restore the original credentials.
        (.interrupt worker)
        (.join worker)))))

(defmacro ^:private with-save-before
  "Stores `before`, then runs `body` with the getter `getter` saving `after` from another thread just before it reads.
  `body` has to call another getter first. Checks that the save landed."
  [getter before after & body]
  `(let [getter# (dynamic-redefs/original-fn (var ~getter))
         after#  ~after]
     (setting/set-many! ~before)
     (let [result# (mt/with-dynamic-fn-redefs [~getter (fn []
                                                         (save-on-another-thread! after#)
                                                         (getter#))]
                     ~@body)]
       (doseq [[k# v#] after#]
         (is (= v# (setting/get-value-of-type :string k#)) "the save landed"))
       result#)))

(deftest saml-keystore-test
  (mt/with-premium-features features
    (doseq [read-keystore [#'providers.saml/sp-cert-keystore-details #'integrations.saml/sp-cert-keystore-details]]
      (testing read-keystore
        (mt/with-temp-env-var-value! [mb-saml-keystore-path nil mb-saml-keystore-password nil mb-saml-keystore-alias nil]
          (mt/with-temporary-raw-setting-values [saml-keystore-path "old"
                                                 saml-keystore-password "old"
                                                 saml-keystore-alias "old"]
            (is (= {:filename "old" :password "old" :alias "old"}
                   (with-save-before ee.sso.settings/saml-keystore-password
                     {:saml-keystore-path "old" :saml-keystore-password "old" :saml-keystore-alias "old"}
                     {:saml-keystore-path "new" :saml-keystore-password "new" :saml-keystore-alias "new"}
                     (read-keystore))))))))))

(deftest slack-connect-test
  ;; The public getter masks the secret. Restore the original rows without passing through it.
  (mt/with-temp-env-var-value! [mb-slack-connect-client-id nil mb-slack-connect-client-secret nil]
    (mt/with-temporary-raw-setting-values [slack-connect-client-id "old"
                                           slack-connect-client-secret "old"]
      (is (=? {:client-id "old" :client-secret "old"}
              (with-save-before sso.settings/unobfuscated-slack-connect-client-secret
                {:slack-connect-client-id "old" :slack-connect-client-secret "old"}
                {:slack-connect-client-id "new" :slack-connect-client-secret "new"}
                (#'slack-connect/build-slack-oidc-config {})))))))
