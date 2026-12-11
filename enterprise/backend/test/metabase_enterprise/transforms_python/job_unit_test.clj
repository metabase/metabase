(ns metabase-enterprise.transforms-python.job-unit-test
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.transforms.jobs :as jobs]
   [metabase.transforms.models.transform-run :as transform-run]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private python-source {:type :python :source-tables [] :body "pass"})

(deftest ^:synchronized run-transform-feature-flag-test
  (testing "Python transforms are skipped without :transforms-python feature"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Transform {transform-id :id} {:name   "Test Python Transform"
                                                          :source python-source
                                                          :target {:type "table" :name "python_feature_flag_target"}}]
        (let [python-transform (t2/select-one :model/Transform :id transform-id)
              run-id           101]
          (mt/with-log-messages-for-level [messages [metabase.transforms.jobs :warn]]
            (mt/with-dynamic-fn-redefs [transform-run/running-run-for-transform-id (constantly nil)]
              (#'jobs/run-transform! {:plan              []
                                      :deps              {}
                                      :parent-run        [:job run-id]
                                      :run-gone?         (constantly false)
                                      :run-method        :cron
                                      :user-id           nil
                                      :add-run-activity! (constantly nil)
                                      :lanes             {:sql 1 :py 1}
                                      :timeout-ms        1000}
                                     (promise)
                                     python-transform)
              (is (= 1 (count (messages)))
                  "Should log exactly one warning")
              (is (= :warn (:level (first (messages))))
                  "Should log at warn level")
              (is (re-matches (re-pattern (str ".*Skip running transform " transform-id " due to lacking premium features.*"))
                              (:message (first (messages))))
                  "Warning message should indicate transform was skipped due to missing features"))))))))
