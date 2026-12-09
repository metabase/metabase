(ns metabase.permissions-rest.data-permissions.graph-test
  (:require
   [clojure.test :refer :all]
   [metabase.audit-app.core :as audit]
   [metabase.permissions-rest.data-permissions.graph :as data-perms.graph]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest update-db-level-view-data-permissions!-test
  (mt/with-premium-features #{:advanced-permissions :sandboxes}
    (mt/with-temp [:model/PermissionsGroup {group-id-1 :id}      {}
                   :model/Database         {database-id-1 :id}   {}
                   :model/Table            {table-id-1 :id}      {:db_id database-id-1
                                                                  :schema "PUBLIC"}]
      ;; Clear default perms for the group
      (t2/delete! :model/DataPermissions :group_id group-id-1)
      (testing "data permissions can be updated via API-style graph"
        (are [api-graph db-graph] (= db-graph
                                     (do
                                       (data-perms.graph/update-data-perms-graph! {:groups api-graph})
                                       (data-perms.graph/data-permissions-graph :group-id group-id-1)))
          {group-id-1
           {database-id-1
            {:view-data :unrestricted}}}
          {group-id-1
           {database-id-1
            {:perms/view-data :unrestricted}}}

          {group-id-1
           {database-id-1
            {:view-data :impersonated}}}
          {group-id-1
           {database-id-1
            {:perms/view-data :unrestricted}}}

          {group-id-1
           {database-id-1
            {:view-data {"PUBLIC" {table-id-1 :sandboxed}}}}}
          {group-id-1
           {database-id-1
            {:perms/view-data :unrestricted}}}

          ;; Setting block permissions for the database also removes query access and download access
          {group-id-1
           {database-id-1
            {:view-data :blocked}}}
          {group-id-1
           {database-id-1
            {:perms/view-data :blocked
             :perms/create-queries :no
             :perms/transforms :no
             :perms/download-results :no}}})))))

(deftest update-db-level-create-queries-permissions!-test
  (mt/with-premium-features #{:advanced-permissions :sandboxes}
    (mt/with-temp [:model/PermissionsGroup {group-id-1 :id}      {}
                   :model/Database         {database-id-1 :id}   {}
                   :model/Table            {table-id-1 :id}      {:db_id database-id-1
                                                                  :schema "PUBLIC"}]
      (testing "data permissions can be updated via API-style graph"
        (are [api-graph db-graph] (= db-graph
                                     (do
                                       ;; Clear default perms for the group
                                       (t2/delete! :model/DataPermissions :group_id group-id-1)
                                       (data-perms.graph/update-data-perms-graph! {:groups api-graph})
                                       (data-perms.graph/data-permissions-graph :group-id group-id-1)))
          {group-id-1
           {database-id-1
            {:create-queries :query-builder-and-native}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries :query-builder-and-native
             :perms/view-data :unrestricted}}}

          {group-id-1
           {database-id-1
            {:create-queries :query-builder}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries :query-builder
             :perms/view-data :unrestricted
             :perms/transforms :no}}}

          {group-id-1
           {database-id-1
            {:create-queries :no}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries :no
             :perms/transforms :no}}}

          {group-id-1
           {database-id-1
            {:create-queries {"PUBLIC" :query-builder}}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries {"PUBLIC" {table-id-1 :query-builder}}
             :perms/view-data :unrestricted
             :perms/transforms :no}}}

          {group-id-1
           {database-id-1
            {:create-queries {"PUBLIC" :no}}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries {"PUBLIC" {table-id-1 :no}}
             :perms/transforms :no}}}

          {group-id-1
           {database-id-1
            {:create-queries {"PUBLIC" {table-id-1 :query-builder}}}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries {"PUBLIC" {table-id-1 :query-builder}}
             :perms/view-data :unrestricted
             :perms/transforms :no}}}

          {group-id-1
           {database-id-1
            {:create-queries {"PUBLIC" {table-id-1 :no}}}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries {"PUBLIC" {table-id-1 :no}}
             :perms/transforms :no}}})))))

(deftest update-db-level-data-access-permissions!-test
  (mt/with-premium-features #{:advanced-permissions :sandboxes}
    (mt/with-temp [:model/PermissionsGroup {group-id-1 :id}      {}
                   :model/Database         {database-id-1 :id}   {}
                   :model/Table            {table-id-1 :id}      {:db_id database-id-1
                                                                  :schema "PUBLIC"}
                   :model/Table            {table-id-2 :id}      {:db_id database-id-1
                                                                  :schema "PUBLIC"}
                   :model/Table            {table-id-3 :id}      {:db_id database-id-1
                                                                  :schema nil}]
      ;; Clear default perms for the group
      (t2/delete! :model/DataPermissions :group_id group-id-1)
      (testing "data-access permissions can be updated via API-style graph"
        (are [api-graph db-graph] (= db-graph
                                     (do
                                       (data-perms.graph/update-data-perms-graph! {:groups api-graph})
                                       (data-perms.graph/data-permissions-graph :group-id group-id-1)))
          ;; Setting granular data access permissions
          {group-id-1
           {database-id-1
            {:create-queries :no
             :view-data {"PUBLIC"
                         {table-id-1 :unrestricted
                          table-id-2 :legacy-no-self-service}
                         ""
                         {table-id-3 :unrestricted}}}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries :no
             :perms/transforms :no
             :perms/view-data {"PUBLIC"
                               {table-id-1 :unrestricted
                                table-id-2 :legacy-no-self-service}
                               ""
                               {table-id-3 :unrestricted}}}}}

          ;; Restoring full data access and native query permissions
          {group-id-1
           {database-id-1
            {:create-queries :query-builder-and-native
             :view-data :unrestricted
             :transforms :yes}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries :query-builder-and-native
             :perms/view-data :unrestricted
             :perms/transforms :yes}}}

          ;; Setting data access permissions at the schema-level
          {group-id-1
           {database-id-1
            {:create-queries :no
             :view-data {"PUBLIC" :unrestricted
                         "" :legacy-no-self-service}}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries :no
             :perms/transforms :no
             :perms/view-data {"PUBLIC"
                               {table-id-1 :unrestricted
                                table-id-2 :unrestricted}
                               ""
                               {table-id-3 :legacy-no-self-service}}}}}

          ;; Setting block permissions for the database also sets :create-queries and :download-results to :no and :transforms to :no
          {group-id-1
           {database-id-1
            {:view-data :blocked}}}
          {group-id-1
           {database-id-1
            {:perms/create-queries :no
             :perms/view-data :blocked
             :perms/transforms :no
             :perms/download-results :no}}})))))

(deftest update-db-level-download-permissions!-test
  (mt/with-temp [:model/PermissionsGroup {group-id-1 :id}      {}
                 :model/Database         {database-id-1 :id}   {}
                 :model/Table            {table-id-1 :id}      {:db_id database-id-1
                                                                :schema "PUBLIC"}
                 :model/Table            {table-id-2 :id}      {:db_id database-id-1
                                                                :schema "PUBLIC"}
                 :model/Table            {table-id-3 :id}      {:db_id database-id-1
                                                                :schema nil}]
    ;; Clear default perms for the group
    (t2/delete! :model/DataPermissions :group_id group-id-1)
    (testing "download permissions can be updated via API-style graph"
      (are [api-graph db-graph] (= db-graph
                                   (do
                                     (data-perms.graph/update-data-perms-graph! {:groups api-graph})
                                     (data-perms.graph/data-permissions-graph :group-id group-id-1)))
        ;; Setting granular download permissions
        {group-id-1
         {database-id-1
          {:download
           {:schemas {"PUBLIC"
                      {table-id-1 :full
                       table-id-2 :none}
                      ""
                      {table-id-3 :limited}}}}}}
        {group-id-1
         {database-id-1
          {:perms/download-results {"PUBLIC"
                                    {table-id-1 :one-million-rows
                                     table-id-2 :no}
                                    ""
                                    {table-id-3 :ten-thousand-rows}}}}}

        ;; Restoring full download permissions
        {group-id-1
         {database-id-1
          {:download
           {:schemas :full}}}}
        {group-id-1
         {database-id-1
          {:perms/download-results :one-million-rows}}}

        ;; Setting download permissions at the schema-level
        {group-id-1
         {database-id-1
          {:download
           {:schemas {"PUBLIC" :full
                      ""       :none}}}}}
        {group-id-1
         {database-id-1
          {:perms/download-results {"PUBLIC"
                                    {table-id-1 :one-million-rows
                                     table-id-2 :one-million-rows}
                                    ""
                                    {table-id-3 :no}}}}}

        ;; Revoking download permissions for the database
        {group-id-1
         {database-id-1
          {:download
           {:schemas :none}}}}
        {group-id-1
         {database-id-1
          {:perms/download-results :no}}}))))

(deftest update-db-level-metadata-permissions!-test
  (mt/with-temp [:model/PermissionsGroup {group-id-1 :id}      {}
                 :model/Database         {database-id-1 :id}   {}
                 :model/Table            {table-id-1 :id}      {:db_id database-id-1
                                                                :schema "PUBLIC"}
                 :model/Table            {table-id-2 :id}      {:db_id database-id-1
                                                                :schema "PUBLIC"}
                 :model/Table            {table-id-3 :id}      {:db_id database-id-1
                                                                :schema nil}]
    ;; Clear default perms for the group
    (t2/delete! :model/DataPermissions :group_id group-id-1)
    (testing "data model editing permissions can be updated via API-style graph"
      (are [api-graph db-graph] (= db-graph
                                   (do
                                     (data-perms.graph/update-data-perms-graph! {:groups api-graph})
                                     (data-perms.graph/data-permissions-graph :group-id group-id-1)))
        ;; Setting granular data model editing permissions
        {group-id-1
         {database-id-1
          {:data-model
           {:schemas {"PUBLIC"
                      {table-id-1 :all
                       table-id-2 :none}
                      ""
                      {table-id-3 :none}}}}}}
        {group-id-1
         {database-id-1
          {:perms/manage-table-metadata {"PUBLIC"
                                         {table-id-1 :yes
                                          table-id-2 :no}
                                         ""
                                         {table-id-3 :no}}}}}

        ;; Restoring full data model editing permissions
        {group-id-1
         {database-id-1
          {:data-model
           {:schemas :all}}}}
        {group-id-1
         {database-id-1
          {:perms/manage-table-metadata :yes}}}

        ;; Setting data model editing permissions at the schema-level
        {group-id-1
         {database-id-1
          {:data-model
           {:schemas {"PUBLIC" :all
                      ""       :none}}}}}
        {group-id-1
         {database-id-1
          {:perms/manage-table-metadata {"PUBLIC"
                                         {table-id-1 :yes
                                          table-id-2 :yes}
                                         ""
                                         {table-id-3 :no}}}}}

        ;; Revoking all data model editing permissions for the database
        {group-id-1
         {database-id-1
          {:data-model
           {:schemas :none}}}}
        {group-id-1
         {database-id-1
          {:perms/manage-table-metadata :no}}}))))

(deftest update-details-perms!-test
  (mt/with-temp [:model/PermissionsGroup {group-id-1 :id}      {}
                 :model/Database         {database-id-1 :id}   {}]
    ;; Clear default perms for the group
    (t2/delete! :model/DataPermissions :group_id group-id-1)
    (testing "database details editing permissions can be updated via API-style graph"
      (are [api-graph db-graph] (= db-graph
                                   (do
                                     (data-perms.graph/update-data-perms-graph! {:groups api-graph})
                                     (data-perms.graph/data-permissions-graph :group-id group-id-1)))
        ;; Granting permission to edit database details
        {group-id-1
         {database-id-1
          {:details :yes}}}
        {group-id-1
         {database-id-1
          {:perms/manage-database :yes}}}

        ;; Revoking permission to edit database details
        {group-id-1
         {database-id-1
          {:details :no}}}
        {group-id-1
         {database-id-1
          {:perms/manage-database :no}}}))))

(deftest data-permissions-graph-view-data-collapse-test
  (testing "data-permissions-graph collapses uniform table-level :perms/view-data values to a db-level scalar (#73520)"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                     :model/Database         {db-id :id}    {}
                     :model/Table            {t1 :id}       {:db_id db-id :schema "PUBLIC"}
                     :model/Table            {t2 :id}       {:db_id db-id :schema "PUBLIC"}
                     :model/Table            {t3 :id}       {:db_id db-id :schema "OTHER"}]
        (t2/delete! :model/DataPermissions :group_id group-id)
        (testing "all tables uniformly :blocked across one schema collapses to scalar"
          (data-perms/set-table-permissions! group-id :perms/view-data {t1 :blocked t2 :blocked})
          (is (= :blocked
                 (get-in (data-perms.graph/data-permissions-graph :group-id group-id)
                         [group-id db-id :perms/view-data]))))
        (testing "all tables uniformly :blocked across multiple schemas collapses to scalar"
          (data-perms/set-table-permissions! group-id :perms/view-data {t3 :blocked})
          (is (= :blocked
                 (get-in (data-perms.graph/data-permissions-graph :group-id group-id)
                         [group-id db-id :perms/view-data]))))
        (testing "mixed values within a schema do not collapse"
          (data-perms/set-table-permissions! group-id :perms/view-data {t2 :unrestricted})
          (is (= {"PUBLIC" {t1 :blocked t2 :unrestricted}
                  "OTHER" {t3 :blocked}}
                 (get-in (data-perms.graph/data-permissions-graph :group-id group-id)
                         [group-id db-id :perms/view-data]))))
        (testing "uniform within each schema but different across schemas does not collapse"
          (data-perms/set-table-permissions! group-id :perms/view-data {t2 :blocked})
          (data-perms/set-table-permissions! group-id :perms/view-data {t3 :unrestricted})
          (is (= {"PUBLIC" {t1 :blocked t2 :blocked}
                  "OTHER" {t3 :unrestricted}}
                 (get-in (data-perms.graph/data-permissions-graph :group-id group-id)
                         [group-id db-id :perms/view-data]))))
        (testing "other granular perm types are not collapsed"
          (t2/delete! :model/DataPermissions :group_id group-id)
          (data-perms/set-table-permissions! group-id :perms/create-queries {t1 :no t2 :no t3 :no})
          (is (= {"PUBLIC" {t1 :no t2 :no}
                  "OTHER" {t3 :no}}
                 (get-in (data-perms.graph/data-permissions-graph :group-id group-id)
                         [group-id db-id :perms/create-queries]))))))))

;; ------------------------------ API Graph Tests ------------------------------

(deftest ellide?-test
  (is (not (#'data-perms.graph/ellide? :perms/view-data :unrestricted)))
  (is (#'data-perms.graph/ellide? :perms/view-data :blocked)))

(deftest perms-are-renamed-test
  (testing "Perm keys and values are correctly renamed, and permissions are ellided as necessary"
    (are [db-graph api-graph] (= api-graph (-> db-graph
                                               (#'data-perms.graph/rename-perm)
                                               (#'data-perms.graph/remove-empty-vals)))
      {:perms/view-data :unrestricted}                  {:view-data :unrestricted}
      {:perms/view-data :legacy-no-self-service}        {:view-data :legacy-no-self-service}
      {:perms/view-data :blocked}                       {}
      {:perms/create-queries :query-builder-and-native} {:create-queries :query-builder-and-native}
      {:perms/create-queries :query-builder}            {:create-queries :query-builder}
      {:perms/create-queries :no}                       {}
      {:perms/download-results :one-million-rows}       {:download {:schemas :full}}
      {:perms/download-results :ten-thousand-rows}      {:download {:schemas :limited}}
      {:perms/download-results :no}                     {}
      {:perms/manage-table-metadata :yes}               {:data-model {:schemas :all}}
      {:perms/manage-table-metadata :no}                {}
      {:perms/manage-database :yes}                     {:details :yes}
      {:perms/manage-database :no}                      {}
      ;; with schemas:
      {:perms/view-data
       {"PUBLIC" {1 :unrestricted
                  2 :legacy-no-self-service}}}          {:view-data {"PUBLIC" {1 :unrestricted
                                                                               2 :legacy-no-self-service}}}
      {:perms/view-data
       {"PUBLIC" {1 :unrestricted
                  2 :unrestricted}}}                    {:view-data {"PUBLIC" :unrestricted}}
      {:perms/view-data
       {"PUBLIC" {1 :blocked ;; table level blocked is removed:
                  2 :unrestricted}}}                    {:view-data {"PUBLIC" {2 :unrestricted}}}
      {:perms/view-data
       {"PUBLIC" {1 :legacy-no-self-service
                  2 :legacy-no-self-service}}}          {:view-data {"PUBLIC" :legacy-no-self-service}}
      {:perms/download-results
       {"PUBLIC" {1 :one-million-rows
                  2 :no}}}                              {:download {:schemas {"PUBLIC" {1 :full}}}}
      {:perms/download-results
       {"PUBLIC" {1 :one-million-rows
                  2 :ten-thousand-rows}}}               {:download {:schemas {"PUBLIC" {1 :full
                                                                                        2 :limited}}}}
      {:perms/manage-table-metadata
       {"PUBLIC" {1 :yes}}}                             {:data-model {:schemas {"PUBLIC" :all}}}
      {:perms/manage-table-metadata
       {"PUBLIC" {1 :no}}}                              {}
      {:perms/manage-table-metadata
       {"PUBLIC" {1 :yes
                  2 :no}}}                              {:data-model {:schemas {"PUBLIC" {1 :all}}}}
      ;; multiple schemas
      {:perms/view-data
       {"PUBLIC" {1 :unrestricted}
        "OTHER" {2 :legacy-no-self-service}}}           {:view-data {"PUBLIC" :unrestricted
                                                                     "OTHER" :legacy-no-self-service}}
      {:perms/view-data
       {"PUBLIC" {1 :unrestricted
                  2 :legacy-no-self-service}
        "OTHER" {3 :legacy-no-self-service
                 4 :legacy-no-self-service}}}           {:view-data {"PUBLIC" {1 :unrestricted
                                                                               2 :legacy-no-self-service}
                                                                     "OTHER" :legacy-no-self-service}})))

(defn- test-query-graph [group]
  (get-in (data-perms.graph/api-graph) [:groups (u/the-id group) (mt/id) :create-queries "PUBLIC"]))

(deftest graph-set-partial-permissions-for-table-test
  (testing "Test that setting partial permissions for a table retains permissions for other tables -- #3888"
    (mt/with-temp [:model/PermissionsGroup group]
      (data-perms/set-database-permission! group (mt/id) :perms/create-queries :no)
      (testing "before"
        ;; first, graph permissions only for VENUES
        (data-perms/set-table-permission! group (mt/id :venues) :perms/create-queries :query-builder)
        (is (= {(mt/id :venues) :query-builder}
               (test-query-graph group))))
      (testing "after"
        ;; next, grant permissions via `update-graph!` for CATEGORIES as well. Make sure permissions for VENUES are
        ;; retained (#3888)
        (data-perms/set-table-permission! group (mt/id :categories) :perms/create-queries :query-builder)
        (is (= {(mt/id :categories) :query-builder, (mt/id :venues) :query-builder}
               (test-query-graph group)))))))

(deftest api-graph-uniform-blocked-not-granular-test
  (testing "api-graph elides :view-data when all tables are uniformly :blocked, instead of returning a map (#73520)"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                     :model/Database         {db-id :id}    {}
                     :model/Table            {t1 :id}       {:db_id db-id :schema "PUBLIC"}
                     :model/Table            {t2 :id}       {:db_id db-id :schema "PUBLIC"}
                     :model/Table            {t3 :id}       {:db_id db-id :schema "OTHER"}]
        (t2/delete! :model/DataPermissions :group_id group-id)
        (data-perms/set-table-permissions! group-id :perms/view-data {t1 :blocked t2 :blocked t3 :blocked})
        (let [api-perms (get-in (data-perms.graph/api-graph :group-id group-id :db-id db-id)
                                [:groups group-id db-id])]
          (testing ":view-data is elided (the FE infers :blocked from absence) — not surfaced as a granular map"
            (is (not (contains? api-perms :view-data)))))))))

(deftest api-graph-database-and-table-rows-coexist-test
  (testing "The graph reads a group whose DB-level and table-level rows of one perm type coexist, as older releases
            could leave them (#68792)"
    (mt/with-premium-features #{:advanced-permissions :sandboxes}
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                     :model/Database         {db-id :id}    {}
                     :model/Table            {t1 :id}       {:db_id db-id :schema "public"}
                     :model/Table            {t2 :id}       {:db_id db-id :schema "public"}]
        (t2/delete! :model/DataPermissions :group_id group-id :db_id db-id)
        (doseq [[schema table-id value] [[nil nil :unrestricted]
                                         ["public" t1 :unrestricted]
                                         ["public" t2 :blocked]]]
          (t2/insert! :model/DataPermissions {:group_id    group-id
                                              :db_id       db-id
                                              :perm_type   :perms/view-data
                                              :perm_value  value
                                              :schema_name schema
                                              :table_id    table-id}))
        (testing "premise: both kinds of row are stored"
          (is (= #{nil t1 t2}
                 (t2/select-fn-set :table_id :model/DataPermissions
                                   :group_id group-id :db_id db-id :perm_type :perms/view-data))))
        (is (= {:view-data :unrestricted}
               (get-in (data-perms.graph/api-graph :group-id group-id :db-id db-id)
                       [:groups group-id db-id])))))))

(def ^:private api-key->api-val->db-val
  {:view-data      {:unrestricted :unrestricted, :sandboxed :unrestricted, :legacy-no-self-service :legacy-no-self-service}
   :create-queries {:query-builder-and-native :query-builder-and-native, :query-builder :query-builder}
   :download       {:full :one-million-rows, :limited :ten-thousand-rows}
   :data-model     {:all :yes}})

(defn- shown-table-values
  "The `perm-type` value that the API graph entry `db-perms` shows for each of `tables`, as `{table-id db-value}`. A
  value the graph leaves out is the least permissive one."
  [db-perms perm-type tables]
  (let [api-key (#'data-perms.graph/->api-keys perm-type)
        least   (perms/least-permissive-data-perms-value perm-type)
        shown   (cond-> (get db-perms api-key) (#{:download :data-model} api-key) :schemas)
        ->db    #(get-in api-key->api-val->db-val [api-key %] least)]
    (into {} (for [{:keys [id schema]} tables
                   :let [schema-val (when (map? shown) (get shown schema))]]
               [id (cond
                     (keyword? shown)     (->db shown)
                     (keyword? schema-val) (->db schema-val)
                     (map? schema-val)     (->db (get schema-val id))
                     :else                 least)]))))

(deftest api-graph-shows-enforced-value-of-table-without-row-test
  (testing "With a DB-level row and table-level rows of one perm type, a table with no row of its own is shown with
            the DB-level value that permission checks give it, and a PUT of the shown graph changes no access (#68792)"
    (mt/with-premium-features #{:advanced-permissions :sandboxes}
      (doseq [{:keys [perm-type db-value t0-value sandbox?]}
              [{:perm-type :perms/view-data :db-value :blocked :t0-value :unrestricted}
               {:perm-type :perms/view-data :db-value :blocked :t0-value :unrestricted :sandbox? true}
               {:perm-type :perms/view-data :db-value :legacy-no-self-service :t0-value :unrestricted}
               {:perm-type :perms/view-data :db-value :legacy-no-self-service :t0-value :blocked}
               {:perm-type :perms/create-queries :db-value :no :t0-value :query-builder}
               {:perm-type :perms/download-results :db-value :no :t0-value :one-million-rows}
               {:perm-type :perms/manage-table-metadata :db-value :no :t0-value :yes}]]
        (testing (pr-str perm-type :db db-value :t0 t0-value :sandbox? (boolean sandbox?))
          (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                         :model/Database         {db-id :id}    {}
                         :model/Table            {t0 :id}       {:db_id db-id :schema "public"}
                         :model/Table            {t1 :id}       {:db_id db-id :schema "public"}
                         :model/Table            {t2 :id}       {:db_id db-id :schema "public"}]
            (let [tables   [{:id t0 :schema "public"} {:id t1 :schema "public"} {:id t2 :schema "public"}]
                  enforced #(perms/table-permissions-for-groups #{group-id} perm-type {t0 db-id t1 db-id t2 db-id})
                  shown    #(get-in (data-perms.graph/api-graph :group-id group-id :db-id db-id)
                                    [:groups group-id db-id])]
              (t2/delete! :model/DataPermissions :group_id group-id :db_id db-id)
              ;; consistent DB-level rows of the other perm types, so that no implication of theirs changes
              ;; `perm-type` on the PUT
              (doseq [[other-type value] (dissoc {:perms/view-data             :unrestricted
                                                  :perms/create-queries        (if (= perm-type :perms/view-data)
                                                                                 :no
                                                                                 :query-builder)
                                                  :perms/download-results      :no
                                                  :perms/manage-table-metadata :no
                                                  :perms/manage-database       :no}
                                                 perm-type)]
                (t2/insert! :model/DataPermissions {:group_id group-id :db_id db-id
                                                    :perm_type other-type :perm_value value}))
              (doseq [[schema table-id value] [[nil nil db-value] ["public" t0 t0-value]]]
                (t2/insert! :model/DataPermissions {:group_id group-id :db_id db-id :perm_type perm-type
                                                    :perm_value value :schema_name schema :table_id table-id}))
              (when sandbox?
                (t2/insert! :model/Sandbox {:group_id group-id :table_id t0 :card_id nil
                                            :attribute_remappings {"attr" ["dimension" ["field" 1 nil]]}}))
              (let [expected {t0 (perms/coalesce perm-type [db-value t0-value]) t1 db-value t2 db-value}]
                (testing "premise: checks give the tables without a row the DB-level value"
                  (is (= expected (enforced))))
                (testing "the graph shows what checks enforce"
                  (is (= expected (shown-table-values (shown) perm-type tables))))
                (when sandbox?
                  (testing "the sandboxed table is shown sandboxed"
                    (is (= :sandboxed (get-in (shown) [:view-data "public" t0])))))
                (testing "a PUT of the shown graph changes no access"
                  (is (some? (shown)))
                  (when-let [db-perms (shown)]
                    (data-perms.graph/update-data-perms-graph! {:revision (perms/latest-permissions-revision-id)
                                                                :groups   {group-id {db-id db-perms}}}))
                  (is (= expected (enforced)))
                  (when sandbox?
                    (is (= 1 (t2/count :model/Sandbox :group_id group-id)))))))))))))

(deftest put-graph-writes-table-edit-beside-inactive-table-row-test
  (testing "With a DB-level row and table-level rows of one perm type, and a row of an inactive table, a PUT that
            blocks one table is written (#68792)"
    (mt/with-premium-features #{:advanced-permissions :sandboxes}
      (doseq [inactive-row? [false true]]
        (testing (if inactive-row? "with the inactive table's row" "control: without the inactive table's row")
          (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                         :model/Database         {db-id :id}    {}
                         :model/Table            {t0 :id}       {:db_id db-id :schema "public"}
                         :model/Table            {t1 :id}       {:db_id db-id :schema "public"}
                         :model/Table            {t2 :id}       {:db_id db-id :schema "public"}
                         :model/Table            {inactive :id} {:db_id db-id :schema "public" :active false}]
            (let [enforced #(perms/table-permissions-for-groups #{group-id} :perms/view-data
                                                                {t0 db-id t1 db-id t2 db-id})]
              (t2/delete! :model/DataPermissions :group_id group-id :db_id db-id)
              (doseq [[schema table-id value] (cond-> [[nil nil :unrestricted] ["public" t0 :blocked]]
                                                inactive-row? (conj ["public" inactive :blocked]))]
                (t2/insert! :model/DataPermissions {:group_id group-id :db_id db-id :perm_type :perms/view-data
                                                    :perm_value value :schema_name schema :table_id table-id}))
              (testing "premise: checks give t0 :unrestricted, and the graph shows the database unrestricted"
                (is (= {t0 :unrestricted t1 :unrestricted t2 :unrestricted} (enforced)))
                (is (= {:view-data :unrestricted}
                       (get-in (data-perms.graph/api-graph :group-id group-id :db-id db-id)
                               [:groups group-id db-id]))))
              ;; what the admin UI sends to block t0 when the database is shown unrestricted
              (data-perms.graph/update-data-perms-graph!
               {:revision (perms/latest-permissions-revision-id)
                :groups   {group-id {db-id {:view-data {"public" {t0 :blocked t1 :unrestricted t2 :unrestricted}}}}}})
              (is (= {t0 :blocked t1 :unrestricted t2 :unrestricted} (enforced))))))))))

(deftest graph-set-blocked-permissions-for-table-test
  (let [view-data (fn view-data [group]
                    (get-in (data-perms.graph/api-graph)
                            [:groups (u/the-id group) (mt/id) :view-data]))]
    (testing "It is possible to set :blocked permissions for a table -- #46542"
      (mt/with-temp [:model/PermissionsGroup group]
        (data-perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
        (testing "before"
          (data-perms/set-table-permission! group (mt/id :venues) :perms/create-queries :query-builder)
          (is (= :unrestricted (view-data group))))
        (testing "after"
          (data-perms/set-table-permission! group (mt/id :categories) :perms/view-data :blocked)
          (is (malli= [:sequential {:min 1} :int] (keys (get (view-data group) "PUBLIC"))))
          (is (not (contains? (view-data group) (mt/id :categories)))))))))

(deftest audit-db-update-test
  (testing "Throws exception when we attempt to change the audit db permission manually."
    (mt/with-temp [:model/PermissionsGroup group    {}]
      (is (thrown-with-msg?
           Exception
           #"Audit database permissions can only be changed by updating audit collection permissions."
           (data-perms.graph/update-data-perms-graph! [(u/the-id group) audit/audit-db-id :data :schemas] :all))))))

(deftest update-graph-validate-db-perms-test
  (testing "Check that validation of native query perms doesn't fail if only one of them changes"
    (mt/with-additional-premium-features #{:advanced-permissions :sandboxes}
      (mt/with-temp [:model/Database {db-id :id}]
        (mt/with-no-data-perms-for-all-users!
          (let [ks [:groups (u/the-id (perms-group/all-users)) db-id]]
            (letfn [(perms []
                      (get-in (data-perms.graph/api-graph) ks))
                    (set-perms! [new-perms]
                      (data-perms.graph/update-data-perms-graph! (assoc-in {} ks new-perms))
                      (perms))]
              (testing "Should initially have no perms"
                (is (= nil
                       (perms))))
              (testing "grant unrestricted data perms"
                (is (= {:view-data :unrestricted}
                       (set-perms! {:view-data :unrestricted}))))
              (testing "grant native query perms"
                (is (= {:view-data :unrestricted
                        :create-queries :query-builder-and-native}
                       (set-perms! {:view-data :unrestricted
                                    :create-queries :query-builder-and-native}))))
              (testing "revoke native perms"
                (is (= {:view-data :unrestricted
                        :create-queries :query-builder}
                       (set-perms! {:view-data :unrestricted
                                    :create-queries :query-builder}))))
              (testing "revoke schema perms"
                (is (= nil
                       (set-perms! {:view-data :blocked}))))
              (testing "disallow blocked data access + native querying"
                (is (thrown-with-msg?
                     Exception
                     #"Invalid DB permissions: If you have write access for native queries, you must have data access to all schemas."
                     (set-perms! {:view-data :blocked
                                  :create-queries :query-builder-and-native})))
                (is (= nil
                       (perms)))))))))))

(deftest no-op-partial-graph-updates
  (testing "Partial permission graphs with no changes to the existing graph do not error when run repeatedly (#25221)"
    (mt/with-additional-premium-features #{:advanced-permissions :sandboxes}
      (mt/with-temp [:model/PermissionsGroup group]
        ;; Bind *current-user* so that permission revisions are written, which was the source of the original error
        (mt/with-current-user (mt/user->id :rasta)
          (is (nil? (data-perms.graph/update-data-perms-graph! {:groups {(u/the-id group) {(mt/id) {:view-data :blocked
                                                                                                    :create-queries :no}}}
                                                                :revision (:revision (data-perms.graph/api-graph))})))
          (is (nil? (data-perms.graph/update-data-perms-graph! {:groups {(u/the-id group) {(mt/id) {:view-data :blocked
                                                                                                    :create-queries :no}}}
                                                                :revision (:revision (data-perms.graph/api-graph))})))
          (data-perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
          (is (nil? (data-perms.graph/update-data-perms-graph! {:groups {(u/the-id group) {(mt/id) {:view-data :unrestricted
                                                                                                    :create-queries :query-builder}}}
                                                                :revision (:revision (data-perms.graph/api-graph))})))
          (is (nil? (data-perms.graph/update-data-perms-graph! {:groups {(u/the-id group) {(mt/id) {:view-data :unrestricted
                                                                                                    :create-queries :query-builder}}}
                                                                :revision (:revision (data-perms.graph/api-graph))}))))))))

(deftest reduce-into-graph-test
  (let [reduce-into-graph @#'data-perms.graph/reduce-into-graph
        row               (fn [group-id db-id perm-type schema table-id value]
                            {:group-id group-id :db-id db-id :type perm-type
                             :schema schema :table-id table-id :value value})]
    (testing "rows ordered by (group, db) are folded into a nested group -> db -> perm-map graph"
      (is (= {1 {10 {:perms/view-data       :unrestricted
                     :perms/create-queries  {"PUBLIC" {100 :query-builder}}}}
              2 {20 {:perms/view-data :blocked}}}
             (reduce-into-graph
              [(row 1 10 :perms/view-data      nil    nil :unrestricted)
               (row 1 10 :perms/create-queries "PUBLIC" 100 :query-builder)
               (row 2 20 :perms/view-data      nil    nil :blocked)]
              identity))))
    (testing "a nil table-id is a db-level perm; a present table-id is table-level keyed by schema then table-id"
      (is (= {1 {10 {:perms/manage-database :yes
                     :perms/view-data       {"PUBLIC" {100 :unrestricted
                                                       101 :blocked}}}}}
             (reduce-into-graph
              [(row 1 10 :perms/manage-database nil      nil :yes)
               (row 1 10 :perms/view-data       "PUBLIC" 100 :unrestricted)
               (row 1 10 :perms/view-data       "PUBLIC" 101 :blocked)]
              identity))))
    (testing "a nil schema on a table-level row defaults to the empty-string schema key"
      (is (= {1 {10 {:perms/view-data {"" {100 :unrestricted}}}}}
             (reduce-into-graph
              [(row 1 10 :perms/view-data nil 100 :unrestricted)]
              identity))))
    (testing "finalize is applied to each (group, db) perm-map, and entries it empties are dropped"
      (is (= {1 {10 {:perms/view-data :unrestricted}}}
             (reduce-into-graph
              [(row 1 10 :perms/view-data nil nil :unrestricted)
               (row 2 20 :perms/view-data nil nil :blocked)]
              ;; keep the first group as-is, but empty the second so it should not appear in the graph
              (fn [perm-map]
                (if (= perm-map {:perms/view-data :unrestricted})
                  perm-map
                  {}))))))
    (testing "an empty reducible yields an empty graph"
      (is (= {} (reduce-into-graph [] identity))))))

(deftest ^:parallel reduce-into-graph-database-and-table-rows-coexist-test
  (testing "A DB-level row and table-level rows of the same perm type combine as permission checks combine them,
            whichever comes first, and a table with no row of its own gets the DB-level value (#68792)"
    (let [reduce-into-graph @#'data-perms.graph/reduce-into-graph
          ;; database 10 has tables 100, 101 and 102 in "public" and table 103 with no schema
          db-id->tables     {10 [{:id 100 :schema "public"} {:id 101 :schema "public"}
                                 {:id 102 :schema "public"} {:id 103 :schema nil}]
                             20 [{:id 200 :schema "public"}]}
          database-tables   #(select-keys db-id->tables %)
          row               (fn [perm-type schema table-id value]
                              {:group-id 1 :db-id 10 :type perm-type
                               :schema schema :table-id table-id :value value})
          both-orders       (fn [db-row table-rows]
                              (for [rows [(cons db-row table-rows) (concat table-rows [db-row])]]
                                (reduce-into-graph rows identity database-tables)))]
      (testing "a DB-level value that every table's combined value equals covers the whole database"
        (is (apply = {1 {10 {:perms/view-data :unrestricted}}}
                   (both-orders (row :perms/view-data nil nil :unrestricted)
                                [(row :perms/view-data "public" 100 :unrestricted)
                                 (row :perms/view-data "public" 101 :blocked)])))
        (is (apply = {1 {10 {:perms/create-queries :query-builder-and-native}}}
                   (both-orders (row :perms/create-queries nil nil :query-builder-and-native)
                                [(row :perms/create-queries "public" 100 :no)]))))
      (testing "otherwise each table shows its combined value, and a table with no row shows the DB-level value"
        (is (apply = {1 {10 {:perms/view-data {"public" {100 :unrestricted
                                                         101 :blocked
                                                         102 :blocked}
                                               ""       {103 :blocked}}}}}
                   (both-orders (row :perms/view-data nil nil :blocked)
                                [(row :perms/view-data "public" 100 :unrestricted)])))
        (is (apply = {1 {10 {:perms/view-data {"public" {100 :blocked
                                                         101 :legacy-no-self-service
                                                         102 :legacy-no-self-service}
                                               ""       {103 :legacy-no-self-service}}}}}
                   (both-orders (row :perms/view-data nil nil :legacy-no-self-service)
                                [(row :perms/view-data "public" 100 :blocked)])))
        (is (apply = {1 {10 {:perms/download-results {"public" {100 :one-million-rows
                                                                101 :ten-thousand-rows
                                                                102 :ten-thousand-rows}
                                                      ""       {103 :ten-thousand-rows}}}}}
                   (both-orders (row :perms/download-results nil nil :ten-thousand-rows)
                                [(row :perms/download-results "public" 100 :one-million-rows)
                                 (row :perms/download-results "public" 101 :no)]))))
      (testing "the tables of every database that needs them are read in one call"
        (let [calls (atom [])]
          (is (= {1 {10 {:perms/view-data {"public" {100 :unrestricted 101 :blocked 102 :blocked}
                                           ""       {103 :blocked}}}
                     20 {:perms/view-data :blocked}}
                  2 {10 {:perms/view-data :unrestricted}
                     20 {:perms/view-data {"public" {200 :unrestricted}}}}}
                 (reduce-into-graph [(row :perms/view-data nil nil :blocked)
                                     (row :perms/view-data "public" 100 :unrestricted)
                                     {:group-id 1 :db-id 20 :type :perms/view-data :value :blocked}
                                     {:group-id 2 :db-id 10 :type :perms/view-data :value :unrestricted}
                                     {:group-id 2 :db-id 20 :type :perms/view-data :value :blocked}
                                     {:group-id 2 :db-id 20 :type :perms/view-data :schema "public" :table-id 200
                                      :value :unrestricted}]
                                    identity
                                    (fn [db-ids]
                                      (swap! calls conj db-ids)
                                      (database-tables db-ids)))))
          (is (= [#{10 20}] @calls)))))))

(deftest transforms-require-query-builder-and-native-test
  (testing "Granting transforms permission requires \"Query builder and native\" (create-queries = :query-builder-and-native)"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                   :model/Database         {db-id :id}    {}]
      ;; Clear default perms for the group
      (t2/delete! :model/DataPermissions :group_id group-id)
      (testing "transforms:yes together with create-queries:query-builder-and-native is allowed"
        (is (nil? (data-perms.graph/update-data-perms-graph!
                   {:groups {group-id {db-id {:view-data :unrestricted
                                              :create-queries :query-builder-and-native
                                              :transforms :yes}}}})))
        (is (= :yes (get (data-perms/database-permissions-for-user (data-perms/user-info (mt/user->id :crowberto)) :perms/transforms [db-id]) db-id))))
      (testing "transforms:yes together with create-queries:query-builder is rejected"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Query builder and native"
             (data-perms.graph/update-data-perms-graph!
              {:groups {group-id {db-id {:view-data :unrestricted
                                         :create-queries :query-builder
                                         :transforms :yes}}}}))))
      (testing "transforms:yes alone is rejected when existing create-queries is not query-builder-and-native"
        ;; Downgrade create-queries so the group no longer has native access
        (data-perms.graph/update-data-perms-graph!
         {:groups {group-id {db-id {:view-data :unrestricted
                                    :create-queries :query-builder}}}})
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Query builder and native"
             (data-perms.graph/update-data-perms-graph!
              {:groups {group-id {db-id {:transforms :yes}}}})))))))

(defn- data-permission-rows
  "The `data_permissions` rows of the group with `group-id` on the Database with `db-id`, each as `[perm-type table-name
  schema-name value]`, sorted."
  [group-id db-id table-id->name]
  (->> (t2/select :model/DataPermissions :group_id group-id :db_id db-id)
       (map (fn [{:keys [perm_type perm_value table_id schema_name]}]
              [perm_type (table-id->name table_id) schema_name perm_value]))
       sort
       vec))

(defn- data-permission-writer-snapshots!
  "The rows the group has on the temp Database after each of a fixed list of programmatic and graph writes."
  []
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-temp [:model/PermissionsGroup {set-group-id :id}   {}
                   :model/PermissionsGroup {graph-group-id :id} {}
                   :model/Database         {db-id :id}          {}
                   :model/Table            {t1 :id}             {:db_id db-id :schema "s1" :name "t1"}
                   :model/Table            {t2 :id}             {:db_id db-id :schema "s1" :name "t2"}
                   :model/Table            {t3 :id}             {:db_id db-id :schema "s2" :name "t3"}]
      (t2/delete! :model/DataPermissions :db_id db-id :group_id [:in [set-group-id graph-group-id]])
      (let [table-id->name {t1 "t1" t2 "t2" t3 "t3"}
            snapshot       (fn [group-id] (data-permission-rows group-id db-id table-id->name))
            set-steps      [#(data-perms/set-database-permission! set-group-id db-id :perms/create-queries :query-builder-and-native)
                            #(data-perms/set-database-permission! set-group-id db-id :perms/transforms :yes)
                            #(data-perms/set-table-permission! set-group-id t1 :perms/create-queries :query-builder)
                            #(data-perms/set-table-permissions! set-group-id :perms/create-queries {t2 :query-builder t3 :no})
                            #(data-perms/set-table-permissions! set-group-id :perms/create-queries {t3 :query-builder})
                            #(data-perms/set-table-permission! set-group-id t1 :perms/view-data :blocked)
                            #(data-perms/set-table-permission! set-group-id t1 :perms/view-data :unrestricted)
                            #(data-perms/set-database-permission! set-group-id db-id :perms/view-data :blocked)
                            #(data-perms/set-database-permission! set-group-id db-id :perms/view-data :legacy-no-self-service)
                            #(data-perms/set-database-permission! set-group-id db-id :perms/create-queries :query-builder)
                            #(data-perms/set-database-permission! set-group-id db-id :perms/download-results :ten-thousand-rows)
                            #(data-perms/set-table-permission! set-group-id t3 :perms/download-results :no)
                            #(data-perms/set-database-permission! set-group-id db-id :perms/manage-table-metadata :yes)
                            #(data-perms/set-table-permission! set-group-id t2 :perms/manage-table-metadata :no)
                            #(data-perms/set-database-permission! set-group-id db-id :perms/manage-database :yes)
                            #(data-perms/set-table-permissions! set-group-id :perms/view-data {t1 :blocked t2 :blocked t3 :blocked})]
            graph-steps    [{:view-data :unrestricted :create-queries :query-builder-and-native :transforms :yes}
                            {:create-queries {"s1" {t1 :query-builder}}}
                            {:create-queries {"s1" :query-builder "s2" :no}}
                            {:view-data {"s1" {t1 :blocked} "s2" :unrestricted}}
                            {:view-data {"s1" {t1 :unrestricted}}}
                            {:view-data :blocked}
                            {:view-data :legacy-no-self-service :create-queries :query-builder}
                            {:download {:schemas :limited}}
                            {:download {:schemas {"s1" :full "s2" :none}}}
                            {:data-model {:schemas {"s1" {t1 :all}}}}
                            {:details :yes}
                            {:view-data :unrestricted :create-queries :query-builder-and-native}
                            {:view-data :blocked :create-queries :query-builder}
                            {:view-data {"s1" :blocked "s2" :blocked}}]]
        {:set   (mapv (fn [step] (step) (snapshot set-group-id)) set-steps)
         :graph (mapv (fn [step]
                        (data-perms.graph/update-data-perms-graph! {:groups {graph-group-id {db-id step}}})
                        (snapshot graph-group-id))
                      graph-steps)}))))

(def ^:private writer-rows
  "The rows [[data-permission-writer-snapshots!]] returns."
  {:set   [[[:perms/create-queries nil nil :query-builder-and-native]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries nil nil :query-builder-and-native]
            [:perms/transforms nil nil :yes]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries "t1" "s1" :query-builder]
            [:perms/create-queries "t2" "s1" :query-builder]
            [:perms/create-queries "t3" "s2" :query-builder]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries "t1" "s1" :query-builder]
            [:perms/create-queries "t2" "s1" :query-builder]
            [:perms/create-queries "t3" "s2" :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries "t1" "s1" :no]
            [:perms/create-queries "t2" "s1" :query-builder]
            [:perms/create-queries "t3" "s2" :query-builder]
            [:perms/download-results "t1" "s1" :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data "t1" "s1" :blocked]
            [:perms/view-data "t2" "s1" :unrestricted]
            [:perms/view-data "t3" "s2" :unrestricted]]
           [[:perms/create-queries "t1" "s1" :no]
            [:perms/create-queries "t2" "s1" :query-builder]
            [:perms/create-queries "t3" "s2" :query-builder]
            [:perms/download-results "t1" "s1" :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries nil nil :no]
            [:perms/download-results nil nil :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :blocked]]
           [[:perms/create-queries nil nil :no]
            [:perms/download-results nil nil :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :legacy-no-self-service]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results nil nil :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results nil nil :ten-thousand-rows]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results "t1" "s1" :ten-thousand-rows]
            [:perms/download-results "t2" "s1" :ten-thousand-rows]
            [:perms/download-results "t3" "s2" :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results "t1" "s1" :ten-thousand-rows]
            [:perms/download-results "t2" "s1" :ten-thousand-rows]
            [:perms/download-results "t3" "s2" :no]
            [:perms/manage-table-metadata nil nil :yes]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results "t1" "s1" :ten-thousand-rows]
            [:perms/download-results "t2" "s1" :ten-thousand-rows]
            [:perms/download-results "t3" "s2" :no]
            [:perms/manage-table-metadata "t1" "s1" :yes]
            [:perms/manage-table-metadata "t2" "s1" :no]
            [:perms/manage-table-metadata "t3" "s2" :yes]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results "t1" "s1" :ten-thousand-rows]
            [:perms/download-results "t2" "s1" :ten-thousand-rows]
            [:perms/download-results "t3" "s2" :no]
            [:perms/manage-database nil nil :yes]
            [:perms/manage-table-metadata "t1" "s1" :yes]
            [:perms/manage-table-metadata "t2" "s1" :no]
            [:perms/manage-table-metadata "t3" "s2" :yes]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries "t1" "s1" :no]
            [:perms/create-queries "t2" "s1" :no]
            [:perms/create-queries "t3" "s2" :no]
            [:perms/download-results "t1" "s1" :no]
            [:perms/download-results "t2" "s1" :no]
            [:perms/download-results "t3" "s2" :no]
            [:perms/manage-database nil nil :yes]
            [:perms/manage-table-metadata "t1" "s1" :yes]
            [:perms/manage-table-metadata "t2" "s1" :no]
            [:perms/manage-table-metadata "t3" "s2" :yes]
            [:perms/transforms nil nil :no]
            [:perms/view-data "t1" "s1" :blocked]
            [:perms/view-data "t2" "s1" :blocked]
            [:perms/view-data "t3" "s2" :blocked]]]
   :graph [[[:perms/create-queries nil nil :query-builder-and-native]
            [:perms/transforms nil nil :yes]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries "t1" "s1" :query-builder]
            [:perms/create-queries "t2" "s1" :query-builder]
            [:perms/create-queries "t3" "s2" :query-builder]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries "t1" "s1" :query-builder]
            [:perms/create-queries "t2" "s1" :query-builder]
            [:perms/create-queries "t3" "s2" :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries "t1" "s1" :no]
            [:perms/create-queries "t2" "s1" :query-builder]
            [:perms/create-queries "t3" "s2" :no]
            [:perms/download-results "t1" "s1" :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data "t1" "s1" :blocked]
            [:perms/view-data "t2" "s1" :unrestricted]
            [:perms/view-data "t3" "s2" :unrestricted]]
           [[:perms/create-queries "t1" "s1" :no]
            [:perms/create-queries "t2" "s1" :query-builder]
            [:perms/create-queries "t3" "s2" :no]
            [:perms/download-results "t1" "s1" :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data "t1" "s1" :unrestricted]
            [:perms/view-data "t2" "s1" :unrestricted]
            [:perms/view-data "t3" "s2" :unrestricted]]
           [[:perms/create-queries nil nil :no]
            [:perms/download-results nil nil :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :blocked]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results nil nil :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :legacy-no-self-service]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results nil nil :ten-thousand-rows]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :legacy-no-self-service]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results "t1" "s1" :one-million-rows]
            [:perms/download-results "t2" "s1" :one-million-rows]
            [:perms/download-results "t3" "s2" :no]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :legacy-no-self-service]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results "t1" "s1" :one-million-rows]
            [:perms/download-results "t2" "s1" :one-million-rows]
            [:perms/download-results "t3" "s2" :no]
            [:perms/manage-table-metadata "t1" "s1" :yes]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :legacy-no-self-service]]
           [[:perms/create-queries nil nil :query-builder]
            [:perms/download-results "t1" "s1" :one-million-rows]
            [:perms/download-results "t2" "s1" :one-million-rows]
            [:perms/download-results "t3" "s2" :no]
            [:perms/manage-database nil nil :yes]
            [:perms/manage-table-metadata "t1" "s1" :yes]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :legacy-no-self-service]]
           [[:perms/create-queries nil nil :query-builder-and-native]
            [:perms/download-results "t1" "s1" :one-million-rows]
            [:perms/download-results "t2" "s1" :one-million-rows]
            [:perms/download-results "t3" "s2" :no]
            [:perms/manage-database nil nil :yes]
            [:perms/manage-table-metadata "t1" "s1" :yes]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :unrestricted]]
           [[:perms/create-queries nil nil :no]
            [:perms/download-results nil nil :no]
            [:perms/manage-database nil nil :yes]
            [:perms/manage-table-metadata "t1" "s1" :yes]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :blocked]]
           [[:perms/create-queries nil nil :no]
            [:perms/download-results nil nil :no]
            [:perms/manage-database nil nil :yes]
            [:perms/manage-table-metadata "t1" "s1" :yes]
            [:perms/transforms nil nil :no]
            [:perms/view-data nil nil :blocked]]]})

(deftest data-permission-writers-rows-test
  (testing "programmatic and graph writes leave fixed data_permissions rows"
    (is (= writer-rows (data-permission-writer-snapshots!)))))
