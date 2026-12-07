(ns ^:mb/driver-tests metabase.query-processor.middleware.cache-drivers-test
  "The tests from [[metabase.query-processor.middleware.cache-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.cache-drivers-test]}}}}}}
  (:require
   [clojure.core.async :as a]
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase.cache.core]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.query-processor.middleware.cache-test :as cache-test]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.initialize :as initialize]))

(set! *warn-on-reflection* true)

;; one-time DB init; a :once fixture runs before any tests, parallel or not
#_{:clj-kondo/ignore [:metabase/validate-deftest]}
(use-fixtures :once (fn [thunk]
                      (initialize/initialize-if-needed! :db)
                      (thunk)))

(deftest array-query-can-be-cached-test
  (mt/test-drivers (disj (mt/normal-drivers-with-feature :test/arrays)
                         ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                         #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
                         :sqlite) ;; Disabling until issue #57301 is resolved
    (cache-test/with-mock-cache! [save-chan]
      (mt/with-temporary-setting-values [enable-query-caching true]
        (mt/with-clock #t "2025-02-06T00:00:00.000Z[UTC]"
          (let [query           (mt/native-query {:query (tx/native-array-query driver/*driver*)})
                query           (assoc query :cache-strategy (cache-test/ttl-strategy))
                original-result (qp/process-query query)
                ;; clear any existing values in the `save-chan`
                _               (while (a/poll! save-chan))
                _               (mt/wait-for-result save-chan)
                cached-result   (qp/process-query query)]
            (is (=? {:cache/details {:stored true
                                     :hash   some?}
                     :row_count     1
                     :status        :completed}
                    original-result))
            (is (=? {:cache/details {:cached     true
                                     :updated_at #t "2025-02-06T00:00:00.000Z[UTC]"
                                     :hash       some?}
                     :row_count     1
                     :status        :completed}
                    cached-result))
            (is (= (seq (-> original-result :cache/details :hash))
                   (seq (-> cached-result :cache/details :hash))))
            (is (= (dissoc original-result :cache/details)
                   (dissoc cached-result :cache/details)))))))))

(deftest postgres-domain-can-be-cached-test
  ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
  #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
  (mt/test-driver :postgres
    (mt/dataset (mt/dataset-definition
                 "domain_dataset"
                 [["placeholder"
                   [{:field-name "foo", :base-type :type/Integer}]
                   [[1]]]])
      (let [spec (sql-jdbc.conn/connection-details->spec :postgres (:details (mt/db)))
            dom-name (str "dom_" (mt/random-name))]
        (jdbc/execute! spec [(format "CREATE DOMAIN %s AS text CHECK (VALUE <> '')" dom-name)])
        (cache-test/with-mock-cache! [save-chan]
          (mt/with-temporary-setting-values [enable-query-caching true]
            (mt/with-clock #t "2025-02-06T00:00:00.000Z[UTC]"
              (let [query           (mt/native-query {:query (format "SELECT 'foo'::%s;" dom-name)})
                    query           (assoc query :cache-strategy (cache-test/ttl-strategy))
                    original-result (qp/process-query query)
                    ;; clear any existing values in the `save-chan`
                    _               (while (a/poll! save-chan))
                    _               (mt/wait-for-result save-chan)
                    cached-result   (qp/process-query query)]
                (is (= [["foo"]]
                       (mt/rows original-result)))
                (is (= [["foo"]]
                       (mt/rows cached-result)))
                (is (=? {:cache/details {:stored true
                                         :hash   some?}
                         :row_count     1
                         :status        :completed}
                        original-result))
                (is (=? {:cache/details {:cached     true
                                         :updated_at #t "2025-02-06T00:00:00.000Z[UTC]"
                                         :hash       some?}
                         :row_count     1
                         :status        :completed}
                        cached-result))
                (is (= (seq (-> original-result :cache/details :hash))
                       (seq (-> cached-result :cache/details :hash))))
                (is (= (dissoc original-result :cache/details)
                       (dissoc cached-result :cache/details)))))))))))
