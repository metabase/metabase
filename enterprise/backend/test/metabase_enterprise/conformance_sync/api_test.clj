(ns metabase-enterprise.conformance-sync.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.conformance-sync.api :as conformance-sync.api]
   [metabase-enterprise.conformance-sync.db :as conformance-sync.db]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest routes-need-the-feature-test
  (testing "every route gives 402 without the :conformance-sync feature"
    (mt/with-premium-features #{}
      (doseq [url [(format "ee/conformance-sync/database/%d/inventory" (mt/id))
                   (format "ee/conformance-sync/database/%d/groups" (mt/id))
                   "ee/conformance-sync/group/1"]]
        (testing url
          (mt/assert-has-premium-feature-error "Conformance sync" (mt/user-http-request :crowberto :get 402 url))))
      (testing "PUT group/:id/close-rule"
        (mt/assert-has-premium-feature-error
         "Conformance sync"
         (mt/user-http-request :crowberto :put 402 "ee/conformance-sync/group/1/close-rule" {:mode "LAST_N" :value 2}))))))

;;; ------------------------------------------------- Inventory -------------------------------------------------

(deftest fetch-database-inventory-test
  (mt/with-premium-features #{:conformance-sync}
    (testing "GET /api/ee/conformance-sync/database/:id/inventory"
      (let [result (mt/user-http-request :rasta :get 200 (format "ee/conformance-sync/database/%d/inventory" (mt/id)))]
        (is (=? {:inventory         string?
                 :schemas           1
                 :tables            pos-int?
                 :entries           pos-int?
                 :estimated_tokens  pos-int?
                 :signatures_folded false
                 :truncated         false}
                result))
        (is (str/starts-with? (:inventory result) "# DATABASE: test-data (h2) (1 schemas, "))
        (is (str/includes? (:inventory result) "\nPUBLIC:\n"))
        (is (re-find #"(?m)^  VENUES \(ID:BigInteger, NAME:Text, " (:inventory result))))
      (testing "max-tokens"
        (is (=? {:truncated true}
                (mt/user-http-request :rasta :get 200 (format "ee/conformance-sync/database/%d/inventory" (mt/id)) :max-tokens 30)))))))

(deftest fetch-database-inventory-permissions-test
  (mt/with-premium-features #{:conformance-sync}
    (testing "GET /api/ee/conformance-sync/database/:id/inventory"
      (mt/with-temp [:model/Database {db-id :id}    {:name "inv"}
                     :model/Table    {table-id :id} {:db_id db-id, :schema "s", :name "visible"}
                     :model/Table    {hidden-id :id} {:db_id db-id, :schema "s", :name "hidden", :visibility_type "hidden"}
                     :model/Table    _              {:db_id db-id, :schema "s", :name "inactive", :active false}
                     :model/Field    _              {:table_id table-id, :name "id", :base_type :type/Integer, :position 0}
                     :model/Field    _              {:table_id table-id, :name "secret", :base_type :type/Text, :position 1
                                                     :visibility_type :sensitive}
                     :model/Field    _              {:table_id hidden-id, :name "id", :base_type :type/Integer}]
        (testing "hidden and inactive tables and sensitive fields are left out"
          (is (= "# DATABASE: inv (1 schemas, 1 physical tables -> 1 logical entries)\n\n# === SCHEMAS ===\ns:\n  visible (id:Integer)"
                 (:inventory (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/database/%d/inventory" db-id))))))
        (testing "include-hidden=true"
          (is (=? {:tables 2}
                  (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/database/%d/inventory" db-id) :include-hidden true))))
        (testing "a user without access to the database"
          (mt/with-no-data-perms-for-all-users!
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 (format "ee/conformance-sync/database/%d/inventory" db-id))))))))))

(deftest fetch-database-inventory-conformance-groups-test
  (mt/with-premium-features #{:conformance-sync}
    (testing "GET /api/ee/conformance-sync/database/:id/inventory reads the Fields of a Conformance Group once, from its Canonical Table"
      (mt/with-temp [:model/Database {db-id :id}     {:name "inv"}
                     :model/Table    {canonical :id} {:db_id db-id, :schema "s", :name "shard_03"}
                     :model/Table    {member-1 :id}  {:db_id db-id, :schema "s", :name "shard_01"}
                     :model/Table    {member-2 :id}  {:db_id db-id, :schema "s", :name "shard_02"}
                     :model/Table    {other :id}     {:db_id db-id, :schema "s", :name "users"}
                     :model/Field    _               {:table_id canonical, :name "id", :base_type :type/Integer, :position 0}
                     :model/Field    _               {:table_id canonical, :name "label", :base_type :type/Text, :position 1}
                     :model/Field    _               {:table_id member-1, :name "id", :base_type :type/Integer, :position 0}
                     :model/Field    _               {:table_id member-1, :name "label", :base_type :type/Text, :position 1}
                     :model/Field    _               {:table_id member-2, :name "id", :base_type :type/Integer, :position 0}
                     :model/Field    secret          {:table_id member-2, :name "label", :base_type :type/Text, :position 1}
                     :model/Field    _               {:table_id other, :name "email", :base_type :type/Text}
                     :model/TableConformanceGroup {group :id} {:db_id              db-id
                                                               :schema_scope       "INTRA_SCHEMA"
                                                               :schema_name        "s"
                                                               :name_template      "shard_{NUM}"
                                                               :col_sig            (apply str (repeat 64 "a"))
                                                               :group_key          "k"
                                                               :canonical_table_id canonical
                                                               :member_count       3}]
        (t2/update! :model/Table :id [:in [canonical member-1 member-2]] {:conformance_group_id group})
        (let [expected   (str "# DATABASE: inv (1 schemas, 4 physical tables -> 2 logical entries)\n\n# === SCHEMAS ===\ns:\n"
                              "  shard_{01..03} [n=3] (id:Integer, label:Text)\n"
                              "  users (email:Text)")
              inventory! #(:inventory (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/database/%d/inventory" db-id)))
              read-ids   (atom nil)
              read       (mt/original-fn #'conformance-sync.db/active-top-level-fields-for-tables)]
          (testing "the text is the same as without groups"
            (is (= expected (inventory!))))
          (testing "the Fields of the Member Tables are not read"
            (mt/with-dynamic-fn-redefs [conformance-sync.db/active-top-level-fields-for-tables
                                        (fn [table-ids]
                                          (reset! read-ids (set table-ids))
                                          (read table-ids))]
              (is (= expected (inventory!)))
              (is (= #{canonical other} @read-ids))))
          (testing "a Member Table with a sensitive Field is read itself"
            (t2/update! :model/Field :id (:id secret) {:visibility_type :sensitive})
            (is (= (str "# DATABASE: inv (1 schemas, 4 physical tables -> 3 logical entries)\n\n# === SCHEMAS ===\ns:\n"
                        "  shard_02 (id:Integer)\n"
                        "  shard_{01,03} [n=2] (id:Integer, label:Text)\n"
                        "  users (email:Text)")
                   (inventory!)))))))))

;;; -------------------------------------------------- Groups --------------------------------------------------

(def ^:private sig (apply str (repeat 64 "a")))

(defn- do-with-groups
  "Call `f` with the ids of a Database with a `SHARD` group `orders` and a `SHARD` group `customers` over the schemas
  `tenant_acme` and `tenant_beta`, and a `PARTITION` group `shard_{NUM}` of 3 Tables in the schema `s`."
  [f]
  (mt/with-temp [:model/Database {db-id :id}           {:name "groups"}
                 :model/Table    {acme-orders :id}     {:db_id db-id :schema "tenant_acme" :name "orders"}
                 :model/Table    {beta-orders :id}     {:db_id db-id :schema "tenant_beta" :name "orders"}
                 :model/Table    {acme-customers :id}  {:db_id db-id :schema "tenant_acme" :name "customers"}
                 :model/Table    {beta-customers :id}  {:db_id db-id :schema "tenant_beta" :name "customers"}
                 :model/Table    {shard-1 :id}         {:db_id db-id :schema "s" :name "shard_01"}
                 :model/Table    {shard-2 :id}         {:db_id db-id :schema "s" :name "shard_02"}
                 :model/Table    {shard-3 :id}         {:db_id db-id :schema "s" :name "shard_03"}
                 :model/TableConformanceGroup {orders :id} {:db_id db-id :schema_scope "CROSS_SCHEMA"
                                                            :name_template "orders" :col_sig sig :group_key "o"
                                                            :canonical_table_id acme-orders :member_count 2
                                                            :axis "SHARD"}
                 :model/TableConformanceGroup {customers :id} {:db_id db-id :schema_scope "CROSS_SCHEMA"
                                                               :name_template "customers" :col_sig sig
                                                               :group_key "c" :canonical_table_id acme-customers
                                                               :member_count 2 :axis "SHARD"}
                 :model/TableConformanceGroup {shards :id} {:db_id db-id :schema_scope "INTRA_SCHEMA"
                                                            :schema_name "s" :name_template "shard_{NUM}"
                                                            :col_sig sig :group_key "s"
                                                            :canonical_table_id shard-3 :member_count 3
                                                            :axis "PARTITION"}]
    (t2/update! :model/Table :id [:in [acme-orders beta-orders]] {:conformance_group_id orders})
    (t2/update! :model/Table :id [:in [acme-customers beta-customers]] {:conformance_group_id customers})
    (t2/update! :model/Table :id [:in [shard-1 shard-2 shard-3]] {:conformance_group_id shards})
    (f {:db-id db-id :orders orders :customers customers :shards shards
        :acme-orders acme-orders :beta-orders beta-orders
        :acme-customers acme-customers :beta-customers beta-customers
        :shard-1 shard-1 :shard-2 shard-2 :shard-3 shard-3})))

(deftest schema-set-label-test
  (are [schemas label] (= label (#'conformance-sync.api/schema-set-label schemas))
    ["tenant_acme" "tenant_beta"] "tenant_*"
    ["abc1" "abc2"]               "abc*"
    ["ab1" "ab2"]                 "ab1 and 1 more"
    ["alpha" "beta" "gamma"]      "alpha and 2 more"))

(deftest groups-test
  (testing "GET /api/ee/conformance-sync/database/:id/groups"
    (mt/with-premium-features #{:conformance-sync}
      (do-with-groups (fn [{:keys [db-id orders customers shards acme-orders acme-customers shard-3]}]
                        (is (= {:groups      [{:id                 orders
                                               :axis               "SHARD"
                                               :schema_scope       "CROSS_SCHEMA"
                                               :name_template      "orders"
                                               :member_count       2
                                               :canonical_table_id acme-orders
                                               :canonical_schema   "tenant_acme"
                                               :schema             nil
                                               :ordered_parameter  nil
                                               :close_rule         nil
                                               :open_count         2
                                               :declaration_id     nil}
                                              {:id                 customers
                                               :axis               "SHARD"
                                               :schema_scope       "CROSS_SCHEMA"
                                               :name_template      "customers"
                                               :member_count       2
                                               :canonical_table_id acme-customers
                                               :canonical_schema   "tenant_acme"
                                               :schema             nil
                                               :ordered_parameter  nil
                                               :close_rule         nil
                                               :open_count         2
                                               :declaration_id     nil}
                                              {:id                 shards
                                               :axis               "PARTITION"
                                               :schema_scope       "INTRA_SCHEMA"
                                               :name_template      "shard_{NUM}"
                                               :member_count       3
                                               :canonical_table_id shard-3
                                               :canonical_schema   "s"
                                               :schema             "s"
                                               :ordered_parameter  "NUM"
                                               :close_rule         nil
                                               :open_count         3
                                               :declaration_id     nil}]
                                :schema_sets [{:label          "tenant_*"
                                               :declaration_id nil
                                               :schemas        ["tenant_acme" "tenant_beta"]
                                               :group_ids      (sort [orders customers])}]}
                               (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/database/%d/groups" db-id)))))))))

(deftest groups-permissions-test
  (testing "GET /api/ee/conformance-sync/database/:id/groups"
    (mt/with-premium-features #{:conformance-sync}
      (do-with-groups (fn [{:keys [db-id orders shard-3 acme-orders]}]
                        (mt/with-no-data-perms-for-all-users!
                          (testing "a user without access to the Database"
                            (is (= "You don't have permissions to do that."
                                   (mt/user-http-request :rasta :get 403 (format "ee/conformance-sync/database/%d/groups" db-id)))))
                          (testing "a group is listed only when the user can read its Canonical Table"
                            (data-perms/set-database-permission! (perms/all-users-group) db-id :perms/view-data :unrestricted)
                            (data-perms/set-table-permission! (perms/all-users-group) acme-orders :perms/create-queries :query-builder)
                            (is (=? {:groups      [{:id orders}]
                                     :schema_sets [{:label "tenant_acme" :schemas ["tenant_acme"] :group_ids [orders]}]}
                                    (mt/user-http-request :rasta :get 200 (format "ee/conformance-sync/database/%d/groups" db-id))))
                            (testing "GET /api/ee/conformance-sync/group/:id lists only the readable Tables"
                              (is (=? {:id orders :tables [{:id acme-orders}]}
                                      (mt/user-http-request :rasta :get 200 (format "ee/conformance-sync/group/%d" orders))))
                              (is (= 1 (count (:tables (mt/user-http-request :rasta :get 200 (format "ee/conformance-sync/group/%d" orders)))))))
                            (testing "GET /api/ee/conformance-sync/group/:id is 404 when the user can read none of its Tables"
                              (is (= "Not found."
                                     (mt/user-http-request :rasta :get 404 (format "ee/conformance-sync/group/%d"
                                                                                   (t2/select-one-fn :conformance_group_id
                                                                                                     :model/Table :id shard-3)))))))))))))

(deftest groups-hide-unreadable-member-schemas-test
  (mt/with-premium-features #{:conformance-sync}
    (do-with-groups
     (fn [{:keys [db-id orders acme-orders beta-orders]}]
       (testing "GET /api/ee/conformance-sync/database/:id/groups shows no schema of a member Table the user cannot read"
         (mt/with-no-data-perms-for-all-users!
           (data-perms/set-database-permission! (perms/all-users-group) db-id :perms/view-data :unrestricted)
           (data-perms/set-table-permission! (perms/all-users-group) acme-orders :perms/create-queries :query-builder)
           (let [response (mt/user-http-request :rasta :get 200 (format "ee/conformance-sync/database/%d/groups" db-id))]
             (is (= [["tenant_acme"]] (mapv :schemas (:schema_sets response)))))))
       (testing "GET /api/ee/conformance-sync/group/:id shows no Canonical Table the user cannot read"
         (mt/with-no-data-perms-for-all-users!
           (data-perms/set-database-permission! (perms/all-users-group) db-id :perms/view-data :unrestricted)
           (data-perms/set-table-permission! (perms/all-users-group) beta-orders :perms/create-queries :query-builder)
           (let [response (mt/user-http-request :rasta :get 200 (format "ee/conformance-sync/group/%d" orders))]
             (is (=? {:tables [{:id beta-orders}]} response))
             (is (not= "tenant_acme" (:canonical_schema response)))
             (is (not= acme-orders (:canonical_table_id response))))))))))

(deftest group-test
  (testing "GET /api/ee/conformance-sync/group/:id"
    (mt/with-premium-features #{:conformance-sync}
      (do-with-groups (fn [{:keys [shards shard-1 shard-2 shard-3]}]
                        (t2/update! :model/Table :id shard-2 {:active false})
                        (is (= {:id                 shards
                                :axis               "PARTITION"
                                :schema_scope       "INTRA_SCHEMA"
                                :name_template      "shard_{NUM}"
                                :member_count       3
                                :canonical_table_id shard-3
                                :canonical_schema   "s"
                                :schema             "s"
                                :ordered_parameter  "NUM"
                                :close_rule         nil
                                :open_count         2
                                :declaration_id     nil
                                :tables             [{:id shard-1 :schema "s" :name "shard_01" :display_name "Shard 01"
                                                      :closed_at nil}
                                                     {:id shard-3 :schema "s" :name "shard_03" :display_name "Shard 03"
                                                      :closed_at nil}]}
                               (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/group/%d" shards))))
                        (testing "a group that does not exist"
                          (is (= "Not found."
                                 (mt/user-http-request :crowberto :get 404 (format "ee/conformance-sync/group/%d" Integer/MAX_VALUE))))))))))

;;; ------------------------------------------------ Close rules ------------------------------------------------

(defn- close-rule! [user status group-id body]
  (mt/user-http-request user :put status (format "ee/conformance-sync/group/%d/close-rule" group-id) body))

(deftest close-rule-test
  (testing "PUT /api/ee/conformance-sync/group/:id/close-rule"
    (mt/with-premium-features #{:conformance-sync}
      (do-with-groups
       (fn [{:keys [db-id shards orders shard-1]}]
         (mt/with-model-cleanup [:model/TableCloseRule]
           (testing "stores the rule of the Name Template and returns the group"
             (is (=? {:id shards :ordered_parameter "NUM" :close_rule {:mode "LAST_N" :value 2} :open_count 3}
                     (close-rule! :crowberto 200 shards {:mode "LAST_N" :value 2})))
             (is (=? [{:db_id db-id :name_template "shard_{NUM}" :mode "LAST_N" :value 2}]
                     (t2/select :model/TableCloseRule :db_id db-id))))
           (testing "a second PUT replaces the rule"
             (close-rule! :crowberto 200 shards {:mode "LAST_N" :value 5})
             (is (=? [{:mode "LAST_N" :value 5}] (t2/select :model/TableCloseRule :db_id db-id))))
           (testing "the group endpoints show the rule, and open_count counts the Tables with no closed_at"
             (t2/update! :model/Table :id shard-1 {:closed_at :%now})
             (let [group (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/group/%d" shards))]
               (is (=? {:close_rule {:mode "LAST_N" :value 5} :open_count 2} group))
               (is (=? [{:id shard-1 :closed_at some?} {:closed_at nil} {:closed_at nil}] (:tables group))))
             (is (=? {:groups [{:id orders :close_rule nil} {} {:id shards :close_rule {:mode "LAST_N"} :open_count 2}]}
                     (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/database/%d/groups" db-id)))))
           (testing "400: a LOOKBACK window on a {NUM} Name Template"
             (close-rule! :crowberto 400 shards {:mode "LOOKBACK" :value 7}))
           (testing "400: a group that is not a PARTITION group"
             (close-rule! :crowberto 400 orders {:mode "LAST_N" :value 1}))
           (testing "400: a rule with no value, or a value that is not positive"
             (close-rule! :crowberto 400 shards {:mode "LAST_N"})
             (close-rule! :crowberto 400 shards {:mode "LAST_N" :value 0}))
           (testing "403: a user who cannot manage the metadata of every Table of the Name Template"
             (close-rule! :rasta 403 shards {:mode "LAST_N" :value 1})
             (is (=? [{:value 5}] (t2/select :model/TableCloseRule :db_id db-id))))
           (testing "404: a group that does not exist"
             (close-rule! :crowberto 404 Integer/MAX_VALUE {:mode "LAST_N" :value 1}))
           (testing "a null mode removes the rule"
             (is (=? {:close_rule nil} (close-rule! :crowberto 200 shards {:mode nil})))
             (is (= [] (t2/select :model/TableCloseRule :db_id db-id))))))))))

(deftest close-rule-needs-an-ordered-parameter-test
  (testing "PUT /api/ee/conformance-sync/group/:id/close-rule is 400 for a Name Template with no ordered parameter"
    (mt/with-premium-features #{:conformance-sync}
      (mt/with-temp [:model/Database {db-id :id} {:name "groups"}
                     :model/Table    {a :id}     {:db_id db-id :schema "s" :name "a_orders"}
                     :model/Table    {b :id}     {:db_id db-id :schema "s" :name "b_orders"}
                     :model/TableConformanceGroup {group :id} {:db_id db-id :schema_scope "INTRA_SCHEMA" :schema_name "s"
                                                               :name_template "{HEX}_orders" :col_sig sig :group_key "h"
                                                               :canonical_table_id a :member_count 2
                                                               :axis "PARTITION"}]
        (t2/update! :model/Table :id [:in [a b]] {:conformance_group_id group})
        (is (=? {:ordered_parameter nil :close_rule nil}
                (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/group/%d" group))))
        (close-rule! :crowberto 400 group {:mode "LAST_N" :value 1})))))

(deftest close-rule-on-inactive-tables-needs-permissions-test
  (testing "PUT /api/ee/conformance-sync/group/:id/close-rule is 403 for a user without data permissions when every Table is inactive"
    (mt/with-premium-features #{:conformance-sync}
      (mt/with-temp [:model/Database {db-id :id} {:name "groups"}
                     :model/Table    {a :id}     {:db_id db-id :schema "s" :name "ev_2026_11_01" :active false}
                     :model/Table    {b :id}     {:db_id db-id :schema "s" :name "ev_2026_11_02" :active false}
                     :model/TableConformanceGroup {group :id} {:db_id db-id :schema_scope "INTRA_SCHEMA" :schema_name "s"
                                                               :name_template "ev_{DATE}" :col_sig sig :group_key "e"
                                                               :canonical_table_id a :member_count 2
                                                               :axis "PARTITION"}]
        (t2/update! :model/Table :id [:in [a b]] {:conformance_group_id group})
        (mt/with-model-cleanup [:model/TableCloseRule]
          (mt/with-no-data-perms-for-all-users!
            (close-rule! :rasta 403 group {:mode "LAST_N" :value 1})
            (is (= [] (t2/select :model/TableCloseRule :db_id db-id)))))))))

(defn- do-with-tenant-partitions
  "Call `f` with the ids of a Database whose schemas `tenant_a` and `tenant_b` each hold `invoices_2026_10` and
  `invoices_2026_11`: a `PARTITION` group in each schema, and a `SHARD` group over the 4 Tables, which point to the
  `PARTITION` group of their schema, as sync makes them."
  [f]
  (mt/with-temp [:model/Database {db-id :id} {:name "tenants"}
                 :model/Table    {a-10 :id}  {:db_id db-id :schema "tenant_a" :name "invoices_2026_10"}
                 :model/Table    {a-11 :id}  {:db_id db-id :schema "tenant_a" :name "invoices_2026_11"}
                 :model/Table    {b-10 :id}  {:db_id db-id :schema "tenant_b" :name "invoices_2026_10"}
                 :model/Table    {b-11 :id}  {:db_id db-id :schema "tenant_b" :name "invoices_2026_11"}
                 :model/TableConformanceGroup {intra-a :id} {:db_id db-id :schema_scope "INTRA_SCHEMA"
                                                             :schema_name "tenant_a" :name_template "invoices_{YYYY_MM}"
                                                             :col_sig sig :group_key "ia" :canonical_table_id a-11
                                                             :member_count 2 :axis "PARTITION"}
                 :model/TableConformanceGroup {intra-b :id} {:db_id db-id :schema_scope "INTRA_SCHEMA"
                                                             :schema_name "tenant_b" :name_template "invoices_{YYYY_MM}"
                                                             :col_sig sig :group_key "ib" :canonical_table_id b-11
                                                             :member_count 2 :axis "PARTITION"}
                 :model/TableConformanceGroup {tenant :id} {:db_id db-id :schema_scope "CROSS_SCHEMA"
                                                            :name_template "invoices_{YYYY_MM}" :col_sig sig
                                                            :group_key "t" :canonical_table_id a-11
                                                            :member_count 4 :axis "SHARD"}]
    (t2/update! :model/Table :id [:in [a-10 a-11]] {:conformance_group_id intra-a})
    (t2/update! :model/Table :id [:in [b-10 b-11]] {:conformance_group_id intra-b})
    (f {:db-id db-id :tenant tenant :intra-a intra-a :intra-b intra-b :a-10 a-10 :a-11 a-11 :b-10 b-10 :b-11 b-11})))

(deftest shard-group-over-partition-groups-test
  (mt/with-premium-features #{:conformance-sync}
    (do-with-tenant-partitions
     (fn [{:keys [db-id tenant intra-a a-10 a-11 b-10 b-11]}]
       (t2/update! :model/Table :id a-10 {:closed_at :%now})
       (testing "GET database/:id/groups: the SHARD group is in the schema set of the schemas of its Tables"
         (is (=? {:groups      [{:id intra-a :ordered_parameter "YYYY_MM" :open_count 1}
                                {:ordered_parameter "YYYY_MM" :open_count 2}
                                {:id tenant :ordered_parameter "YYYY_MM" :open_count 3 :member_count 4}]
                  :schema_sets [{:label "tenant_*" :schemas ["tenant_a" "tenant_b"] :group_ids [tenant]}]}
                 (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/database/%d/groups" db-id)))))
       (testing "GET group/:id: the member Tables of the SHARD group are the Tables of the PARTITION groups"
         (is (=? {:id         tenant
                  :open_count 3
                  :tables     [{:id a-10 :closed_at some?} {:id a-11 :closed_at nil}
                               {:id b-10 :closed_at nil} {:id b-11 :closed_at nil}]}
                 (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/group/%d" tenant)))))
       (testing "PUT group/:id/close-rule on the SHARD group stores the rule of its Name Template"
         (mt/with-model-cleanup [:model/TableCloseRule]
           (is (=? {:id tenant :close_rule {:mode "LOOKBACK" :value 3}}
                   (close-rule! :crowberto 200 tenant {:mode "LOOKBACK" :value 3})))
           (testing "and the PARTITION groups of the Name Template show it"
             (is (=? {:close_rule {:mode "LOOKBACK" :value 3}}
                     (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/group/%d" intra-a)))))))))))
