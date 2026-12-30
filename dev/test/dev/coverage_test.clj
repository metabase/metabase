(ns dev.coverage-test
  (:require
   [clojure.test :refer :all]
   [dev.coverage :as coverage]
   [dev.coverage-fixture :as fixture]
   [dev.mutation-testing :as mutation-testing]
   [metabase.test :as mt]))

(def ^:private target 'dev.coverage-fixture/clamp-positive)

(deftest a-failing-test-counts-no-kills-test
  (let [no-tests  (coverage/test-mutations target [])
        red-only  (coverage/test-mutations target [`fixture/red-check])
        with-both (coverage/test-mutations target [`fixture/red-check `fixture/green-check])]
    (testing "the failing test is reported and left out"
      (is (= [`fixture/red-check] (:baseline-failures red-only)))
      (is (= (:killed no-tests) (:killed red-only))))
    (testing "kills come from the passing test"
      (is (= [`fixture/red-check] (:baseline-failures with-both)))
      (is (some #(= "Replace 0 with 1" (:description %)) (:killed with-both)))
      (is (empty? (:survived with-both))))))

(deftest an-unmeasured-function-is-unverified-test
  (mt/with-dynamic-fn-redefs [mutation-testing/invoke-claude! (fn [_] (throw (ex-info "Claude must not run" {})))
                              ;; the fixture's checks are not `deftest`s, so they are listed here
                              mutation-testing/all-test-names (constantly #{`fixture/green-check})]
    (testing "every function measured"
      (is (= :success (:status (mutation-testing/verify-and-retry!
                                {:fn-names [target] :test-ns 'dev.coverage-test :max-retries 0})))))
    (testing "a function without source"
      (let [result (mutation-testing/verify-and-retry!
                    {:fn-names [target 'dev.coverage-fixture/no-such-fn] :test-ns 'dev.coverage-test :max-retries 0})]
        (is (= :unverified (:status result)))
        (is (= ['dev.coverage-fixture/no-such-fn] (:unverified result)))))))

(deftest an-unverified-group-opens-no-pr-test
  (let [calls   (atom [])
        record  (fn [k] (fn [& _] (swap! calls conj k) k))
        process (fn [status]
                  (reset! calls [])
                  (mt/with-dynamic-fn-redefs [mutation-testing/create-branch!               (record :branch)
                                              mutation-testing/build-test-prompt            (constantly "")
                                              mutation-testing/invoke-claude!               (record :claude)
                                              mutation-testing/count-tests                  (constantly 0)
                                              mutation-testing/verify-and-retry!            (constantly {:status     status
                                                                                                         :unverified ['a/b]})
                                              mutation-testing/set-aside-unverified-tests!  (constantly "a.patch")
                                              mutation-testing/commit-and-push!             (record :commit)
                                              mutation-testing/create-issue-for-function!   (record :issue)
                                              mutation-testing/create-draft-pr!             (record :pr)
                                              mutation-testing/return-to-base!              (record :base)]
                    (mutation-testing/process-group!
                     {:target-ns 'dev.coverage-fixture :test-ns 'dev.coverage-fixture :test-path "x_test.clj"}
                     {:primary-fn target :fn-names [target] :mutations []})))]
    (testing "unverified: the tests are set aside"
      (is (= {:primary-fn target :unverified ['a/b] :patch "a.patch"} (process :unverified)))
      (is (= [:branch :claude] @calls)))
    (testing "verified: commit, issue and PR"
      (is (= :pr (:pr-url (process :partial))))
      (is (= [:branch :claude :commit :issue :pr :base] @calls)))))
