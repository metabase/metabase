(ns ^:mb/driver-tests metabase.warehouse-schema-rest.api.field-drivers-test
  "The tests from [[metabase.warehouse-schema-rest.api.field-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.mysql :as mysql]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema-rest.api.field-test]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :plugins))

(deftest ^:parallel search-values-test-everything
  (mt/test-drivers (mt/normal-drivers)
    (testing "must supply a limit if value is omitted"
      (is (mt/user-http-request :crowberto :get 400 (format "field/%d/search/%d"
                                                            (mt/id :venues :id)
                                                            (mt/id :venues :name)))))
    (testing "return the first N results if value is omitted"
      (is (= [[1 "Red Medicine"]
              [2 "Stout Burgers & Beers"]
              [3 "The Apple Pan"]]
             (mt/format-rows-by
              [int str]
              (mt/user-http-request :crowberto :get 200 (format "field/%d/search/%d?limit=3"
                                                                (mt/id :venues :id)
                                                                (mt/id :venues :name)))))))))

(deftest json-unfolding-initially-true-test
  (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
    (when-not (mysql/mariadb? (mt/db))
      (mt/dataset json
        ;; Create a new database with the same details as the json dataset, with json unfolding enabled
        (let [database (t2/select-one :model/Database :id (mt/id))]
          (mt/with-temp [:model/Database database {:engine driver/*driver* :details (assoc (:details database) :json-unfolding true)}]
            (mt/with-db database
              ;; Sync the new database
              (sync/sync-database! (:id database))
              (let [field (t2/select-one :model/Field :id (mt/id :json :json_bit))
                    get-database (fn [] (t2/select-one :model/Database :id (mt/id)))
                    set-json-unfolding-for-field! (fn [v]
                                                    (mt/user-http-request :crowberto :put 200 (format "field/%d" (mt/id :json :json_bit))
                                                                          {:json_unfolding v}))
                    set-json-unfolding-for-db! (fn [v]
                                                 (let [updated-db (into {} (assoc-in database [:details :json-unfolding] v))]
                                                   (mt/user-http-request :crowberto :put 200 (format "database/%d" (:id database))
                                                                         updated-db)))
                    nested-fields          (fn []
                                             (->> (t2/select :model/Field :table_id (mt/id :json) :active true :nfc_path [:not= nil])
                                                  (filter (fn [field] (= (first (:nfc_path field)) "json_bit")))))]
                (testing "json_unfolding is enabled by default at the field level"
                  (is (true? (:json_unfolding field))))
                (testing "nested fields are present since json unfolding is enabled by default"
                  (is (seq (nested-fields))))
                (testing "nested fields are removed when json unfolding is disabled for the DB"
                  (set-json-unfolding-for-db! false)
                  (sync/sync-database! (:id (get-database)))
                  (is (empty? (nested-fields))))
                (testing "nested fields are added when json unfolding is enabled again for the DB"
                  (set-json-unfolding-for-db! true)
                  (sync/sync-database! (:id (get-database)))
                  (is (seq (nested-fields))))
                (testing "nested fields are removed when json unfolding is disabled for the field"
                  (set-json-unfolding-for-field! false)
                  (is (empty? (nested-fields))))
                (testing "nested fields are added when json unfolding is enabled again for the field"
                  (set-json-unfolding-for-field! true)
                  (is (seq (nested-fields))))))))))))

(deftest json-unfolding-initially-false-test
  (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
    (when-not (mysql/mariadb? (mt/db))
      (mt/dataset json
        (let [database (t2/select-one :model/Database :id (mt/id))]
          (testing "When json_unfolding is disabled at the DB level on the first sync"
            ;; Create a new database with the same details as the json dataset, with json unfolding disabled
            (mt/with-temp [:model/Database database {:engine driver/*driver* :details (assoc (:details database) :json-unfolding false)}]
              (mt/with-db database
                ;; Sync the new database
                (sync/sync-database! (:id database))
                (let [get-field (fn [] (t2/select-one :model/Field :id (mt/id :json :json_bit)))
                      get-database (fn [] (t2/select-one :model/Database :id (mt/id)))
                      set-json-unfolding-for-field! (fn [v]
                                                      (mt/user-http-request :crowberto :put 200 (format "field/%d" (mt/id :json :json_bit))
                                                                            {:json_unfolding v}))
                      set-json-unfolding-for-db! (fn [v]
                                                   (let [updated-db (into {} (assoc-in database [:details :json-unfolding] v))]
                                                     (mt/user-http-request :crowberto :put 200 (format "database/%d" (:id database))
                                                                           updated-db)))
                      nested-fields (fn []
                                      (->> (t2/select :model/Field :table_id (mt/id :json) :active true :nfc_path [:not= nil])
                                           (filter (fn [field] (= (first (:nfc_path field)) "json_bit")))))]
                  (testing "nested fields are not created"
                    (is (empty? (nested-fields))))
                  (testing "yet json_unfolding is enabled by default at the field level"
                    (is (true? (:json_unfolding (get-field)))))
                  (testing "nested fields are added automatically when json unfolding is enabled for the field,
                            and json unfolding is alread enabled for the DB"
                    (set-json-unfolding-for-field! false)
                    (set-json-unfolding-for-db! true)
                    (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
                      (set-json-unfolding-for-field! true))
                    (is (seq (nested-fields))))
                  (testing "nested fields are added when json unfolding is enabled for the DB"
                    (set-json-unfolding-for-db! true)
                    (is (true? (:json-unfolding (:details (get-database)))))
                    (is (true? (:json_unfolding (get-field))))
                    (sync/sync-database! (:id (get-database)))
                    (is (seq (nested-fields))))
                  (testing "nested fields are removed when json unfolding is disabled again"
                    (set-json-unfolding-for-db! false)
                    (sync/sync-database! (:id (get-database)))
                    (is (empty? (nested-fields)))))))))))))

(deftest update-field-in-worktree-test
  (when config/ee-available?
    (mt/test-driver :h2
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-temp [:model/Database {db-id :id}    {}
                       :model/Table    {table-id :id} {:db_id db-id}
                       :model/Field    {field-id :id} {:table_id table-id :display_name "Main name" :semantic_type :type/Category}]
          (let [opts (worktree.tu/worktree-request-options worktree-id)
                path (str "field/" field-id)]
            (testing "worktree edit is what worktree reads"
              (is (=? {:display_name "Worktree name" :semantic_type "type/Name"}
                      (mt/user-http-request :crowberto :put 200 path opts
                                            {:display_name "Worktree name" :semantic_type "type/Name"})))
              (is (=? {:display_name "Worktree name" :semantic_type "type/Name"}
                      (mt/user-http-request :crowberto :get 200 path opts))))
            (testing "main app keeps its Field as it was"
              (is (=? {:display_name "Main name" :semantic_type "type/Category"}
                      (mt/user-http-request :crowberto :get 200 path)))
              (is (= "Main name" (t2/select-one-fn :display_name :model/Field :id field-id))))))))))

(deftest display-values-in-worktree-test
  (when config/ee-available?
    (mt/test-driver :h2
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-temp [:model/Database {db-id :id}    {}
                       :model/Table    {table-id :id} {:db_id db-id}
                       :model/Field    {field-id :id} {:table_id table-id :base_type :type/Integer :has_field_values :list}]
          (let [opts (worktree.tu/worktree-request-options worktree-id)]
            (testing "display values are refused in worktree"
              (is (= "Display values can only be changed in the default worktree."
                     (mt/user-http-request :crowberto :post 400 (format "field/%d/values" field-id) opts
                                           {:values [[1 "one"] [2 "two"]]})))
              (is (not (t2/exists? :model/FieldValues :field_id field-id :type :full))))))))))

(deftest field-values-requests-share-in-flight-scan-test
  (testing "GET /api/field/:id/values requests made while the values of the Field are being fetched wait on that fetch instead of each scanning the warehouse again (#66342)"
    (mt/test-driver :h2
      (mt/with-temp-copy-of-db
        (let [field-id             (mt/id :categories :name)
              scans                (atom 0)
              started              (promise)
              release              (promise)
              real-distinct-values (mt/original-fn #'field-values/distinct-values)
              request              #(mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id))]
          (mt/user-http-request :crowberto :post 200 (format "field/%d/discard_values" field-id))
          (mt/with-dynamic-fn-redefs [field-values/distinct-values (fn [field]
                                                                     (swap! scans inc)
                                                                     (deliver started true)
                                                                     @release
                                                                     (real-distinct-values field))]
            (try
              (let [first-request (future (request))]
                (is (true? (deref started 30000 ::timed-out)))
                (let [later-requests (doall (repeatedly 3 #(future (request))))]
                  (testing "no request returns while the scan is running"
                    (is (every? #{::waiting} (map #(deref % 1000 ::waiting) later-requests))))
                  (deliver release true)
                  (is (=? (repeat 4 {:field_id field-id, :values seq})
                          (map #(deref % 30000 ::timed-out) (cons first-request later-requests))))
                  (is (= 1 @scans))
                  (testing "the fetched values are saved"
                    (is (seq (:values (t2/select-one :model/FieldValues :field_id field-id :type :full)))))))
              (finally
                (deliver release true)))))))))
