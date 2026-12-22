(ns metabase.warehouse-schema-rest.isolated-schema-readers-test
  "No reader returns a Table whose schema starts with `mb__isolation_`, or a Field of it, whether it lists Tables and
  Fields or follows a stored reference from a visible row. The hidden Table and Fields carry the marker `zq` in their
  names, and the visible ones `kv`, so that a response can be checked as text: the visible marker shows that the
  reader lists such rows at all, and the hidden one must not appear."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.db :as parameters.db]
   [metabase.permissions.core :as perms]
   [metabase.search.core :as search]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(defn- hidden? [x] (str/includes? (pr-str x) "zq"))
(defn- visible? [x] (str/includes? (pr-str x) "kv"))

(defn- do-with-hidden-table!
  "Call `f` with the ids of a Database with a visible Table `T` and a Table `H` in schema `mb__isolation_x`:

  - `T`: `t_id` (PK), `t_total` (category, with FieldValues), `t_ref` (FK to `h_id`), `t_name` (with an external
    Dimension whose human-readable Field is `h_name`);
  - `H`: `h_id` (PK), `h_name` (category, with FieldValues), `h_ref` (FK to `t_id`);
  - a Card on `T`.

  The rows of `H` are written in the sync scope, since the API refuses these references while `H` is hidden."
  [f]
  (mt/with-temp [:model/Database    {db :id}      {:name "isolated_readers_db"}
                 :model/Table       {t :id}       {:db_id db :schema "public" :name "orders_kv" :display_name "Orders kv"
                                                   :active true}
                 :model/Field       {t-id :id}    {:table_id t :name "id_kv" :display_name "Id kv"
                                                   :base_type :type/Integer :semantic_type :type/PK}
                 :model/Field       {t-total :id} {:table_id t :name "total_kv" :display_name "Total kv"
                                                   :base_type :type/Text :semantic_type :type/Category
                                                   :has_field_values :list}
                 :model/FieldValues _             {:field_id t-total :values ["a_kv" "b_kv"]}]
    (mdb/with-warehouse-tables
      (mt/with-temp [:model/Table       {h :id}      {:db_id db :schema "mb__isolation_x" :name "orders_zq"
                                                      :display_name "Orders zq" :active true}
                     :model/Field       {h-id :id}   {:table_id h :name "id_zq" :display_name "Id zq"
                                                      :base_type :type/Integer :semantic_type :type/PK}
                     :model/Field       {h-name :id} {:table_id h :name "name_zq" :display_name "Name zq"
                                                      :base_type :type/Text :semantic_type :type/Category
                                                      :has_field_values :list}
                     :model/Field       {h-ref :id}  {:table_id h :name "ref_zq" :display_name "Ref zq"
                                                      :base_type :type/Integer :semantic_type :type/FK
                                                      :fk_target_field_id t-id}
                     :model/FieldValues _            {:field_id h-name :values ["secret_zq"]}
                     :model/Field       {t-ref :id}  {:table_id t :name "ref_kv" :display_name "Ref kv"
                                                      :base_type :type/Integer :semantic_type :type/FK
                                                      :fk_target_field_id h-id :has_field_values :list}
                     :model/Field       {t-name :id} {:table_id t :name "name_kv" :display_name "Name kv"
                                                      :base_type :type/Integer :semantic_type :type/Category
                                                      :has_field_values :list}
                     :model/Dimension   _            {:field_id t-name :type :external :name "Name kv"
                                                      :human_readable_field_id h-name}
                     :model/Card        {card :id}   {:database_id db :table_id t
                                                      :dataset_query {:database db :type :query
                                                                      :query {:source-table t}}}]
        (mdb/with-default-worktree-scope
          (f {:db db :t t :t-id t-id :t-total t-total :t-ref t-ref :t-name t-name
              :h h :h-id h-id :h-name h-name :h-ref h-ref :card card}))))))

(defn- check-reader
  "`response` of a reader lists visible rows and no hidden one."
  [response]
  (is (visible? response) "control: the reader lists the visible Table or Field")
  (is (not (hidden? response)) "the reader leaves out the hidden Table and its Fields"))

(deftest database-routes-test
  (do-with-hidden-table!
   (fn [{:keys [db]}]
     (testing "GET /api/database/:id/metadata"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "database/%d/metadata" db))))
     (testing "GET /api/database/:id/metadata?include_hidden=true"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "database/%d/metadata" db) :include_hidden true)))
     (testing "GET /api/database/:id/schemas"
       (is (= ["public"] (mt/user-http-request :crowberto :get 200 (format "database/%d/schemas" db)))))
     (testing "GET /api/database/:id/schema/:schema"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "database/%d/schema/public" db)))
       (is (not (hidden? (mt/user-http-request :crowberto :get (format "database/%d/schema/mb__isolation_x" db))))))
     (testing "GET /api/database/:id/fields"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "database/%d/fields" db))))
     (testing "GET /api/database/:id/idfields"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "database/%d/idfields" db))))
     (testing "GET /api/database/:id?include=tables.fields"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "database/%d" db) :include "tables.fields")))
     (testing "GET /api/database/:id/autocomplete_suggestions, Tables and Fields"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "database/%d/autocomplete_suggestions" db)
                                           :substring "o"))
       (check-reader (mt/user-http-request :crowberto :get 200 (format "database/%d/autocomplete_suggestions" db)
                                           :substring "na"))))))

(deftest table-routes-test
  (do-with-hidden-table!
   (fn [{:keys [t h]}]
     (testing "GET /api/table"
       (check-reader (mt/user-http-request :crowberto :get 200 "table")))
     (testing "GET /api/table/:id/query_metadata"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "table/%d/query_metadata" t)))
       (is (not (hidden? (mt/user-http-request :crowberto :get (format "table/%d/query_metadata" h))))))
     (testing "GET /api/table/:id of the hidden Table"
       (is (= 404 (:status (mt/user-http-request-full-response :crowberto :get (format "table/%d" h))))))
     (testing "C4: GET /api/table/:id/fks of a Table that a hidden FK Field targets"
       (is (= [] (mt/user-http-request :crowberto :get 200 (format "table/%d/fks" t))))))))

(deftest field-routes-test
  (do-with-hidden-table!
   (fn [{:keys [t-total h-name t-ref t-name]}]
     (testing "GET /api/field/:id of a visible Field (control)"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "field/%d" t-total))))
     (doseq [path ["field/%d" "field/%d/summary" "field/%d/values" "field/%d/related"]]
       (testing (str "GET /api/" path " of a hidden Field is a 404, as for a Field that does not exist")
         (let [response (mt/user-http-request-full-response :crowberto :get (format path h-name))]
           (is (not (hidden? (:body response))))
           (is (= 404 (:status response))))))
     (testing "POST /api/field/table-ids"
       (is (not (hidden? (mt/user-http-request :crowberto :post 200 "field/table-ids" {:field_ids [h-name]})))))
     (testing "C2: the FK target of a visible Field, GET /api/field/:id?include_editable_data_model=true"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "field/%d" t-ref) :include_editable_data_model true)))
     (testing "C3: the human-readable Field of a Dimension, GET /api/field/:id"
       (check-reader (mt/user-http-request :crowberto :get 200 (format "field/%d" t-name)))))))

(deftest stored-references-test
  (do-with-hidden-table!
   (fn [{:keys [t card t-ref t-name h-name]}]
     (testing "C3: GET /api/table/:id/query_metadata, /api/card/:id/query_metadata, /api/dashboard/:id/query_metadata"
       (mt/with-temp [:model/Dashboard     {dash :id} {}
                      :model/DashboardCard _          {:dashboard_id dash :card_id card}]
         (check-reader (mt/user-http-request :crowberto :get 200 (format "table/%d/query_metadata" t)))
         (check-reader (mt/user-http-request :crowberto :get 200 (format "card/%d/query_metadata" card)))
         (check-reader (mt/user-http-request :crowberto :get 200 (format "dashboard/%d/query_metadata" dash)))))
     (testing "O3: the remap of a visible Field through a Dimension whose human-readable Field is hidden"
       (is (nil? (parameters.db/remapped-field t-name false))))
     (testing "O3, O4, O5: values, search and remapping of a visible Field whose FK target or remap is hidden"
       (doseq [[path id] [["field/%d/values" t-name]
                          ["field/%d/values" t-ref]
                          ["field/%d/search/%d" t-ref]
                          ["field/%d/search/%d" t-name]
                          ["field/%d/remapping/%d" t-name]]]
         (testing path
           (let [response (mt/user-http-request-full-response :crowberto :get (format path id h-name) :value "secret")]
             (is (not (hidden? (:body response))) (pr-str (:status response)))))))
     (testing "O1, O2: the X-ray of the visible Table"
       (let [response (mt/user-http-request-full-response :crowberto :get (format "automagic-dashboards/table/%d" t))]
         (is (not (hidden? (:body response))) (pr-str (:status response))))))))

(deftest dashboard-param-fields-test
  (testing "L1, O6, O7: param_fields of parameters on visible Fields whose FK target or remap is hidden"
    (do-with-hidden-table!
     (fn [{:keys [card t-ref t-name]}]
       (mt/with-temp [:model/Dashboard     {dash :id} {:parameters [{:id "p1" :type "category" :slug "p" :name "P"}
                                                                    {:id "p2" :type "category" :slug "q" :name "Q"}]}
                      :model/DashboardCard _          {:dashboard_id dash :card_id card
                                                       :parameter_mappings [{:parameter_id "p1" :card_id card
                                                                             :target [:dimension [:field t-ref nil]]}
                                                                            {:parameter_id "p2" :card_id card
                                                                             :target [:dimension [:field t-name nil]]}]}]
         (check-reader (mt/user-http-request :crowberto :get 200 (format "dashboard/%d" dash))))))))

(deftest dashboard-parameter-mapping-on-hidden-field-test
  (testing "L2: a user cannot store a parameter mapping on a hidden Field; L1: its columns never come back"
    (do-with-hidden-table!
     (fn [{:keys [card h-name]}]
       (mt/with-temp [:model/Dashboard     {dash :id} {}
                      :model/DashboardCard {dc :id}   {:dashboard_id dash :card_id card}]
         (let [response (mt/user-http-request-full-response
                         :rasta :put (format "dashboard/%d" dash)
                         {:parameters [{:id "p1" :type "category" :slug "p" :name "P"}]
                          :dashcards  [{:id dc :card_id card :row 0 :col 0 :size_x 4 :size_y 4
                                        :parameter_mappings [{:parameter_id "p1" :card_id card
                                                              :target [:dimension [:field h-name nil]]}]}]})]
           (testing "the PUT, which a fault on master accepts: it stores a mapping on any Field id it cannot find"
             (is (not (hidden? (:body response))))
             (is (#{400 403 404} (:status response)) (str "status " (:status response) ": the mapping was stored")))
           (testing "GET /api/dashboard/:id"
             (is (not (hidden? (mt/user-http-request :crowberto :get 200 (format "dashboard/%d" dash))))))))))))

(deftest card-with-template-tag-on-hidden-field-test
  (testing "L5: saving a native Card whose field filter names a hidden Field does not name the Field"
    (do-with-hidden-table!
     (fn [{:keys [db h-name]}]
       (mt/with-model-cleanup [:model/Card]
         (let [response (mt/user-http-request-full-response
                         :crowberto :post "card"
                         {:name                   "template tag on hidden Field"
                          :display                "table"
                          :visualization_settings {}
                          :dataset_query          {:database db :type :native
                                                   :native   {:query         "select 1 where {{x}}"
                                                              :template-tags {"x" {:id "x" :name "x" :display-name "X"
                                                                                   :type :dimension
                                                                                   :dimension [:field h-name nil]
                                                                                   :widget-type :category}}}}})]
           (is (not (hidden? (:body response))) (pr-str (:status response)))))))))

(deftest search-test
  (testing "the app DB search index, reindexed after the rows exist, or the search without an index where there is none"
    (search.tu/with-temp-index-table-if-supported
      (do-with-hidden-table!
       (fn [_]
         (search/reindex! {:async? false :in-place? true})
         (check-reader (mt/user-http-request :crowberto :get 200 "search" :q "orders" :models "table")))))))

(deftest permissions-graph-test
  (testing "the permissions graph leaves out the data permissions of a hidden Table"
    (do-with-hidden-table!
     (fn [{:keys [db t h]}]
       (mt/with-temp [:model/PermissionsGroup {group :id} {}]
         (perms/set-table-permission! group t :perms/view-data :unrestricted)
         (perms/set-table-permission! group t :perms/create-queries :query-builder)
         (mdb/with-warehouse-tables
           (perms/set-table-permission! group h :perms/view-data :unrestricted)
           (perms/set-table-permission! group h :perms/create-queries :no))
         (testing "GET /api/permissions/graph/group/:id"
           (let [s (pr-str (mt/user-http-request :crowberto :get 200 (format "permissions/graph/group/%d" group)))]
             (is (str/includes? s ":public") "control")
             (is (not (str/includes? s "mb__isolation_x")))
             (is (not (str/includes? s (str ":" h " "))))))
         (testing "GET /api/permissions/graph/db/:id"
           (is (not (str/includes? (pr-str (mt/user-http-request :crowberto :get 200 (format "permissions/graph/db/%d" db)))
                                   "mb__isolation_x")))))))))

(deftest lib-metadata-provider-test
  (do-with-hidden-table!
   (fn [{:keys [db t h h-name]}]
     (let [mp (lib-be/application-database-metadata-provider db)]
       (testing "tables"
         (is (contains? (set (map :id (lib.metadata/tables mp))) t) "control")
         (is (not (contains? (set (map :id (lib.metadata/tables mp))) h))))
       (testing "tables by id"
         (is (= [t] (map :id (lib.metadata/bulk-metadata mp :metadata/table [t h])))))
       (testing "fields by id"
         (is (empty? (lib.metadata/bulk-metadata mp :metadata/column [h-name]))))
       (testing "fields of the hidden Table"
         (is (empty? (lib.metadata/fields mp h))))
       (testing "a query on the hidden Table cannot be built"
         (is (thrown? Exception (lib/query mp (lib.metadata/table mp h)))))))))

(deftest xray-candidates-test
  (do-with-hidden-table!
   (fn [{:keys [db]}]
     (testing "GET /api/automagic-dashboards/database/:id/candidates"
       (is (not (hidden? (mt/user-http-request :crowberto :get 200
                                               (format "automagic-dashboards/database/%d/candidates" db)))))))))
