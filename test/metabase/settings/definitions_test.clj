(ns metabase.settings.definitions-test
  (:require
   [clojure.test :refer :all]
   [metabase.settings.core :as setting]
   [metabase.settings.definitions :as setting-def]
   [metabase.settings.models.setting :as models.setting]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(setting/defsetting definitions-test-limit
  "A setting that names and definitions both read and write."
  :visibility :internal
  :type       :integer
  :export?    false
  :default    50)

(setting/defsetting definitions-test-label
  "A second setting, to read with the first."
  :visibility :internal
  :encryption :no
  :export?    false)

(setting/defsetting definitions-test-read-only
  "A read-only setting."
  :visibility :internal
  :type       :integer
  :export?    false
  :setter     :none
  :default    7)

(setting/defsetting definitions-test-custom
  "A setting with its own getter and setter."
  :visibility :internal
  :type       :integer
  :export?    false
  :getter     (fn [] (some-> (models.setting/get-value-of-type :integer :definitions-test-custom) inc))
  :setter     (fn [x] (models.setting/set-value-of-type! :integer :definitions-test-custom (some-> x (* 10)))))

(setting/defsetting definitions-test-gated
  "A setting that is turned off."
  :visibility :internal
  :type       :integer
  :export?    false
  :enabled?   (constantly false)
  :default    1)

(setting/defsetting ^:private definitions-test-private
  "A private setting."
  :visibility :internal
  :encryption :no
  :export?    false)

(deftest ^:parallel definition-var-test
  (testing "the var holds the registered definition"
    (is (setting/definition? definitions-test-limit-setting))
    (is (identical? definitions-test-limit-setting (setting/resolve-setting :definitions-test-limit))))
  (testing "a name or a plain map is not a definition"
    (is (not-any? setting/definition? [:definitions-test-limit
                                       "definitions-test-limit"
                                       (into {} definitions-test-limit-setting)
                                       nil])))
  (testing "the definition of a private setting is private"
    (is (:private (meta #'definitions-test-private-setting)))
    (is (not (:private (meta #'definitions-test-limit-setting))))
    (is (= nil (definitions-test-private) (setting-def/get definitions-test-private-setting)))))

(deftest ^:parallel every-setting-has-a-definition-test
  (is (every? setting/definition? (vals @setting/registered-settings))))

(deftest names-and-definitions-share-a-value-test
  (mt/discard-setting-changes [definitions-test-limit]
    (testing "written by the setter"
      (definitions-test-limit! 10)
      (is (= 10 (setting-def/get definitions-test-limit-setting))))
    (testing "written through the definition"
      (setting-def/set! definitions-test-limit-setting 0)
      (is (= 0
             (definitions-test-limit)
             (setting/get :definitions-test-limit)
             (setting-def/get definitions-test-limit-setting))))
    (testing "cleared through the definition"
      (setting-def/clear! definitions-test-limit-setting)
      (is (= 50 (definitions-test-limit) (setting-def/get definitions-test-limit-setting))))
    (testing "set by an environment variable"
      (setting-def/set! definitions-test-limit-setting 20)
      (mt/with-temp-env-var-value! [mb-definitions-test-limit "30"]
        (is (= 30 (definitions-test-limit) (setting-def/get definitions-test-limit-setting)))))))

(deftest custom-accessors-test
  (mt/discard-setting-changes [definitions-test-custom]
    (setting-def/set! definitions-test-custom-setting 2)
    (is (= 21 (definitions-test-custom) (setting-def/get definitions-test-custom-setting)))
    (setting-def/clear! definitions-test-custom-setting)
    (is (nil? (setting-def/get definitions-test-custom-setting)))))

(deftest default-accessors-look-nothing-up-by-name-test
  (mt/discard-setting-changes [definitions-test-limit]
    (definitions-test-limit! 10)
    (let [names    (atom [])
          original (dynamic-redefs/original-fn #'models.setting/get-raw-value)]
      (mt/with-dynamic-fn-redefs [models.setting/get-raw-value (fn [definition-or-name & args]
                                                                 (when-not (setting/definition? definition-or-name)
                                                                   (swap! names conj definition-or-name))
                                                                 (apply original definition-or-name args))]
        (is (= 10 (definitions-test-limit) (setting-def/get definitions-test-limit-setting))))
      (is (= [] @names)))))

(deftest only-definitions-test
  (doseq [x [:definitions-test-limit "definitions-test-limit" (into {} definitions-test-limit-setting) nil]
          f [setting-def/get
             setting-def/clear!
             #(setting-def/set! % 1)
             #(setting-def/get-all {:limit %})]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Expected a Setting definition" (f x))))
  (testing "the message doesn't repeat what was passed"
    (is (= "Expected a Setting definition, got java.lang.String"
           (try (setting-def/get "hunter2") (catch Exception e (ex-message e)))))))

(deftest set-needs-a-value-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Use clear! to remove the value"
                        (setting-def/set! definitions-test-limit-setting nil))))

(deftest same-checks-as-by-name-test
  (testing "read-only"
    (is (= 7 (setting-def/get definitions-test-read-only-setting)))
    (is (thrown-with-msg? UnsupportedOperationException #"read-only"
                          (setting-def/set! definitions-test-read-only-setting 1))))
  (testing "turned off"
    (is (= 1 (setting-def/get definitions-test-gated-setting)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is not enabled"
                          (setting-def/set! definitions-test-gated-setting 2)))))

(deftest get-all-test
  (mt/discard-setting-changes [definitions-test-limit definitions-test-label]
    (setting/set-many! {:definitions-test-limit 1, :definitions-test-label "old"})
    (let [group    (array-map :limit definitions-test-limit-setting, :label definitions-test-label-setting)
          original (dynamic-redefs/original-fn #'models.setting/get)
          read!    (fn [thunk]
                     ;; another thread saves both settings between the two reads
                     (mt/with-dynamic-fn-redefs [models.setting/get
                                                 (fn [definition]
                                                   (when (= definitions-test-label-setting definition)
                                                     (tu/on-other-thread
                                                      #(setting/set-many! {:definitions-test-limit 2
                                                                           :definitions-test-label "new"})))
                                                   (original definition))]
                       (thunk)))]
      (is (= {:limit 1, :label "old"} (setting-def/get-all group)))
      (testing "the values come from one moment"
        (is (= {:limit 1, :label "old"} (read! #(setting-def/get-all group))))
        (is (= {:limit 2, :label "new"} (setting-def/get-all group))))
      (testing "control: separate reads mix two saves"
        (setting/set-many! {:definitions-test-limit 1, :definitions-test-label "old"})
        (is (= {:limit 1, :label "new"} (read! #(update-vals group setting-def/get))))))))
