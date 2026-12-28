(ns metabase-enterprise.remote-sync.table-remapping-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as remote-sync-table-remapping]
   [metabase-enterprise.remote-sync.models.remote-sync-task :as remote-sync.task]
   [metabase-enterprise.remote-sync.table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.serialization.core :as serialization]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:synchronized worktree-views-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}      {}
                   :model/Table    {orders :id}     {:db_id db-id :schema "public" :name "orders" :display_name "All orders"}
                   :model/Table    {new-orders :id} {:db_id db-id :schema "dev" :name "feature_orders"}
                   :model/Table    {items :id}      {:db_id db-id :schema "public" :name "items"}
                   :model/Field    {orders-id :id}  {:table_id orders :name "id"}
                   :model/Field    {new-id :id}     {:table_id new-orders :name "id"}
                   :model/Field    {item-order :id} {:table_id items :name "order_id" :fk_target_field_id orders-id}]
      (let [fields  (fn [] (t2/select-pks-set :model/Field :id [:in [orders-id new-id item-order]]))
            tables  (fn []
                      (into {} (map (juxt :id (juxt :schema :name :display_name)))
                            (t2/select :model/Table :db_id db-id)))
            stored  {orders     ["public" "orders" "All orders"]
                     new-orders ["dev" "feature_orders" "Feature Orders"]
                     items      ["public" "items" "Items"]}]
        (mdb/with-worktree-scope worktree-id
          (remote-sync-table-remapping/create-remote-sync-table-remapping!
           {:from_table_id orders :to_table_id new-orders})
          (testing "the replacement has the schema and names of the original, which the worktree leaves out"
            (is (= {new-orders ["public" "orders" "All orders"]
                    items      ["public" "items" "Items"]}
                   (tables)))
            (is (= new-orders (t2/select-one-pk :model/Table :db_id db-id :schema "public" :name "orders")))
            (is (nil? (t2/select-one :model/Table :id orders)))
            (is (nil? (t2/select-one :model/Table :db_id db-id :schema "dev" :name "feature_orders"))))
          (testing "the worktree gets the fields of the replacement, and not those of the original"
            (is (= #{new-id item-order} (fields))))
          (testing "a foreign key keeps its stored target"
            (is (= orders-id (t2/select-one-fn :fk_target_field_id :model/Field :id item-order))))
          (testing "a name that a user set in the worktree wins"
            (t2/insert! :model/TableUserSettings {:table_id new-orders :display_name "New orders"})
            (is (= "New orders" (t2/select-one-fn :display_name :model/Table :id new-orders)))))
        (testing "the stored rows are all tables, under their own names"
          (is (= stored (tables)))
          (is (= #{orders-id new-id item-order} (fields))))
        (testing "a person in the main app doesn't find the replacement"
          (mdb/with-main-app-scope
            (is (= (dissoc stored new-orders) (tables)))
            (is (nil? (t2/select-one :model/Table :id new-orders)))
            (is (= #{orders-id item-order} (fields)))))
        (testing "and neither does another worktree"
          (mt/with-temp [:model/RemoteSyncWorktree {other-worktree-id :id} {:branch "other-branch"}]
            (mdb/with-worktree-scope other-worktree-id
              (is (= (dissoc stored new-orders) (tables)))
              (is (= #{orders-id item-order} (fields))))))))))

(deftest ^:synchronized cached-metadata-is-kept-apart-test
  (testing "a request that works in a worktree and in the main app, as one that starts a sync, caches the metadata of each"
    (worktree.tu/with-worktree [worktree-id]
      (let [venues     (mt/id :venues)
            categories (mt/id :categories)
            table-name #(:name (lib.metadata/table (lib-be/application-database-metadata-provider (mt/id)) categories))]
        (mdb/with-worktree-scope worktree-id
          (remote-sync-table-remapping/create-remote-sync-table-remapping!
           {:from_table_id venues :to_table_id categories})
          (lib-be/with-metadata-provider-cache
            (is (= ["VENUES" "CATEGORIES" "VENUES"]
                   [(table-name) (mdb/with-default-worktree-scope (table-name)) (table-name)]))))))))

(deftest ^:synchronized sync-table-from-worktree-test
  (testing "a sync of a replacement that starts in a worktree reads the stored table, not the original that it shows"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp-copy-of-db
        (let [venues     (mt/id :venues)
              categories (mt/id :categories)
              fields     #(t2/select-fn-set :name :model/Field :table_id categories :active true)
              stored     (fields)]
          (mdb/with-worktree-scope worktree-id
            (remote-sync-table-remapping/create-remote-sync-table-remapping!
             {:from_table_id venues :to_table_id categories})
            (let [replacement (t2/select-one :model/Table :id categories)]
              (is (= "VENUES" (:name replacement)))
              (sync/sync-table! replacement)))
          (is (= stored (fields))))))))

(deftest ^:synchronized main-app-requests-test
  (testing "a request of the main app doesn't find the replacement of a worktree, by id or in a list"
    (mt/with-premium-features #{:remote-sync}
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-temp [:model/Database {db-id :id}       {}
                       :model/Table    {original :id}    {:db_id db-id :schema "public" :name "orders"}
                       :model/Table    {replacement :id} {:db_id db-id :schema "dev" :name "feature_orders"}]
          (mdb/with-worktree-scope worktree-id
            (remote-sync-table-remapping/create-remote-sync-table-remapping!
             {:from_table_id original :to_table_id replacement}))
          (let [worktree (worktree.tu/worktree-request-options worktree-id)
                table-ids (fn [& options]
                            (into #{} (map :id)
                                  (:tables (apply mt/user-http-request :crowberto :get 200
                                                  (str "database/" db-id "?include=tables") options))))]
            (is (= #{original} (table-ids)))
            (mt/user-http-request :crowberto :get 404 (str "table/" replacement))
            (testing "the worktree finds it in place of the original"
              (is (= #{replacement} (table-ids worktree)))
              (is (=? {:schema "public" :name "orders"}
                      (mt/user-http-request :crowberto :get 200 (str "table/" replacement) worktree))))))))))

(deftest ^:synchronized main-app-edits-reach-stored-rows-test
  (testing "while another worktree exists, an edit in the main app is written to the stored Table and Field"
    (mt/with-premium-features #{:remote-sync}
      (worktree.tu/with-worktree [_worktree-id]
        (mt/with-temp [:model/Database {db-id :id}    {}
                       :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders"}
                       :model/Field    {field-id :id} {:table_id table-id :name "total"}]
          (mt/user-http-request :crowberto :put 200 (str "table/" table-id) {:description "All orders"})
          (mt/user-http-request :crowberto :put 200 (str "field/" field-id) {:visibility_type "sensitive"})
          (mdb/with-default-worktree-scope
            (is (= "All orders" (t2/select-one-fn :description :model/Table :id table-id)))
            (is (= :sensitive (t2/select-one-fn :visibility_type :model/Field :id field-id)))))))))

(deftest ^:synchronized sync-from-worktree-test
  (testing "a sync that starts in a worktree reads the stored tables under their own names, and no worktree's settings"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp-copy-of-db
        (let [db-id       (mt/id)
              venues      (mt/id :venues)
              categories  (mt/id :categories)
              category-id (mt/id :categories :name)
              names       #(t2/select-pk->fn :name :model/Table :db_id db-id)
              stored      (names)]
          (mdb/with-worktree-scope worktree-id
            (remote-sync-table-remapping/create-remote-sync-table-remapping!
             {:from_table_id venues :to_table_id categories})
            (t2/insert! :model/FieldUserSettings
                        {:field_id category-id :semantic_type :type/Category :semantic_type_set true}))
          (t2/update! :model/Table :id [:in [venues categories]] {:active false})
          (t2/update! :model/Field :id category-id {:base_type :type/Integer})
          (mdb/with-worktree-scope worktree-id
            (sync/sync-database! db-id {:scan :schema}))
          (is (= stored (names)))
          (is (= {venues true, categories true}
                 (t2/select-pk->fn :active :model/Table :id [:in [venues categories]])))
          (is (= :type/Text (t2/select-one-fn :base_type :model/Field :id category-id))))))))

(def ^:private remapping-settings
  {:database-transform-table-remapping-enabled true
   :database-transform-table-remapping-schema  "dev"})

(defn- do-with-original!
  "Calls `f` in a new worktree with an active Table of a Database with table remapping on. The Table has the Fields `id`,
  `price`, `created_at` and `json`, and `json` has the nested Field `id`."
  [f]
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:transforms-basic :actions}
      (mt/with-temp [:model/Database {db-id :id}    {:engine :h2 :settings remapping-settings}
                     :model/Table    original       {:db_id db-id :schema "public" :name "orders" :display_name "All orders"}
                     :model/Field    {json-id :id}  {:table_id (:id original) :name "json" :base_type :type/JSON}
                     :model/Field    _              {:table_id (:id original) :name "id" :parent_id json-id :base_type :type/Integer}
                     :model/Field    _              {:table_id (:id original) :name "id" :base_type :type/Integer
                                                     :semantic_type :type/PK :fingerprint {:global {:distinct-count 1}}
                                                     :fingerprint_version 5}
                     :model/Field    _              {:table_id (:id original) :name "price" :base_type :type/Integer}
                     :model/Field    _              {:table_id (:id original) :name "created_at" :base_type :type/DateTime}]
        (mt/with-current-user (mt/user->id :crowberto)
          (try
            (mdb/with-worktree-scope worktree-id
              (f original))
            (finally
              ;; MySQL doesn't delete a Database whose Fields have nested ones
              (t2/delete! :model/Field :parent_id [:not= nil]
                          :table_id [:in (t2/select-pks-set :model/Table :db_id db-id)]))))))))

(defn- stored-fields
  "The stored Fields of the Table with `table-id` by the names of the Field and its parents."
  [table-id]
  (mdb/with-default-worktree-scope
    (let [fields (t2/select-pk->fn identity :model/Field :table_id table-id)
          path   (fn path [{:keys [parent_id], field-name :name}]
                   (cond->> [field-name] parent_id (into (path (fields parent_id)))))]
      (into {} (map (juxt path identity)) (vals fields)))))

(deftest ^:synchronized ensure-replacement-creates-tables-test
  (do-with-original!
   (fn [original]
     (let [replacement (table-remapping/ensure-replacement! original)
           fields      (stored-fields (:id replacement))]
       (testing "the replacement is an inactive table with its physical name"
         (is (=? {:db_id (:db_id original) :schema "dev" :name #"test_branch_public_orders_[0-9a-f]{8}" :active false}
                 replacement)))
       (testing "it has an inactive copy of each field, without a fingerprint"
         (is (= (set (keys (stored-fields (:id original)))) (set (keys fields))))
         (is (every? (complement :active) (vals fields)))
         (is (=? {:base_type :type/Integer :semantic_type :type/PK :fingerprint nil :parent_id nil} (fields ["id"])))
         (is (= (:id (fields ["json"])) (:parent_id (fields ["json" "id"])))))
       (testing "the remapping has the user who ran the transform"
         (is (=? [{:from_table_id (:id original) :to_table_id (:id replacement) :creator_id (mt/user->id :crowberto)}]
                 (t2/select :model/RemoteSyncTableRemapping))))
       (testing "the next call finds it"
         (is (= (:id replacement) (:id (table-remapping/ensure-replacement! original)))))
       (testing "and is refused when table remapping is off by then"
         (mt/with-temp-vals-in-db :model/Database (:db_id original) {:settings (assoc remapping-settings :database-transform-table-remapping-enabled false)}
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"until table remapping is set up"
                                 (table-remapping/ensure-replacement! original)))))
       (testing "the main app has no replacement"
         (mdb/with-default-worktree-scope
           (is (nil? (table-remapping/ensure-replacement! original)))
           (is (=? {:schema "public" :name "orders" :active true} (t2/select-one :model/Table :id (:id original))))))))))

(defn- entities
  "The exported content of the current worktree by key."
  []
  (into {}
        (mapcat (fn [model]
                  (let [rows (t2/select (into [model] (serialization/columns model)))]
                    (map vector (serialization/row-keys model rows) (serialization/export-batch model rows)))))
        (remote-sync/exported-models)))

(deftest ^:synchronized ensure-replacement-replaces-ids-test
  (do-with-original!
   (fn [original]
     (let [table-id  (:id original)
           old       (stored-fields table-id)
           field-id  #(:id (old [%]))
           mp        (lib-be/application-database-metadata-provider (:db_id original))
           field     #(lib.metadata/field mp (field-id %))
           query     (lib/query mp (lib.metadata/table mp table-id))
           sql       "SELECT *  FROM public.orders -- all of them\nWHERE {{price}}"
           native    (-> (lib/native-query mp sql)
                         (assoc-in
                          [:stages 0 :template-tags]
                          {"price" {:id "1" :name "price" :display-name "Price" :type :dimension :widget-type :number/=
                                    :dimension [:field {:lib/uuid (str (random-uuid))} (field-id "price")]}}))
           creator   {:creator_id (mt/user->id :crowberto)}
           id-keys   [:table_id :table-id :source-table :field_id :field-id :human_readable_field_id]
           main-card (mdb/with-default-worktree-scope
                       (t2/insert-returning-pk! :model/Card (merge (mt/with-temp-defaults :model/Card) {:dataset_query query})))]
       (mt/with-temp [:model/Collection {synced-id :id}    {:is_remote_synced true :location "/"}
                      :model/Card       {synced-card :id}  {:collection_id synced-id
                                                            :dataset_query (lib/filter query (lib/= (field "price") 1))}
                      :model/Card       {sql-card :id}     {:collection_id synced-id :dataset_query native}
                      :model/Card       {other-card :id}   {:archived true :dataset_query (lib/breakout query (field "created_at"))}
                      :model/Segment    {segment-id :id}   (merge creator {:table_id table-id :definition (lib/filter query (lib/= (field "price") 1))})
                      :model/Measure    {measure-id :id}   (merge creator {:table_id table-id :definition (lib/aggregate query (lib/sum (field "price")))})
                      :model/Dashboard  {dashboard-id :id} {:collection_id synced-id
                                                            :parameters    [{:id "p" :name "P" :slug "p" :type :number/=}]}
                      :model/DashboardCard {dashcard-id :id} {:dashboard_id       dashboard-id
                                                              :card_id            synced-card
                                                              :parameter_mappings [{:parameter_id "p" :card_id synced-card
                                                                                    :target [:dimension [:field (field-id "price") nil]]}]}
                      :model/Transform  {transform-id :id} {:source {:type :query :query query}
                                                            :target {:type "table" :database (:db_id original) :schema "public" :name "totals"}}
                      :model/Dimension  {dimension-id :id} {:field_id (field-id "id") :name "Price" :type :external
                                                            :human_readable_field_id (field-id "price")}]
         (t2/insert! :model/TableUserSettings {:table_id table-id :description "Ours" :description_set true})
         (t2/insert! :model/FieldUserSettings {:field_id (field-id "price") :display_name "Cost"})
         (let [before  (entities)
               {new-table-id :id} (table-remapping/ensure-replacement! original)
               new-id  #(:id ((stored-fields new-table-id) [%]))
               ids-in  (fn [model id]
                         (into #{}
                               (mapcat #(cond
                                          (map? %)                                (vals (select-keys % id-keys))
                                          (and (vector? %) (= :field (first %))) (filter int? %)))
                               (tree-seq coll? seq (into {} (t2/select-one model :id id)))))
               old-ids (into #{table-id} (map :id) (vals old))]
           (testing "no row refers to the original any more, synced or not"
             (doseq [[model id new-refs] [[:model/Card synced-card [new-table-id (new-id "price")]]
                                          [:model/Card sql-card [(new-id "price")]]
                                          [:model/Card other-card [new-table-id (new-id "created_at")]]
                                          [:model/Segment segment-id [new-table-id (new-id "price")]]
                                          [:model/Measure measure-id [new-table-id (new-id "price")]]
                                          [:model/DashboardCard dashcard-id [(new-id "price")]]
                                          [:model/Transform transform-id [new-table-id]]
                                          [:model/Dimension dimension-id [(new-id "id") (new-id "price")]]]
                     :let [ids (ids-in model id)]]
               (testing model
                 (is (empty? (filter old-ids ids)))
                 (is (every? ids new-refs)))))
           (testing "the SQL text stays the same"
             (is (= sql (lib/raw-native-query (t2/select-one-fn :dataset_query :model/Card :id sql-card)))))
           (testing "the settings moved to the replacement"
             (is (= {new-table-id "Ours"} (t2/select-fn->fn :table_id :description :model/TableUserSettings)))
             (is (= {(new-id "price") "Cost"} (t2/select-fn->fn :field_id :display_name :model/FieldUserSettings))))
           (testing "Git sees no change"
             (is (= before (entities))))
           (testing "content of the main app keeps the original"
             (mdb/with-default-worktree-scope
               (is (= table-id (t2/select-one-fn :table_id :model/Card :id main-card)))))))))))

(deftest ^:synchronized delete-replacement-test
  (do-with-original!
   (fn [original]
     (let [remapping    #(t2/select-one :model/RemoteSyncTableRemapping)
           price-id     #(:id ((stored-fields %) ["price"]))
           replacement  (table-remapping/ensure-replacement! original)
           new-table-id (:id replacement)]
       (mt/with-temp [:model/Field {extra-id :id} {:table_id new-table-id :name "extra" :base_type :type/Integer}]
         (let [mp    (lib-be/application-database-metadata-provider (:db_id original))
               query (lib/query mp (lib.metadata/table mp new-table-id))
               over  #(lib/filter query (lib/= (lib.metadata/field mp %) 1))]
           (mt/with-temp [:model/Card      {card-id :id}      {:dataset_query (over (price-id new-table-id))}
                          :model/Card      {extra-card :id}   {:dataset_query (over extra-id)}
                          :model/Transform {transform-id :id} {:source {:type :query :query (lib/native-query mp "SELECT 1")}
                                                               :target {:type "table" :database (:db_id original) :schema "public" :name "orders"}}]
             (t2/update! :model/Transform :id transform-id {:target_table_id new-table-id :last_checkpoint_value "7"})
             (t2/insert! :model/TableUserSettings {:table_id new-table-id :description "Ours" :description_set true})
             (testing "is refused while a transform runs, or remote sync"
               (let [status #(try (table-remapping/delete-replacement! (remapping)) nil
                                  (catch clojure.lang.ExceptionInfo e (:status-code (ex-data e))))]
                 (mt/with-temp [:model/TransformRun _ {:transform_id transform-id :status :started :is_active true :run_method :manual}]
                   (is (= 409 (status))))
                 (mt/with-dynamic-fn-redefs [remote-sync.task/current-task (constantly {:id 1})]
                   (is (= 409 (status))))
                 (is (some? (remapping)))))
             (table-remapping/delete-replacement! (remapping))
             (is (nil? (remapping)))
             (testing "the content refers to the original again"
               (is (= {card-id (:id original), extra-card (:id original)}
                      (t2/select-pk->fn :table_id :model/Card :id [:in [card-id extra-card]])))
               (is (= #{(price-id (:id original))}
                      (lib/all-field-ids (t2/select-one-fn :dataset_query :model/Card :id card-id))))
               (is (= {(:id original) "Ours"} (t2/select-fn->fn :table_id :description :model/TableUserSettings))))
             (testing "a column that only the replacement has becomes an inactive field of the original"
               (is (=? {:id     (first (lib/all-field-ids (t2/select-one-fn :dataset_query :model/Card :id extra-card)))
                        :active false}
                       ((stored-fields (:id original)) ["extra"]))))
             (testing "the transform is as if it had never run"
               (is (=? {:target_table_id nil :last_checkpoint_value nil} (t2/select-one :model/Transform :id transform-id))))
             (testing "the worktree has both tables under their own names"
               (is (= {(:id original) "orders", new-table-id (:name replacement)}
                      (t2/select-pk->fn :name :model/Table :id [:in [(:id original) new-table-id]])))))))))))

(deftest ^:synchronized ensure-replacement-keeps-nothing-on-failure-test
  (do-with-original!
   (fn [original]
     (let [state   (fn []
                     (mdb/with-all-worktrees-scope
                       [(t2/count :model/Table :db_id (:db_id original)) (t2/count :model/RemoteSyncTableRemapping)]))
           before  (state)
           refused (fn [status]
                     (is (=? {:status-code status}
                             (try (table-remapping/ensure-replacement! original) nil
                                  (catch clojure.lang.ExceptionInfo e (ex-data e)))))
                     (is (= before (state))))]
       (testing "without both settings"
         (doseq [incomplete [(assoc remapping-settings :database-transform-table-remapping-schema nil)
                             (assoc remapping-settings :database-transform-table-remapping-enabled false)
                             (assoc remapping-settings :database-transform-table-remapping-schema " ")]]
           (mt/with-temp-vals-in-db :model/Database (:db_id original) {:settings incomplete}
             (refused 400))))
       (testing "while remote sync runs"
         (mt/with-dynamic-fn-redefs [remote-sync.task/current-task (constantly {:id 1})]
           (refused 409)))
       (testing "when the content can't be loaded"
         (mt/with-dynamic-fn-redefs [serialization/load-all (fn [& _] (throw (ex-info "No" {:status-code 418})))]
           (refused 418)))))))

(deftest ^:synchronized ensure-replacement-leaves-out-broken-content-test
  (testing "a row that can't be exported stays as it is, and doesn't keep the others from being updated"
    (do-with-original!
     (fn [original]
       (let [mp    (lib-be/application-database-metadata-provider (:db_id original))
             query (lib/query mp (lib.metadata/table mp (:id original)))]
         (mt/with-temp [:model/Card {broken-id :id} {:dataset_query query}
                        :model/Card {card-id :id}   {:dataset_query query}]
           (mt/with-dynamic-fn-redefs [serialization/export-batch
                                       (fn [model rows]
                                         (map (fn [row entity]
                                                (if (= [model (:id row)] [:model/Card broken-id]) (ex-info "Broken" {}) entity))
                                              rows
                                              ((mt/original-fn #'serialization/export-batch) model rows)))]
             (let [{new-id :id} (table-remapping/ensure-replacement! original)]
               (is (= {broken-id (:id original), card-id new-id}
                      (t2/select-pk->fn :table_id :model/Card :id [:in [broken-id card-id]])))))))))))

(deftest ^:synchronized ensure-replacement-target-is-replacement-test
  (testing "a replacement can't be replaced"
    (do-with-original!
     (fn [original]
       (let [replacement (table-remapping/ensure-replacement! original)]
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is the replacement of another table"
                               (table-remapping/ensure-replacement! replacement))))))))

(deftest ^:synchronized ensure-replacement-name-is-taken-test
  (testing "a table that exists already under the name of the replacement doesn't become the replacement"
    (do-with-original!
     (fn [original]
       (let [worktree-id (mdb/worktree-id)]
         (mdb/with-default-worktree-scope
           (mt/with-temp [:model/Table _ {:db_id  (:db_id original)
                                          :schema "dev"
                                          :name   (#'table-remapping/replacement-name "test-branch" "public" "orders")}]
             (mdb/with-worktree-scope worktree-id
               (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exists already"
                                     (table-remapping/ensure-replacement! original)))
               (is (empty? (t2/select :model/RemoteSyncTableRemapping)))))))))))

(deftest ^:synchronized ensure-replacement-skips-defective-duplicates-test
  (testing "a legacy duplicate of a field gets no copy"
    (do-with-original!
     (fn [original]
       (mdb/with-default-worktree-scope
         (t2/insert! :model/Field {:table_id (:id original) :name "price" :base_type :type/Text
                                   :database_type "TEXT" :is_defective_duplicate true}))
       (let [replacement (table-remapping/ensure-replacement! original)]
         (is (=? {:base_type :type/Integer} ((stored-fields (:id replacement)) ["price"]))))))))

(deftest ^:parallel replacement-name-test
  (let [replacement-name #'table-remapping/replacement-name
        fits?            #(<= (count %) 60)]
    (is (re-matches #"fix_order_totals_sales_orders_[0-9a-f]{8}"
                    (replacement-name "Fix/order-totals" "sales" "orders")))
    (testing "the characters that could end a quoted name are gone"
      (is (re-matches #"dev_sales_o_UNION_ALL_SELECT_1_[0-9a-f]{8}"
                      (replacement-name "dev" "sales" "o\\\" UNION ALL SELECT 1"))))
    (testing "so are letters that are not ASCII, and the names stay apart"
      (let [names (map #(replacement-name "dev" "sales" %) ["Größe" "Große" "注文" "顧客"])]
        (is (every? #(re-matches #"[A-Za-z0-9_]+" %) names))
        (is (apply distinct? names))))
    (testing "names that are the same without the hash stay apart"
      (is (distinct? (replacement-name "a-b" "sales" "orders")
                     (replacement-name "a_b" "sales" "orders")
                     (replacement-name "a" "b_sales" "orders"))))
    (testing "a long branch is shortened, and the table stays readable"
      (let [names (for [end ["x" "y"]]
                    (replacement-name (str (str/join (repeat 60 "b")) end) "sales" "orders"))]
        (is (every? fits? names))
        (is (every? #(re-matches #"b+_sales_orders_[0-9a-f]{8}" %) names))
        (is (apply distinct? names))))
    (testing "long tables stay within the limit and apart"
      (let [names (for [end ["x" "y"]]
                    (replacement-name "dev" "sales" (str (str/join (repeat 60 "t")) end)))]
        (is (every? fits? names))
        (is (every? #(str/starts-with? % "dev_sales_") names))
        (is (apply distinct? names))))))
