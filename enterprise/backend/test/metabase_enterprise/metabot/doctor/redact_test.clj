(ns metabase-enterprise.metabot.doctor.redact-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase-enterprise.metabot.doctor.tools.setting-disclosure :as disclosure]
   [metabase.metabot.self :as metabot.self]
   [metabase.settings.core :as setting]
   [metabase.sso.oidc.check :as oidc.check]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.json :as json]
   [metabase.util.string :as u.str]
   [toucan2.core :as t2])
  (:import
   (java.net URLEncoder)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users))

(defn- redact
  "`text` as the function of [[redact/redactor]] for `values` gives it."
  [text values]
  ((redact/redactor values) text))

;;; ------------------------------------------------- The matching ---------------------------------------------------

(deftest ^:parallel redactor-test
  (testing "each value is replaced, ignoring case, the longest first"
    (is (= "connect to [redacted] at [redacted] failed"
           (redact "connect to SMTP.example.com at https://h.example.com/T0K failed"
                   ["smtp.example.com" "h.example.com" "https://h.example.com/T0K"]))))
  (testing "of two values with the same start, the longer one is replaced whole"
    (is (= "user [redacted] refused" (redact "user admin12345 refused" ["admin1" "admin12345"])))
    (is (= "user [redacted] refused" (redact "user admin12345 refused" ["admin12345" "admin1"]))))
  (testing "nil and blank values are skipped"
    (is (= "a b" (redact "a b" [nil "" "  "])))
    (is (= "a b" (redact "a b" nil))))
  (testing "nil is an empty text"
    (is (= "" (redact nil ["secret-value"])))))

(deftest ^:parallel redactor-email-test
  (testing "a value that looks like an email address is redacted, as a random password can hold a `@` and a `.`"
    (is (= "password [redacted] refused" (redact "password x7@k.q2 refused" ["x7@k.q2"])))))

(deftest ^:parallel redactor-short-value-test
  (testing "a short value is replaced, also in the words that hold it"
    (is (= "login [redacted] refused" (redact "login abc refused" ["abc"])))
    (is (= "[redacted] host: [redacted].gmail.com" (redact "SMTP host: smtp.gmail.com" ["smtp"]))))
  (testing "a blank value is skipped"
    (is (= "login abc refused" (redact "login abc refused" [" " ""])))))

(deftest ^:parallel redactor-one-pass-test
  (testing "a value does not match inside an earlier [redacted]"
    (is (= "login [redacted] refused" (redact "login secret-password refused" ["secret-password" "redacted"]))))
  (testing "a value is trimmed, and it also matches a part of a word"
    (is (= "[redacted]strator" (redact "administrator" [" admini "])))))

(deftest ^:parallel redactor-overlapping-values-test
  (testing "no part of a value stays when it overlaps with another value"
    (is (= "login [redacted] refused" (redact "login admin-secret-pw refused" ["admin-secret" "secret-pw"])))
    (is (= "login [redacted] refused" (redact "login abcdefghijkl refused" ["abcdefgh" "efghijkl"]))))
  (testing "a value that overlaps with itself is replaced whole"
    (is (= "key [redacted] refused" (redact "key abababababa refused" ["abababa"]))))
  (testing "two values next to each other are replaced one by one"
    (is (= "login [redacted][redacted]" (redact "login bobbieS3CRET1" ["bobbie" "s3cret1"])))))

(deftest ^:parallel redactor-non-ascii-case-test
  (testing "a match ignores the case of letters outside ASCII too"
    (is (= "login [redacted] refused" (redact "login JÖRGEN refused" ["jörgen"])))
    (is (= "login [redacted]..." (redact "login JÖRGEN-SEC..." ["jörgen-secret"])))))

(deftest ^:parallel redactor-cut-text-test
  (testing "at the end of a text cut with `...`, the start of a value is replaced"
    (is (= "connect to [redacted]..." (redact "connect to hooks.exa..." ["hooks.example.com"]))))
  (testing "a cut in the middle of a text, as error-text joins cut parts, is found too"
    (is (= "message [redacted]... Exceptions: refused"
           (redact "message hunter2-sm... Exceptions: refused" ["hunter2-smtp-password"]))))
  (testing "a start of fewer than 4 characters stays"
    (is (= "connect to hoo..." (redact "connect to hoo..." ["hooks.example.com"]))))
  (testing "a text that is not cut keeps the start of a value"
    (is (= "connect to hooks.exa" (redact "connect to hooks.exa" ["hooks.example.com"]))))
  (testing "the start of a cut URL is replaced also when its user info is a value too"
    (let [url "https://bob:hunter2pass@hooks.example.com/services/T000/B000/SECRETTOKENVALUE123456"]
      (is (= "Invalid webhook URL: [redacted]..."
             (redact (u.str/elide (str "Invalid webhook URL: " url) 80) [url "bob:hunter2pass"])))))
  (testing "a value that holds the `...` is replaced whole"
    (is (= "login [redacted]" (redact "login s3cret..." ["s3cret..."]))))
  (testing "a long value that is cut is replaced"
    (let [token (apply str (repeat 1000 "aB3+/="))]
      (is (= "token [redacted]..." (redact (str "token " (subs token 0 4000) "...") [token]))))))

(deftest ^:parallel redactor-value-forms-test
  (let [secret "pa$$ \"word\"\\ & more"]
    (testing "a value URL-encoded with `+` and with `%20` for a space is replaced"
      (let [form-encoded (URLEncoder/encode secret StandardCharsets/UTF_8)]
        (is (= "pwd=[redacted]&x=1" (redact (str "pwd=" form-encoded "&x=1") [secret])))
        (is (= "pwd=[redacted]&x=1" (redact (str "pwd=" (str/replace form-encoded "+" "%20") "&x=1") [secret])))))
    (testing "a value in a JSON string is replaced"
      (is (= "{\"message\":\"login [redacted] refused\"}"
             (redact (json/encode {:message (str "login " secret " refused")}) [secret]))))
    (testing "a value that the text of a JSON string already quotes with escapes is replaced"
      (is (= "{\"message\":\"{:password \\\"[redacted]\\\"} refused\"}"
             (redact (json/encode {:message (str (pr-str {:password secret}) " refused")}) [secret]))))
    (testing "a value with its whitespace joined, as error-text writes it, is replaced"
      (let [key "-----BEGIN KEY-----\nMIIEvQIBADANBg\n-----END KEY-----"]
        (is (= "tunnel failed: [redacted]"
               (redact (doctor.common/error-text (str "tunnel failed:\n" key)) [key])))))
    (testing "the start of a value whose lines a tool indented, before the cut of read_logs, is replaced"
      (let [key "-----BEGIN KEY-----\nMIIEvQIBADANBg\n-----END KEY-----"]
        (doseq [cut ["-----BEGIN KEY-----\n  MIIEvQ" "-----BEGIN KEY-----\n  " "-----BEGIN KEY-----\n"]]
          (testing (pr-str cut)
            (is (= "2026-12-18 ERROR m: tunnel failed:\n  [redacted]...\n  the rest of this event is cut"
                   (redact (str "2026-12-18 ERROR m: tunnel failed:\n  " cut "...\n  the rest of this event is cut")
                           [key])))))))
    (testing "a value whose lines a tool indented, as read_logs writes a message, is replaced"
      (let [key "-----BEGIN KEY-----\nMIIEvQIBADANBg\n-----END KEY-----"]
        (is (= "2026-12-18 ERROR m: tunnel failed:\n  [redacted]\n  at x.y"
               (redact (str "2026-12-18 ERROR m: tunnel failed:\n  "
                            (str/replace key "\n" "\n  ")
                            "\n  at x.y")
                       [key])))))))

(deftest ^:parallel redactor-json-output-test
  (testing "a secret in a JSON output is replaced, also where JSON escapes it"
    (is (= "{\"message\":\"login [redacted] refused\"}"
           (redact (json/encode {:message "login \"p4ssw0rd\" refused"}) ["\"p4ssw0rd\""]))))
  (testing "the output is not kept valid JSON: a secret in a number replaces only its digits"
    (is (= "{\"duration\":[redacted]7}" (redact (json/encode {:duration 1234567}) ["123456"])))))

(deftest ^:parallel redactor-embedding-token-test
  ;; join the parts, so that the token scanner of mage does not see a JWT literal
  (let [token (str/join "." ["eyJhbGciOiJIUzI1NiJ9" "eyJyZXNvdXJjZSI6eyJxdWVzdGlvbiI6MX19" "c2lnbmF0dXJl"])]
    (testing "the token in the path of a request log line is replaced, and the rest of the line stays"
      (doseq [path ["/api/embed/card/%s/query"
                    "/api/embed/dashboard/%s/dashcard/1/card/2"
                    "/api/embed/pivot/card/%s/query"
                    "/api/embed/pivot/dashboard/%s/dashcard/1/card/2"
                    "/api/embed/tiles/card/%s/1/2/3"
                    "/api/embed/tiles/dashboard/%s/dashcard/1/card/2/1/2/3"
                    "/api/preview_embed/card/%s/query"
                    "/api/preview_embed/dashboard/%s"
                    "/api/ee/content-translation/dictionary/%s"
                    "/api/ee/custom-viz-plugin/guest/%s/list"
                    "/api/ee/custom-viz-plugin/guest/%s/1/bundle"
                    "/api/preview_embed/custom-viz-plugin/%s/list"]]
        (is (= (str "GET " (format path "[redacted]") " 202 [ASYNC: completed] 12.3 ms (4 DB calls)")
               (redact (str "GET " (format path token) " 202 [ASYNC: completed] 12.3 ms (4 DB calls)") nil))
            path)))
    (testing "a token before a query string is replaced"
      (is (= "GET /api/embed/card/[redacted]?parameters=x" (redact (str "GET /api/embed/card/" token "?parameters=x")
                                                                   nil))))
    (testing "other paths are not changed"
      (is (= "GET /api/card/12/query 202" (redact "GET /api/card/12/query 202" nil)))
      (is (= "GET /api/embed/card 404" (redact "GET /api/embed/card 404" nil))))))

(deftest ^:parallel redactor-public-link-test
  (testing "the UUID of a public link in the path of a request log line is replaced, and the rest of the line stays"
    (let [uuid (str (random-uuid))]
      (doseq [path ["/api/public/card/%s"
                    "/api/public/card/%s/query/csv?parameters=x"
                    "/api/public/dashboard/%s/dashcard/1/card/2"
                    "/api/public/document/%s/card/2"
                    "/api/public/action/%s/execute"
                    "/api/public/pivot/card/%s/query"
                    "/api/public/pivot/dashboard/%s/dashcard/1/card/2"
                    "/api/public/tiles/card/%s/1/2/3"
                    "/api/public/tiles/dashboard/%s/dashcard/1/card/2/1/2/3"]]
        (is (= (str "GET " (format path "[redacted]") " 202 12.3 ms")
               (redact (str "GET " (format path uuid) " 202 12.3 ms") nil))
            path))))
  (testing "a public path with no UUID is not changed"
    (is (= "GET /api/public/oembed 200" (redact "GET /api/public/oembed 200" nil)))))

(deftest ^:parallel redactor-real-error-texts-test
  (testing "the Snowflake error for a JDBC URL that does not parse quotes the passphrase form-encoded"
    (let [passphrase "my key pass&1"
          url        (str "jdbc:snowflake://acct.snowflakecomputing.com?user=svc&private_key_file=%2Ftmp%2Fk.p8"
                          "&db=ANALYTICS&private_key_pwd=" (URLEncoder/encode passphrase StandardCharsets/UTF_8)
                          "&queryTimeout=0 &role=X")
          out        (redact (doctor.common/error-text (str "Invalid Connect String: " url)) [passphrase])]
      (is (str/includes? out "private_key_pwd=[redacted]&queryTimeout=0"))
      (is (not (str/includes? out "my+key")))))
  (testing "the Presto error with Kerberos and no SSL quotes all details"
    (let [out (redact (str "Authentication using Kerberos requires SSL to be enabled: {host=presto.example.com, "
                           "user=analyst, password=pr3sto-pass, SSLKeyStorePassword=keystore-pw}")
                      ["pr3sto-pass" "keystore-pw"])]
      (is (= (str "Authentication using Kerberos requires SSL to be enabled: {host=presto.example.com, "
                  "user=analyst, password=[redacted], SSLKeyStorePassword=[redacted]}")
             out)))))

;;; ------------------------------------------------- The secrets ----------------------------------------------------

(def ^:private slack-token
  ;; Built from two parts: a whole token-shaped literal makes GitHub push protection refuse the commit.
  (str "xoxb-" "1234567890-secret"))

(deftest secret-values-test
  (mt/with-temporary-setting-values [email-smtp-host     "smtp.example.com"
                                     email-smtp-username "mailer-user"
                                     email-smtp-password "hunter2-smtp"
                                     slack-app-token     slack-token
                                     site-name           "Toucan Co"]
    (mt/with-temp [:model/Database _ {:engine  :postgres
                                      :details {:host "pg.example.com" :password "pg-secret-password"}}
                   :model/Channel  _ {:name    "Heron hook"
                                      :type    :channel/http
                                      :details {:url         "https://u:pw@hooks.example.com/T0K3N?key=abc"
                                                :auth-method "header"
                                                :auth-info   {"Authorization" "Bearer s3cret"}}}]
      (let [values (set (redact/secret-values))]
        (testing "the stored secrets of databases, settings and webhooks are in the values"
          (doseq [secret ["pg-secret-password" "hunter2-smtp" "Bearer s3cret"
                          "https://u:pw@hooks.example.com/T0K3N?key=abc" "u:pw"]]
            (is (contains? values secret) secret)))
        (testing "the Slack app token is in the values as it is stored, not as its getter masks it"
          (is (contains? values slack-token)))
        (testing "values that are not secrets are not in the values"
          (is (not-any? #{"smtp.example.com" "mailer-user" "pg.example.com" "Toucan Co"} values))))
      (testing "the instance redactor replaces them in a log line, and keeps the user name and an email address"
        (is (= (str "535 auth failed for mailer-user with [redacted] at smtp.example.com; "
                    "db password [redacted] refused; token [redacted]; admin rasta@metabase.com")
               ((redact/instance-redactor)
                (str "535 auth failed for mailer-user with hunter2-smtp at smtp.example.com; "
                     "db password pg-secret-password refused; token " slack-token "; "
                     "admin rasta@metabase.com"))))))))

(deftest secret-values-workspace-test
  (testing "the password of the isolated user of a workspace database is in the values, and its user name is not"
    (mt/with-temp [:model/Workspace         {ws-id :id} {}
                   :model/Database          {db-id :id} {}
                   :model/WorkspaceDatabase _           {:workspace_id     ws-id
                                                         :database_id      db-id
                                                         :database_details {:user     "mb_isolation_ws_user"
                                                                            :password "ws-isolation-pa55"}}]
      (let [values (set (redact/secret-values))]
        (is (contains? values "ws-isolation-pa55"))
        (is (not (contains? values "mb_isolation_ws_user")))))))

(deftest secret-values-user-name-test
  (testing "an SMTP user name is not a secret, also when the settings tool does not show it"
    (mt/with-premium-features #{:cloud-custom-smtp}
      (mt/with-temporary-setting-values [email-smtp-username          "apikey"
                                         email-smtp-username-override "cloud-mailer@example.com"]
        (is (= :secret (disclosure/disclosure (:email-smtp-username @setting/registered-settings))))
        (let [values (set (redact/secret-values))]
          (is (not (contains? values "apikey")))
          (is (not (contains? values "cloud-mailer@example.com"))))))))

(deftest secret-values-email-test
  (testing "a password that looks like an email address is a secret"
    (mt/with-temporary-setting-values [email-smtp-password "pa55@word.io"]
      (mt/with-temp [:model/Database _ {:engine :postgres :details {:password "db@pa55.word"}}]
        (let [values (set (redact/secret-values))]
          (is (contains? values "pa55@word.io"))
          (is (contains? values "db@pa55.word")))))))

(deftest secret-values-no-init-test
  (testing "a secret setting with no value is not made by its :init when the doctor reads the secrets"
    (mt/with-temporary-setting-values [mfa-challenge-signing-key nil]
      (redact/secret-values)
      (is (nil? (setting/db-stored-value :mfa-challenge-signing-key))))))

(setting/defsetting doctor-redact-test-default-secret
  "A secret setting with a default, for [[secret-values-default-test]]."
  :sensitive? true
  :visibility :internal
  :export?    false
  :default    "default-secret-1")

(deftest secret-values-default-test
  (testing "the :default of a secret setting is not a secret: it is in the source code"
    (is (= :default (setting/get-raw-value-source :doctor-redact-test-default-secret)))
    (is (not (contains? (set (redact/secret-values)) "default-secret-1"))))
  (testing "a value that the instance stores is a secret"
    ;; the raw form restores the absence of the row: the other form stores the default when it restores it
    (mt/with-temporary-raw-setting-values [doctor-redact-test-default-secret "stored-secret-1"]
      (is (contains? (set (redact/secret-values)) "stored-secret-1")))))

(deftest secret-values-env-test
  (testing "the value of a secret setting from an environment variable is a secret"
    (mt/with-temporary-raw-setting-values [email-smtp-password nil]
      (mt/with-temp-env-var-value! [mb-email-smtp-password "env-smtp-pa55"]
        (is (= :env (setting/get-raw-value-source :email-smtp-password)))
        (is (contains? (set (redact/secret-values)) "env-smtp-pa55")))))
  (testing "the stored value that an environment variable overrides is a secret too"
    (mt/with-temporary-raw-setting-values [email-smtp-password "stored-smtp-pa55"]
      (mt/with-temp-env-var-value! [mb-email-smtp-password "env-smtp-pa55"]
        (is (set/subset? #{"env-smtp-pa55" "stored-smtp-pa55"} (set (redact/secret-values)))))))
  (testing "the secrets inside a JSON setting are read from the environment variable and from the stored value"
    (let [llm-json  #(json/encode [{:key "a" :type "anthropic" :name "A" :config {:api-key %}}])
          oidc-json #(json/encode [{:key "o" :client-id "doctor-client-id" :client-secret %}])]
      (mt/with-temporary-raw-setting-values [llm-providers  (llm-json "stored-llm-key")
                                             oidc-providers (oidc-json "stored-oidc-secret")]
        (mt/with-temp-env-var-value! [mb-llm-providers  (llm-json "env-llm-key")
                                      mb-oidc-providers (oidc-json "env-oidc-secret")]
          (is (set/subset? #{"env-llm-key" "stored-llm-key" "env-oidc-secret" "stored-oidc-secret"}
                           (set (redact/secret-values)))))
        (testing "an environment variable that is not valid JSON does not hide the stored secrets"
          (mt/with-temp-env-var-value! [mb-llm-providers "[not json"]
            (is (contains? (set (redact/secret-values)) "stored-llm-key"))))))))

(deftest json-setting-secrets-complete-test
  (testing "each sensitive or secret JSON setting has a function that gives the secrets inside it"
    (is (= #{}
           (set/difference (set (for [setting (vals @setting/registered-settings)
                                      :when   (and (= :json (:type setting))
                                                   (or (:sensitive? setting)
                                                       (= :secret (disclosure/disclosure setting))))]
                                  (:name setting)))
                           (set (keys @#'redact/json-setting-secrets)))))))

(deftest secret-values-json-document-test
  (testing "the raw value of a JSON setting is not a secret, so `[]` does not show as [redacted]"
    (mt/with-temporary-raw-setting-values [llm-providers "[]"]
      (is (= :database (setting/get-raw-value-source :llm-providers)))
      (is (not (contains? (set (redact/secret-values)) "[]"))))))

(deftest secret-values-llm-providers-test
  (testing "the secret fields of an LLM provider connection that the provider API saves are secrets"
    (mt/with-dynamic-fn-redefs [metabot.self/list-models (constantly {:models [{:id "claude-sonnet-4-6"}]})]
      (mt/with-temporary-raw-setting-values [llm-providers nil llm-metabot-provider nil]
        (mt/user-http-request :crowberto :post 200 "llm/providers"
                              {:type "anthropic" :key "doctor-anthropic" :config {:api-key "sk-ant-doctor-key"}})
        (let [values (set (redact/secret-values))]
          (is (contains? values "sk-ant-doctor-key"))
          (testing "a field that is not secret is not"
            (is (not (contains? values "doctor-anthropic")))))))))

(deftest secret-values-oidc-providers-test
  (testing "the client secret of an OIDC provider that the SSO API saves is a secret"
    (mt/with-premium-features #{:sso-oidc}
      (mt/with-dynamic-fn-redefs [oidc.check/check-oidc-configuration (constantly {:ok true})]
        (mt/with-temporary-raw-setting-values [oidc-providers nil]
          (mt/user-http-request :crowberto :post 200 "ee/sso/oidc"
                                {:key           "doctor-okta"
                                 :login-prompt  "Doctor Okta"
                                 :issuer-uri    "https://doctor.okta.example.com"
                                 :client-id     "doctor-client-id"
                                 :client-secret "doctor-client-secret"})
          (let [values (set (redact/secret-values))]
            (is (contains? values "doctor-client-secret"))
            (testing "a field that is not secret is not"
              (is (not (contains? values "doctor-client-id"))))
            (testing "the secret stays a secret when the instance loses the feature"
              (mt/with-premium-features #{}
                (is (contains? (set (redact/secret-values)) "doctor-client-secret"))))))))))

(deftest tool-output-redacts-test
  (testing "tool-output redacts the whole text with the instance redactor"
    (mt/with-temporary-setting-values [email-smtp-password "hunter2-smtp"]
      (is (= {:output "login [redacted] refused"} (doctor.common/tool-output "login hunter2-smtp refused")))))
  (testing "tool-output uses the redactor that a tool gives"
    (is (= {:output "LOGIN"} (doctor.common/tool-output u/upper-case-en "login")))))

(deftest secret-values-notification-test
  (testing "the SMTP passwords, also that of the Cloud SMTP server, and the URL, user info and auth values of webhooks"
    (mt/with-premium-features #{:cloud-custom-smtp}
      (mt/with-temporary-setting-values [email-smtp-username          "smtp-us3r"
                                         email-smtp-password          "smtp-pa55"
                                         email-smtp-username-override "cloud-us3r"
                                         email-smtp-password-override "cloud-pa55"]
        (mt/with-temp [:model/Channel _ {:name    "Heron hook"
                                         :type    :channel/http
                                         :details {:url         "https://u:p%40ss@hooks.example.com/T0K3N"
                                                   :auth-method "query-param"
                                                   :auth-info   {"creds" {"api_key" "n3sted key"}}}}
                       :model/Channel _ {:name    "Egret hook"
                                         :type    :channel/http
                                         :details {:url         "http://e:gr%40et@alert_receiver:9000/hook"
                                                   :auth-method "header"
                                                   :auth-info   {"token" 987654321
                                                                 "keys"  ["l1st-s3cret" nil]
                                                                 "on"    true}}}
                       :model/Channel _ {:name    "Ibis hook"
                                         :type    :channel/http
                                         :details {:url "http://u:p%zz@ibis.example.com" :auth-method "none"}}]
          (let [values (set (redact/secret-values))]
            (is (set/subset? #{"smtp-pa55" "cloud-pa55"
                               "https://u:p%40ss@hooks.example.com/T0K3N" "u:p%40ss" "u:p@ss" "n3sted key"
                               "http://e:gr%40et@alert_receiver:9000/hook" "e:gr%40et" "e:gr@et"
                               "987654321" "l1st-s3cret"
                               "http://u:p%zz@ibis.example.com"}
                             values))
            (testing "the host of a webhook is not a secret"
              (is (not-any? #{"hooks.example.com" "alert_receiver"} values)))
            (testing "a value that the send puts URL-encoded in a query param is redacted in that form"
              (is (= "GET /hook?api_key=[redacted] refused"
                     ((redact/redactor (vec values)) "GET /hook?api_key=n3sted+key refused"))))))))))

(deftest ^:parallel url-origin-test
  (are [url expected] (= expected (redact/url-origin url))
    "https://hooks.example.com/a/b?c=d" "https://hooks.example.com"
    "http://u:p@10.0.0.1:8080/x"        "http://10.0.0.1:8080"
    "http://alert_receiver:9000/hook"    "http://alert_receiver:9000"
    "not a url"                          nil
    "http://bad host/x"                  nil
    "http:///no-host"                    nil
    nil                                  nil))

(deftest secret-values-webhook-origin-test
  (testing "a webhook URL that is only a scheme, a host and a port is not a secret: notification_channels shows it"
    (mt/with-temp [:model/Channel _ {:name "Root hook" :type :channel/http
                                     :details {:url "https://Root.example.com" :auth-method "none"}}
                   :model/Channel _ {:name "Port hook" :type :channel/http
                                     :details {:url "https://port.example.com:8443/" :auth-method "none"}}
                   :model/Channel _ {:name "Path hook" :type :channel/http
                                     :details {:url "https://path.example.com/T0K3N" :auth-method "none"}}
                   :model/Channel _ {:name "Query hook" :type :channel/http
                                     :details {:url "https://query.example.com?key=abc" :auth-method "none"}}]
      (let [values (set (redact/secret-values))]
        (is (not-any? #{"https://Root.example.com" "https://port.example.com:8443/"} values))
        (is (set/subset? #{"https://path.example.com/T0K3N" "https://query.example.com?key=abc"} values))))))

(deftest secret-values-unreadable-channel-test
  (testing "a webhook whose details do not decrypt is left out, and the other webhooks are read"
    (mt/with-temp [:model/Channel _ {:name "Good hook" :type :channel/http
                                     :details {:url "https://good.example.com/T0K3N-good" :auth-method "none"}}
                   :model/Channel {bad-id :id} {:name "Bad hook" :type :channel/http
                                                :details {:url "https://bad.example.com/T0K3N-bad" :auth-method "none"}}]
      ;; a stored value that no read has cached yet, which the decrypt refuses, as it refuses a value that is not
      ;; encrypted with the key of the instance; the test instance has no key, so the other values are plain JSON
      (let [bad-details (str "not encrypted " (random-uuid))]
        (t2/update! (t2/table-name :model/Channel) :id bad-id {:details bad-details})
        (mt/with-dynamic-fn-redefs [encryption/maybe-decrypt (fn [v & _]
                                                               (if (= bad-details v)
                                                                 (throw (ex-info "Expected an encrypted value" {}))
                                                                 v))]
          (mt/with-log-messages-for-level [messages :warn]
            (let [values (set (redact/secret-values))]
              (is (contains? values "https://good.example.com/T0K3N-good"))
              (is (not-any? #(str/includes? % "bad.example.com") values)))
            (testing "the read logs no warning, as each doctor tool call reads the rows again"
              (is (empty? (messages))))))))))
