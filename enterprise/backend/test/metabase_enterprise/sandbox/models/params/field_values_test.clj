(ns metabase-enterprise.sandbox.models.params.field-values-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.models.params.field-values-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.sandbox.models.params.field-values :as ee-params.field-values]
   [metabase-enterprise.test :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.permissions.core :as perms]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest get-or-create-advanced-field-values!-test
  (testing "create a new field values and fix up the human readable values"
    (met/with-gtaps! {:gtaps {:categories {:query (mt/mbql-query categories {:filter [:and
                                                                                      [:> $id 3]
                                                                                      [:< $id 6]]})}}}
      ;; the categories-id doesn't have a field values, we fake it with a full fieldvalues to make it easier to test
      (t2/insert! :model/FieldValues {:type                  :full
                                      :field_id              (mt/id :categories :id)
                                      :values                (range 10)
                                      :human_readable_values (map #(str "id_" %) (range 10))})
      (let [categories-id (mt/id :categories :id)
            f             (assoc (t2/select-one :model/Field :id (mt/id :categories :id)) :has_field_values :list)
            card-id       (-> f :table_id (#'ee-params.field-values/table-id->sandbox) :card :id)
            fv            (params.field-values/get-or-create-field-values! f)]
        (is (= [(range 4 6)]
               (t2/select-fn-vec :values :model/FieldValues
                                 :field_id categories-id :type :advanced
                                 {:order-by [:id]})))
        (is (= [4 5] (:values fv)))
        (is (= ["id_4" "id_5"] (:human_readable_values fv)))
        (is (some? (:hash_key fv)))
        (testing "call second time shouldn't create a new FieldValues"
          (params.field-values/get-or-create-field-values! f)
          (is (= 1 (t2/count :model/FieldValues :field_id categories-id :type :advanced))))
        (testing "after changing the question, should create new FieldValues"
          (let [new-query (mt/mbql-query categories
                            {:filter [:and [:> $id 1] [:< $id 4]]})]
            (Thread/sleep 1)
            (mt/with-test-user :crowberto
              (t2/update! :model/Card :id card-id {:dataset_query new-query
                                                   :updated_at    (t/local-date-time)})))
          (params.field-values/get-or-create-field-values! f)
          (is (= [(range 4 6)
                  (range 2 4)]
                 (t2/select-fn-vec :values :model/FieldValues
                                   :field_id categories-id :type :advanced
                                   {:order-by [:id]}))))))))

(deftest advanced-field-values-only-for-fields-that-should-have-them-test
  (met/with-gtaps! {:gtaps {:categories
                            {:query (let [mp (mt/metadata-provider)]
                                      (lib/filter (lib/query mp (lib.metadata/table mp (mt/id :categories)))
                                                  (lib/< (lib.metadata/field mp (mt/id :categories :id)) 6)))}}}
    (mt/with-temp-vals-in-db :model/Field (mt/id :categories :id) {:has_field_values "none"}
      (mt/with-temp-vals-in-db :model/Field (mt/id :categories :name) {:has_field_values "list"}
        (let [id->values (params.field-values/field-id->field-values-for-current-user
                          [(mt/id :categories :id) (mt/id :categories :name)])]
          (is (= 5 (count (:values (id->values (mt/id :categories :name))))))
          (is (= {} (id->values (mt/id :categories :id))))
          (is (nil? (params.field-values/get-or-create-field-values!
                     (t2/select-one :model/Field :id (mt/id :categories :id)))))
          (testing "no warehouse query runs for the field without FieldValues"
            (is (= #{(mt/id :categories :name)}
                   (t2/select-fn-set :field_id :model/FieldValues
                                     :field_id [:in [(mt/id :categories :id) (mt/id :categories :name)]]
                                     :type :advanced)))))))))

(deftest advanced-field-values-hash-test
  (mt/with-premium-features #{:sandboxes}
    ;; copy at top level so that `with-gtaps-for-user!` does not have to create a new copy every time it gets called
    (mt/with-temp-copy-of-db
      (testing "gtap with remappings"
        (let [hash-input-for-user-id (fn [user-id login-attributes field]
                                       (met/with-gtaps-for-user! user-id
                                         {:gtaps      {:categories {:remappings {"State" [:dimension [:field (mt/id :categories :name) nil]]}}}
                                          :attributes login-attributes}
                                         (ee-params.field-values/hash-input-for-sandbox field)))
              field (t2/select-one :model/Field :id (mt/id :categories :name))]
          (mt/with-temp [:model/User {user-id-1 :id} {}
                         :model/User {user-id-2 :id} {}]
            (testing "2 users with the same attribute"
              (testing "should have the same hash for the same field"
                (is (= (hash-input-for-user-id user-id-1 {"State" "CA"} field)
                       (hash-input-for-user-id user-id-2 {"State" "CA"} field))))
              (testing "having extra login attributes won't effect the hash"
                (is (= (hash-input-for-user-id user-id-1 {"State" "CA"
                                                          "City"  "San Jose"} field)
                       (hash-input-for-user-id user-id-2 {"State" "CA"} field)))))
            (testing "2 users with the same attribute should have the different hash for different "
              (is (= (hash-input-for-user-id user-id-1 {"State" "CA"} field)
                     (hash-input-for-user-id user-id-2 {"State" "CA"} field))))
            (testing "same users but the login_attributes change should have different hash"
              (is (not= (hash-input-for-user-id user-id-1 {"State" "CA"} field)
                        (hash-input-for-user-id user-id-1 {"State" "NY"} field))))
            (testing "2 users with different login_attributes should have different hash"
              (is (not= (hash-input-for-user-id user-id-1 {"State" "CA"} field)
                        (hash-input-for-user-id user-id-2 {"State" "NY"} field)))
              (is (not= (hash-input-for-user-id user-id-1 {} field)
                        (hash-input-for-user-id user-id-2 {"State" "NY"} field))))))))))

(deftest advanced-field-values-hash-test-2
  (mt/with-premium-features #{:sandboxes}
    (testing "gtap with card and remappings"
      ;; hack so that we don't have to setup all the sandbox permissions the table
      (mt/with-dynamic-fn-redefs [ee-params.field-values/field-is-sandboxed? (constantly true)]
        (let [field (t2/select-one :model/Field :id (mt/id :categories :name))
              hash-input-for-user-id-with-attributes (fn [user-id login-attributes field]
                                                       (mt/with-temp-vals-in-db :model/User user-id {:login_attributes login-attributes}
                                                         (request/with-current-user user-id
                                                           (ee-params.field-values/hash-input-for-sandbox field))))]
          (testing "2 users in the same group"
            (mt/with-temp
              [:model/Card                       {card-id :id} {}
               :model/PermissionsGroup           {group-id :id} {}
               :model/User                       {user-id-1 :id} {}
               :model/User                       {user-id-2 :id} {}
               :model/PermissionsGroupMembership _ {:group_id group-id
                                                    :user_id user-id-1}
               :model/PermissionsGroupMembership _ {:group_id group-id
                                                    :user_id user-id-2}
               :model/Sandbox     _ {:card_id card-id
                                     :group_id group-id
                                     :table_id (mt/id :categories)
                                     :attribute_remappings {"State" [:dimension [:field (mt/id :categories :name) nil]]}}]
              (testing "with same attributes, the hash should be the same field"
                (is (= (hash-input-for-user-id-with-attributes user-id-1 {"State" "CA"} field)
                       (hash-input-for-user-id-with-attributes user-id-2 {"State" "CA"} field))))
              (testing "with different attributes, the hash should be the different"
                (is (not= (hash-input-for-user-id-with-attributes user-id-1 {"State" "CA"} field)
                          (hash-input-for-user-id-with-attributes user-id-2 {"State" "NY"} field))))))
          (testing "gtap with native question"
            (mt/with-temp
              [:model/Card                       {card-id :id} {:query_type :native
                                                                :name "A native query"
                                                                :dataset_query
                                                                {:type :native
                                                                 :database (mt/id)
                                                                 :native
                                                                 {:query "SELECT * FROM People WHERE state = {{STATE}}"
                                                                  :template-tags
                                                                  {"STATE" {:id "72461b3b-3877-4538-a5a3-7a3041924517"
                                                                            :name "STATE"
                                                                            :display-name "STATE"
                                                                            :type "text"}}}}}
               :model/PermissionsGroup           {group-id :id} {}
               :model/User                       {user-id :id} {}
               :model/PermissionsGroupMembership _ {:group_id group-id
                                                    :user_id user-id}
               :model/Sandbox     _ {:card_id card-id
                                     :group_id group-id
                                     :table_id (mt/id :categories)
                                     :attribute_remappings {"State" [:variable [:template-tag "STATE"]]}}]
              (testing "same users but if the login_attributes change, they should have different hash (#24966)"
                (is (not= (hash-input-for-user-id-with-attributes user-id {"State" "CA"} field)
                          (hash-input-for-user-id-with-attributes user-id {"State" "NY"} field))))))
          (testing "2 users in different groups but gtaps use the same card"
            (mt/with-temp
              [:model/Card                       {card-id :id} {}

               ;; user 1 in group 1
               :model/User                       {user-id-1 :id} {}
               :model/PermissionsGroup           {group-id-1 :id} {}
               :model/PermissionsGroupMembership _ {:group_id group-id-1
                                                    :user_id user-id-1}
               :model/Sandbox     _ {:card_id card-id
                                     :group_id group-id-1
                                     :table_id (mt/id :categories)
                                     :attribute_remappings {"State" [:dimension [:field (mt/id :categories :name) nil]]}}
               ;; user 2 in group 2 with gtap using the same card
               :model/User                       {user-id-2 :id} {}
               :model/PermissionsGroup           {group-id-2 :id} {}
               :model/PermissionsGroupMembership _ {:group_id group-id-2
                                                    :user_id user-id-2}
               :model/Sandbox     _ {:card_id card-id
                                     :group_id group-id-2
                                     :table_id (mt/id :categories)
                                     :attribute_remappings {"State" [:dimension [:field (mt/id :categories :name) nil]]}}]
              (testing "with the same attributes, the hash should be the same"
                (is (= (hash-input-for-user-id-with-attributes user-id-1 {"State" "CA"} field)
                       (hash-input-for-user-id-with-attributes user-id-2 {"State" "CA"} field))))
              (testing "with different attributes, the hash should be the different"
                (is (not= (hash-input-for-user-id-with-attributes user-id-1 {"State" "CA"} field)
                          (hash-input-for-user-id-with-attributes user-id-2 {"State" "NY"} field))))))
          (testing "2 users in different groups and gtaps use 2 different cards"
            (mt/with-temp
              [:model/Card                       {card-id-1 :id} {}
               :model/User                       {user-id-1 :id} {}
               :model/PermissionsGroup           {group-id-1 :id} {}
               :model/PermissionsGroupMembership _ {:group_id group-id-1
                                                    :user_id user-id-1}
               :model/Sandbox     _ {:card_id card-id-1
                                     :group_id group-id-1
                                     :table_id (mt/id :categories)
                                     :attribute_remappings {"State" [:dimension [:field (mt/id :categories :name) nil]]}}
               ;; user 2 in group 2 with gtap using card 2
               :model/Card                       {card-id-2 :id} {}
               :model/User                       {user-id-2 :id} {}
               :model/PermissionsGroup           {group-id-2 :id} {}
               :model/PermissionsGroupMembership _ {:group_id group-id-2
                                                    :user_id user-id-2}
               :model/Sandbox     _ {:card_id card-id-2
                                     :group_id group-id-2
                                     :table_id (mt/id :categories)
                                     :attribute_remappings {"State" [:dimension [:field (mt/id :categories :name) nil]]}}]
              (testing "the hash are different even though they have the same attribute"
                (is (not= (hash-input-for-user-id-with-attributes user-id-1 {"State" "CA"} field)
                          (hash-input-for-user-id-with-attributes user-id-2 {"State" "CA"} field)))
                (is (not= (hash-input-for-user-id-with-attributes user-id-1 {"State" "CA"} field)
                          (hash-input-for-user-id-with-attributes user-id-2 {"State" "NY"} field)))))))))))

(deftest cross-table-remapping-hash-test
  (testing "remappings whose target is not a column of the sandboxed table must still affect the hash (SEC-874)"
    (mt/with-premium-features #{:sandboxes}
      ;; hack so that we don't have to setup all the sandbox permissions for the table
      (mt/with-dynamic-fn-redefs [ee-params.field-values/field-is-sandboxed? (constantly true)]
        (let [field      (t2/select-one :model/Field :id (mt/id :orders :user_id))
              hash-input (fn [user-id login-attributes]
                           (mt/with-temp-vals-in-db :model/User user-id {:login_attributes login-attributes}
                             (request/with-current-user user-id
                               (ee-params.field-values/hash-input-for-sandbox field))))
              token      (fn [user-id login-attributes]
                           (mt/with-temp-vals-in-db :model/User user-id {:login_attributes login-attributes}
                             (request/with-current-user user-id
                               (ee-params.field-values/sandbox-token-for-table (mt/id :orders)))))]
          (testing "remapping targeting a joined table's column"
            (mt/with-temp
              [:model/Card                       {card-id :id} {}
               :model/PermissionsGroup           {group-id :id} {}
               :model/User                       {user-id-1 :id} {}
               :model/User                       {user-id-2 :id} {}
               :model/PermissionsGroupMembership _ {:group_id group-id
                                                    :user_id user-id-1}
               :model/PermissionsGroupMembership _ {:group_id group-id
                                                    :user_id user-id-2}
               :model/Sandbox     _ {:card_id card-id
                                     :group_id group-id
                                     :table_id (mt/id :orders)
                                     :attribute_remappings {"state" [:dimension
                                                                     [:field (mt/id :people :state)
                                                                      {:join-alias "People"}]]}}]
              (testing "different attribute values produce different hash inputs"
                (is (not= (hash-input user-id-1 {"state" "CA"})
                          (hash-input user-id-2 {"state" "TX"}))))
              (testing "equal attribute values still share a hash input"
                (is (= (hash-input user-id-1 {"state" "CA"})
                       (hash-input user-id-2 {"state" "CA"}))))
              (testing "different attribute values produce different sandbox tokens"
                (is (not= (token user-id-1 {"state" "CA"})
                          (token user-id-2 {"state" "TX"}))))))
          (testing "remapping targeting a column by name"
            (mt/with-temp
              [:model/Card                       {card-id :id} {}
               :model/PermissionsGroup           {group-id :id} {}
               :model/User                       {user-id-1 :id} {}
               :model/User                       {user-id-2 :id} {}
               :model/PermissionsGroupMembership _ {:group_id group-id
                                                    :user_id user-id-1}
               :model/PermissionsGroupMembership _ {:group_id group-id
                                                    :user_id user-id-2}
               :model/Sandbox     _ {:card_id card-id
                                     :group_id group-id
                                     :table_id (mt/id :orders)
                                     :attribute_remappings {"state" [:dimension
                                                                     [:field "STATE"
                                                                      {:base-type :type/Text}]]}}]
              (testing "different attribute values produce different hash inputs"
                (is (not= (hash-input user-id-1 {"state" "CA"})
                          (hash-input user-id-2 {"state" "TX"})))))))))))

(deftest unresolved-sandbox-attributes-test
  (testing "a sandboxed user whose sandbox can't be resolved gets no values"
    (met/with-gtaps! {:gtaps {:venues {:remappings {:cat [:variable [:field (mt/id :venues :category_id) nil]]}}}}
      (let [field (t2/select-one :model/Field :id (mt/id :venues :price))]
        (is (ee-params.field-values/field-is-sandboxed? field))
        ;; the request's permissions cache keeps the sandbox, while the attribute lookup reads the app DB
        (t2/delete! :model/Sandbox :group_id (u/the-id &group))
        (t2/insert! :model/FieldValues {:field_id (u/the-id field)
                                        :type     :advanced
                                        :hash_key (str (hash {:field-id (u/the-id field), :sandbox-attributes nil}))
                                        :values   [1 2 3 4]})
        (is (nil? (params.field-values/get-or-create-field-values! field)))
        (is (= {(u/the-id field) {}}
               (params.field-values/field-id->field-values-for-current-user [(u/the-id field)])))))))

(deftest batched-field-values-without-sandboxes-feature-test
  (testing "the batched fetches give a sandboxed user no values while sandboxing is unavailable"
    (mt/with-temp-copy-of-db
      (field-values/get-or-create-full-field-values! (t2/select-one :model/Field :id (mt/id :venues :price)))
      (met/with-gtaps! {:gtaps      {:venues {:remappings {:cat [:variable [:field (mt/id :venues :category_id) nil]]}}}
                        :attributes {:cat 4}}
        (mt/with-premium-features #{}
          (is (= {(mt/id :venues :price) {}}
                 (params.field-values/field-id->field-values-for-current-user [(mt/id :venues :price)])))
          (is (= {(mt/id :venues :price) {}}
                 (params.field-values/get-or-create-field-values-by-field-id!
                  [(t2/select-one :model/Field :id (mt/id :venues :price))]))))))))

(deftest batched-field-values-without-table-id-test
  (testing "a field with no :table_id throws"
    (is (thrown? AssertionError
                 (params.field-values/get-or-create-field-values-by-field-id!
                  [(dissoc (t2/select-one :model/Field :id (mt/id :venues :price)) :table_id)])))))

(deftest batched-field-values-query-count-test
  (testing "the batched fetch resolves a user's restrictions once per table, not once per field"
    (doseq [features [#{} #{:sandboxes :advanced-permissions :database-routing}]]
      (mt/with-premium-features features
        (mt/with-test-user :rasta
          (let [field-ids   (t2/select-pks-vec :model/Field :table_id (mt/id :venues))
                query-count (fn [ids]
                              ;; warms the memoized field and table lookups
                              (params.field-values/field-id->field-values-for-current-user ids)
                              (t2/with-call-count [call-count]
                                (params.field-values/field-id->field-values-for-current-user ids)
                                (call-count)))]
            (is (= (query-count (take 1 field-ids))
                   (query-count field-ids)))))))))

(deftest cross-table-remapping-get-or-create-test
  (testing "two tenants sandboxed via a joined-table remapping must not share one FieldValues row (SEC-874)"
    (met/with-gtaps-for-all-users!
      {:gtaps {:orders {:query      (mt/mbql-query orders
                                      {:joins [{:source-table $$people
                                                :alias        "People"
                                                :condition    [:= $user_id &People.people.id]
                                                :fields       :none}]})
                        :remappings {"state" [:dimension
                                              [:field (mt/id :people :state)
                                               {:join-alias "People"}]]}}}}
      (let [field   (assoc (t2/select-one :model/Field :id (mt/id :orders :user_id)) :has_field_values :list)
            fv-for  (fn [user-kw state]
                      (met/with-user-attributes! user-kw {"state" state}
                        (mt/with-test-user user-kw
                          (params.field-values/get-or-create-field-values! field))))
            fv-1    (fv-for :rasta "CA")
            fv-2    (fv-for :lucky "TX")]
        (testing "each tenant gets their own FieldValues row"
          (is (not= (:hash_key fv-1) (:hash_key fv-2)))
          (is (= 2 (t2/count :model/FieldValues :field_id (mt/id :orders :user_id) :type :advanced))))
        (testing "and the cached values differ, since the joined-table filter differs"
          (is (seq (:values fv-1)))
          (is (seq (:values fv-2)))
          (is (not= (:values fv-1) (:values fv-2))))))))

(deftest sandbox-tokens-for-tables-matches-one-table-calls-test
  (testing "the sandbox tokens of many Tables read together are those of each Table read on its own"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}}
                      :attributes {"cat" 50}}
      (let [table-ids [(mt/id :venues) (mt/id :checkins) (mt/id :users)]
            answers   (fn []
                        [(into {} (map (juxt identity ee-params.field-values/sandbox-token-for-table)) table-ids)
                         (ee-params.field-values/sandbox-tokens-for-tables table-ids)])]
        (testing "sandboxed user"
          (let [[alone together] (answers)]
            (is (some? (get alone (mt/id :venues))))
            (is (= alone together))))
        (testing "superuser"
          (request/with-current-user (mt/user->id :crowberto)
            (let [[alone together] (answers)]
              (is (= alone together)))))))))

(deftest data-access-token-reader-binding-test
  (testing "a reader created under one binding answers as the plain token under the binding it is used under"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}}
                      :attributes {"cat" 50}}
      (let [target  {:database-id (mt/id) :table-ids #{(mt/id :venues) (mt/id :checkins)}}
            as-user (perms/data-access-token target)
            admin   (request/as-admin (perms/data-access-token target))]
        (is (seq (:sandbox as-user)))
        (is (not= as-user admin))
        (testing "created as admin, used as the sandboxed user"
          (is (= as-user ((request/as-admin (perms/data-access-token-reader [target])) target))))
        (testing "created as the sandboxed user, used as admin"
          (let [reader (perms/data-access-token-reader [target])]
            (is (= admin (request/as-admin (reader target))))))))))

(defn- save-sandbox! [sandbox-id body]
  (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id) body))

(defn- with-sandbox-query-for-all-users!
  "`body-fn` is called once the temp copy of the database exists, so it can use `mt/id`."
  [body-fn f]
  (met/with-gtaps-for-all-users! {:gtaps {:venues {}}}
    (let [id (t2/select-one-pk :model/Sandbox :group_id (u/the-id (perms/all-users-group)) :table_id (mt/id :venues))]
      (save-sandbox! id (body-fn))
      (f id))))

(defn- lens!
  [user-kw attributes]
  (met/with-user-attributes! user-kw attributes
    (mt/with-test-user user-kw
      {:fingerprint (ee-params.field-values/sandbox-token-for-table (mt/id :venues))
       :token       (perms/data-access-token {:database-id (mt/id), :table-ids #{(mt/id :venues)}})})))

(defn- cat-remapping []
  {"cat" [:dimension [:field (mt/id :venues :category_id) nil]]})

(defn- id-below [n]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/filter (lib/< (lib.metadata/field mp (mt/id :venues :id)) n)))))

(defn- mbql-sandbox []
  {:dataset_query (id-below 50), :attribute_remappings (cat-remapping)})

(deftest sandbox-query-advanced-field-values-test
  (testing "Users with the same remapped attribute values under the same sandbox query share advanced FieldValues"
    (with-sandbox-query-for-all-users! mbql-sandbox
      (fn [_]
        (let [field     (assoc (t2/select-one :model/Field :id (mt/id :venues :price)) :has_field_values :list)
              values-of (fn [user-kw cat]
                          (met/with-user-attributes! user-kw {"cat" cat, "unrelated" (name user-kw)}
                            (mt/with-test-user user-kw
                              (params.field-values/get-or-create-field-values! field))))
              advanced  #(t2/count :model/FieldValues :field_id (mt/id :venues :price) :type :advanced)
              rasta     (values-of :rasta "11")]
          (is (seq (:values rasta)))
          (is (= (:hash_key rasta) (:hash_key (values-of :lucky "11"))))
          (is (= 1 (advanced)))
          (testing "different values do not"
            (is (not= (:hash_key rasta) (:hash_key (values-of :lucky "2"))))
            (is (= 2 (advanced)))))))))

(deftest sandbox-query-fingerprint-test
  (with-sandbox-query-for-all-users! mbql-sandbox
    (fn [id]
      (let [attributes {"cat" "11", "unrelated" "1"}
            before     (lens! :rasta attributes)]
        (testing "The fingerprint is the sandbox id, the content hash and the remapped attributes"
          (is (= [id (t2/select-one-fn :content_hash :model/Sandbox :id id) {"cat" "11"}]
                 (:fingerprint before)))
          (is (some? (:token before))))
        (testing "Saving an identical query again keeps the fingerprint and the token"
          (save-sandbox! id (mbql-sandbox))
          (is (= before (lens! :rasta attributes))))
        (testing "Changing a remapping target changes them"
          (save-sandbox! id {:attribute_remappings {"cat" [:dimension [:field (mt/id :venues :price) nil]]}})
          (let [after (lens! :rasta attributes)]
            (is (not= (:fingerprint before) (:fingerprint after)))
            (is (not= (:token before) (:token after)))))
        (testing "Replacing the sandbox query changes them"
          (save-sandbox! id (mbql-sandbox))
          (is (= before (lens! :rasta attributes)))
          (save-sandbox! id {:dataset_query (id-below 40), :attribute_remappings (cat-remapping)})
          (let [after (lens! :rasta attributes)]
            (is (not= (:fingerprint before) (:fingerprint after)))
            (is (not= (:token before) (:token after)))))))))

(deftest native-sandbox-query-fingerprint-test
  (testing "The fingerprint of a native sandbox query holds all login attributes"
    (with-sandbox-query-for-all-users!
      (fn []
        {:dataset_query        (lib/native-query (mt/metadata-provider)
                                                 "SELECT * FROM VENUES WHERE CATEGORY_ID = {{cat}}")
         :attribute_remappings {"cat" [:variable [:template-tag "cat"]]}})
      (fn [_]
        (let [attributes {"cat" "11", "unrelated" "1"}]
          (is (= attributes (last (:fingerprint (lens! :rasta attributes)))))
          (is (not= (lens! :rasta attributes)
                    (lens! :rasta (assoc attributes "unrelated" "2")))))))))

(deftest sandbox-query-fingerprint-fails-closed-test
  (testing "An enforced-sandboxed user whose fingerprint cannot be computed gets a user-scoped token"
    (with-sandbox-query-for-all-users! mbql-sandbox
      (fn [id]
        (t2/query-one {:update :sandboxes
                       :set    {:conversion_state "failed", :dataset_query nil, :content_hash nil}
                       :where  [:= :id id]})
        (let [{:keys [fingerprint token]} (lens! :rasta {"cat" "11"})]
          (is (= [::ee-params.field-values/indeterminate-sandbox (mt/user->id :rasta)] fingerprint))
          (is (some? token))
          (is (not= token (:token (lens! :lucky {"cat" "11"})))))))))
