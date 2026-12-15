(ns metabase-enterprise.metabot.doctor.tools.settings-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.metabot.doctor.tools.setting-disclosure :as disclosure]
   [metabase-enterprise.metabot.doctor.tools.settings :as doctor.settings]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :web-server))

(defn- settings-out [args]
  (mt/with-current-user (mt/user->id :crowberto)
    (:output (tools.core/handle doctor.settings/settings-tool args nil))))

(defn- line
  "The line of the setting `setting-name` in `out`."
  [out setting-name]
  (m/find-first #(re-find (re-pattern (str "^- " (java.util.regex.Pattern/quote setting-name) "[ :]")) %)
                (str/split-lines out)))

(defn- plain-line
  "The line of the setting `setting-name` without its description."
  [setting-name]
  (#'doctor.settings/setting-line (#'doctor.settings/reading (setting/resolve-setting setting-name)) false))

;;; ------------------------------------------------ Disclosure decisions ------------------------------------------------

(defn- test-setting?
  "Whether `setting` is defined by a test helper or a test namespace, so it exists only in tests."
  [{setting-ns :namespace}]
  (let [setting-ns (str setting-ns)]
    (or (str/starts-with? setting-ns "metabase.test.")
        (str/ends-with? setting-ns "-test"))))

(defn- text-settings
  "The names of the registered settings that the tool reads, that hold text or JSON and that are not `:sensitive?`."
  []
  (into (sorted-set)
        (comp (remove :sensitive?)
              (remove disclosure/plain-type?)
              (remove test-setting?)
              (map :name))
        (vals (#'doctor.settings/readable-settings))))

(deftest ^:parallel each-text-setting-has-a-decision-test
  (testing (str "Each setting that holds text or JSON has a decision in `setting-disclosure/text-settings`. Add the "
                "new setting there: `:show` when its value is a host, URL, name, attribute, path or schedule; "
                "`:secret` when it is or can hold a credential; `:withheld` for file data, free text and "
                "bookkeeping. The doctor sends what it shows to an AI provider.")
    (is (= #{} (set/difference (text-settings) (set (keys disclosure/text-settings))))))
  (testing (str "Each decision names a registered, non-sensitive setting that holds text or JSON, or a sensitive one "
                "that `sign_in_status` reads")
    (let [readable (#'doctor.settings/readable-settings)]
      (is (= #{} (into (sorted-set)
                       (remove #(and (:sensitive? (get readable %))
                                     (not (disclosure/plain-type? (get readable %)))
                                     (= :sign-in-status (get disclosure/text-settings %))))
                       (set/difference (set (keys disclosure/text-settings)) (text-settings)))))))
  (testing "Each decision is one of the known kinds"
    (is (= #{} (set/difference (set (vals disclosure/text-settings)) disclosure/disclosures)))))

(deftest every-setting-line-saves-nothing-test
  (testing "the line of each setting that the tool reads saves nothing that a page that an admin opens does not save"
    (mt/user-http-request :crowberto :get 200 "session/properties")
    (let [before (t2/select-fn-set :key :model/Setting)
          lines  (mapv plain-line (keys (#'doctor.settings/readable-settings)))]
      (is (every? #(str/starts-with? % "- ") lines))
      (is (= before (t2/select-fn-set :key :model/Setting))))))

(deftest ^:parallel sensitive-disclosure-test
  (testing "a sensitive setting is a secret, unless `sign_in_status` reads its fields that are not secret"
    (are [setting expected] (= expected (disclosure/disclosure setting))
      {:name :oidc-providers :type :json :sensitive? true}       :sign-in-status
      {:name :jwt-shared-secret :type :string :sensitive? true}  :secret
      {:name :site-url :type :string :sensitive? true}           :secret
      {:name :site-url :type :string}                            :show
      {:name :saml-group-mappings :type :json}                   :sign-in-status
      {:name :not-a-setting :type :string}                       :withheld)))

(deftest oidc-providers-line-test
  (testing "the OIDC providers point to `sign_in_status`, and the line holds no field of a provider"
    (mt/with-premium-features #{:sso-oidc}
      (mt/with-temporary-setting-values [oidc-providers [{:key           "okta-heron"
                                                          :client-id     "client-id-heron-123"
                                                          :client-secret "client-secret-heron-456"}]]
        (is (= "- oidc-providers: saved in Metabase; `sign_in_status` reads its value"
               (plain-line :oidc-providers)))))))

;;; ------------------------------------------------------ Values ------------------------------------------------------

(deftest value-and-source-test
  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
    (testing "a saved value"
      (is (= "- site-url = \"http://localhost:3000\"; saved in Metabase"
             (plain-line :site-url))))
    (testing "an environment variable, also when the call names the setting by its environment variable"
      (mt/with-temp-env-var-value! [mb-site-url "https://metabase.example.com"]
        (is (= (str "- site-url = \"https://metabase.example.com\"; set by the environment variable MB_SITE_URL on "
                    "this node, so it cannot be changed in Admin settings")
               (plain-line :site-url)))
        (is (str/starts-with? (line (settings-out {:keys ["MB_SITE_URL"]}) "site-url") (plain-line :site-url))))))
  (testing "the environment variable of the deprecated name of a setting finds the setting"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-temp-env-var-value! [mb-remote-sync-url "https://git.example.com/acme/metabase.git"]
        (let [out (settings-out {:keys ["MB_REMOTE_SYNC_URL"]})]
          (is (str/starts-with? (line out "git-sync-url")
                                (str "- git-sync-url = \"https://git.example.com/acme/metabase.git\"; set by the "
                                     "environment variable MB_REMOTE_SYNC_URL on this node")))
          (is (not (str/includes? out "no setting reads this environment variable"))))))))

(deftest secrets-test
  (testing "a secret shows only where it comes from, also when it is not `:sensitive?`"
    (mt/with-premium-features #{:sso-jwt :embedding}
      (mt/with-temporary-setting-values [jwt-shared-secret    "0123456789abcdef0123456789abcdef"
                                         embedding-secret-key "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"]
        (let [out (settings-out {:keys ["jwt-shared-secret" "embedding-secret-key" "ldap-password"]})]
          (is (= "- jwt-shared-secret: saved in Metabase; a secret, so its value is not shown"
                 (plain-line :jwt-shared-secret)))
          (is (= "- embedding-secret-key: saved in Metabase; a secret, so its value is not shown"
                 (plain-line :embedding-secret-key)))
          (is (= "- ldap-password: no value; a secret, so its value is not shown"
                 (plain-line :ldap-password)))
          (is (not (str/includes? out "0123456789abcdef")))
          (is (not (str/includes? out "fedcba9876543210"))))))))

(deftest url-credentials-test
  (testing "a URL loses its user name, password and query string"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [notification-link-base-url "https://me:pw@metabase.example.com/base?token=abc"]
        (is (= (str "- notification-link-base-url = \"https://metabase.example.com/base?[query not shown]\"; saved "
                    "in Metabase; internal")
               (plain-line :notification-link-base-url))))))
  (testing "a password with an `@`, a `/` or a `?` does not show in part"
    (doseq [[text expected] {"https://me:p@ssw0rd@host/a.git"    "https://host/a.git"
                             "https://u:p/w@host.com/x"          "https://host.com/x"
                             "https://u:p?w@host.com/x?a=b"      "https://host.com/x?[query not shown]"
                             "https://metabase.example.com/base" "https://metabase.example.com/base"
                             "see \"https://u:pw@a.example.com\" or https://b.example.com/x"
                             "see \"https://a.example.com\" or https://b.example.com/x"}]
      (is (= expected (#'doctor.settings/without-url-credentials text)))))
  (testing "an `@` in the path or the query string removes the part of the URL before it"
    (is (= "https://acme/post" (#'doctor.settings/without-url-credentials "https://medium.com/@acme/post")))
    (is (= "https://example.com"
           (#'doctor.settings/without-url-credentials "https://host.com/a?email=me@example.com")))))

(deftest value-in-effect-test
  (testing "a value that a getter computes when nothing sets the setting"
    (is (re-find #"^- search-engine = [a-z-]+; computed; read-only$" (plain-line :search-engine))))
  (testing "a getter that computes another value than the saved one"
    (mt/with-premium-features #{:disable-password-login}
      (mt/with-temporary-setting-values [google-auth-enabled false enable-password-login false]
        (is (= (str "- enable-password-login = true; saved in Metabase; the stored value is false, but Metabase "
                    "computes the value in effect from it and from other settings")
               (plain-line :enable-password-login))))))
  (testing "a setting that the license does not allow gives its default"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-enabled true]
        (mt/with-premium-features #{}
          (is (= (str "- jwt-enabled = false; saved in Metabase; the stored value is true, but the license has no "
                      "`sso-jwt` feature, so Metabase uses the default")
                 (plain-line :jwt-enabled)))))))
  (testing "a value that is not shown and that Metabase computes"
    (is (= "- available-fonts: computed; its value is not shown; read-only" (plain-line :available-fonts))))
  (testing "an empty value is the same as an empty default"
    (mt/with-temporary-setting-values [ldap-group-mappings nil]
      (is (= "- ldap-group-mappings: the default; `sign_in_status` reads its value" (plain-line :ldap-group-mappings)))))
  (testing "a getter that computes another value than the default"
    (mt/with-premium-features #{:sso-saml :scim}
      (mt/with-temporary-setting-values [scim-enabled true]
        (is (= "- saml-user-provisioning-enabled? = false; computed, the default is true"
               (plain-line :saml-user-provisioning-enabled?))))))
  (testing "a stored text that its type reads as the value in effect is not another value"
    (mt/with-temp-env-var-value! [mb-ldap-group-sync "TRUE"]
      (is (= (str "- ldap-group-sync = true; set by the environment variable MB_LDAP_GROUP_SYNC on this node, so it "
                  "cannot be changed in Admin settings")
             (plain-line :ldap-group-sync))))))

(deftest value-on-a-connection-test
  (testing "a key that another setting holds shows as set, and the output never holds it"
    (mt/with-temporary-raw-setting-values [llm-providers (json/encode [{:key    "openai"
                                                                        :type   "openai"
                                                                        :name   "OpenAI"
                                                                        :config {:api-key "sk-heron-secret"}}])]
      (is (= "sk-heron-secret" (setting/read-setting :llm-openai-api-key)))
      (is (= "- llm-openai-api-key: set through another setting; a secret, so its value is not shown"
             (plain-line :llm-openai-api-key)))
      (let [out (settings-out {:query "openai" :only_set true})]
        (is (line out "llm-openai-api-key"))
        (is (not (str/includes? out "heron"))))))
  (testing "with no key anywhere, it has no value"
    (mt/with-temporary-raw-setting-values [llm-providers nil]
      (is (= "- llm-openai-api-key: no value; a secret, so its value is not shown"
             (plain-line :llm-openai-api-key))))))

(deftest overridden-secret-test
  (testing "a secret whose stored value the license overrides does not show the stored value"
    (mt/with-premium-features #{:sso-jwt}
      (mt/with-temporary-setting-values [jwt-shared-secret "0123456789abcdef0123456789abcdef"]
        (mt/with-premium-features #{}
          (is (= (str "- jwt-shared-secret: saved in Metabase, but the license has no `sso-jwt` feature, so Metabase "
                      "uses the default; a secret, so its value is not shown")
                 (plain-line :jwt-shared-secret))))))))

(deftest removed-setting-test
  (testing "a removed setting says so, and does not look like a fault"
    (is (= "- uploads-enabled: removed in Metabase 0.50.0, so it has no effect; internal"
           (plain-line :uploads-enabled)))))

(deftest change-flag-test
  (testing "a setting that only its environment variable changes"
    (is (= "- send-email-on-first-login-from-new-device = true; the default; env-only; internal"
           (plain-line :send-email-on-first-login-from-new-device)))
    (testing "has no flag when the variable is set, as the line then says the same"
      (mt/with-temp-env-var-value! [mb-send-email-on-first-login-from-new-device "false"]
        (is (str/ends-with? (plain-line :send-email-on-first-login-from-new-device)
                            "so it cannot be changed in Admin settings; internal")))))
  (testing "a setting that Metabase computes is not `env-only`, also when it has a default"
    (is (str/ends-with? (plain-line :slack-connect-configured) "; the default; read-only")))
  (testing "a setting that Admin settings change has no flag"
    (is (not (re-find #"env-only|read-only" (plain-line :ldap-port)))))
  (testing "the output explains each flag once, and only a flag that it has"
    (let [out (settings-out {:query "first login new device"})]
      (is (= 1 (count (re-seq #"`env-only`: " out))))
      (is (not (str/includes? out "`read-only`"))))
    (is (not (re-find #"env-only|read-only|internal" (settings-out {:keys ["ldap-port"]}))))))

(deftest internal-flag-test
  (testing "a setting that Metabase shows to nobody else has its value and the `internal` flag"
    (is (= "- search-language: no value; internal" (plain-line :search-language))))
  (testing "the output explains once what an internal setting is"
    (let [out (settings-out {:keys ["search-language" "llm-proxy-base-url"]})]
      (is (= 1 (count (re-seq #"`internal`: " out)))))))

(deftest git-sync-type-test
  (testing "the git sync type shows without a call to the git remote, so also when nothing can reach it"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-temporary-setting-values [git-sync-url  "https://git.invalid/acme/metabase.git"
                                         git-sync-type :read-write]
        (is (= "- git-sync-type = read-write; saved in Metabase"
               (plain-line :git-sync-type)))))))

(deftest withheld-and-pointer-test
  (let [out (settings-out {:keys ["custom-geojson" "saml-identity-provider-certificate"]})]
    (is (re-find #"^- custom-geojson: [^;]+; its value is not shown"
                 (line out "custom-geojson")))
    (is (re-find #"^- saml-identity-provider-certificate: [^;]+; `sign_in_status` reads its value"
                 (line out "saml-identity-provider-certificate")))))

(deftest getter-value-test
  (mt/with-temporary-setting-values [ldap-port 636
                                     site-name "Acme"]
    (let [read-setting (mt/original-fn #'setting/read-setting)]
      (mt/with-dynamic-fn-redefs [setting/read-setting (fn [setting-name]
                                                         (case setting-name
                                                           :ldap-port {:password "hunter2"}
                                                           :site-name (throw (ex-info "The getter failed" {}))
                                                           (read-setting setting-name)))]
        (testing "a setting of a plain type whose getter returns another type does not show the value"
          (is (= (str "- ldap-port: saved in Metabase, but Metabase computes the value in effect from it and from "
                      "other settings; its value is not shown")
                 (plain-line :ldap-port))))
        (testing "a setting whose getter throws says so"
          (is (= "- site-name: saved in Metabase; Metabase could not read its value"
                 (plain-line :site-name)))))))
  (testing "a long value is cut to 300 characters"
    (mt/with-temporary-setting-values [site-name (apply str (repeat 400 "a"))]
      (is (= (str "- site-name = \"" (apply str (repeat 297 "a")) "...\"; saved in Metabase")
             (plain-line :site-name))))))

;;; ------------------------------------------------------ Finding ------------------------------------------------------

(deftest query-test
  (mt/with-premium-features #{:sso-saml}
    (mt/with-temporary-setting-values [saml-attribute-email "mail"]
      (let [out (settings-out {:query "saml email"})]
        (testing "each word matches the name, the environment variable, the namespace or the description"
          (is (str/starts-with? out "The settings of this instance that match \"saml email\""))
          (is (= "- saml-attribute-email = \"mail\"; saved in Metabase. SAML attribute for the user's email address"
                 (line out "saml-attribute-email")))))))
  (testing "the settings that are set come first, also when `limit` cuts the result"
    (mt/with-temporary-setting-values [ldap-attribute-email     nil
                                       ldap-attribute-firstname nil
                                       ldap-attribute-lastname  "surname"]
      (let [setting-names (fn [out] (keep #(second (re-find #"^- ([^ :]+)" %)) (str/split-lines out)))
            all-names     (setting-names (settings-out {:query "ldap attribute"}))]
        (is (= "ldap-attribute-lastname" (first all-names)))
        (is (some #{"ldap-attribute-email"} (rest all-names)))
        (is (= ["ldap-attribute-lastname"] (setting-names (settings-out {:query "ldap attribute" :limit 1})))))))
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
      (is (str/includes? out "- \"dismissed-browse-models-banner\": a setting of each user,"))))
  (let [out (settings-out {:keys ["auto-cruft-columns" "security-center-disabled"]})]
    (testing "a setting of each database"
      (is (str/includes? out "- \"auto-cruft-columns\": a setting of each database, which this tool does not read")))
    (testing "a setting that Metabase does not list"
      (is (str/includes? out (str "- \"security-center-disabled\": a setting that Metabase does not list in its "
                                  "settings, which this tool does not read")))))
  (testing "a name with a leading `:` finds the setting"
    (let [out (settings-out {:keys [":site-name"]})]
      (is (line out "site-name"))
      (is (not (str/includes? out "\":site-name\"")))))
  (testing "a query that matches nothing says so"
    (let [out (settings-out {:query "zzqx-no-such-word"})]
      (is (str/starts-with? out "The settings of this instance that match \"zzqx-no-such-word\" (0)."))
      (is (str/includes? out "\n- none. Call again with other words, or with fewer of them.")))))
