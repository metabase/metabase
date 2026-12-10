(ns metabase-enterprise.advanced-config.file.settings-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.advanced-config.file :as advanced-config.file]
   [metabase.core.config-from-file :as config-from-file]
   [metabase.premium-features.settings :as premium-features.settings]
   [metabase.premium-features.test-util :as premium-features.tu]
   [metabase.premium-features.token-check :as token-check]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]))

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each (fn [thunk]
                      (binding [advanced-config.file/*supported-versions* {:min 1, :max 1}]
                        (mt/with-premium-features #{:config-text-file}
                          (thunk)))))

(defsetting config-from-file-settings-test-setting
  "Internal test setting."
  :visibility :internal
  :encryption :no)

(defsetting config-from-file-feature-gated-test-setting
  "Internal test setting gated behind a premium feature."
  :visibility :internal
  :encryption :no
  :feature    :test-config-ordering-feature)

(deftest settings-applied-token-first-test
  (testing "premium-embedding-token is applied before other settings, regardless of file order (UXW-3782)"
    ;; Simulate a token that, once set, unlocks `:test-config-ordering-feature`. We stub the token setter so we don't
    ;; hit the MetaStore, and make the feature set reflect whether the token has been applied yet.
    (mt/with-dynamic-fn-redefs [token-check/-set-premium-embedding-token!
                                #(setting/set-value-of-type! :string :premium-embedding-token %)]
      (binding [token-check/*token-features* (fn []
                                               (cond-> #{"config-text-file"}
                                                 (premium-features.settings/premium-embedding-token)
                                                 (conj "test-config-ordering-feature")))]
        ;; Inside the stubbed setter, so the original token is restored through the stub too.
        (mt/with-temporary-setting-values [premium-embedding-token                     nil
                                           config-from-file-feature-gated-test-setting nil]
          (testing "feature-gated setting listed BEFORE the token still succeeds"
            (advanced-config.file/initialize!
             {:version 1
              ;; array-map preserves insertion order: gated setting first, token second
              ;; The YAML reader preserves order similarly, so this is a good test without needing a real file.
              :config  {:settings (array-map
                                   :config-from-file-feature-gated-test-setting "yes"
                                   :premium-embedding-token                     (premium-features.tu/random-token))}})
            (is (= "yes"
                   (config-from-file-feature-gated-test-setting)))))))))

(deftest settings-test
  (testing "Should be able to set settings with config-from-file"
    (config-from-file-settings-test-setting! nil)
    (testing "happy path"
      (advanced-config.file/initialize!
       {:version 1
        :config  {:settings {:config-from-file-settings-test-setting "wow"}}})
      (is (= "wow"
             (config-from-file-settings-test-setting))))
    (testing "Wrong value type should throw an error."
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Invalid input: .*"
           (advanced-config.file/initialize!
            {:version 1
             :config  {:settings {:config-from-file-settings-test-setting 1000}}})))
      (testing "value should not have been updated"
        (is (= "wow"
               (config-from-file-settings-test-setting)))))
    (testing "Invalid Setting (does not exist) should log a warning and continue."
      (mt/with-log-messages-for-level [messages [metabase-enterprise.advanced-config.file.settings :warn]]
        (is (= :ok
               (advanced-config.file/initialize!
                {:version 1
                 :config  {:settings {:config-from-file-settings-test-setting-FAKE 1000}}})))
        (is (=? [{:level :warn, :message (u/colorize :yellow "Ignoring unknown setting in config: config-from-file-settings-test-setting-FAKE.")}]
                (messages)))))
    (testing "A Setting that was removed should log that it was removed and continue."
      (mt/with-log-messages-for-level [messages [metabase-enterprise.advanced-config.file.settings :warn]]
        (is (= :ok
               (advanced-config.file/initialize!
                {:version 1
                 :config  {:settings {:metabot-enabled                        true
                                      :config-from-file-settings-test-setting "after a removed one"}}})))
        (is (=? [{:level :warn, :message (u/colorize :yellow "Ignoring setting in config: Setting metabot-enabled was removed.")}]
                (messages)))
        (is (= "after a removed one"
               (config-from-file-settings-test-setting)))))))

(defsetting config-from-file-renamed-test-setting
  "Internal test setting with a deprecated name."
  :visibility      :internal
  :encryption      :no
  :deprecated-name :config-from-file-old-name-test-setting)

(deftest deprecated-setting-name-test
  (mt/with-temporary-setting-values [config-from-file-renamed-test-setting nil]
    (testing "a setting given under its deprecated name is applied"
      (is (= :ok
             (advanced-config.file/initialize!
              {:version 1
               :config  {:settings {:config-from-file-old-name-test-setting "old"}}})))
      (is (= "old" (config-from-file-renamed-test-setting))))
    (testing "the current name wins over the deprecated name, in either order"
      (doseq [settings [{:config-from-file-old-name-test-setting "old"
                         :config-from-file-renamed-test-setting  "current"}
                        {:config-from-file-renamed-test-setting  "current"
                         :config-from-file-old-name-test-setting "old"}]]
        (setting/set! :config-from-file-renamed-test-setting nil)
        (advanced-config.file/initialize! {:version 1, :config {:settings settings}})
        (is (= "current" (config-from-file-renamed-test-setting)))))))

(deftest stub-setting-test
  (testing "A config file that sets a stub Setting stores nothing for it, and its other Settings are applied"
    ;; `agent-api-enabled?` is a stub with no effect since 0.66.0. A config file written for 0.65 can have it.
    (mt/with-temporary-setting-values [config-from-file-settings-test-setting nil]
      (mt/with-log-messages-for-level [messages [metabase.agent-api.settings :warn]]
        (is (= :ok
               (advanced-config.file/initialize!
                {:version 1
                 :config  {:settings {:agent-api-enabled?                     true
                                      :config-from-file-settings-test-setting "applied"}}})))
        (testing "the setter of the stub logs what to use"
          (is (=? [{:level   :warn
                    :message #"agent-api-enabled\? has been removed.*"}]
                  (messages))))
        (is (nil? (setting/db-stored-value :agent-api-enabled?)))
        (is (= "applied"
               (config-from-file-settings-test-setting)))))))

(deftest boot-initialize-test
  (testing "The OSS boot hook applies the config file from disk, with `{{env VAR}}` templates expanded"
    (mt/with-temp-file [filename "boot-config-file.yml"]
      (spit filename (str "version: 1\n"
                          "config:\n"
                          "  settings:\n"
                          "    config-from-file-settings-test-setting: '{{env config-from-file-boot-test-value}}'\n"))
      (mt/with-temporary-setting-values [config-from-file-settings-test-setting nil]
        (binding [advanced-config.file/*env* (assoc @#'advanced-config.file/*env*
                                                    :mb-config-file-path             filename
                                                    :config-from-file-boot-test-value "from-env")]
          (config-from-file/boot-initialize!)
          (is (= "from-env"
                 (config-from-file-settings-test-setting))))))))
