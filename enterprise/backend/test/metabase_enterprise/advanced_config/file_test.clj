(ns metabase-enterprise.advanced-config.file-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [environ.core]
   [metabase-enterprise.advanced-config.file :as advanced-config.file]
   [metabase-enterprise.advanced-config.file.interface :as advanced-config.file.i]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.match :as match]
   [metabase.util.yaml :as yaml]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (binding [advanced-config.file/*supported-versions* {:min 1.0, :max 1.999}]
                        (mt/with-premium-features #{:config-text-file}
                          (thunk)))))

(defn- re-quote [^String s]
  (re-pattern (java.util.regex.Pattern/quote s)))

(def ^:private mock-yaml
  {:version 1
   :config  {:settings {:my-setting "abc123"}}})

(deftest config-test
  (testing "Specify a custom path and read from YAML"
    (mt/with-temp-file [filename "temp-config-file.yml"]
      (spit filename (yaml/generate-string mock-yaml))
      (binding [advanced-config.file/*env* (assoc @#'advanced-config.file/*env* :mb-config-file-path filename)]
        (is (= mock-yaml
               (#'advanced-config.file/config-from-disk)))))))

(deftest ^:parallel blank-config-file-path-test
  (testing "A blank MB_CONFIG_FILE_PATH counts as unset (on JDK 25+ the empty path 'exists' as the current directory)"
    (doseq [blank ["" "   "]]
      (binding [advanced-config.file/*env* (assoc @#'advanced-config.file/*env* :mb-config-file-path blank)]
        (is (nil? (#'advanced-config.file/path)))))))

(deftest ^:parallel validate-config-test
  (testing "Config should throw an error"
    (testing "if it is not a map"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           (re-quote "failed: map?")
           (#'advanced-config.file/config [1 2 3 4]))))
    (testing "if version"
      (testing "is not included"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             (re-quote "failed: (contains? % :version)")
             (#'advanced-config.file/config {:config {:settings {}}}))))
      (testing "is unsupported"
        (testing "because it is too old"
          (binding [advanced-config.file/*supported-versions* {:min 2.0, :max 3.0}]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 (re-quote "failed: supported-version?")
                 (#'advanced-config.file/config {:version 1.0, :config {}})))))
        (testing "because it is too new"
          (binding [advanced-config.file/*supported-versions* {:min 2.0, :max 3.0}]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 (re-quote "failed: supported-version?")
                 (#'advanced-config.file/config {:version 4.0, :config {}})))))))))

(defn- mock-config-with-setting [s]
  {:version 1.0, :config {:settings {:my-setting s}}})

(deftest ^:parallel expand-template-forms-test
  (testing "Ignore single curly brackets, or brackets with spaces between them"
    (are [s] (= (mock-config-with-setting s)
                (#'advanced-config.file/config (mock-config-with-setting s) {:expand-templates? true}))
      "{}}"
      "{}}"
      "{ {}}")))

(deftest ^:parallel literal-value-test
  (testing "Can specify literal values with {{{'s"
    (are [input output] (= (mock-config-with-setting output)
                           (#'advanced-config.file/config (mock-config-with-setting input) {:expand-templates? true}))
      "{{{asdf}}}" "asdf"
      "{{{ asdf }}}" "asdf"
      "{{{ {{ asdf }}  }}}" "{{ asdf }}"
      "{{{ {{ asdf }}}" "{{ asdf")))

(deftest ^:parallel expand-template-forms-test-2
  (testing "Invalid template forms"
    (are [template error-pattern] (thrown-with-msg?
                                   clojure.lang.ExceptionInfo
                                   error-pattern
                                   (#'advanced-config.file/config (mock-config-with-setting template) {:expand-templates? true}))
      ;; {{ without a corresponding }}
      "{{}"                        (re-quote "Invalid query: found '[[' or '{{' with no matching ']]' or '}}'")
      "{{} }"                      (re-quote "Invalid query: found '[[' or '{{' with no matching ']]' or '}}'")
      ;; raw token, not a list
      "{{CONFIG_FILE_BIRD_NAME}}"  (re-quote "CONFIG_FILE_BIRD_NAME - failed: valid-template-type?")
      ;; unbalanced parens
      "{{(env MY_ENV_VAR}}"        (re-quote "Error parsing template string \"(env MY_ENV_VAR\": EOF while reading")
      ;; unknown template type
      "{{bird \"Parrot Hilton\"}}" (re-quote "bird - failed: valid-template-type?"))))

(deftest ^:parallel recursive-template-form-expansion-test
  (testing "Recursive expansion is unsupported, for now."
    (binding [advanced-config.file/*env* (assoc @#'advanced-config.file/*env* :x "{{env Y}}", :y "Y")]
      (is (= (mock-config-with-setting "{{env Y}}")
             (#'advanced-config.file/config (mock-config-with-setting "{{env X}}") {:expand-templates? true}))))))

(deftest ^:parallel expand-template-env-var-values-test
  (testing "env var values"
    (binding [advanced-config.file/*env* (assoc @#'advanced-config.file/*env* :config-file-bird-name "Parrot Hilton")]
      (testing "Nothing weird"
        (is (= (mock-config-with-setting "Parrot Hilton")
               (#'advanced-config.file/config (mock-config-with-setting "{{env CONFIG_FILE_BIRD_NAME}}") {:expand-templates? true}))))
      (testing "Should handle multiple templates in one string"
        (is (= (mock-config-with-setting "Parrot Hilton-Parrot Hilton")
               (#'advanced-config.file/config (mock-config-with-setting "{{env CONFIG_FILE_BIRD_NAME}}-{{env CONFIG_FILE_BIRD_NAME}}") {:expand-templates? true}))))
      (testing "Ignore whitespace inside the template brackets"
        (is (= (mock-config-with-setting "Parrot Hilton")
               (#'advanced-config.file/config (mock-config-with-setting "{{  env CONFIG_FILE_BIRD_NAME  }}") {:expand-templates? true}))))
      (testing "Ignore excess brackets"
        (are [template expected] (= (mock-config-with-setting expected)
                                    (#'advanced-config.file/config (mock-config-with-setting template) {:expand-templates? true}))
          "{{{env CONFIG_FILE_BIRD_NAME}}" "{Parrot Hilton"
          "{{env CONFIG_FILE_BIRD_NAME}}}" "Parrot Hilton}"))
      (testing "handle lisp-case/snake-case and case variations"
        (is (= (mock-config-with-setting "Parrot Hilton")
               (#'advanced-config.file/config (mock-config-with-setting "{{env config-file-bird-name}}") {:expand-templates? true})))))))

(deftest ^:parallel keywordize-matches-environ-test
  (testing "our copy of keywordize normalizes names exactly like environ"
    (doseq [s ["FOO" "foo" "MY_PG2_PASSWORD" "MY_PG_2_PASSWORD" "my-pg2-password" "user.dir" "MyVar" "MB_DB_HOST"]]
      (is (= (@#'environ.core/keywordize s)
             (#'advanced-config.file/keywordize s))
          s))))

(deftest ^:parallel expand-template-env-var-with-digits-test
  (testing "env var names with a digit next to a letter resolve to the key environ stores them under"
    (binding [advanced-config.file/*env* (assoc @#'advanced-config.file/*env*
                                                :my-pg2-password  "digit in word"
                                                :my-pg-2-password "digit as segment")]
      (are [template expected] (= (mock-config-with-setting expected)
                                  (#'advanced-config.file/config (mock-config-with-setting template) {:expand-templates? true}))
        "{{env MY_PG2_PASSWORD}}"  "digit in word"
        "{{env my-pg2-password}}"  "digit in word"
        "{{env MY_PG_2_PASSWORD}}" "digit as segment"))))

(deftest ^:parallel expand-template-env-var-values-validation-test
  (testing "(config) should walk the config map and expand {{template}} forms"
    (testing "env var values"
      (testing "validation"
        (are [template error-pattern] (thrown-with-msg?
                                       clojure.lang.ExceptionInfo
                                       error-pattern
                                       (#'advanced-config.file/config (mock-config-with-setting template) {:expand-templates? true}))
          ;; missing env var name
          "{{env}}"                           #"Insufficient input"
          ;; too many args
          "{{env SOME_ENV_VAR SOME_ENV_VAR}}" #"failed: Extra input"
          ;; wrong env var type
          "{{env :SOME_ENV_VAR}}"             (re-quote "SOME_ENV_VAR - failed: symbol?"))))))

(deftest ^:parallel optional-template-test
  (testing "[[optional {{template}}]] values"
    (binding [advanced-config.file/*env* (assoc @#'advanced-config.file/*env* :my-sensitive-password "~~~SeCrEt123~~~")]
      (testing "env var exists"
        (is (= (mock-config-with-setting "~~~SeCrEt123~~~")
               (#'advanced-config.file/config (mock-config-with-setting "[[{{env MY_SENSITIVE_PASSWORD}}]]") {:expand-templates? true})))
        (is (= (mock-config-with-setting "password__~~~SeCrEt123~~~")
               (#'advanced-config.file/config (mock-config-with-setting "password__[[{{env MY_SENSITIVE_PASSWORD}}]]") {:expand-templates? true})))
        (testing "with text inside optional brackets before/after the templated part"
          (is (= (mock-config-with-setting "before__~~~SeCrEt123~~~__after")
                 (#'advanced-config.file/config (mock-config-with-setting "[[before__{{env MY_SENSITIVE_PASSWORD}}__after]]") {:expand-templates? true})))))
      (testing "env var does not exist"
        (is (= (mock-config-with-setting "")
               (#'advanced-config.file/config (mock-config-with-setting "[[{{env MY_OTHER_SENSITIVE_PASSWORD}}]]") {:expand-templates? true})))
        (is (= (mock-config-with-setting "password__")
               (#'advanced-config.file/config (mock-config-with-setting "password__[[{{env MY_OTHER_SENSITIVE_PASSWORD}}]]") {:expand-templates? true})))
        (testing "with text inside optional brackets before/after the templated part"
          (is (= (mock-config-with-setting "")
                 (#'advanced-config.file/config (mock-config-with-setting "[[before__{{env MY_OTHER_SENSITIVE_PASSWORD}}__after]]") {:expand-templates? true}))))))))

(deftest initialize-section-test
  (testing "Ignore unknown sections"
    (mt/with-log-messages-for-level [messages [metabase-enterprise.advanced-config.file.interface :warn]]
      (is (= :ok
             (advanced-config.file/initialize! {:version 1.0, :config {:unknown-section {}}})))
      (is (=? [{:level :warn, :message (u/colorize :yellow "Ignoring unknown config section :unknown-section.")}]
              (messages))))))

(deftest require-advanced-config-test
  (testing "Config files should require the `:config-text-file` token feature"
    (mt/with-premium-features #{}
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Metabase config files require a Premium token with the :config-text-file feature"
           (advanced-config.file/initialize! {:version 1.0, :config {:unknown-section {}}}))))))

(deftest ^:parallel error-validation-do-not-leak-env-vars-test
  (testing "spec errors should not include contents of env vars -- expand templates after spec validation."
    (binding [advanced-config.file/*env* (assoc @#'advanced-config.file/*env* :my-sensitive-password "~~~SeCrEt123~~~")]
      (let [bad-config {:version 1
                        :config  {:users [{:first_name "Cam"
                                           :last_name  "Era"
                                           :password   "{{env MY_SENSITIVE_PASSWORD}}"}]}}]
        (is (thrown?
             clojure.lang.ExceptionInfo
             (#'advanced-config.file/config bad-config {:expand-templates? true})))
        (try
          (#'advanced-config.file/config bad-config {:expand-templates? true})
          (catch Throwable e
            (letfn [(contains-password? [form]
                      (match/match-one form
                        (s :guard (and (string? s) (str/includes? s "~~~SeCrEt123~~~"))) true))]
              (is (not (contains-password? (ex-message e))))
              (is (not (contains-password? (ex-data e)))))))))))

(deftest always-init-settings-first-test
  (testing "Always apply the :settings section first regardless of the order the YAML file is in."
    (doseq [config [{:settings {:my-setting 1000}
                     :users    [{:first_name "Cam"
                                 :last_name  "Era"
                                 :email      "camera@example.com"
                                 :password   "toucans"}]}
                    {:users    [{:first_name "Cam"
                                 :last_name  "Era"
                                 :email      "camera@example.com"
                                 :password   "toucans"}]
                     :settings {:my-setting 1000}}]]
      (testing (format "config = %s" (pr-str config))
        (let [initialized-sections (atom [])]
          (with-redefs [advanced-config.file.i/initialize-section! (fn [section-name _section-config]
                                                                     (swap! initialized-sections conj section-name))]
            (advanced-config.file/initialize! {:version 1, :config config})
            (is (= [:settings
                    :users]
                   @initialized-sections))))))))

(deftest non-settings-sections-require-premium-token-test
  (testing "a section other than :settings needs the :config-text-file token"
    (mt/with-empty-h2-app-db!
      (mt/with-premium-features #{}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Premium token with the :config-text-file feature"
             (advanced-config.file/initialize!
              {:version 1
               :config  {:users [{:first_name "X" :last_name "Y"
                                  :email "x@example.com" :password "pw"}]}})))))))
