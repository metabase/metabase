(ns metabase.test.data-test
  (:require
   [clojure.test :refer :all]
   [metabase.secrets.core :as secret]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :plugins :test-drivers))

(deftest ^:parallel validate-selector-features-test
  (testing "driver features and unqualified keywords pass"
    (is (nil? (data/validate-selector-features [:nested-queries :metadata/key-constraints :not-a-feature]))))
  (testing "a test-only feature that some `database-supports?` method mentions passes"
    (is (nil? (data/validate-selector-features [:test/time-type]))))
  (testing "a test-only feature that no method mentions would select no driver, so it throws"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"No driver/database-supports\? method mentions the test-only feature :metabase.test.data-test/no-such-feature"
         (data/validate-selector-features [:nested-queries ::no-such-feature])))))

(deftest with-temp-copy-of-db-copies-secrets-test
  (testing "a temp copy of a Database has its own copy of each Secret, in the instance and in the app DB"
    (mt/with-driver :secret-test-driver
      (mt/with-model-cleanup [:model/Database :model/Secret]
        (let [[original] (database/create-databases! [{:engine   :secret-test-driver
                                                       :name     "Database with a Secret"
                                                       :details  {:host "localhost" :keystore-value "titok"}
                                                       :settings {:database-source-dataset-name "test-data"}}])]
          (mt/with-db original
            (mt/with-temp-copy-of-db
              (doseq [details [(:details (mt/db)) (t2/select-one-fn :details :model/Database :id (mt/id))]]
                (is (= "titok" (secret/value-as-string :secret-test-driver details "keystore")))
                (is (not= (:keystore-id (:details original)) (:keystore-id details)))))))))))
