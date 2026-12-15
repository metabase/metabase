(ns metabase-enterprise.metabot.doctor.tools.settings-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.tools.setting-disclosure :as disclosure]
   [metabase-enterprise.metabot.doctor.tools.settings :as doctor.settings]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- settings-out [args]
  (mt/with-current-user (mt/user->id :crowberto)
    (:output (tools.core/handle doctor.settings/settings-tool args nil))))

(defn- line
  "The line of the setting `setting-name` in `out`."
  [out setting-name]
  (some #(when (re-find (re-pattern (str "^- " (java.util.regex.Pattern/quote setting-name) "[ :]")) %) %)
        (str/split-lines out)))

(defn- without-description
  "`line` without the description that a call of a few settings adds."
  [line]
  (some-> line (str/replace #"\. [A-Z][^;]*$" "")))

;;; ------------------------------------------------ Disclosure decisions ------------------------------------------------

(defn- test-setting?
  "Whether `setting` is defined by a test helper, so it exists only in tests."
  [{:keys [namespace]}]
  (str/starts-with? (str namespace) "metabase.test."))

(defn- text-settings
  "The names of the registered settings that the tool reads, that hold text or JSON and that are not `:sensitive?`."
  []
  (into (sorted-set)
        (comp (map val)
              (filter #(and (not= :only (:user-local %))
                            (not= :only (:database-local %))
                            (:include-in-list? %)))
              (remove :sensitive?)
              (remove #(#{:boolean :integer :positive-integer :double :keyword :timestamp} (:type %)))
              (remove test-setting?)
              (map :name))
        @setting/registered-settings))

(deftest ^:parallel each-text-setting-has-a-decision-test
  (testing (str "Each setting that holds text or JSON has a decision in `setting-disclosure/text-settings`. Add the "
                "new setting there: `:show` when its value is a host, URL, name, attribute, path or schedule; "
                "`:secret` when it is or can hold a credential; `:withheld` for file data, free text and "
                "bookkeeping. The doctor sends what it shows to an AI provider.")
    (is (= #{} (set/difference (text-settings) (set (keys disclosure/text-settings))))))
  (testing "Each decision names a registered, non-sensitive setting that holds text or JSON"
    (is (= #{} (set/difference (set (keys disclosure/text-settings)) (text-settings)))))
  (testing "Each decision is one of the known kinds"
    (is (= #{} (set/difference (set (vals disclosure/text-settings)) disclosure/disclosures)))))

(deftest every-setting-line-saves-nothing-test
  (testing "the line of each setting that the tool reads runs no `:init` and no getter that saves a value"
    (let [before (t2/select-fn-set :key :model/Setting)
          lines  (setting/with-user-local-values {}
                   (mapv #(#'doctor.settings/setting-line % false) (vals (#'doctor.settings/readable-settings))))]
      (is (every? #(str/starts-with? % "- ") lines))
      (is (= before (t2/select-fn-set :key :model/Setting))))))

;;; ------------------------------------------------------ Values ------------------------------------------------------

(deftest value-and-source-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (testing "a saved value"
      (is (= "- site-url = \"http://localhost:3000\"; saved in Metabase"
             (without-description (line (settings-out {:keys ["site-url"]}) "site-url")))))
    (testing "an environment variable, also when the call names the setting by its environment variable"
      (mt/with-temp-env-var-value! [mb-site-url "https://metabase.example.com"]
        (is (= (str "- site-url = \"https://metabase.example.com\"; set by the environment variable MB_SITE_URL on "
                    "this node, so it cannot be changed in Admin settings")
               (without-description (line (settings-out {:keys ["MB_SITE_URL"]}) "site-url"))))))))

(deftest secrets-test
  (testing "a secret shows only where it comes from, also when it is not `:sensitive?`"
    (mt/with-premium-features #{:sso-jwt :embedding}
      (mt/with-temporary-setting-values [jwt-shared-secret    "0123456789abcdef0123456789abcdef"
                                         embedding-secret-key "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"]
        (let [out (settings-out {:keys ["jwt-shared-secret" "embedding-secret-key" "ldap-password"]})]
          (is (= "- jwt-shared-secret: saved in Metabase; a secret, so its value is not shown"
                 (without-description (line out "jwt-shared-secret"))))
          (is (= "- embedding-secret-key: saved in Metabase; a secret, so its value is not shown"
                 (without-description (line out "embedding-secret-key"))))
          (is (= "- ldap-password: no value; a secret, so its value is not shown"
                 (without-description (line out "ldap-password"))))
          (is (not (str/includes? out "0123456789abcdef")))
          (is (not (str/includes? out "fedcba9876543210"))))))))

(deftest url-credentials-test
  (testing "a URL loses its user name, password and query string"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [notification-link-base-url "https://me:pw@metabase.example.com/base?token=abc"]
        (is (= (str "- notification-link-base-url = \"https://metabase.example.com/base?[query not shown]\"; saved "
                    "in Metabase")
               (without-description (line (settings-out {:keys ["notification-link-base-url"]})
                                          "notification-link-base-url"))))))))

(deftest value-in-effect-test
  (testing "a getter that computes another value than the saved one"
    (mt/with-premium-features #{:disable-password-login}
      (mt/with-temporary-setting-values [google-auth-enabled false enable-password-login false]
        (is (= (str "- enable-password-login = true; saved in Metabase; the stored value is \"false\", but Metabase "
                    "computes the value in effect from it and from other settings")
               (without-description (line (settings-out {:keys ["enable-password-login"]})
                                          "enable-password-login")))))))
  (testing "a setting that the license does not allow gives its default"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-enabled true]
        (mt/with-premium-features #{}
          (is (= (str "- jwt-enabled = false; saved in Metabase; the stored value is \"true\", but the license has no "
                      "`sso-jwt` feature, so Metabase uses the default")
                 (without-description (line (settings-out {:keys ["jwt-enabled"]}) "jwt-enabled")))))))))

(deftest withheld-and-pointer-test
  (let [out (settings-out {:keys ["custom-geojson" "saml-identity-provider-certificate"]})]
    (is (re-find #"^- custom-geojson: [^;]+; its value is not shown"
                 (without-description (line out "custom-geojson"))))
    (is (re-find #"^- saml-identity-provider-certificate: [^;]+; `sign_in_status` reads its value"
                 (without-description (line out "saml-identity-provider-certificate"))))))

;;; ------------------------------------------------------ Finding ------------------------------------------------------

(deftest query-test
  (mt/with-premium-features #{:sso-saml}
    (mt/with-temporary-setting-values [saml-attribute-email "mail"]
      (let [out (settings-out {:query "saml email"})]
        (testing "each word matches the name, the environment variable, the namespace or the description"
          (is (str/starts-with? out "The settings of this instance that match \"saml email\""))
          (is (= "- saml-attribute-email = \"mail\"; saved in Metabase. SAML attribute for the user's email address"
                 (line out "saml-attribute-email"))))
        (testing "the settings that are set come first"
          (is (str/starts-with? (second (str/split-lines out)) "- saml-attribute-email "))))))
  (testing "a namespace word finds the settings of a module"
    (is (line (settings-out {:query "sso settings"}) "ldap-host"))))

(deftest amount-test
  (mt/with-temporary-setting-values [site-url  "http://localhost:3000"
                                     ldap-host nil]
    (testing "with no argument, it shows every setting that it reads"
      (let [out (settings-out {})]
        (is (= (count (#'doctor.settings/readable-settings))
               (count (filter #(str/starts-with? % "- ") (str/split-lines out)))))
        (is (line out "ldap-host"))
        (is (not (str/includes? out " more. Call again")))))
    (testing "`only_set` leaves out the settings that nothing sets"
      (let [out (settings-out {:only_set true})]
        (is (line out "site-url"))
        (is (not (line out "ldap-host"))))
      (is (not (line (settings-out {:query "ldap host" :only_set true}) "ldap-host"))))
    (testing "`only_set` does not hide a setting that the call names"
      (is (line (settings-out {:keys ["ldap-host"] :only_set true}) "ldap-host")))
    (testing "`limit` cuts the result, and the output says how many are left"
      (let [out (settings-out {:query "ldap" :limit 2})]
        (is (= 2 (count (filter #(str/starts-with? % "- ") (str/split-lines out)))))
        (is (re-find #"\(\d+ more\. Call again with a higher `limit`" out))))))

(deftest missing-names-test
  (let [out (settings-out {:keys ["MB_DB_HOST" "site-urll" "dismissed-browse-models-banner"]})]
    (testing "an environment variable that no setting reads"
      (is (str/includes? out "- \"MB_DB_HOST\": no setting reads this environment variable. It can be startup")))
    (testing "a name that no setting has, with near names"
      (is (re-find #"- \"site-urll\": no setting has this name\. Near names: .*site-url" out)))
    (testing "a setting of each user"
      (is (str/includes? out "- \"dismissed-browse-models-banner\": a setting of each user,")))))
