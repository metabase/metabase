(ns metabase.warehouse-schema-rest.api.field-test
  "Tests for `/api/field` endpoints."
  (:require
   [clojure.test :refer :all]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.audit-app.core :as audit]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.mysql :as mysql]
   [metabase.driver.util :as driver.u]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema-rest.db :as warehouse-schema-rest.db]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :plugins))

;; Helper Fns

(defn- db-details []
  (merge
   {:engine   "h2"
    :name     "test-data (h2)"
    :features (mapv u/qualified-name (driver.u/features :h2 (mt/db)))
    :settings {}}
   (select-keys (mt/db) [:id :initial_sync_status :cache_field_values_schedule :metadata_sync_schedule])))

(deftest ^:parallel get-field-test
  (testing "GET /api/field/:id"
    (is (=? (merge
             (t2/select-one [:model/Field :created_at :updated_at :last_analyzed :fingerprint :fingerprint_version
                             :database_position :database_required :database_is_auto_increment]
                            :id (mt/id :users :name))
             {:table_id         (mt/id :users)
              :table            (merge
                                 (t2/select-one [:model/Table :created_at :updated_at
                                                 :initial_sync_status :view_count]
                                                :id (mt/id :users))
                                 {:description             nil
                                  :entity_type             "entity/UserTable"
                                  :data_layer              "internal"
                                  :db                      (db-details)
                                  :schema                  "PUBLIC"
                                  :name                    "USERS"
                                  :display_name            "Users"
                                  :active                  true
                                  :id                      (mt/id :users)
                                  :db_id                   (mt/id)
                                  :caveats                 nil
                                  :points_of_interest      nil
                                  :show_in_getting_started false})
              :semantic_type    "type/Name"
              :name             "NAME"
              :display_name     "Name"
              :position         1
              :target           nil
              :id               (mt/id :users :name)
              :visibility_type  "normal"
              :database_type    "CHARACTER VARYING"
              :base_type        "type/Text"
              :effective_type   "type/Text"
              :has_field_values "list"
              :database_required false
              ;; Index sync is turned off across the application as it is not used ATM.
              #_#_:database_indexed  false
              :database_is_auto_increment false
              :dimensions       []
              :name_field       nil})
            (-> (mt/user-http-request :rasta :get 200 (format "field/%d" (mt/id :users :name)))
                (update-in [:table :db] dissoc :updated_at :created_at :timezone :dbms_version))))))

(deftest ^:parallel get-field-test-2
  (testing "GET /api/field/:id"
    (testing "target should be hydrated"
      (is (=? {:target {:id (mt/id :categories :id)}}
              (mt/user-http-request :rasta :get 200 (format "field/%d" (mt/id :venues :category_id))))))))

(deftest ^:parallel get-field-table-ids-test
  (testing "POST /api/field/table-ids"
    (is (= {:table_ids (sort [(mt/id :categories) (mt/id :venues)])}
           (mt/user-http-request :rasta :post 200 "field/table-ids"
                                 {:field_ids [(mt/id :venues :name)
                                              (mt/id :venues :category_id)
                                              (mt/id :categories :name)]})))))

(deftest ^:parallel get-field-table-ids-empty-and-missing-test
  (testing "POST /api/field/table-ids accepts empty and missing field IDs"
    (is (= {:table_ids []}
           (mt/user-http-request :rasta :post 200 "field/table-ids"
                                 {:field_ids []})))
    (is (= {:table_ids []}
           (mt/user-http-request :rasta :post 200 "field/table-ids"
                                 {:field_ids [2147483647]})))))

(deftest ^:parallel get-field-table-ids-too-many-test
  (testing "POST /api/field/table-ids rejects oversized field ID requests"
    (is (= "field_ids may contain at most 1000 IDs."
           (mt/user-http-request :rasta :post 400 "field/table-ids"
                                 {:field_ids (vec (range 1 1002))})))))

(deftest ^:parallel get-field-summary-test
  (testing "GET /api/field/:id/summary"
    ;; TODO -- why doesn't this come back as a dictionary ?
    (is (= [["count" 75]
            ["distincts" 75]]
           (mt/user-http-request :crowberto :get 200 (format "field/%d/summary" (mt/id :categories :name)))))))

(defn- field-row
  "The Field row in `metabase_field`."
  [field-id]
  (t2/select-one :model/Field :id field-id))

(defn simple-field-details [field]
  (select-keys field [:name
                      :display_name
                      :description
                      :visibility_type
                      :semantic_type
                      :json_unfolding
                      :fk_target_field_id
                      :data_sensitivity]))

(mt/defdataset integer-coerceable
  [["t" [{:field-name "f"
          :base-type  :type/Integer}]
    [[100000] [200000] [300000]]]])

(deftest update-field-test
  (testing "PUT /api/field/:id"
    (testing "test that we can do basic field update work, including unsetting some fields such as semantic-type"
      (mt/with-temp [:model/Field {field-id :id} {:name "Field Test" :display_name "Field Test"}]
        (let [original-field (simple-field-details (field-row field-id))]
          (testing "orignal value"
            (is (= {:name               "Field Test"
                    :display_name       "Field Test"
                    :description        nil
                    :semantic_type      nil
                    :visibility_type    :normal
                    :json_unfolding     false
                    :fk_target_field_id nil
                    :data_sensitivity   nil}
                   original-field)))
          (let [;; set it
                response (mt/user-http-request :crowberto :put 200
                                               (format "field/%d" field-id)
                                               {:name            "something else"
                                                :display_name    "yay"
                                                :description     "foobar"
                                                :semantic_type   :type/Name
                                                :json_unfolding  true
                                                :visibility_type :sensitive
                                                :data_sensitivity "PII"})]
            (testing "response body shows the user's values"
              (is (= {:name               "Field Test"
                      :display_name       "yay"
                      :description        "foobar"
                      :semantic_type      "type/Name"
                      :visibility_type    "sensitive"
                      :json_unfolding     true
                      :fk_target_field_id nil
                      :data_sensitivity   "PII"}
                     (simple-field-details response))))
            (testing "Field row shows user's values and FieldUserSettings records them"
              (is (= {:name               "Field Test"
                      :display_name       "yay"
                      :description        "foobar"
                      :semantic_type      :type/Name
                      :visibility_type    :sensitive
                      :json_unfolding     true
                      :fk_target_field_id nil
                      :data_sensitivity   :PII}
                     (simple-field-details (field-row field-id))))
              (is (=? {:display_name      "yay"
                       :description       "foobar"
                       :description_set   true
                       :semantic_type     :type/Name
                       :semantic_type_set true
                       :visibility_type   :sensitive
                       :json_unfolding    true
                       :data_sensitivity  :PII}
                      (t2/select-one :model/FieldUserSettings :field_id field-id))))
            (testing "GET /api/field/:id shows the user's values"
              (is (= {:name               "Field Test"
                      :display_name       "yay"
                      :description        "foobar"
                      :semantic_type      "type/Name"
                      :visibility_type    "sensitive"
                      :json_unfolding     true
                      :fk_target_field_id nil
                      :data_sensitivity   "PII"}
                     (simple-field-details (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id))))))
            ;; unset it
            (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:description      nil
                                                                                    :semantic_type    nil
                                                                                    :data_sensitivity nil})
            (testing "Field row shows cleared values"
              (is (= {:name               "Field Test"
                      :display_name       "yay"
                      :description        nil
                      :semantic_type      nil
                      :visibility_type    :sensitive
                      :json_unfolding     true
                      :fk_target_field_id nil
                      :data_sensitivity   nil}
                     (simple-field-details (field-row field-id)))))
            (testing "GET shows the cleared values"
              (is (= {:name               "Field Test"
                      :display_name       "yay"
                      :description        nil
                      :semantic_type      nil
                      :visibility_type    "sensitive"
                      :json_unfolding     true
                      :fk_target_field_id nil
                      :data_sensitivity   nil}
                     (simple-field-details (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id))))))))))))

(deftest update-field-clear-description-test
  (testing "PUT /api/field/:id with description nil clears the description users see"
    (mt/with-temp [:model/Field {field-id :id} {:name "Field Test" :description "synced description"}]
      (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:description "user description"})
      (is (= "user description"
             (:description (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id)))))
      (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:description nil})
      (testing "user's cleared description is written to Field and recorded in its settings"
        (is (nil? (:description (field-row field-id))))
        (is (nil? (:description (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id)))))
        (is (=? {:description nil :description_set true}
                (t2/select-one :model/FieldUserSettings :field_id field-id)))))))

(deftest update-field-data-sensitivity-test
  (testing "PUT /api/field/:id"
    (mt/with-temp [:model/Field {field-id :id} {:name "Field Test"}]
      (testing "setting data_sensitivity writes it to Field and its settings"
        (is (= "SEC_KEY"
               (:data_sensitivity (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id)
                                                        {:data_sensitivity "SEC_KEY"}))))
        (is (= :SEC_KEY (:data_sensitivity (field-row field-id))))
        (is (= :SEC_KEY (t2/select-one-fn :data_sensitivity :model/FieldUserSettings :field_id field-id))))
      (testing "a null data_sensitivity clears the user setting"
        (is (nil? (:data_sensitivity (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id)
                                                           {:data_sensitivity nil}))))
        (is (nil? (:data_sensitivity (field-row field-id))))
        (is (nil? (t2/select-one-fn :data_sensitivity :model/FieldUserSettings :field_id field-id))))
      (testing "an update that omits data_sensitivity leaves it unchanged"
        (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:data_sensitivity "PHI"})
        (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:description "unrelated"})
        (is (= :PHI (:data_sensitivity (field-row field-id))))
        (is (= :PHI (t2/select-one-fn :data_sensitivity :model/FieldUserSettings :field_id field-id)))
        (is (= "PHI" (:data_sensitivity (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id)))))))))

(deftest update-field-data-sensitivity-validation-test
  (testing "PUT /api/field/:id rejects data_sensitivity values outside the enum"
    (mt/with-temp [:model/Field {field-id :id} {:name "Field Test"}]
      (doseq [bad-value ["pii" "NOT_A_MEMBER" 123 ["PII"]]]
        (testing (pr-str bad-value)
          (is (=? {:errors {:data_sensitivity some?}}
                  (mt/user-http-request :crowberto :put 400 (format "field/%d" field-id)
                                        {:data_sensitivity bad-value})))
          (is (nil? (:data_sensitivity (field-row field-id)))))))))

(deftest update-field-test-2
  (testing "PUT /api/field/:id"
    (testing "updating coercion strategies"
      (mt/with-temp [:model/Field {field-id :id} {:name "Field Test"}]
        (testing "When valid, updates coercion strategy and effective type"
          (is (= ["type/DateTime" "Coercion/YYYYMMDDHHMMSSString->Temporal"]
                 ((juxt :effective_type :coercion_strategy)
                  (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id)
                                        {:coercion_strategy :Coercion/YYYYMMDDHHMMSSString->Temporal})))))
        (testing "Sending a nil coercion_strategy restores the effective type"
          (is (= ["type/Text" nil]
                 ((juxt :effective_type :coercion_strategy)
                  (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id)
                                        {:coercion_strategy nil})))))))))

(deftest update-field-test-2b
  (testing "PUT /api/field/:id"
    (testing "updating coercion strategies"
      (mt/with-temp [:model/Field {field-id :id} {:name "Field Test"}]
        (testing "When not a valid strategy does not change the coercion or effective type"
          (is (=? {:message "Incompatible coercion strategy."
                   :base-type "type/Text"
                   :coercion-strategy "Coercion/UNIXMicroSeconds->DateTime"
                   :effective-type "type/Instant"}
                  (mt/user-http-request :crowberto :put 400 (format "field/%d" field-id)
                                        ;; unix is an integer->Temporal conversion
                                        {:coercion_strategy :Coercion/UNIXMicroSeconds->DateTime}))))))))

(deftest update-field-test-2c
  (testing "PUT /api/field/:id"
    (testing "updating coercion strategies"
      (testing "Refingerprints field when updated"
        (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
          (mt/dataset integer-coerceable
            (sync/sync-database! (:id (t2/select-one :model/Database :id (mt/id))))
            (let [field-id      (mt/id :t :f)
                  set-strategy! (fn [strategy]
                                  (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id)
                                                        {:coercion_strategy strategy}))]
              ;; ensure that there is no coercion strategy from previous tests
              (let [response (set-strategy! nil)]
                (is (= "type/Integer" (:effective_type response)))
                (is (contains? (get-in (t2/select-one :model/Field :id field-id) [:fingerprint :type]) :type/Number)))
              (let [response (set-strategy! :Coercion/UNIXSeconds->DateTime)]
                (is (= "type/Instant" (:effective_type response)))
                (is (= "type/Instant" (:effective_type (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id)))))
                (is (= :type/Instant (:effective_type (field-row field-id))))
                (is (contains? (get-in (t2/select-one :model/Field :id field-id) [:fingerprint :type]) :type/DateTime))))))))))

(deftest update-field-coercion-set-then-cleared-test
  (testing "PUT /api/field/:id"
    (mt/with-temp [:model/Field {field-id :id} {:name "Field Test"}]
      (testing "setting coercion strategy writes it to Field and its settings"
        (let [response (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id)
                                             {:coercion_strategy :Coercion/YYYYMMDDHHMMSSString->Temporal})]
          (is (= "Coercion/YYYYMMDDHHMMSSString->Temporal" (:coercion_strategy response)))
          (is (= "type/DateTime" (:effective_type response))))
        (is (=? {:coercion_strategy :Coercion/YYYYMMDDHHMMSSString->Temporal :effective_type :type/DateTime}
                (field-row field-id)))
        (is (= :Coercion/YYYYMMDDHHMMSSString->Temporal
               (t2/select-one-fn :coercion_strategy :model/FieldUserSettings :field_id field-id)))
        (is (= :type/DateTime
               (t2/select-one-fn :effective_type :model/FieldUserSettings :field_id field-id))))
      (testing "clearing it records the user's choice of no coercion, with the effective type back at the base type"
        (let [response (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id)
                                             {:coercion_strategy nil})]
          (is (nil? (:coercion_strategy response)))
          (is (= "type/Text" (:effective_type response))))
        (is (=? {:coercion_strategy nil :effective_type :type/Text} (field-row field-id)))
        (is (=? {:coercion_strategy nil :effective_type :type/Text}
                (t2/select-one :model/FieldUserSettings :field_id field-id)))))))

(deftest update-field-test-3
  (testing "PUT /api/field/:id"
    (testing "A field can only be updated by a superuser"
      (mt/with-temp [:model/Field {field-id :id} {:name "Field Test"}]
        (mt/user-http-request :rasta :put 403 (format "field/%d" field-id) {:name "Field Test 2"})
        (mt/user-http-request :rasta :put 403 (format "field/%d" field-id) {:data_sensitivity "PII"})
        (is (nil? (:data_sensitivity (field-row field-id))))))))

(deftest ^:parallel update-field-hydrated-target-test
  (testing "PUT /api/field/:id"
    (testing "target should be hydrated"
      (mt/with-temp [:model/Field fk-field-1 {}
                     :model/Field fk-field-2 {}
                     :model/Field field {:display_name       "Test Field"
                                         :semantic_type      :type/FK
                                         :fk_target_field_id (:id fk-field-1)}]
        (is (= (:id fk-field-2)
               (:id (:target (mt/user-http-request :crowberto :put 200 (format "field/%d" (:id field)) (-> field
                                                                                                           (dissoc :has_field_values)
                                                                                                           (assoc :fk_target_field_id (:id fk-field-2))))))))))))

(deftest remove-fk-semantic-type-test
  (testing "PUT /api/field/:id"
    (testing "when we set the semantic-type from `:type/FK` to something else, `:fk_target_field_id` is cleared"
      (mt/with-temp [:model/Field {fk-field-id :id} {}
                     :model/Field {field-id :id} {:semantic_type :type/FK :fk_target_field_id fk-field-id}]
        (testing "before API call"
          (is (= fk-field-id (:fk_target_field_id (field-row field-id)))))
        ;; unset the :type/FK semantic-type
        (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:semantic_type :type/Name})
        (testing "after API call"
          (is (=? {:semantic_type :type/Name :fk_target_field_id nil} (field-row field-id)))
          (is (=? {:semantic_type      :type/Name
                   :semantic_type_set  true
                   :fk_target_field_id nil}
                  (t2/select-one :model/FieldUserSettings :field_id field-id)))
          (is (nil? (:fk_target_field_id (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id))))))))))

(deftest remove-sync-detected-fk-test
  (testing "PUT /api/field/:id clearing semantic_type on a sync-detected FK clears the target"
    (mt/with-temp [:model/Field {target-id :id} {}
                   :model/Field {field-id :id} {}]
      (t2/update! :model/Field :id field-id {:semantic_type :type/FK :fk_target_field_id target-id})
      (testing "before the user's edit, GET shows the sync-detected FK"
        (is (=? {:semantic_type      "type/FK"
                 :fk_target_field_id target-id
                 :target             {:id target-id}}
                (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id)))))
      (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:semantic_type nil})
      (testing "after the user's edit, GET shows no FK or target"
        (is (=? {:semantic_type      nil
                 :fk_target_field_id nil
                 :target             nil}
                (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id)))))
      (testing "Field row has no FK, and its settings record user cleared it"
        (is (=? {:semantic_type nil :fk_target_field_id nil} (field-row field-id)))
        (is (=? {:semantic_type_set true :fk_target_field_id_set true}
                (t2/select-one :model/FieldUserSettings :field_id field-id)))))))

(deftest update-fk-target-field-id-test
  (testing "PUT /api/field/:id"
    (testing "check that you *can* set `:fk_target_field_id` if it *is* the proper base type"
      (mt/with-temp [:model/Field {field-id :id} {:base_type :type/Integer}]
        (mt/user-http-request :crowberto :put 200 (str "field/" field-id)
                              {:semantic_type :type/Quantity})
        (is (= :type/Quantity (:semantic_type (field-row field-id))))
        (is (= :type/Quantity
               (t2/select-one-fn :semantic_type :model/FieldUserSettings :field_id field-id)))
        (is (= "type/Quantity"
               (:semantic_type (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id)))))))))

(defn- field->field-values
  "Fetch the `FieldValues` object that corresponds to a given `Field`."
  [table-kw field-kw]
  (t2/select-one :model/FieldValues :field_id (mt/id table-kw field-kw)))

(defn- field-values-id [table-key field-key]
  (:id (field->field-values table-key field-key)))

(deftest field-values-test
  (testing "GET /api/field/:id/values"
    (testing "Should return something useful for a field whose `has_field_values` is `list`"
      (mt/with-temp-copy-of-db
        ;; clear out existing human_readable_values in case they're set
        (when-let [id (field-values-id :venues :price)]
          (t2/update! :model/FieldValues :id id {:human_readable_values nil}))
        (t2/update! :model/Field :id (mt/id :venues :price) {:has_field_values "list"})
        ;; now update the values via the API
        (is (= {:values [[1] [2] [3] [4]], :field_id (mt/id :venues :price), :has_more_values false}
               (mt/user-http-request :crowberto :get 200 (format "field/%d/values" (mt/id :venues :price)))))))
    (testing "Should return nothing for a field whose `has_field_values` is not `list`"
      (is (= {:values [], :field_id (mt/id :venues :id), :has_more_values false}
             (mt/user-http-request :crowberto :get 200 (format "field/%d/values" (mt/id :venues :id))))))
    (testing "Sensitive fields do not have field values and should return empty"
      (is (= {:values [], :field_id (mt/id :users :password), :has_more_values false}
             (mt/user-http-request :crowberto :get 200 (format "field/%d/values" (mt/id :users :password))))))
    (testing "External remapping"
      (mt/with-column-remappings [venues.category_id categories.name]
        (mt/with-temp-vals-in-db :model/Field (mt/id :venues :category_id) {:has_field_values "list"}
          (is (partial= {:field_id (mt/id :venues :category_id)
                         :values   [[1 "African"]
                                    [2 "American"]
                                    [3 "Artisan"]]}
                        (mt/user-http-request :crowberto :get 200 (format "field/%d/values" (mt/id :venues :category_id))))))))))

(deftest ^:mb/driver-tests field-values-requests-share-in-flight-scan-test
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

(def ^:private list-field {:name "Field Test", :base_type :type/Integer, :has_field_values "list"})

(deftest update-field-values-no-human-readable-values-test
  (testing "POST /api/field/:id/values"
    (testing "Human readable values are optional"
      (mt/with-temp [:model/Field       {field-id :id} list-field
                     :model/FieldValues _              {:values (range 5 10) :field_id field-id}]
        (testing "fetch initial values"
          (is (= {:values [[5] [6] [7] [8] [9]], :field_id true, :has_more_values false}
                 (mt/boolean-ids-and-timestamps
                  (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id))))))
        (testing "update values"
          (is (= {:status "success"}
                 (mt/boolean-ids-and-timestamps
                  (mt/user-http-request :crowberto :post 200 (format "field/%d/values" field-id)
                                        {:values (map vector (range 1 5))})))))
        (testing "fetch updated values"
          (is (= {:values [[1] [2] [3] [4]], :field_id true, :has_more_values false}
                 (mt/boolean-ids-and-timestamps
                  (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id))))))))))

(deftest update-field-values-with-human-readable-values-test
  (testing "POST /api/field/:id/values"
    (testing "Existing field values can be updated (with their human readable values)"
      (mt/with-temp [:model/Field {field-id :id} list-field
                     :model/FieldValues _ {:values (conj (range 1 5) nil) :field_id field-id}]
        (testing "fetch initial values"
          (is (= {:values [[nil] [1] [2] [3] [4]], :field_id true, :has_more_values false}
                 (mt/boolean-ids-and-timestamps
                  (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id))))))
        (testing "update values"
          (is (= {:status "success"}
                 (mt/boolean-ids-and-timestamps
                  (mt/user-http-request :crowberto :post 200 (format "field/%d/values" field-id)
                                        {:values [[nil "no $"] [1 "$"] [2 "$$"] [3 "$$$"] [4 "$$$$"]], :has_more_values false})))))
        (testing "fetch updated values"
          (is (= {:values [[nil "no $"] [1 "$"] [2 "$$"] [3 "$$$"] [4 "$$$$"]], :field_id true, :has_more_values false}
                 (mt/boolean-ids-and-timestamps
                  (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id))))))))))

(deftest create-field-values-when-not-present-test
  (testing "POST /api/field/:id/values"
    (testing "Field values should be created when not present"
      ;; this will print an error message because it will try to fetch the FieldValues, but the Field doesn't
      ;; exist; we can ignore that
      (mt/with-temp [:model/Field {field-id :id} list-field]
        (is (= {:values [], :field_id true, :has_more_values false}
               (mt/boolean-ids-and-timestamps
                (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id)))))
        (is (= {:status "success"}
               (mt/user-http-request :crowberto :post 200 (format "field/%d/values" field-id)
                                     {:values [[1 "$"] [2 "$$"] [3 "$$$"] [4 "$$$$"]]})))
        (is (= {:values [1 2 3 4], :human_readable_values ["$" "$$" "$$$" "$$$$"], :has_more_values false}
               (into {} (t2/select-one [:model/FieldValues :values :human_readable_values, :has_more_values] :field_id field-id))))
        (is (= {:values [[1 "$"] [2 "$$"] [3 "$$$"] [4 "$$$$"]], :field_id true, :has_more_values false}
               (mt/boolean-ids-and-timestamps
                (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id)))))))))

(deftest remove-field-values-test
  (testing "POST /api/field/:id/values"
    (mt/with-temp [:model/Field {field-id :id} list-field]
      (testing "should be able to unset FieldValues"
        (mt/with-temp [:model/FieldValues _ {:values (range 1 5), :field_id field-id}]
          (testing "before updating values"
            (is (= {:values [[1] [2] [3] [4]], :field_id true, :has_more_values false}
                   (mt/boolean-ids-and-timestamps (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id))))))
          (testing "API response"
            (is (= {:status "success"}
                   (mt/user-http-request :crowberto :post 200 (format "field/%d/values" field-id) {:values [], :field_id true}))))
          (testing "after updating values"
            (is (= {:values [], :field_id true, :has_more_values false}
                   (mt/boolean-ids-and-timestamps (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id)))))) [])))))

(deftest remove-field-values-test-2
  (testing "POST /api/field/:id/values"
    (mt/with-temp [:model/Field {field-id :id} list-field]
      (testing "should be able to unset just the human-readable values"
        (mt/with-temp [:model/FieldValues _ {:values                (range 1 5)
                                             :field_id              field-id
                                             :human_readable_values ["$" "$$" "$$$" "$$$$"]}]
          (testing "before updating values"
            (is (= {:values [[1 "$"] [2 "$$"] [3 "$$$"] [4 "$$$$"]], :field_id true, :has_more_values false}
                   (mt/boolean-ids-and-timestamps (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id))))))
          (testing "API response"
            (is (= {:status "success"}
                   (mt/user-http-request :crowberto :post 200 (format "field/%d/values" field-id) {:values [[1] [2] [3] [4]]}))))
          (testing "after updating values"
            (is (= {:values [[1] [2] [3] [4]], :field_id true, :has_more_values false}
                   (mt/boolean-ids-and-timestamps (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id)))))))))))

(deftest remove-field-values-test-3
  (testing "POST /api/field/:id/values"
    (testing "attempting to updated values should throw when human readable values are present but not for every value"
      (mt/with-temp [:model/Field {field-id :id} {:name "Field Test", :base_type :type/Integer, :has_field_values "list"}]
        (is (=? {:specific-errors {:values [#".*must be specified for all field values.*"]}}
                (mt/user-http-request :crowberto :post 400 (format "field/%d/values" field-id)
                                      {:values [[1 "$"] [2 "$$"] [3] [4]]})))))))

(defn- dimension-for-field [field-id]
  (-> (t2/select-one :model/Field :id field-id)
      (t2/hydrate :dimensions)
      :dimensions
      first))

(defn- create-dimension-via-API!
  [field-id map-to-post & {:keys [expected-status-code]
                           :or   {expected-status-code 200}}]
  (mt/user-http-request :crowberto :post expected-status-code (format "field/%d/dimension" field-id) map-to-post))

(deftest update-display-name-dimension-test
  (testing "Updating a field's display_name should update the dimension's name"
    (mt/with-temp
      [:model/Database  db    {:name "field-db" :engine :h2}
       :model/Table     table1 {:schema "PUBLIC" :name "widget" :db_id (:id db)}
       :model/Table     table2 {:schema "PUBLIC" :name "orders" :db_id (:id db)}
       :model/Field     field {:name          "WIDGET_ID"
                               :display_name  "Widget ID"
                               :table_id      (:id table2)
                               :semantic_type :type/FK}
       :model/Field     human-readable-field {:name "Name" :table_id (:id table1)}
       :model/Dimension _dim  {:field_id                (:id field)
                               :name                    (:display_name field)
                               :type                    :external
                               :human_readable_field_id (:id human-readable-field)}]
      (testing "before update"
        (is (= "Widget ID"
               (:name (dimension-for-field (:id field))))))
      (mt/user-http-request :crowberto :put 200 (format "field/%d" (:id field)) (-> field
                                                                                    (dissoc :has_field_values)
                                                                                    (assoc :display_name "SKU")))
      (testing "after update"
        (is (= "SKU"
               (:name (dimension-for-field (:id field)))))))))

(deftest create-update-dimension-test
  (mt/with-temp [:model/Field {field-id :id} {:name "Field Test"}]
    (testing "no dimension should exist for a new Field"
      (is (= nil
             (dimension-for-field field-id))))
    (testing "Create a dimension"
      (create-dimension-via-API! field-id {:name "some dimension name", :type "internal"})
      (let [new-dim (dimension-for-field field-id)]
        (is (= {:id                      true
                :entity_id               true
                :created_at              true
                :updated_at              true
                :type                    :internal
                :name                    "some dimension name"
                :human_readable_field_id false
                :field_id                true}
               (mt/boolean-ids-and-timestamps new-dim)))
        (testing "Update a Dimension"
          (create-dimension-via-API! field-id {:name "different dimension name", :type "internal"})
          (let [updated-dim (dimension-for-field field-id)]
            (is (= {:id                      true
                    :entity_id               true
                    :created_at              true
                    :updated_at              true
                    :type                    :internal
                    :name                    "different dimension name"
                    :human_readable_field_id false
                    :field_id                true}
                   (mt/boolean-ids-and-timestamps updated-dim)))
            (testing "attempting to create a dimension when one already exists should update the existing"
              (is (= (u/the-id new-dim)
                     (u/the-id updated-dim))))))))))

(deftest create-dimension-with-human-readable-field-id-test
  (testing "POST /api/field/:id/dimension"
    (mt/with-temp [:model/Field {field-id-1 :id} {:name "Field Test 1"}
                   :model/Field {field-id-2 :id} {:name "Field Test 2"}]
      (testing "before creation"
        (is (nil? (dimension-for-field field-id-1))))
      (is (=? {:id       pos-int?
               :field_id pos-int?}
              (create-dimension-via-API! field-id-1
                                         {:name "some dimension name", :type "external" :human_readable_field_id field-id-2})))
      (testing "after creation"
        (is (=? {:id                      pos-int?
                 :entity_id               string?
                 :created_at              java.time.temporal.Temporal
                 :updated_at              java.time.temporal.Temporal
                 :type                    :external
                 :name                    "some dimension name"
                 :human_readable_field_id pos-int?
                 :field_id                pos-int?}
                (dimension-for-field field-id-1)))))))

(deftest create-dimension-validation-test
  (testing "POST /api/field/:id/dimension"
    (testing "External remappings require a human readable field id"
      (mt/with-temp [:model/Field {field-id :id} {:name "Field Test 1"}]
        (is (= "Foreign key based remappings require a human readable field id"
               (create-dimension-via-API! field-id
                                          {:name "some dimension name", :type "external"}
                                          :expected-status-code 400)))))))

(deftest ^:parallel create-dimension-validation-test-2
  (testing "POST /api/field/:id/dimension"
    (testing "Non-admin users can't update dimension"
      (mt/with-temp [:model/Field {field-id :id} {:name "Field Test 1"}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 (format "field/%d/dimension" field-id)
                                     {:name "some dimension name", :type "internal"})))))))

(deftest fk-target-field-cross-database-test
  (testing "PUT /api/field/:id rejects fk_target_field_id from a different database"
    (mt/with-temp [:model/Database db1    {:name "db1" :engine :h2}
                   :model/Database db2    {:name "db2" :engine :h2}
                   :model/Table    table1 {:schema "PUBLIC" :name "t1" :db_id (:id db1)}
                   :model/Table    table2 {:schema "PUBLIC" :name "t2" :db_id (:id db2)}
                   :model/Field    field1 {:name "Field 1" :table_id (:id table1) :base_type :type/Integer}
                   :model/Field    field2 {:name "Field 2" :table_id (:id table2) :base_type :type/Integer}]
      (is (= "Target field must belong to the same database"
             (-> (mt/user-http-request :crowberto :put 400 (format "field/%d" (:id field1))
                                       {:semantic_type :type/FK :fk_target_field_id (:id field2)})
                 :errors vals first))))))

(deftest dimension-human-readable-field-cross-database-test
  (testing "POST /api/field/:id/dimension rejects human_readable_field_id from a different database"
    (mt/with-temp [:model/Database db1    {:name "db1" :engine :h2}
                   :model/Database db2    {:name "db2" :engine :h2}
                   :model/Table    table1 {:schema "PUBLIC" :name "t1" :db_id (:id db1)}
                   :model/Table    table2 {:schema "PUBLIC" :name "t2" :db_id (:id db2)}
                   :model/Field    field1 {:name "Field 1" :table_id (:id table1) :base_type :type/Integer}
                   :model/Field    field2 {:name "Field 2" :table_id (:id table2) :base_type :type/Integer}]
      (is (= "Target field must belong to the same database"
             (-> (create-dimension-via-API! (:id field1)
                                            {:name "test dim" :type "external" :human_readable_field_id (:id field2)}
                                            :expected-status-code 400)
                 :errors vals first))))))

(deftest dimension-human-readable-field-missing-test
  (testing "POST /api/field/:id/dimension rejects human_readable_field_id of a Field that does not exist"
    (mt/with-temp [:model/Database db1    {:name "db1" :engine :h2}
                   :model/Table    table1 {:schema "PUBLIC" :name "t1" :db_id (:id db1)}
                   :model/Field    field1 {:name "Field 1" :table_id (:id table1) :base_type :type/Integer}]
      (is (= "Invalid target field"
             (-> (create-dimension-via-API! (:id field1)
                                            {:name "test dim" :type "external" :human_readable_field_id Integer/MAX_VALUE}
                                            :expected-status-code 400)
                 :errors vals first))))))

(deftest dimension-human-readable-field-same-database-test
  (testing "POST /api/field/:id/dimension accepts human_readable_field_id from the same database"
    (mt/with-temp [:model/Database db1    {:name "db1" :engine :h2}
                   :model/Table    table1 {:schema "PUBLIC" :name "t1" :db_id (:id db1)}
                   :model/Table    table2 {:schema "PUBLIC" :name "t2" :db_id (:id db1)}
                   :model/Field    field1 {:name "Field 1" :table_id (:id table1) :base_type :type/Integer}
                   :model/Field    field2 {:name "Field 2" :table_id (:id table2) :base_type :type/Integer}]
      (is (=? {:field_id (:id field1)
               :human_readable_field_id (:id field2)}
              (create-dimension-via-API! (:id field1)
                                         {:name "test dim" :type "external" :human_readable_field_id (:id field2)}))))))

(deftest delete-dimension-test
  (testing "DELETE /api/field/:id/dimension"
    (testing "Ensure we can delete a dimension"
      (mt/with-temp [:model/Field {field-id :id} {:name "Field Test"}]
        (create-dimension-via-API! field-id {:name "some dimension name", :type "internal"})
        (testing "before deletion"
          (is (= {:id                      true
                  :entity_id               true
                  :created_at              true
                  :updated_at              true
                  :type                    :internal
                  :name                    "some dimension name"
                  :human_readable_field_id false
                  :field_id                true}
                 (mt/boolean-ids-and-timestamps (dimension-for-field field-id)))))
        (mt/user-http-request :crowberto :delete 204 (format "field/%d/dimension" field-id))
        (testing "after deletion"
          (is (= nil
                 (dimension-for-field field-id))))))))

(deftest ^:parallel delete-dimension-permissions-test
  (testing "DELETE /api/field/:id/dimension"
    (testing "Non-admin users can't delete a dimension"
      (mt/with-temp [:model/Field {field-id :id} {:name "Field Test 1"}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :delete 403 (format "field/%d/dimension" field-id))))))))

(deftest clear-external-dimension-when-fk-semantic-type-is-removed-test
  (testing "PUT /api/field/:id"
    (testing "When an FK field gets it's semantic_type removed, we should clear the external dimension"
      (mt/with-temp [:model/Field {field-id-1 :id} {:name          "Field Test 1"
                                                    :semantic_type :type/FK}
                     :model/Field {field-id-2 :id} {:name "Field Test 2"}]
        (create-dimension-via-API! field-id-1
                                   {:name "fk-remove-dimension", :type "external" :human_readable_field_id field-id-2})
        (testing "before update"
          (is (= {:id                      true
                  :entity_id               true
                  :created_at              true
                  :updated_at              true
                  :type                    :external
                  :name                    "fk-remove-dimension"
                  :human_readable_field_id true
                  :field_id                true}
                 (mt/boolean-ids-and-timestamps (dimension-for-field field-id-1)))))
        (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id-1) {:semantic_type nil})
        (testing "after update"
          (is (= nil
                 (mt/boolean-ids-and-timestamps (dimension-for-field field-id-1)))))))))

(deftest update-field-should-not-affect-dimensions-test
  (testing "PUT /api/field/:id"
    (testing "Updating unrelated properties should not affect a Field's `:dimensions`"
      (mt/with-temp [:model/Field {field-id-1 :id} {:name          "Field Test 1"
                                                    :semantic_type :type/FK}
                     :model/Field {field-id-2 :id} {:name "Field Test 2"}]
        ;; create the Dimension
        (create-dimension-via-API! field-id-1
                                   {:name "fk-remove-dimension", :type "external" :human_readable_field_id field-id-2})
        (let [expected {:id                      true
                        :entity_id               true
                        :created_at              true
                        :updated_at              true
                        :type                    :external
                        :name                    "fk-remove-dimension"
                        :human_readable_field_id true
                        :field_id                true}]
          (testing "before API request"
            (is (= expected
                   (mt/boolean-ids-and-timestamps (dimension-for-field field-id-1)))))
          ;; now change something unrelated: description
          (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id-1)
                                {:description "something diffrent"})
          (testing "after API request"
            (is (= expected
                   (mt/boolean-ids-and-timestamps (dimension-for-field field-id-1))))))))))

(deftest remove-fk-semantic-type-test-2
  (testing "When removing the FK semantic type, the fk_target_field_id is cleared too"
    (mt/with-temp [:model/Field {field-id-1 :id} {:name "Field Test 1"}
                   :model/Field {field-id-2 :id} {:name               "Field Test 2"
                                                  :semantic_type      :type/FK
                                                  :fk_target_field_id field-id-1}]
      (let [raw-field #(simple-field-details (field-row field-id-2))
            before    (raw-field)]
        (testing "before change"
          (is (= {:semantic_type :type/FK, :fk_target_field_id field-id-1}
                 (select-keys before [:semantic_type :fk_target_field_id]))))
        (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id-2) {:semantic_type nil})
        (testing "after change, Field row has no FK"
          (is (= (assoc before :semantic_type nil :fk_target_field_id nil) (raw-field))))
        (testing "after change, the user sees no FK"
          (is (=? {:semantic_type nil, :fk_target_field_id nil}
                  (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id-2)))))))))

(deftest update-fk-target-field-id-test-2
  (testing "Checking update of the fk_target_field_id"
    (mt/with-temp [:model/Field {field-id-1 :id} {:name "Field Test 1"}
                   :model/Field {field-id-2 :id} {:name "Field Test 2"}
                   :model/Field {field-id-3 :id} {:name               "Field Test 3"
                                                  :semantic_type      :type/FK
                                                  :fk_target_field_id field-id-1}]
      (let [raw-field #(simple-field-details (field-row field-id-3))
            before    (raw-field)]
        (testing "before change"
          (is (= field-id-1 (:fk_target_field_id before))))
        (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id-3) {:fk_target_field_id field-id-2})
        (testing "after change, Field row has new target"
          (is (= (assoc before :fk_target_field_id field-id-2) (raw-field))))
        (testing "after change, the user sees the new target"
          (is (= field-id-2
                 (:fk_target_field_id (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id-3))))))))))

(deftest update-fk-target-field-id-with-fk-test
  (testing "Checking update of the fk_target_field_id along with an FK change"
    (mt/with-temp [:model/Field {field-id-1 :id} {:name "Field Test 1"}
                   :model/Field {field-id-2 :id} {:name "Field Test 2"}]
      (let [raw-field #(simple-field-details (field-row field-id-2))
            before    (raw-field)]
        (testing "before change"
          (is (= {:semantic_type nil, :fk_target_field_id nil}
                 (select-keys before [:semantic_type :fk_target_field_id]))))
        (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id-2) {:semantic_type      :type/FK
                                                                                  :fk_target_field_id field-id-1})
        (testing "after change, Field row has new FK"
          (is (= (assoc before :semantic_type :type/FK :fk_target_field_id field-id-1) (raw-field))))
        (testing "after change, the user sees the new FK"
          (is (=? {:semantic_type "type/FK", :fk_target_field_id field-id-1}
                  (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id-2)))))))))

(deftest fk-target-field-id-shouldnt-change-test
  (testing "PUT /api/field/:id"
    (testing "fk_target_field_id and FK should remain unchanged on updates of other fields"
      (mt/with-temp [:model/Field {field-id-1 :id} {:name "Field Test 1"}
                     :model/Field {field-id-2 :id} {:name               "Field Test 2"
                                                    :semantic_type      :type/FK
                                                    :fk_target_field_id field-id-1}]
        (let [raw-field #(simple-field-details (field-row field-id-2))
              before    (raw-field)]
          (testing "before change"
            (is (= {:semantic_type :type/FK, :fk_target_field_id field-id-1, :description nil}
                   (select-keys before [:semantic_type :fk_target_field_id :description]))))
          (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id-2) {:description "foo"})
          (testing "after change, Field row has new description and same FK"
            (is (= (assoc before :description "foo") (raw-field))))
          (testing "after change, the user sees the new description and the same FK"
            (is (=? {:semantic_type "type/FK", :fk_target_field_id field-id-1, :description "foo"}
                    (mt/user-http-request :crowberto :get 200 (format "field/%d" field-id-2))))))))))

(deftest update-field-type-dimension-test
  (testing "PUT /api/field/:id"
    (testing "Changing a remapped field's type to something that can't be remapped will clear the dimension"
      (mt/with-temp [:model/Field {field-id :id} {:name      "Field Test"
                                                  :base_type "type/Integer"}]
        (create-dimension-via-API! field-id {:name "some dimension name", :type "internal"})
        (testing "before API request"
          (is (= {:id                      true
                  :entity_id               true
                  :created_at              true
                  :updated_at              true
                  :type                    :internal
                  :name                    "some dimension name"
                  :human_readable_field_id false
                  :field_id                true}
                 (mt/boolean-ids-and-timestamps (dimension-for-field field-id)))))
        (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:semantic_type "type/AvatarURL"})
        (testing "after API request"
          (is (= nil
                 (dimension-for-field field-id))))))
    (testing "Change from supported type to supported type will leave the dimension"
      (mt/with-temp [:model/Field {field-id :id} {:name      "Field Test"
                                                  :base_type "type/Integer"}]
        (create-dimension-via-API! field-id {:name "some dimension name", :type "internal"})
        (let [expected {:id                      true
                        :entity_id               true
                        :created_at              true
                        :updated_at              true
                        :type                    :internal
                        :name                    "some dimension name"
                        :human_readable_field_id false
                        :field_id                true}]
          (testing "before API request"
            (is (= expected
                   (mt/boolean-ids-and-timestamps (dimension-for-field field-id)))))
          (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:has_field_values "list"})
          (testing "after API request"
            (is (= expected
                   (mt/boolean-ids-and-timestamps (dimension-for-field field-id))))))))))

(deftest update-field-settings-test
  (testing "Can we update Field.settings, and fetch it?"
    (mt/with-temp [:model/Field field {:name "Crissy Field"}]
      (mt/user-http-request :crowberto :put 200 (format "field/%d" (u/the-id field)) {:settings {:field_is_cool true}})
      (is (= {:field_is_cool true}
             (-> (mt/user-http-request :crowberto :get 200 (format "field/%d" (u/the-id field)))
                 :settings))))))

(deftest ^:parallel ^:mb/driver-tests search-values-test-everything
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

(deftest field-values-remapped-fields-test
  (testing "GET /api/field/:id/values"
    (testing "Should return tuples of [original remapped] for a remapped Field (#13235)"
      (mt/dataset test-data
        (mt/with-temp-copy-of-db
          ;; create a human-readable-values remapping. Do this via the API because the crazy things may or may not be
          ;; happening
          (is (partial= {:field_id                (mt/id :orders :product_id)
                         :human_readable_field_id (mt/id :products :title)
                         :type                    "external"}
                        (mt/user-http-request :crowberto :post 200
                                              (format "field/%d/dimension" (mt/id :orders :product_id))
                                              {:human_readable_field_id (mt/id :products :title)
                                               :name                    "Product ID"
                                               :type                    :external})))
          ;; trigger a field values rescan (this API endpoint is synchronous)
          (snowplow-test/with-fake-snowplow-collector
            (is (= {:status "success"}
                   (mt/user-http-request :crowberto :post 200 (format "field/%d/rescan_values" (mt/id :orders :product_id)))))
            (testing "triggers snowplow event"
              (is (=?
                   {"event" "field_manual_scan", "target_id" (mt/id :orders :product_id)}
                   (:data (last (snowplow-test/pop-event-data-and-user-id!)))))))
          ;; mark the Field as has_field_values = list
          (mt/with-temp-vals-in-db :model/Field (mt/id :orders :product_id) {:has_field_values "list"}
            (is (partial= {:values [[1 "Rustic Paper Wallet"]
                                    [2 "Small Marble Shoes"]
                                    [3 "Synergistic Granite Chair"]]}
                          (mt/user-http-request :crowberto :get 200 (format "field/%d/values" (mt/id :orders :product_id)))))))))))

(deftest rescan-values-reports-scan-failure-test
  (testing "POST /api/field/:id/rescan_values"
    (testing "reports a failed scan rather than answering success — a failed scan leaves the cached
              FieldValues untouched, so there is otherwise no trace of it (GHY-2937)"
      (mt/with-temp-vals-in-db :model/Field (mt/id :venues :price) {:has_field_values "list"}
        (mt/with-dynamic-fn-redefs [field-values/distinct-values (constantly nil)]
          (is (=? {:message #"Failed to scan field values.*"}
                  (mt/user-http-request :crowberto :post 500
                                        (format "field/%d/rescan_values" (mt/id :venues :price))))))))))

(deftest ^:mb/driver-tests json-unfolding-initially-true-test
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

(deftest ^:mb/driver-tests json-unfolding-initially-false-test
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

(deftest coercion-strategy-is-respected-after-follow-up-request-test
  (testing "Coercion is not erased on follow-up requests (#60483)"
    (mt/with-temp-copy-of-db
      (mt/user-http-request :crowberto :put 200 (str "field/" (mt/id :venues :price))
                            {:coercion_strategy "Coercion/UNIXSeconds->DateTime"})
      (let [field (mt/user-http-request :crowberto :get 200 (format "field/%d" (mt/id :venues :price)))]
        (is (= "Coercion/UNIXSeconds->DateTime" (:coercion_strategy field)))
        (is (isa? (keyword (:effective_type field)) :type/DateTime)))
      (mt/user-http-request :crowberto :put 200 (str "field/" (mt/id :venues :price))
                            {:settings {:time_enabled "minutes"}})
      (let [field (mt/user-http-request :crowberto :get 200 (format "field/%d" (mt/id :venues :price)))]
        (is (= "Coercion/UNIXSeconds->DateTime" (:coercion_strategy field)))
        (is (isa? (keyword (:effective_type field)) :type/DateTime))
        (is (= "minutes" (-> field :settings :time_enabled))))
      (testing "Field row keeps coercion strategy"
        (is (= :Coercion/UNIXSeconds->DateTime (:coercion_strategy (field-row (mt/id :venues :price)))))))))

(deftest field-values-requires-query-permission-test
  (testing "GET /api/field/:id/values requires query permission (view-data + create-queries)"
    (mt/with-temp-copy-of-db
      (t2/update! :model/Field :id (mt/id :venues :price) {:has_field_values "list"})
      (testing "User with only view-data permission (no create-queries) cannot access field values"
        (mt/with-no-data-perms-for-all-users!
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (format "field/%d/values" (mt/id :venues :price)))))))
      (testing "User with both view-data and create-queries can access field values"
        (mt/with-temp [:model/PermissionsGroup           {pg-id :id :as pg} {}
                       :model/PermissionsGroupMembership _                  {:user_id  (mt/user->id :rasta)
                                                                             :group_id pg-id}]
          (mt/with-no-data-perms-for-all-users!
            (data-perms/set-database-permission! pg (mt/id) :perms/view-data :unrestricted)
            (data-perms/set-database-permission! pg (mt/id) :perms/create-queries :query-builder)
            (is (= {:values [[1] [2] [3] [4]], :field_id (mt/id :venues :price), :has_more_values false}
                   (mt/user-http-request :rasta :get 200 (format "field/%d/values" (mt/id :venues :price)))))))))))

(deftest update-has-field-values-test
  (testing "PUT /api/field/:id can change has_field_values across the list/search/none filtering types"
    (mt/with-temp [:model/Field {fid :id} {:base_type :type/Integer :has_field_values "list"}]
      (doseq [v ["search" "none" "list"]]
        (testing (format "has_field_values = %s" v)
          (mt/user-http-request :crowberto :put 200 (format "field/%d" fid) {:has_field_values v})
          (is (= (keyword v)
                 (t2/select-one-fn :has_field_values :model/FieldUserSettings :field_id fid)))
          (is (= v
                 (:has_field_values (mt/user-http-request :crowberto :get 200 (format "field/%d" fid))))))))))

(deftest discard-field-values-test
  (testing "POST /api/field/:id/discard_values"
    (mt/with-temp [:model/Field       {fid :id} {:table_id (mt/id :venues)}
                   :model/FieldValues {fv :id}  {:field_id fid :values [1 2 3]}]
      (testing "requires metadata write permissions"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 (format "field/%d/discard_values" fid))))
        (is (t2/exists? :model/FieldValues :id fv)))
      (testing "an admin can discard the cached field values"
        (is (= {:status "success"}
               (mt/user-http-request :crowberto :post 200 (format "field/%d/discard_values" fid))))
        (is (not (t2/exists? :model/FieldValues :id fv)))))))

(deftest field-by-name-test
  (testing "GET /api/field/by-name returns the same Field as GET /api/field/:id"
    (let [{table-schema :schema table-name :name} (t2/select-one :model/Table :id (mt/id :venues))
          field-name                              (t2/select-one-fn :name :model/Field :id (mt/id :venues :price))
          params                                  [:db (:name (mt/db)) :schema table-schema :table table-name]]
      (is (= (mt/user-http-request :crowberto :get 200 (str "field/" (mt/id :venues :price)))
             (apply mt/user-http-request :crowberto :get 200 "field/by-name" :field field-name params)))
      (testing "takes the query params of GET /api/field/:id"
        (is (= (mt/user-http-request :crowberto :get 200 (str "field/" (mt/id :venues :price))
                                     :include_editable_data_model true)
               (apply mt/user-http-request :crowberto :get 200 "field/by-name" :field field-name
                      :include_editable_data_model true params)))
        (testing "for a user who may read the Field but not edit its metadata"
          (is (= (mt/user-http-request :rasta :get 403 (str "field/" (mt/id :venues :price))
                                       :include_editable_data_model true)
                 (apply mt/user-http-request :rasta :get 403 "field/by-name" :field field-name
                        :include_editable_data_model true params)))))
      (testing "an unknown name is a 404"
        (is (= "Not found."
               (apply mt/user-http-request :crowberto :get 404 "field/by-name" :field "NO_SUCH_FIELD" params))))
      (testing "a field is required"
        (apply mt/user-http-request :crowberto :get 400 "field/by-name" params))))
  (mt/with-temp [:model/Database {db-id :id}     {:name "by-name fields" :engine :h2 :details {}}
                 :model/Table    {table-id :id}  {:db_id db-id :schema "S" :name "T"}
                 :model/Field    {parent-id :id} {:table_id table-id :name "address"}
                 :model/Field    {nested-id :id} {:table_id table-id :name "city" :parent_id parent-id}]
    (testing "a repeated field param names a nested Field, root first"
      (is (=? {:id nested-id}
              (mt/user-http-request :crowberto :get 200 "field/by-name"
                                    :db "by-name fields" :schema "S" :table "T" :field ["address" "city"])))
      (is (=? {:id parent-id}
              (mt/user-http-request :crowberto :get 200 "field/by-name"
                                    :db "by-name fields" :schema "S" :table "T" :field "address"))))
    (testing "PUT /api/field/by-name updates like PUT /api/field/:id"
      (is (=? {:id nested-id :description "Updated by name"}
              (mt/user-http-request :crowberto :put 200 "field/by-name" {:description "Updated by name"}
                                    :db "by-name fields" :schema "S" :table "T" :field ["address" "city"])))
      (testing "and checks permissions"
        (mt/user-http-request :rasta :put 403 "field/by-name" {:description "No"}
                              :db "by-name fields" :schema "S" :table "T" :field "address")))))

(deftest field-by-name-twins-test
  (mt/with-temp [:model/Database {older-db :id}   {:name "by-name twin fields" :engine :h2 :details {}}
                 :model/Database {newer-db :id}   {:name "by-name twin fields" :engine :h2 :details {}}
                 ;; the Table and Field of the newer Database are the older rows, so the age of a row alone names the
                 ;; wrong one
                 :model/Table    {newer-t :id}    {:db_id newer-db :schema "S" :name "T"}
                 :model/Table    {older-t :id}    {:db_id older-db :schema "S" :name "T"}
                 :model/Field    {only-newer :id} {:table_id newer-t :name "ONLY_NEWER"}
                 :model/Field    {newer-f :id}    {:table_id newer-t :name "F"}
                 :model/Field    {older-f :id}    {:table_id older-t :name "F"}]
    (let [params [:db "by-name twin fields" :schema "S" :table "T"]]
      (testing "a Field name is looked up in every Database with the name, not only the oldest"
        (is (=? {:id only-newer}
                (apply mt/user-http-request :crowberto :get 200 "field/by-name" :field "ONLY_NEWER" params))))
      (testing "GET names the Field of the oldest Database when several Databases with the name have it"
        (is (=? {:id older-f}
                (apply mt/user-http-request :crowberto :get 200 "field/by-name" :field "F" params))))
      (testing "PUT refuses a name that several Fields the user can read share, and changes none of them"
        (is (= "More than one Field has this name."
               (apply mt/user-http-request :crowberto :put 409 "field/by-name" {:description "Ambiguous"}
                      :field "F" params)))
        (is (= #{nil} (t2/select-fn-set :description :model/Field :id [:in [older-f newer-f]]))))
      (testing "a Field the user cannot read does not take the name from one they can"
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) newer-db :perms/view-data :unrestricted)
          (data-perms/set-database-permission! (perms-group/all-users) newer-db :perms/create-queries :query-builder)
          (is (=? {:id newer-f}
                  (apply mt/user-http-request :rasta :get 200 "field/by-name" :field "F" params))))))))

(deftest field-by-name-exact-name-test
  (testing "a name names only the Field with exactly that Database name and name, where the app DB's collation ignores
           case and trailing spaces"
    (mt/with-temp [:model/Database {upper-db :id} {:name "By-Name Exact Fields" :engine :h2 :details {}}
                   :model/Database {lower-db :id} {:name "by-name exact fields" :engine :h2 :details {}}
                   :model/Table    {upper-t :id}  {:db_id upper-db :schema "S" :name "T"}
                   :model/Table    {lower-t :id}  {:db_id lower-db :schema "S" :name "T"}
                   :model/Field    {upper-f :id}  {:table_id upper-t :name "address"}
                   :model/Field    {lower-f :id}  {:table_id lower-t :name "address"}
                   :model/Field    _              {:table_id lower-t :name "city" :parent_id lower-f}]
      (let [params [:db "by-name exact fields" :schema "S" :table "T"]]
        (is (=? {:id lower-f}
                (apply mt/user-http-request :crowberto :get 200 "field/by-name" :field "address" params)))
        (testing "so a PUT changes that Field, and the one of the other Database does not make its name ambiguous"
          (is (=? {:id lower-f}
                  (apply mt/user-http-request :crowberto :put 200 "field/by-name" {:description "Exact"}
                         :field "address" params)))
          (is (= {upper-f nil, lower-f "Exact"}
                 (t2/select-pk->fn :description :model/Field :id [:in [upper-f lower-f]]))))
        (are [field] (= "Not found."
                        (apply mt/user-http-request :crowberto :get 404 "field/by-name" :field field params))
          "address "
          ["address" "city "])))))

(deftest field-by-name-inexact-match-test
  (testing "a Field is not found by a name that is not exactly its own, also when the app DB's collation matches the
           two"
    (mt/with-temp [:model/Database {db-id :id}             {:name "by-name field collation" :engine :h2 :details {}}
                   :model/Table    {table-id :id}          {:db_id db-id :schema "S" :name "T"}
                   :model/Field    {root-id :id :as root}  {:table_id table-id :name "address"}
                   :model/Field    {city-id :id :as city}  {:table_id table-id :name "city" :parent_id root-id}]
      (let [params [:db "by-name field collation" :schema "S" :table "T"]]
        (mt/with-dynamic-fn-redefs [warehouse-schema-rest.db/top-level-fields-named (constantly [root])
                                    warehouse-schema-rest.db/child-fields-named     (constantly [city])]
          (is (=? {:id city-id}
                  (apply mt/user-http-request :crowberto :get 200 "field/by-name" :field ["address" "city"] params)))
          (are [field] (= "Not found."
                          (apply mt/user-http-request :crowberto :get 404 "field/by-name" :field field params)
                          (apply mt/user-http-request :crowberto :put 404 "field/by-name" {:description "No"}
                                 :field field params))
            "address "
            ["address " "city"]
            ["address" "city "])
          (is (= #{nil} (t2/select-fn-set :description :model/Field :id [:in [root-id city-id]]))))))))

(deftest field-by-name-unreadable-database-test
  (testing "a Field of a Database the user cannot read is not found by name, as that Database is not"
    (mt/with-temp [:model/Database {db-id :id}    {:name "by-name hidden field database" :engine :h2 :details {}}
                   :model/Table    {table-id :id} {:db_id db-id :schema "S" :name "T"}
                   :model/Field    {field-id :id} {:table_id table-id :name "F"}]
      (let [params [:db "by-name hidden field database" :schema "S" :table "T" :field "F"]]
        (mt/with-premium-features #{}
          (testing "the Field is found while the user can read the Database"
            (is (=? {:id field-id}
                    (apply mt/user-http-request :crowberto :get 200 "field/by-name" params))))
          (testing "and not while it is the audit Database and the audit app is off"
            (with-redefs [audit/audit-db-id db-id]
              (is (= "Not found."
                     (apply mt/user-http-request :crowberto :get 404 "field/by-name" params)
                     (apply mt/user-http-request :crowberto :put 404 "field/by-name" {:description "No"} params)))
              (is (nil? (t2/select-one-fn :description :model/Field :id field-id))))))))))

(deftest field-by-name-depth-test
  (testing "a Field path of more names than the deepest path has is a bad request"
    (mt/with-temp [:model/Database {db-id :id} {:name "by-name field depth" :engine :h2 :details {}}
                   :model/Table    _           {:db_id db-id :schema "S" :name "T"}]
      (let [params [:db "by-name field depth" :schema "S" :table "T"]]
        (is (= "Not found."
               (apply mt/user-http-request :crowberto :get 404 "field/by-name" :field (vec (repeat 50 "NO")) params)))
        (is (=? {:errors {:field some?}}
                (apply mt/user-http-request :crowberto :get 400 "field/by-name" :field (vec (repeat 51 "NO")) params)))
        (is (=? {:errors {:field some?}}
                (apply mt/user-http-request :crowberto :put 400 "field/by-name" {:description "No"}
                       :field (vec (repeat 51 "NO")) params)))))))

(deftest field-by-name-defective-duplicate-test
  (testing "a Field name never names a defective duplicate, which the live Field with the name replaced"
    (mt/with-temp [:model/Database {db-id :id}    {:name "by-name defective fields" :engine :h2 :details {}}
                   :model/Table    {table-id :id} {:db_id db-id :schema "S" :name "T"}
                   :model/Field    _              {:table_id table-id :name "F" :active false
                                                   :is_defective_duplicate true}
                   :model/Field    {live-id :id}  {:table_id table-id :name "F"}]
      (is (=? {:id live-id}
              (mt/user-http-request :crowberto :get 200 "field/by-name"
                                    :db "by-name defective fields" :schema "S" :table "T" :field "F"))))))

(deftest field-by-name-unreadable-test
  (let [{table-schema :schema table-name :name} (t2/select-one :model/Table :id (mt/id :venues))
        field-name                              (t2/select-one-fn :name :model/Field :id (mt/id :venues :price))
        params                                  [:db (:name (mt/db)) :schema table-schema :table table-name
                                                 :field field-name]]
    (testing "a Field the user cannot read is a 404 by name, as an unknown one is, so a name reveals nothing"
      (mt/with-no-data-perms-for-all-users!
        (is (= "Not found." (apply mt/user-http-request :rasta :get 404 "field/by-name" params)))
        (is (= "Not found." (apply mt/user-http-request :rasta :put 404 "field/by-name" {:description "No"} params)))))
    (testing "a Field the user can read but not edit is a 403, as by id"
      (apply mt/user-http-request :rasta :put 403 "field/by-name" {:description "No"} params))))

(deftest update-unrelated-property-keeps-custom-mapping-test
  (testing "PUT /api/field/:id keeps the internal dimension and human-readable values of a field"
    (mt/with-temp
      [:model/Database    db    {:name "field-db" :engine :h2}
       :model/Table       table {:schema "PUBLIC" :name "reviews" :db_id (:id db)}
       :model/Field       field {:name "RATING" :display_name "Rating" :table_id (:id table)
                                 :base_type :type/Integer :semantic_type :type/Score}
       :model/FieldValues _fv   {:field_id (:id field) :values [1 2] :human_readable_values ["Bad" "Good"]}
       :model/Dimension   _dim  {:field_id (:id field) :name "Rating" :type :internal}]
      (let [update-field! #(mt/user-http-request :crowberto :put 200 (format "field/%d" (:id field)) %)]
        (testing "description update response"
          (is (=? {:dimensions [{:type "internal"}]}
                  (update-field! {:description "The rating a user left"}))))
        (testing "display name update response"
          (is (=? {:dimensions [{:type "internal"}]}
                  (update-field! {:display_name "Stars"}))))
        (testing "persisted after the updates"
          (is (=? {:type :internal}
                  (dimension-for-field (:id field))))
          (is (= ["Bad" "Good"]
                 (t2/select-one-fn :human_readable_values :model/FieldValues :field_id (:id field)))))))))

(deftest ^:mb/driver-tests update-field-in-worktree-test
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

(deftest ^:mb/driver-tests display-values-in-worktree-test
  (when config/ee-available?
    (mt/test-driver :h2
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-temp [:model/Database {db-id :id}    {}
                       :model/Table    {table-id :id} {:db_id db-id}
                       :model/Field    {field-id :id} {:table_id table-id :base_type :type/Integer :has_field_values :list}]
          (let [opts (worktree.tu/worktree-request-options worktree-id)]
            (testing "display values are refused in worktree"
              (is (= "This can only be done in the default worktree."
                     (mt/user-http-request :crowberto :post 400 (format "field/%d/values" field-id) opts
                                           {:values [[1 "one"] [2 "two"]]})))
              (is (not (t2/exists? :model/FieldValues :field_id field-id :type :full))))
            (testing "so are values without display values, since every worktree reads them"
              (is (= "This can only be done in the default worktree."
                     (mt/user-http-request :crowberto :post 400 (format "field/%d/values" field-id) opts
                                           {:values [[1] [2]]})))
              (is (not (t2/exists? :model/FieldValues :field_id field-id :type :full))))
            (testing "default worktree accepts them"
              (mt/user-http-request :crowberto :post 200 (format "field/%d/values" field-id) {:values [[1] [2]]})
              (is (t2/exists? :model/FieldValues :field_id field-id :type :full)))))))))

(deftest scans-of-a-field-in-a-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database    {db-id :id}    {}
                     :model/Table       {table-id :id} {:db_id db-id}
                     :model/Field       {field-id :id} {:table_id table-id :base_type :type/Integer :has_field_values :list}
                     :model/FieldValues _              {:field_id field-id :values [1 2]}]
        (let [scanned  (atom [])
              url      #(format "field/%d/%s" field-id %)
              refused  #(mt/user-http-request :crowberto :post 400 (url %)
                                              (worktree.tu/worktree-request-options worktree-id) {})
              accepted #(mt/user-http-request :crowberto :post 200 (url %) {})]
          (mt/with-dynamic-fn-redefs [field-values/create-or-update-full-field-values!
                                      (fn [field & _] (swap! scanned conj (:id field)) nil)]
            (testing "a worktree other than the default one can't scan a Field"
              (is (= "This can only be done in the default worktree." (refused "rescan_values")))
              (is (= [] @scanned)))
            (testing "a worktree other than the default one can't discard a Field's values"
              (is (= "This can only be done in the default worktree." (refused "discard_values")))
              (is (t2/exists? :model/FieldValues :field_id field-id)))
            (testing "the default worktree can"
              (accepted "rescan_values")
              (is (= [field-id] @scanned))
              (accepted "discard_values")
              (is (not (t2/exists? :model/FieldValues :field_id field-id))))))))))

(deftest json-unfolding-in-a-worktree-starts-no-sync-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}    {}
                     :model/Table    {table-id :id} {:db_id db-id}
                     :model/Field    {field-id :id} {:table_id       table-id
                                                     :base_type      :type/JSON
                                                     :effective_type :type/JSON
                                                     :json_unfolding false}]
        (let [synced (atom [])
              url    (str "field/" field-id)]
          (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task) nil)
                                      sync/sync-table!        (fn [table] (swap! synced conj (:id table)) nil)]
            (testing "a worktree other than the default one unfolds its own Field, without a sync"
              (is (=? {:json_unfolding true}
                      (mt/user-http-request :crowberto :put 200 url (worktree.tu/worktree-request-options worktree-id)
                                            {:json_unfolding true})))
              (is (= [] @synced)))
            (testing "the same edit in the default worktree starts a sync"
              (mt/user-http-request :crowberto :put 200 url {:json_unfolding true})
              (is (= [table-id] @synced)))))))))

(def ^:private copied-orders
  "A production table, and a copy of it with another range."
  ["CREATE TABLE PUBLIC.ORDERS (ID INT PRIMARY KEY, TOTAL INT)"
   "INSERT INTO PUBLIC.ORDERS SELECT X, X FROM SYSTEM_RANGE(1, 100)"
   "CREATE SCHEMA WS"
   "CREATE TABLE WS.PUBLIC__ORDERS (ID INT, TOTAL INT)"
   "INSERT INTO WS.PUBLIC__ORDERS SELECT X, 1000 + X FROM SYSTEM_RANGE(1, 100)"])

(defn- earliest-after-coercion-of-copied-field!
  "The earliest date of the fingerprint of TOTAL, a Field of a Table that the default worktree has a copy record of,
  read after crowberto coerces TOTAL to a date, with `request-options`, if any, sent with each request."
  [& request-options]
  (mt/with-additional-premium-features #{:workspaces}
    ((requiring-resolve 'metabase-enterprise.workspaces.table-copy-test-util/do-with-copied-table!)
     copied-orders "ORDERS"
     (fn [_database table-id]
       (let [path    (str "field/" (t2/select-one-pk :model/Field :table_id table-id :name "TOTAL"))
             request #(apply mt/user-http-request :crowberto %1 200 path (concat request-options %&))]
         (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
           (request :put {:coercion_strategy "Coercion/UNIXSeconds->DateTime"}))
         (get-in (request :get) [:fingerprint :type :type/DateTime :earliest]))))))

(deftest refingerprint-of-a-copied-field-is-read-in-every-worktree-test
  (when config/ee-available?
    (testing "after a type change of a Field of a copied Table, the new fingerprint is that of the copy"
      (testing "in the default worktree"
        (is (= "1970-01-01T00:16:41Z" (earliest-after-coercion-of-copied-field!))))
      (testing "in another worktree"
        (worktree.tu/with-worktree [worktree-id]
          (is (= "1970-01-01T00:16:41Z"
                 (earliest-after-coercion-of-copied-field! (worktree.tu/worktree-request-options worktree-id)))))))))
