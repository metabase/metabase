(ns ^:mb/driver-tests metabase.warehouse-schema-rest.api.table-drivers-test
  "The tests from [[metabase.warehouse-schema-rest.api.table-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.warehouse-schema-rest.api.table-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.upload.impl-test :as upload-test]
   [metabase.warehouse-schema-rest.api.table :as api.table]
   [metabase.warehouse-schema-rest.api.table-test :as table-test]))

(set! *warn-on-reflection* true)

(defn- update-csv! [options]
  (@#'api.table/update-csv! (merge {:filename "test.csv"} options)))

(defn- update-csv-via-api!
  "Upload a small CSV file to the given collection ID. Default args can be overridden"
  [action]
  (let [table (table-test/create-csv!)
        file  (upload-test/csv-file-with ["name" "Luke Skywalker" "Darth Vader"] (mt/random-name))]
    (mt/with-current-user (mt/user->id :crowberto)
      (update-csv! {:action   action
                    :table-id (:id table)
                    :file     file}))))

(deftest append-csv-test
  (mt/test-driver :h2
    (mt/with-empty-db
      (testing "Happy path"
        (upload-test/with-uploads-enabled!
          (is (= {:status 204, :body nil}
                 (update-csv-via-api! :metabase.upload/append)))))
      (testing "Failure paths return an appropriate status code and a message in the body"
        (upload-test/with-uploads-disabled!
          (is (= {:status 422, :body {:message "Uploads are not enabled."}}
                 (update-csv-via-api! :metabase.upload/append))))))))

(deftest append-csv-deletes-file-test
  (testing "File gets deleted after appending"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :rasta)
        (mt/with-empty-db
          (let [filename (mt/random-name)
                file (upload-test/csv-file-with ["name" "Luke Skywalker" "Darth Vader"] filename)
                table (upload-test/create-upload-table!)]
            (is (.exists file) "File should exist before append-csv!")
            (mt/with-current-user (mt/user->id :crowberto)
              (update-csv! {:action :metabase.upload/append
                            :table-id (:id table)
                            :file     file}))
            (is (not (.exists file)) "File should be deleted after append-csv!")))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          POST /api/table/:id/replace-csv                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest replace-csv-test
  (mt/test-driver :h2
    (mt/with-empty-db
      (testing "Happy path"
        (upload-test/with-uploads-enabled!
          (is (= {:status 204, :body nil}
                 (update-csv-via-api! :metabase.upload/replace)))))
      (testing "Failure paths return an appropriate status code and a message in the body"
        (upload-test/with-uploads-disabled!
          (is (= {:status 422, :body {:message "Uploads are not enabled."}}
                 (update-csv-via-api! :metabase.upload/replace))))))))

(deftest replace-csv-deletes-file-test
  (testing "File gets deleted after replacing"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :rasta)
        (mt/with-empty-db
          (let [filename (mt/random-name)
                file     (upload-test/csv-file-with ["name" "Luke Skywalker" "Darth Vader"] filename)
                table    (upload-test/create-upload-table!)]
            (is (.exists file) "File should exist before replace-csv!")
            (mt/with-current-user (mt/user->id :crowberto)
              (update-csv! {:action   :metabase.upload/replace
                            :table-id (:id table)
                            :file     file}))
            (is (not (.exists file)) "File should be deleted after replace-csv!")))))))

(deftest update-table-in-worktree-test
  (when config/ee-available?
    (mt/test-driver :h2
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-temp [:model/Database {db-id :id}    {}
                       :model/Table    {table-id :id} {:db_id db-id :display_name "Main name" :description "Main description"}]
          (let [opts (worktree.tu/worktree-request-options worktree-id)
                path (str "table/" table-id)]
            (testing "worktree edit is what worktree reads"
              (is (=? {:display_name "Worktree name" :description "Worktree description"}
                      (mt/user-http-request :crowberto :put 200 path opts
                                            {:display_name "Worktree name" :description "Worktree description"})))
              (is (=? {:display_name "Worktree name" :description "Worktree description"}
                      (mt/user-http-request :crowberto :get 200 path opts))))
            (testing "main app keeps its Table as it was"
              (is (=? {:display_name "Main name" :description "Main description"}
                      (mt/user-http-request :crowberto :get 200 path)))
              (is (= "Main name" (table-test/user-table-fn :display_name table-id))))))))))
