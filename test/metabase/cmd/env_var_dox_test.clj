(ns metabase.cmd.env-var-dox-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.cmd.env-var-dox :as sut]
   [metabase.settings.core :as setting]))

(def ^:private ns-set (sut/get-settings #{"metabase.system.settings"}))

(deftest ^:parallel test-format-prefix
  (testing "format-prefix handles deprecated variables."
    (let [normal-var {:name :test-setting}
          deprecated-var {:name :old-setting :deprecated true}
          deprecated-with-msg-var {:name :very-old-setting :deprecated "Since v0.53"}]
      (is (= "MB_TEST_SETTING" (#'sut/format-prefix normal-var)))
      (is (= "MB_OLD_SETTING [DEPRECATED]" (#'sut/format-prefix deprecated-var)))
      (is (= "MB_VERY_OLD_SETTING [DEPRECATED]" (#'sut/format-prefix deprecated-with-msg-var))))))

(deftest ^:parallel test-format-deprecated
  (testing "format-deprecated correctly formats deprecation messages"
    (let [not-deprecated-var {:munged-name "current-setting"}
          deprecated-var {:munged-name "old-setting" :deprecated true}
          deprecated-with-msg-var {:munged-name "very-old-setting" :deprecated "Since v0.53"}]
      (is (nil? (#'sut/format-deprecated not-deprecated-var)))
      (is (= "> DEPRECATED" (#'sut/format-deprecated deprecated-var)))
      (is (= "> DEPRECATED: Since v0.53" (#'sut/format-deprecated deprecated-with-msg-var))))))

(def ^:private settings-filtered
  (filter #(#{:active-users-count ;; active-users-count should be excluded
              :aggregated-query-row-limit
              :admin-email}
            (:name %))
          ns-set))

(def ^:private admin-email-docs
  "### `MB_ADMIN_EMAIL`\n\n- Type: string\n- Default: `null`\n- [Configuration file name](./config-file.md): `admin-email`\n\nThe email address users should be referred to if they encounter a problem.")

(def ^:private aggregated-query-row-limit-docs
  "### `MB_AGGREGATED_QUERY_ROW_LIMIT`\n\n- Type: integer\n- Default: `10000`\n- [Exported as](../installation-and-operation/serialization.md): `aggregated-query-row-limit`.\n- [Configuration file name](./config-file.md): `aggregated-query-row-limit`\n\nMaximum number of rows to return for aggregated queries via the API.\n\nMust be less than 1048575. See also MB_UNAGGREGATED_QUERY_ROW_LIMIT.")

(def ^:private expected-docs
  (str/join "\n\n"
            [admin-email-docs
             aggregated-query-row-limit-docs]))

(deftest ^:parallel test-format-default
  (testing "format-default correctly handles conversion of defaults to strings"
    (let [keyword-default-var {:default :some-keyword}
          string-default-var {:default "some-string"}
          nil-default-var {:default nil}
          false-default-var {:default false}
          number-default-var {:default 42}]
      (is (= "Default: `some-keyword`" (#'sut/format-default keyword-default-var)))
      (is (= "Default: `some-string`" (#'sut/format-default string-default-var)))
      (is (= "Default: `null`" (#'sut/format-default nil-default-var)))
      (is (= "Default: `false`" (#'sut/format-default false-default-var)))
      (is (= "Default: `42`" (#'sut/format-default number-default-var))))))

(deftest ^:parallel test-env-var-docs
  (testing "Environment docs are formatted as expected."
    (let [generated-docs (sut/format-env-var-docs settings-filtered)]
      (is (= expected-docs
             (str/join "\n\n" generated-docs))))))

(deftest ^:parallel format-doc-test
  (testing "format-doc handles different doc values correctly"
    (testing "returns string doc values"
      (is (= "This is documentation"
             (#'sut/format-doc {:doc "This is documentation"}))))
    (testing "returns nil for false doc values (not a string)"
      (is (nil? (#'sut/format-doc {:doc false}))))
    (testing "returns nil for true doc values (not a string)"
      (is (nil? (#'sut/format-doc {:doc true}))))
    (testing "returns nil for nil doc values"
      (is (nil? (#'sut/format-doc {:doc nil}))))
    (testing "returns nil when doc key is missing"
      (is (nil? (#'sut/format-doc {}))))))

(deftest ^:parallel settable-in-config-file?-test
  (testing "Read-only settings can't be set in a config file"
    (is (false? (sut/settable-in-config-file? {:setter :none}))))
  (testing "Settings with a setter can"
    (is (true? (sut/settable-in-config-file? {:setter (fn [_])})))
    (is (true? (sut/settable-in-config-file? {})))))

(def ^:private env-var-only-note
  "Environment variable only: you can't set this in the Admin settings or in a [configuration file](./config-file.md).")

(deftest ^:parallel format-config-name-test
  (testing "Read-only settings are flagged as environment-variable-only, whatever their visibility"
    (is (= env-var-only-note
           (#'sut/format-config-name {:name :show-google-sheets-integration
                                      :munged-name "show-google-sheets-integration"
                                      :setter :none
                                      :visibility :public})))
    (testing "including internal ones, which otherwise get no line at all"
      (is (= env-var-only-note
             (#'sut/format-config-name {:name :audit-max-retention-days
                                        :munged-name "audit-max-retention-days"
                                        :setter :none
                                        :visibility :internal})))))
  (testing "Internal settings with a setter get no config file line"
    (is (nil? (#'sut/format-config-name {:name :internal-setting
                                         :munged-name "internal-setting"
                                         :visibility :internal}))))
  (testing "Settable, non-internal settings get their config file name"
    (is (= "[Configuration file name](./config-file.md): `admin-email`"
           (#'sut/format-config-name {:name :admin-email
                                      :munged-name "admin-email"
                                      :visibility :authenticated}))))
  (testing "A setting whose name ends in `?` keeps the `?` in its config file name"
    (is (= "[Configuration file name](./config-file.md): `bcc-enabled?`"
           (#'sut/format-config-name {:name :bcc-enabled?
                                      :munged-name "bcc-enabled"
                                      :visibility :public})))))

(deftest ^:parallel question-mark-setting-names-test
  (let [setting {:name :metabot-enabled?
                 :munged-name "metabot-enabled"
                 :export? true
                 :visibility :public}]
    (testing "The config file and serialization use the real setting name, with its `?`"
      (is (= "metabot-enabled?" (sut/config-file-name setting)))
      (is (= "[Exported as](../installation-and-operation/serialization.md): `metabot-enabled?`."
             (#'sut/format-export setting))))
    (testing "The environment variable can't contain `?`, so it drops it"
      (is (= "MB_METABOT_ENABLED" (#'sut/format-prefix setting))))))

(deftest ^:parallel format-env-var-entry-with-false-doc-test
  (testing "format-env-var-entry doesn't crash when env-var has :doc false"
    (let [env-var-with-false-doc {:name :test-setting
                                  :munged-name "test-setting"
                                  :type :string
                                  :default "default-value"
                                  :description (constantly "Test description")
                                  :doc false
                                  :visibility :public}]
      (is (string? (#'sut/format-env-var-entry env-var-with-false-doc)))
      (is (str/includes? (#'sut/format-env-var-entry env-var-with-false-doc) "MB_TEST_SETTING")))))

(deftest ^:parallel env-var-docs-exclude-settings-that-ignore-env-vars-test
  (let [setting {:name :metabot-chat-system-prompt
                 :munged-name "metabot-chat-system-prompt"
                 :type :string
                 :default ""
                 :description (constantly "Custom instructions appended to Metabot's system prompt.")
                 :visibility :admin}]
    (testing "A setting that ignores its environment variable gets no entry in the env var docs"
      (is (empty? (sut/format-env-var-docs [(assoc setting :can-read-from-env? false)]))))
    (testing "and a setting that reads its environment variable gets one"
      (is (= 1 (count (sut/format-env-var-docs [setting])))))))

(deftest ^:parallel format-export-test
  (let [setting {:name :test-setting, :export? true, :visibility :admin}]
    (is (= "[Exported as](../installation-and-operation/serialization.md): `test-setting`."
           (#'sut/format-export setting)))
    (testing "the docs don't list a setting as exported when an export can't contain it"
      (are [options] (nil? (#'sut/format-export (merge setting options)))
        {:export? false}
        {:visibility :internal}
        {:database-local :only}))))

(deftest exported-settings-are-exportable-test
  (testing "a setting marked :export? true is one that an export can contain"
    ;; tests define settings that break this on purpose
    (is (= {}
           (into {}
                 (for [{setting-name :name, :keys [export? namespace]} (sut/get-settings #(re-matches #"metabase.*\.settings" %))
                       :when (and export? (not (str/ends-with? (str namespace) "-test")))
                       :let  [reason (setting/unexportable-reason setting-name)]
                       :when reason]
                   [setting-name reason]))))))
