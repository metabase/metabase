(ns metabase.serialization.error-type-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.error-type :as error-type]))

(set! *warn-on-reflection* true)

(deftest ^:parallel query-schema-error-test
  (let [schema-errors {:stages ["Invalid template tag type"]}
        error         (error-type/query-schema-error schema-errors)]
    (is (instance? clojure.lang.ExceptionInfo error))
    (is (= {:type :serialization/query-schema-error :schema-errors schema-errors}
           (ex-data error)))
    (is (re-find #"does not match this Metabase's query schema" (ex-message error)))))

(deftest ^:parallel query-schema-error?-test
  (let [schema-error (error-type/query-schema-error {:stages ["Invalid template tag type"]})]
    (testing "The schema error is recognized directly and through wrappers"
      (are [error] (true? (error-type/query-schema-error? error))
        schema-error
        (ex-info "Failed to load Card" {} schema-error)
        (ex-info "Import failed" {} (ex-info "Failed to load Card" {} schema-error))))
    (testing "Unrelated exceptions and nil are not query schema errors"
      (are [error] (false? (error-type/query-schema-error? error))
        nil
        (ex-info "Different error" {:type :serialization/other-error})
        (ex-info "Import failed" {} (Exception. "Different error"))))))
