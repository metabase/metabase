(ns metabase-enterprise.transforms-python.api-unit-test
  "Unit tests for /api/ee/transforms-python endpoints that do not require python-runner or a warehouse driver."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-python.models.python-library :as python-library]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms.test-util :as transforms.tu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- call-and-restore-library-source!
  "Calls `thunk`, then gives the common library back the source it had before, if it had one."
  [thunk]
  (let [source (t2/select-one-fn :source :model/PythonLibrary :path "common.py")]
    (try
      (thunk)
      (finally
        (when source
          (python-library/update-python-library-source! "common" source))))))

(deftest ^:synchronized get-library-path-test
  (testing "GET /api/ee/transforms-python/library/:path"
    (mt/with-premium-features #{:advanced-permissions :transforms-python :transforms-basic}
      (testing "requires transform permissions"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403 "ee/transforms-python/library/common"))))
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
          (testing "returns nil when no library exists"
            (t2/delete! :model/PythonLibrary)
            (is (= "Not found." (mt/user-http-request :lucky :get 404 "ee/transforms-python/library/common"))))
          (testing "returns existing library"
            (t2/delete! :model/PythonLibrary)
            (python-library/update-python-library-source! "common" "def my_function():\n    return 42")
            (is (=? {:source "def my_function():\n    return 42"
                     :path "common.py"
                     :created_at some?
                     :updated_at some?}
                    (mt/user-http-request :lucky :get 200 "ee/transforms-python/library/common"))))
          (testing "rejects invalid paths"
            (is (=? {:errors {:path "Invalid library path. Only 'common' is currently supported."}}
                    (mt/user-http-request :lucky :get 400 "ee/transforms-python/library/invalid-path")))))))))

(deftest ^:synchronized get-library-can-write-test
  (testing "GET /api/ee/transforms-python/library/:path says whether PUT accepts the current user"
    (mt/with-premium-features #{:advanced-permissions :transforms-python :transforms-basic}
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
          (t2/delete! :model/PythonLibrary)
          (python-library/update-python-library-source! "common" "def my_function():\n    return 42")
          (testing "where synced content can be edited"
            (is (=? {:can_write true}
                    (mt/user-http-request :lucky :get 200 "ee/transforms-python/library/common")))
            (mt/user-http-request :lucky :put 200 "ee/transforms-python/library/common" {:source "x = 1"}))
          (testing "where remote sync keeps transforms read-only"
            (mt/with-dynamic-fn-redefs [remote-sync/transforms-writable? (constantly false)]
              (is (=? {:can_write false}
                      (mt/user-http-request :lucky :get 200 "ee/transforms-python/library/common")))
              (mt/user-http-request :lucky :put 403 "ee/transforms-python/library/common" {:source "x = 2"}))))))))

(deftest ^:synchronized python-endpoints-need-data-analyst-test
  (testing "the library and test-run endpoints accept the transforms permission only from an entitled data analyst"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (call-and-restore-library-source!
         (fn []
           (mt/with-data-analyst-role! (mt/user->id :lucky)
             (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
               (testing "a user with the transforms permission who is not a data analyst is refused"
                 (is (=? {:is_data_analyst false
                          :permissions     {:can_create_transforms false}}
                         (mt/user-http-request :rasta :get 200 "user/current")))
                 (mt/user-http-request :rasta :get 403 "transform")
                 (mt/user-http-request :rasta :get 403 "ee/transforms-python/library/common")
                 (mt/user-http-request :rasta :put 403 "ee/transforms-python/library/common" {:source "x = 1"})
                 (mt/user-http-request :rasta :post 403 "ee/transforms-python/test-run"
                                       {:source_tables [(transforms.tu/default-source-table-entry)]
                                        :code          "def transform():\n  pass"}))
               (testing "a data analyst with the transforms permission is accepted"
                 (is (=? {:is_data_analyst true
                          :permissions     {:can_create_transforms true}}
                         (mt/user-http-request :lucky :get 200 "user/current")))
                 (mt/user-http-request :lucky :get 200 "transform")
                 (is (=? {:can_write true}
                         (mt/user-http-request :lucky :get 200 "ee/transforms-python/library/common")))
                 (mt/user-http-request :lucky :put 200 "ee/transforms-python/library/common" {:source "x = 2"}))))))))))

(deftest ^:synchronized put-library-path-test
  (testing "PUT /api/ee/transforms-python/library/:path"
    (mt/with-premium-features #{:advanced-permissions :transforms-python :transforms-basic}
      (testing "requires transform permissions"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :put 403 "ee/transforms-python/library/common"
                                     {:source "def test(): pass"}))))
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
          (testing "validates request body"
            (testing "requires source field"
              (is (=? {:errors
                       {:source "string"}}
                      (mt/user-http-request :lucky :put 400 "ee/transforms-python/library/common"
                                            {}))))
            (testing "allows empty string"
              (t2/delete! :model/PythonLibrary)
              (is (=? {:source ""
                       :path "common.py"
                       :id integer?
                       :created_at some?
                       :updated_at some?}
                      (mt/user-http-request :lucky :put 200 "ee/transforms-python/library/common"
                                            {:source ""})))))
          (testing "creates new library when none exists"
            (t2/delete! :model/PythonLibrary)
            (is (=? {:source "def new_function():\n    return 100"
                     :path "common.py"
                     :id integer?
                     :created_at some?
                     :updated_at some?}
                    (mt/user-http-request :lucky :put 200 "ee/transforms-python/library/common"
                                          {:source "def new_function():\n    return 100"})))
            (is (= "def new_function():\n    return 100"
                   (t2/select-one-fn :source :model/PythonLibrary))))
          (testing "updates existing library"
            (t2/delete! :model/PythonLibrary)
            (python-library/update-python-library-source! "common" "def old_function():\n    return 1")
            (is (=? {:source "def updated_function():\n    return 2"
                     :path "common.py"
                     :id integer?
                     :created_at some?
                     :updated_at some?}
                    (mt/user-http-request :lucky :put 200 "ee/transforms-python/library/common"
                                          {:source "def updated_function():\n    return 2"})))
            (is (= "def updated_function():\n    return 2"
                   (t2/select-one-fn :source :model/PythonLibrary)))
            (is (= 1 (t2/count :model/PythonLibrary)) "Should not create duplicate records"))
          (testing "rejects invalid paths"
            (is (=? {:errors {:path "Invalid library path. Only 'common' is currently supported."}}
                    (mt/user-http-request :lucky :put 400 "ee/transforms-python/library/invalid-path"
                                          {:source "def test(): pass"})))))))))
