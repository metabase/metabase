(ns metabase-enterprise.sso.grouped-credentials-test
  "Code that reads the parts of one credential from several Settings reads them all at one moment."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sso.integrations.sso-utils :as sso-utils]
   [metabase-enterprise.sso.settings :as ee.sso.settings]
   [metabase.premium-features.token-check :as token-check]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defmacro ^:private with-saml-keystore [& body]
  `(mt/with-premium-features #{:sso-saml}
     (mt/with-temp-env-var-value! [~'mb-saml-keystore-path     nil
                                   ~'mb-saml-keystore-password nil
                                   ~'mb-saml-keystore-alias    nil]
       (mt/with-temporary-raw-setting-values [~'saml-keystore-path     "old"
                                              ~'saml-keystore-password "old"
                                              ~'saml-keystore-alias    "old"]
         ~@body))))

(deftest saml-keystore-test
  (testing "a save between two of the reads doesn't mix two keystores"
    (with-saml-keystore
      (let [password (mt/original-fn #'ee.sso.settings/saml-keystore-password)
            save!    #(mt/with-premium-features #{:sso-saml}
                        (setting/set-many! {:saml-keystore-path     "new"
                                            :saml-keystore-password "new"
                                            :saml-keystore-alias    "new"}))]
        (mt/with-dynamic-fn-redefs [ee.sso.settings/saml-keystore-password (fn []
                                                                             (tu/on-other-thread save!)
                                                                             (password))]
          (is (= {:filename "old" :password "old" :alias "old"}
                 (sso-utils/sp-cert-keystore-details))))
        (is (= {:filename "new" :password "new" :alias "new"}
               (sso-utils/sp-cert-keystore-details))
            "the save landed")))))

(deftest saml-keystore-features-test
  (testing "losing the SAML feature between two of the reads doesn't pair the keystore with the default password"
    (with-saml-keystore
      (let [features (atom #{"sso-saml"})
            path     (mt/original-fn #'ee.sso.settings/saml-keystore-path)]
        (binding [token-check/*token-features* (fn [] @features)]
          (mt/with-dynamic-fn-redefs [ee.sso.settings/saml-keystore-path (fn []
                                                                           (let [path (path)]
                                                                             (reset! features #{})
                                                                             path))]
            (is (= {:filename "old" :password "old" :alias "old"}
                   (sso-utils/sp-cert-keystore-details))))
          (is (= "changeit" (ee.sso.settings/saml-keystore-password)) "the feature is gone"))))))
