(ns metabase.test.data-test
  (:require
   [clojure.test :refer :all]
   [metabase.secrets.core :as secret]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :plugins :test-drivers))

(deftest with-temp-copy-of-db-copies-secrets-test
  (testing "a temp copy of a Database has its own copy of each Secret, in the instance and in the app DB"
    (mt/with-driver :secret-test-driver
      (mt/with-model-cleanup [:model/Database :model/Secret]
        (let [[original] (t2/insert-returning-instances! :model/Database [{:engine   :secret-test-driver
                                                                           :name     "Database with a Secret"
                                                                           :details  {:host "localhost" :keystore-value "titok"}
                                                                           :settings {:database-source-dataset-name "test-data"}}])]
          (mt/with-db original
            (mt/with-temp-copy-of-db
              (doseq [details [(:details (mt/db)) (t2/select-one-fn :details :model/Database :id (mt/id))]]
                (is (= "titok" (secret/value-as-string :secret-test-driver details "keystore")))
                (is (not= (:keystore-id (:details original)) (:keystore-id details)))))))))))
