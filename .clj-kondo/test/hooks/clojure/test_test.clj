(ns hooks.clojure.test-test
  (:require
   [clj-kondo.core :as kondo]
   [clj-kondo.hooks-api :as api]
   [clj-kondo.impl.utils]
   [clojure.edn :as edn]
   [clojure.test :refer :all]
   [hooks.clojure.test]))

(set! *warn-on-reflection* true)

(defn- deftest-warnings
  [form]
  (binding [clj-kondo.impl.utils/*ctx* {:config     {:linters {:metabase/disallow-hardcoded-driver-names-in-tests {:level :warning}}}
                                        :ignores    (atom nil)
                                        :findings   (atom [])
                                        :namespaces (atom {})}]
    (hooks.clojure.test/deftest {:node   (api/parse-string form)
                                 :config {:linters
                                          {:metabase/disallow-hardcoded-driver-names-in-tests
                                           {:drivers
                                            #{:athena}}}}})
    (mapv :message @(:findings clj-kondo.impl.utils/*ctx*))))

(defn- parallel-metadata-findings
  ([form]
   (parallel-metadata-findings form 'example.test))
  ([form ns-sym]
   (let [linters {:metabase/deftest-not-marked-parallel-or-synchronized {:level :warning}
                  :metabase/validate-deftest                             {:level :warning}}]
     (binding [clj-kondo.impl.utils/*ctx* {:config     {:linters linters}
                                           :ignores    (atom nil)
                                           :findings   (atom [])
                                           :namespaces (atom {})}]
       (hooks.clojure.test/deftest {:node   (api/parse-string form)
                                    :lang   :clj
                                    :ns     ns-sym
                                    :config {:linters {:metabase/validate-deftest {}}}})
       @(:findings clj-kondo.impl.utils/*ctx*)))))

(deftest ^:parallel explicit-nonparallel-metadata-test
  (testing "Hawk's supported test markers satisfy the explicit metadata linter"
    (are [metadata] (empty? (parallel-metadata-findings
                             (format "(deftest %s example-test (is true))" metadata)))
      "^:parallel"
      "^:synchronized"))
  (testing "an unmarked test still gets the opt-in linter's guidance"
    (is (=? [{:type    :metabase/deftest-not-marked-parallel-or-synchronized
              :message "Test should be marked either `^:parallel` or `^:synchronized`"}]
            (parallel-metadata-findings "(deftest example-test (is true))"))))
  (testing "the unsupported marker explains that Hawk ignores it"
    (is (some #(and (= (:type %) :metabase/validate-deftest)
                    (re-find #"ignored by Hawk" (:message %)))
              (parallel-metadata-findings
               "(deftest ^:sequential example-test (is true))"))))
  (testing "the verbose Hawk spelling is not accepted as Metabase style"
    (is (some #(and (= (:type %) :metabase/validate-deftest)
                    (re-find #"Use `\^:synchronized` instead" (:message %)))
              (parallel-metadata-findings
               "(deftest ^{:parallel false} example-test (is true))"))))
  (testing "a test cannot request both execution modes"
    (is (some #(and (= (:type %) :metabase/validate-deftest)
                    (re-find #"both `\^:parallel` and `\^:synchronized`" (:message %)))
              (parallel-metadata-findings
               "(deftest ^:parallel ^:synchronized example-test (is true))"))))
  (testing "a namespace-level non-parallel promise rejects parallel tests"
    (is (=? [{:type    :metabase/validate-deftest
              :message #(re-find #"namespace marked.*`\^:synchronized`" %)}]
            (parallel-metadata-findings
             "(deftest ^:parallel example-test (is true))"
             (with-meta 'example.test {:synchronized true}))))))

(defn- parallel-test-messages! [body config]
  (let [source (str "(ns hooks.example-test
                       (:require [clojure.test :refer [deftest]]
                                 [metabase.app-db.schema-migrations-test.impl :as impl]
                                 [metabase.test :as mt]
                                 [metabase.test.data.interface :as tx]
                                 [toucan2.core :as t2]))
                     (deftest ^:parallel example-test " body ")")]
    (->> (with-in-str source
           (kondo/run! {:lint       ["-"]
                        :filename   "example_test.clj"
                        :config-dir ".clj-kondo"
                        :cache      false
                        :config     config}))
         :findings
         (filter #(= :metabase/validate-deftest (:type %)))
         (mapv #(re-find #"^.+? (?:are|is) not allowed" (:message %))))))

(deftest ^:synchronized isolated-app-db-parallel-validation-test
  (doseq [wrapper ["impl/test-migrations [\"v65.1\"] [migrate!] (migrate!)"
                   "impl/with-temp-empty-app-db [_conn :h2]"]]
    (testing wrapper
      (testing "Only known DB writes are exempt, and the exemption ends with the wrapper"
        (is (= ["destructive functions like toucan2.core/insert! are not allowed"]
               (parallel-test-messages!
                (format "(%s (t2/insert! :core_user {:id 1}))
                         (swap! (atom 0) inc)
                         (t2/insert! :core_user {:id 2})" wrapper)
                {})))
        (is (= [] (parallel-test-messages! (format "(%s (t2/insert! :core_user {:id 1}))" wrapper) {}))))
      (testing "Global helpers and unknown mutations still produce warnings"
        (is (= ["destructive functions like metabase.test/with-temp-env-var-value! are not allowed"
                "destructive functions like metabase.test/with-temp-system-property! are not allowed"
                "destructive functions like metabase.test/with-random-premium-token! are not allowed"
                "destructive functions like metabase.test/with-temp-scheduler! are not allowed"
                "destructive functions like metabase.test.data.interface/with-driver-supports-feature! are not allowed"
                "destructive functions like toucan2.core/unknown-write! are not allowed"
                "clojure.core/with-redefs is not allowed"]
               (parallel-test-messages!
                (format "(%s
                           (mt/with-temp-env-var-value! [\"MB_SITE_NAME\" \"test\"] nil)
                           (mt/with-temp-system-property! [\"user.timezone\" \"UTC\"] nil)
                           (mt/with-random-premium-token! [_token] nil)
                           (mt/with-temp-scheduler! nil)
                           (tx/with-driver-supports-feature! [:h2 :actions false] nil)
                           (t2/unknown-write!)
                           (with-redefs [identity inc] nil))" wrapper)
                {}))))
      (testing "An explicit unsafe entry takes precedence over the DB write exemption"
        (is (= ["toucan2.core/insert! is not allowed"]
               (parallel-test-messages!
                (format "(%s (t2/insert! :core_user {:id 1}))" wrapper)
                {:linters {:metabase/validate-deftest {:parallel/unsafe #{'toucan2.core/insert!}}}})))))))

(deftest ^:parallel disallow-hardcoded-driver-names-in-tests-test
  (is (= []
         (deftest-warnings
           "(mt/test-drivers (mt/normal-drivers)
              (do-something))")))
  (is (= ["Do not hardcode driver name :athena in driver tests! [:metabase/disallow-hardcoded-driver-names-in-tests]"]
         (deftest-warnings
           "(mt/test-drivers (mt/normal-drivers)
              (when-not (= driver/*driver* :athena)
                (do-something)))")))
  (testing "make sure :clj-kondo/ignore is propagated correctly"
    (is (= []
           (deftest-warnings
             "(mt/test-drivers (mt/normal-drivers)
                #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
                (when-not (= driver/*driver* :athena)
                  (do-something)))")))))

(deftest ^:parallel check-driver-keywords-test
  (testing "Make sure we keep hooks.clojure.test/driver-keywords up to date"
    (let [driver-keywords (-> (slurp ".clj-kondo/config.edn")
                              edn/read-string
                              (get-in [:linters :metabase/disallow-hardcoded-driver-names-in-tests :drivers]))
          driver-modules (->> (slurp "modules/drivers/deps.edn")
                              edn/read-string
                              :deps
                              vals
                              (keep (comp keyword :local/root))
                              (into #{}))]
      (doseq [driver driver-modules]
        (is (contains? driver-keywords driver)
            (format "hooks.clojure.test/driver-keywords should contain %s, please add it" driver))))))
