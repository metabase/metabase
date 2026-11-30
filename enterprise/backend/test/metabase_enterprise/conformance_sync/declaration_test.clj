(ns metabase-enterprise.conformance-sync.declaration-test
  "Table group declarations: the preview, the endpoints, and the groups that the conformance step makes from them."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.conformance-sync.core :as conformance]
   [metabase-enterprise.conformance-sync.test-util :as tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defmacro ^:private with-blank-db
  "Run `body` with the `:conformance-sync` feature, against a blank one-off H2 database, deleting the declarations it
  makes."
  [& body]
  `(tu/with-blank-db
     (mt/with-model-cleanup [:model/TableGroupDeclaration]
       ~@body)))

(defn- create-table!
  "Create the Table `schema`.`table-name` with the columns `id` and `status`, and the `extra` columns, each a pair of
  name and SQL type."
  [schema table-name & extra]
  (tu/exec! (format "CREATE TABLE \"%s\".\"%s\" (\"id\" INTEGER, \"status\" VARCHAR%s);"
                    schema table-name
                    (apply str (for [[column sql-type] extra] (format ", \"%s\" %s" column sql-type))))
            (format "INSERT INTO \"%s\".\"%s\" (\"id\", \"status\") VALUES (1, 'a');" schema table-name)))

(defn- create-schema! [& schemas]
  (doseq [schema schemas]
    (tu/exec! (format "CREATE SCHEMA \"%s\";" schema))))

(defn- group-of [schema table-name]
  (some->> (t2/select-one-fn :conformance_group_id :model/Table :id (tu/table-id schema table-name))
           (t2/select-one :model/TableConformanceGroup :id)))

(defn- preview! [user status body]
  (mt/user-http-request user :post status "ee/conformance-sync/declaration/preview" (merge {:db_id (mt/id)} body)))

(defn- create! [user status body]
  (mt/user-http-request user :post status "ee/conformance-sync/declaration" (merge {:db_id (mt/id)} body)))

(defn- groups []
  (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/database/%d/groups" (mt/id))))

(defn- create-orders!
  "In the schema `PUBLIC`: `orders_acme`, `orders_beta`, `orders_gamma` with the same columns, and `orders_delta` with
  one more column, then a sync."
  []
  (doseq [table-name ["orders_acme" "orders_beta" "orders_gamma"]]
    (create-table! "PUBLIC" table-name))
  (create-table! "PUBLIC" "orders_delta" ["legal_notes" "VARCHAR"])
  (sync/sync-database! (mt/id)))

;;; ------------------------------------------------- Preview -------------------------------------------------

(deftest partition-preview-test
  (with-blank-db
    (create-orders!)
    (testing "a word that differs gives {KEY}, and the Tables that fit the pattern join as members not selected"
      (is (=? {:name            "orders"
               :schema          "PUBLIC"
               :pattern         "orders_{KEY}"
               :key_kind        "KEY"
               :sample_table_id (tu/table-id "PUBLIC" "orders_beta")
               :sample_schema   nil
               :errors          []
               :members         [{:table_id     (tu/table-id "PUBLIC" "orders_acme")
                                  :name         "orders_acme"
                                  :display_name "Orders Acme"
                                  :schema       "PUBLIC"
                                  :selected     true
                                  :same_columns true
                                  :differences  []}
                                 {:name "orders_beta" :selected true :same_columns true}
                                 {:name         "orders_delta"
                                  :selected     false
                                  :same_columns false
                                  :differences  ["+ legal_notes (type/Text)"]}
                                 {:name "orders_gamma" :selected false :same_columns true}]}
              (preview! :crowberto 200 {:kind      "PARTITION"
                                        :table_ids [(tu/table-id "PUBLIC" "orders_acme") (tu/table-id "PUBLIC" "orders_beta")]}))))
    (testing "a pattern in the body is checked and echoed, and a changed sample changes the differences"
      (is (=? {:pattern  "orders_{KEY}"
               :members  [{:name "orders_acme" :selected true :same_columns false :differences ["- legal_notes"]}
                          {:name "orders_delta" :selected true :same_columns true :differences []}
                          {:name "orders_beta" :selected false :same_columns false}
                          {:name "orders_gamma" :selected false :same_columns false}]
               :errors   ["Fewer than 2 tables have the columns of the sample partition."]}
              (preview! :crowberto 200 {:kind            "PARTITION"
                                        :table_ids       [(tu/table-id "PUBLIC" "orders_acme") (tu/table-id "PUBLIC" "orders_delta")]
                                        :pattern         "orders_{KEY}"
                                        :sample_table_id (tu/table-id "PUBLIC" "orders_delta")}))))
    (testing "a bad pattern is an error; an empty one means none"
      (is (=? {:pattern "orders" :key_kind nil :errors [#".*exactly one.*"]}
              (preview! :crowberto 200 {:kind "PARTITION" :pattern "orders"
                                        :table_ids [(tu/table-id "PUBLIC" "orders_acme") (tu/table-id "PUBLIC" "orders_beta")]})))
      (is (=? {:pattern nil :key_kind nil :errors [] :members [{} {}]}
              (preview! :crowberto 200 {:kind "PARTITION" :pattern ""
                                        :table_ids [(tu/table-id "PUBLIC" "orders_acme") (tu/table-id "PUBLIC" "orders_beta")]}))))
    (testing "one table"
      (is (=? {:errors ["Select at least 2 tables."]}
              (preview! :crowberto 200 {:kind "PARTITION" :table_ids [(tu/table-id "PUBLIC" "orders_acme")]}))))
    (testing "403 for a user who cannot manage the metadata of the tables"
      (preview! :rasta 403 {:kind "PARTITION" :table_ids [(tu/table-id "PUBLIC" "orders_acme") (tu/table-id "PUBLIC" "orders_beta")]}))))

(deftest partition-preview-key-kinds-test
  (with-blank-db
    (doseq [table-name ["events_2026_01_01" "events_2026_01_02" "sales_2026_10" "sales_2026_11" "shard_01" "shard_02"]]
      (create-table! "PUBLIC" table-name))
    (sync/sync-database! (mt/id))
    (are [names pattern kind] (=? {:pattern pattern :key_kind kind :errors []}
                                  (preview! :crowberto 200 {:kind      "PARTITION"
                                                            :table_ids (mapv #(tu/table-id "PUBLIC" %) names)}))
      ["events_2026_01_01" "events_2026_01_02"] "events_{DATE}"   "DATE"
      ["sales_2026_10" "sales_2026_11"]         "sales_{YYYY_MM}" "YYYY_MM"
      ["shard_01" "shard_02"]                   "shard_{NUM}"     "NUM")
    (testing "no pattern can be suggested: null, and the declaration is still valid as a list"
      (is (=? {:pattern nil :key_kind nil :errors []}
              (preview! :crowberto 200 {:kind      "PARTITION"
                                        :table_ids [(tu/table-id "PUBLIC" "events_2026_01_01") (tu/table-id "PUBLIC" "shard_01")]}))))))

(deftest shard-preview-test
  (with-blank-db
    (create-schema! "tenant_acme" "tenant_beta" "tenant_gamma" "other")
    (create-table! "tenant_acme" "orders")
    (create-table! "tenant_acme" "customers")
    (create-table! "tenant_beta" "orders" ["legal_notes" "VARCHAR"])
    (create-table! "tenant_beta" "customers")
    (create-table! "tenant_beta" "audit_log")
    (create-table! "tenant_gamma" "orders")
    (create-table! "other" "orders")
    (sync/sync-database! (mt/id))
    (is (=? {:name          "tenant"
             :schema        nil
             :pattern       "tenant_*"
             :key_kind      nil
             :sample_schema "tenant_beta"
             :members       [{:schema "tenant_acme" :selected true :same_columns false
                              :differences ["- table audit_log" "orders: - legal_notes"]}
                             {:schema "tenant_beta" :selected true :same_columns true :differences []}
                             {:schema "tenant_gamma" :selected false :same_columns false
                              :differences ["- table audit_log" "- table customers" "orders: - legal_notes"]}]
             :tables        [{:name "audit_log" :same_columns true}
                             {:name "customers" :same_columns true}
                             {:name "orders" :same_columns false}]
             :errors        []}
            (preview! :crowberto 200 {:kind "SHARD" :schemas ["tenant_acme" "tenant_beta"]})))
    (testing "the sample shard of the body; a schema with no tables"
      (is (=? {:sample_schema "tenant_acme"
               :members       [{:schema "tenant_acme" :differences []}
                               {:schema "tenant_beta" :differences ["+ table audit_log" "orders: + legal_notes (type/Text)"]}
                               {}]
               :errors        ["Some schemas have no active tables in this database."]}
              (preview! :crowberto 200 {:kind "SHARD" :schemas ["tenant_acme" "tenant_beta" "nowhere"]
                                        :sample_schema "tenant_acme"}))))))

;;; ---------------------------------------------- Partitions ----------------------------------------------

(deftest create-partition-declaration-test
  (with-blank-db
    (create-orders!)
    (let [ids         (mapv #(tu/table-id "PUBLIC" %) ["orders_acme" "orders_beta" "orders_delta"])
          declaration (create! :crowberto 200 {:kind            "PARTITION"
                                               :name            "Orders by customer"
                                               :pattern         "orders_{KEY}"
                                               :auto_add        false
                                               :table_ids       ids
                                               :sample_table_id (first ids)})
          group       (group-of "PUBLIC" "orders_acme")]
      (testing "the declaration, with the group that the conformance step made at once"
        (is (=? {:id              pos-int?
                 :db_id           (mt/id)
                 :kind            "PARTITION"
                 :name            "Orders by customer"
                 :schema          "PUBLIC"
                 :pattern         "orders_{KEY}"
                 :auto_add        false
                 :table_ids       ids
                 :schemas         []
                 :sample_table_id (first ids)
                 :sample_schema   nil
                 :group_ids       [(:id group)]}
                declaration))
        (is (=? {:schema_scope       "INTRA_SCHEMA"
                 :axis               "PARTITION"
                 :name_template      "orders_{KEY}"
                 :member_count       2
                 :declaration_id     (:id declaration)
                 :canonical_table_id (first ids)}
                group)))
      (testing "a member with other columns stays out, and so does a table that is not declared"
        (is (nil? (group-of "PUBLIC" "orders_delta")))
        (is (nil? (group-of "PUBLIC" "orders_gamma"))))
      (testing "GET declaration and GET declaration/:id"
        (is (=? [{:id (:id declaration) :group_ids [(:id group)]}]
                (mt/user-http-request :crowberto :get 200 "ee/conformance-sync/declaration" :db-id (mt/id))))
        (is (=? {:id (:id declaration)}
                (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/declaration/%d" (:id declaration)))))
        (is (= [] (mt/user-http-request :rasta :get 200 "ee/conformance-sync/declaration" :db-id (mt/id))))
        (mt/user-http-request :rasta :get 403 (format "ee/conformance-sync/declaration/%d" (:id declaration))))
      (testing "the group endpoints carry declaration_id; {KEY} has no ordered parameter, so no close rule"
        (is (=? {:id (:id group) :declaration_id (:id declaration) :ordered_parameter nil}
                (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/group/%d" (:id group)))))
        (is (=? {:groups [{:declaration_id (:id declaration)}]} (groups)))
        (mt/user-http-request :crowberto :put 400 (format "ee/conformance-sync/group/%d/close-rule" (:id group))
                              {:mode "LAST_N" :value 1}))
      (testing "a full sync keeps the group"
        (sync/sync-database! (mt/id))
        (is (= (:id group) (:id (group-of "PUBLIC" "orders_beta")))))
      (testing "PUT: auto_add picks up the tables that fit the pattern, and a new one at the next sync"
        (is (=? {:auto_add true :group_ids [pos-int?]}
                (mt/user-http-request :crowberto :put 200 (format "ee/conformance-sync/declaration/%d" (:id declaration))
                                      {:auto_add true})))
        (is (=? {:member_count 3} (group-of "PUBLIC" "orders_gamma")))
        (create-table! "PUBLIC" "orders_zeta")
        (sync/sync-database! (mt/id))
        (is (=? {:member_count 4 :declaration_id (:id declaration)} (group-of "PUBLIC" "orders_zeta"))))
      (testing "PUT: a new sample"
        (mt/user-http-request :crowberto :put 200 (format "ee/conformance-sync/declaration/%d" (:id declaration))
                              {:sample_table_id (second ids)})
        (is (=? {:canonical_table_id (second ids)} (group-of "PUBLIC" "orders_acme"))))
      (testing "DELETE: the group goes at once and no table points to it"
        (is (nil? (mt/user-http-request :crowberto :delete 204 (format "ee/conformance-sync/declaration/%d" (:id declaration)))))
        (is (= [] (t2/select :model/TableConformanceGroup :db_id (mt/id))))
        (is (= #{nil} (t2/select-fn-set :conformance_group_id :model/Table :db_id (mt/id))))
        (mt/user-http-request :crowberto :get 404 (format "ee/conformance-sync/declaration/%d" (:id declaration)))))))

(deftest declared-tables-leave-automatic-grouping-test
  (with-blank-db
    (doseq [n (range 1 5)]
      (create-table! "PUBLIC" (format "shard_%02d" n)))
    (sync/sync-database! (mt/id))
    (is (=? {:member_count 4 :declaration_id nil} (group-of "PUBLIC" "shard_01")))
    (let [declaration (create! :crowberto 200 {:kind      "PARTITION"
                                               :name      "First shards"
                                               :table_ids [(tu/table-id "PUBLIC" "shard_01") (tu/table-id "PUBLIC" "shard_02")]})]
      (testing "the declared tables are in the declared group, the others in an automatic group"
        (is (=? {:member_count 2 :declaration_id (:id declaration) :name_template "First shards"}
                (group-of "PUBLIC" "shard_02")))
        (is (=? {:member_count 2 :declaration_id nil :name_template "shard_{NUM}"} (group-of "PUBLIC" "shard_03")))
        (is (= 2 (t2/count :model/TableConformanceGroup :db_id (mt/id)))))
      (testing "a new automatic group gets a key apart from the declared one"
        (is (apply distinct? (t2/select-fn-vec :group_key :model/TableConformanceGroup :db_id (mt/id)))))
      (testing "after DELETE, automatic grouping returns"
        (mt/user-http-request :crowberto :delete 204 (format "ee/conformance-sync/declaration/%d" (:id declaration)))
        (is (=? [{:member_count 4 :declaration_id nil}] (t2/select :model/TableConformanceGroup :db_id (mt/id))))))))

(deftest declared-date-partitions-can-close-test
  (with-blank-db
    (doseq [day [1 2 3]]
      (create-table! "PUBLIC" (format "evt_x_2026_01_%02d" day)))
    (sync/sync-database! (mt/id))
    (let [declaration (create! :crowberto 200 {:kind      "PARTITION"
                                               :name      "Events"
                                               :pattern   "evt_x_{DATE}"
                                               :table_ids (mapv #(tu/table-id "PUBLIC" (format "evt_x_2026_01_%02d" %)) [1 2 3])})
          group-id    (first (:group_ids declaration))]
      (is (=? {:ordered_parameter "DATE" :name_template "evt_x_{DATE}"}
              (mt/user-http-request :crowberto :get 200 (format "ee/conformance-sync/group/%d" group-id))))
      (mt/with-model-cleanup [:model/TableCloseRule]
        (is (=? {:close_rule {:mode "LAST_N" :value 1}}
                (mt/user-http-request :crowberto :put 200 (format "ee/conformance-sync/group/%d/close-rule" group-id)
                                      {:mode "LAST_N" :value 1})))
        (sync/sync-database! (mt/id))
        (is (= #{"evt_x_2026_01_01" "evt_x_2026_01_02"}
               (t2/select-fn-set :name :model/Table :db_id (mt/id) :closed_at [:not= nil])))))))

(deftest create-declaration-errors-test
  (with-blank-db
    (create-orders!)
    (create-schema! "other")
    (create-table! "other" "orders_omega")
    (sync/sync-database! (mt/id))
    (let [acme  (tu/table-id "PUBLIC" "orders_acme")
          beta  (tu/table-id "PUBLIC" "orders_beta")
          gamma (tu/table-id "PUBLIC" "orders_gamma")
          delta (tu/table-id "PUBLIC" "orders_delta")
          omega (tu/table-id "other" "orders_omega")
          body  {:kind "PARTITION" :name "Orders"}]
      (testing "400: fewer than 2 members"
        (is (re-find #"at least 2" (create! :crowberto 400 (assoc body :table_ids [acme])))))
      (testing "400: tables in more than one schema"
        (is (re-find #"one schema" (create! :crowberto 400 (assoc body :table_ids [acme omega])))))
      (testing "400: a bad pattern"
        (is (re-find #"exactly one" (create! :crowberto 400 (assoc body :table_ids [acme beta] :pattern "orders_x")))))
      (testing "400: fewer than 2 members have the columns of the sample"
        (is (re-find #"Fewer than 2" (create! :crowberto 400 (assoc body :table_ids [acme delta] :sample_table_id delta)))))
      (testing "400: a member already in another declaration"
        (create! :crowberto 200 (assoc body :table_ids [acme beta]))
        (is (re-find #"another grouping" (create! :crowberto 400 (assoc body :table_ids [beta gamma]))))
        (testing "and the preview says so"
          (is (=? {:errors [#".*another grouping.*"]} (preview! :crowberto 200 {:kind "PARTITION" :table_ids [beta gamma]})))))
      (testing "403: a user who cannot manage the metadata of the tables"
        (create! :rasta 403 (assoc body :table_ids [gamma delta])))
      (testing "nothing more is stored"
        (is (= 1 (t2/count :model/TableGroupDeclaration :db_id (mt/id))))))))

;;; ------------------------------------------------- Shards -------------------------------------------------

(deftest create-shard-declaration-test
  (with-blank-db
    (create-schema! "tenant_a" "tenant_b" "tenant_c" "other_x")
    (doseq [schema ["tenant_a" "tenant_b" "tenant_c" "other_x"]]
      (create-table! schema "orders"))
    (doseq [schema ["tenant_a" "tenant_b"]
            month  ["2026_10" "2026_11"]]
      (create-table! schema (str "invoices_" month)))
    (sync/sync-database! (mt/id))
    (let [declaration (create! :crowberto 200 {:kind          "SHARD"
                                               :name          "Tenants"
                                               :pattern       "tenant_*"
                                               :auto_add      false
                                               :schemas       ["tenant_a" "tenant_b"]
                                               :sample_schema "tenant_b"})
          orders      (group-of "tenant_a" "orders")]
      (testing "a SHARD group over the declared schemas, with the sample shard"
        (is (=? {:kind "SHARD" :schema nil :schemas ["tenant_a" "tenant_b"] :table_ids [] :sample_schema "tenant_b"}
                declaration))
        (is (=? {:schema_scope       "CROSS_SCHEMA"
                 :axis               "SHARD"
                 :member_count       2
                 :declaration_id     (:id declaration)
                 :canonical_table_id (tu/table-id "tenant_b" "orders")}
                orders)))
      (testing "the other schemas are grouped across schemas without the declared ones"
        (is (=? {:axis "SHARD" :member_count 2 :declaration_id nil} (group-of "tenant_c" "orders")))
        (is (= (:id (group-of "tenant_c" "orders")) (:id (group-of "other_x" "orders")))))
      (testing "partition groups continue inside each shard, under the SHARD group of the declaration"
        (is (=? {:schema_scope "INTRA_SCHEMA" :axis "PARTITION" :declaration_id (:id declaration)}
                (group-of "tenant_a" "invoices_2026_10")))
        (let [shard-group (t2/select-one :model/TableConformanceGroup :db_id (mt/id) :schema_scope "CROSS_SCHEMA"
                                         :name_template "invoices_{YYYY_MM}")]
          (is (=? {:member_count 4 :declaration_id (:id declaration)} shard-group))
          (is (= 4 (count (:tables (mt/user-http-request :crowberto :get 200
                                                         (format "ee/conformance-sync/group/%d" (:id shard-group))))))))
        (is (= (set (:group_ids declaration))
               (t2/select-pks-set :model/TableConformanceGroup :declaration_id (:id declaration)))))
      (testing "GET database/:id/groups: the declared shards are their own schema set, labelled with the pattern"
        (is (=? [{:label "other_x and 1 more" :declaration_id nil :schemas ["other_x" "tenant_c"]}
                 {:label "tenant_*" :declaration_id (:id declaration) :schemas ["tenant_a" "tenant_b"]
                  :group_ids (sort [(:id orders)
                                    (t2/select-one-pk :model/TableConformanceGroup :db_id (mt/id)
                                                      :schema_scope "CROSS_SCHEMA" :name_template "invoices_{YYYY_MM}")])}]
                (:schema_sets (groups)))))
      (testing "400: a schema already in another declaration"
        (is (re-find #"another grouping" (create! :crowberto 400 {:kind "SHARD" :name "Again" :schemas ["tenant_b" "tenant_c"]}))))
      (testing "auto_add picks up a new schema that fits the pattern at the next sync"
        (mt/user-http-request :crowberto :put 200 (format "ee/conformance-sync/declaration/%d" (:id declaration))
                              {:auto_add true})
        (is (=? {:member_count 3 :declaration_id (:id declaration)} (group-of "tenant_c" "orders")))
        (create-schema! "tenant_d")
        (create-table! "tenant_d" "orders")
        (sync/sync-database! (mt/id))
        (is (=? {:member_count 4 :declaration_id (:id declaration)} (group-of "tenant_d" "orders"))))
      (testing "DELETE: no group keeps the declaration id, and automatic grouping returns"
        (mt/user-http-request :crowberto :delete 204 (format "ee/conformance-sync/declaration/%d" (:id declaration)))
        (is (= #{nil} (t2/select-fn-set :declaration_id :model/TableConformanceGroup :db_id (mt/id))))
        (is (=? {:member_count 5 :declaration_id nil} (group-of "other_x" "orders")))))))

(deftest shard-declaration-permissions-test
  (with-blank-db
    (create-schema! "tenant_a" "tenant_b")
    (doseq [schema ["tenant_a" "tenant_b"]]
      (create-table! schema "orders"))
    (sync/sync-database! (mt/id))
    (testing "403 unless the user manages every table of every schema"
      (create! :rasta 403 {:kind "SHARD" :name "Tenants" :schemas ["tenant_a" "tenant_b"]})
      (preview! :rasta 403 {:kind "SHARD" :schemas ["tenant_a" "tenant_b"]}))))

(deftest preview-pattern-hides-unmanaged-tables-test
  (testing "POST /api/ee/conformance-sync/declaration/preview shows no schema, table or column of a Table the user cannot manage"
    (mt/with-premium-features #{:conformance-sync :advanced-permissions}
      (mt/with-temp [:model/Database {db-id :id}    {:name "preview-perms"}
                     :model/Table    {orders :id}   {:db_id db-id :schema "tenant_a" :name "orders"}
                     :model/Table    {salaries :id} {:db_id db-id :schema "secret_hr" :name "salaries"}
                     :model/Table    {hr-orders :id} {:db_id db-id :schema "secret_hr" :name "orders"}
                     :model/Field    _              {:table_id orders :name "amount" :base_type :type/Integer}
                     :model/Field    _              {:table_id salaries :name "salary" :base_type :type/Integer}
                     :model/Field    _              {:table_id hr-orders :name "amount" :base_type :type/Integer}
                     :model/Field    _              {:table_id hr-orders :name "employee_home_address" :base_type :type/Text}]
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms/all-users-group) db-id :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms/all-users-group) orders :perms/manage-table-metadata :yes)
          (doseq [body [{:kind "SHARD" :schemas [] :pattern "secret*"}
                        {:kind "SHARD" :schemas ["tenant_a"] :pattern "secret*"}]]
            (testing (pr-str body)
              (let [response (mt/user-http-request :rasta :post "ee/conformance-sync/declaration/preview"
                                                   (assoc body :db_id db-id))]
                (is (or (= "You don't have permissions to do that." response)
                        (not (re-find #"secret_hr|salaries|employee_home_address" (pr-str response))))
                    (pr-str response))))))))))

(deftest failed-conformance-step-keeps-no-declaration-test
  (testing "POST /api/ee/conformance-sync/declaration stores nothing when the conformance step fails"
    (with-blank-db
      (create-orders!)
      (mt/with-dynamic-fn-redefs [conformance/sync-conformance-groups! (fn [& _] (throw (ex-info "step failed" {})))]
        (create! :crowberto 500 {:kind      "PARTITION"
                                 :name      "Orders"
                                 :table_ids [(tu/table-id "PUBLIC" "orders_acme") (tu/table-id "PUBLIC" "orders_beta")]}))
      (is (= 0 (t2/count :model/TableGroupDeclaration :db_id (mt/id)))))))

(deftest declaration-routes-need-the-feature-test
  (mt/with-premium-features #{}
    (doseq [[method url body] [[:post "ee/conformance-sync/declaration/preview" {:db_id (mt/id) :kind "SHARD" :schemas []}]
                               [:get (str "ee/conformance-sync/declaration?db-id=" (mt/id)) nil]
                               [:get "ee/conformance-sync/declaration/1" nil]
                               [:post "ee/conformance-sync/declaration" {:db_id (mt/id) :kind "SHARD" :name "x" :schemas []}]
                               [:put "ee/conformance-sync/declaration/1" {:name "x"}]
                               [:delete "ee/conformance-sync/declaration/1" nil]]]
      (testing (str method " " url)
        (mt/assert-has-premium-feature-error
         "Conformance sync"
         (if body
           (mt/user-http-request :crowberto method 402 url body)
           (mt/user-http-request :crowberto method 402 url)))))))
