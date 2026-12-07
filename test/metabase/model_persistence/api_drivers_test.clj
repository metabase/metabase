(ns ^:mb/driver-tests metabase.model-persistence.api-drivers-test
  "The tests from [[metabase.model-persistence.api-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

;;;
;;; Database tests
;;;

(deftest persist-database-test
  (mt/test-drivers (mt/normal-drivers-with-feature :persist-models)
    (let [db-id (mt/id)]
      (mt/with-temp
        [:model/Card card {:database_id db-id
                           :type        :model}]
        (mt/with-temporary-setting-values [persisted-models-enabled false]
          (testing "requires persist setting to be enabled"
            (is (= "Persisting models is not enabled."
                   (mt/user-http-request :crowberto :post 400 (str "persist/database/" db-id "/persist"))))))
        (mt/with-temporary-setting-values [persisted-models-enabled true]
          (testing "only users with permissions can persist a database"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 (str "persist/database/" db-id "/persist")))))
          (testing "should be able to persit an database"
            (mt/user-http-request :crowberto :post 204 (str "persist/database/" db-id "/persist"))
            (is (= "creating" (t2/select-one-fn :state 'PersistedInfo
                                                :database_id db-id
                                                :card_id     (:id card))))
            (is (t2/select-one-fn (comp :persist-models-enabled :settings)
                                  :model/Database
                                  :id db-id))
            (is (get-in (mt/user-http-request :crowberto :get 200
                                              (str "database/" db-id))
                        [:settings :persist-models-enabled])))
          (testing "it's okay to trigger persist even though the database is already persisted"
            (mt/user-http-request :crowberto :post 204 (str "persist/database/" db-id "/persist"))))))))

(deftest unpersist-database-test
  (mt/test-drivers (mt/normal-drivers-with-feature :persist-models)
    (let [db-id (mt/id)]
      (mt/with-temp
        [:model/Card _ {:database_id db-id
                        :type        :model}]
        (testing "only users with permissions can persist a database"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 (str "persist/database/" db-id "/unpersist")))))
        (mt/with-temporary-setting-values [persisted-models-enabled true]
          (testing "should be able to persit an database"
            ;; trigger persist first
            (mt/user-http-request :crowberto :post 204 (str "persist/database/" db-id "/unpersist"))
            (is (nil? (t2/select-one-fn (comp :persist-models-enabled :settings)
                                        :model/Database
                                        :id db-id))))
          (testing "it's okay to unpersist even though the database is not persisted"
            (mt/user-http-request :crowberto :post 204 (str "persist/database/" db-id "/unpersist"))))))))
