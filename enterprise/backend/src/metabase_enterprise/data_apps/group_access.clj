(ns metabase-enterprise.data-apps.group-access
  (:require
   [metabase-enterprise.data-apps.db :as data-apps.db]
   [metabase-enterprise.dependencies.models.dependency :as models.dependency]
   [metabase.api.common :as api]
   [metabase.collections.core :as collections]
   [metabase.graph.core :as graph]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.util.i18n :refer [tru]]
   [toucan2.core :as t2]))

(defn- access-group-ids
  "The ids of the groups other than Administrators that can read the resource collection of `app`."
  [app]
  (if-let [collection-id (:resource_collection_id app)]
    (disj (perms/collection-read-access-group-ids collection-id) (:id (perms/admin-group)))
    #{}))

(defn assigned-groups
  "The groups other than Administrators that can read the resource collection of `app`, with their member counts."
  [app]
  (let [using-tenants? (setting/get :use-tenants)
        group-ids     (access-group-ids app)]
    (mapv (fn [group]
            (assoc group :name (perms/group-display-name group using-tenants?)))
          (t2/hydrate (perms/groups-by-ids group-ids) :member_count))))

(defn- check-assignable-groups
  "Reject missing groups and Administrators. Require the tenants feature for tenant groups."
  [group-ids]
  (let [group-tenant-flags (perms/group-tenant-flags (set group-ids))]
    (api/check-404 (every? #(contains? group-tenant-flags %) group-ids))
    (api/check-400 (not-any? #(= % (:id (perms/admin-group))) group-ids)
                   (tru "Admins cannot be assigned to data apps."))
    (when (some group-tenant-flags group-ids)
      (premium-features/assert-has-feature :tenants (tru "Tenants")))))

(defn- app-collection
  "The resource collection of `app`, or a 404."
  [app]
  (api/check-404 (some-> (:resource_collection_id app) data-apps.db/resource-collection)))

(defn add-groups!
  "Grant groups read access to the resource collection of `app`."
  [app group-ids]
  (let [group-ids  (vec (distinct group-ids))
        collection (app-collection app)]
    (check-assignable-groups group-ids)
    (perms/with-global-permissions-lock
      (t2/with-transaction [_conn]
        (api/check-400 (not-any? (access-group-ids app) group-ids)
                       (tru "One or more groups already have access to this data app."))
        (perms/grant-collection-read-permissions-to-groups! (mapv #(vector % collection) group-ids)))))
  (assigned-groups app))

(defn remove-group!
  "Revoke a group's access to the resource collection of `app`."
  [app group-id]
  (let [collection (app-collection app)]
    (perms/with-global-permissions-lock
      (t2/with-transaction [_conn]
        (api/check-404 (contains? (access-group-ids app) group-id))
        (perms/revoke-collection-permissions! group-id collection))))
  nil)

(defn- group-has-table-access?
  [{:keys [permissions]} group-id {table-id :id database-id :database_id}]
  (some (fn [{permission-table-id :table_id value :perm_value}]
          (and (or (nil? permission-table-id) (= permission-table-id table-id))
               (= value :unrestricted)))
        (get permissions [group-id database-id :perms/view-data])))

(defn- group-table-access
  [group-ids tables]
  (let [table-ids    (mapv :id tables)
        database-ids (into #{} (map :database_id) tables)]
    (when (seq tables)
      {:permissions (group-by (juxt :group_id :db_id :perm_type)
                              (data-apps.db/permissions-for-warnings group-ids database-ids table-ids))})))

(defn- table-details
  [table-ids]
  (->> (t2/hydrate (data-apps.db/active-tables (set table-ids)) :db)
       (map (fn [{:keys [id schema db] table-name :display_name database-id :db_id}]
              {:id id
               :name table-name
               :schema schema
               :database_id database-id
               :database_name (:name db)}))
       (sort-by (juxt :database_name :schema :name))
       vec))

(defn opted-in-actions
  "The unarchived actions that `app` opts in to, with the collections of the data actions namespace they are in, nil for
  its root."
  [{app-id :id}]
  (->> (data-apps.db/actions-with-collections (vec (get (data-apps.db/opted-in-action-ids [app-id]) app-id)))
       (remove :archived)
       (map #(select-keys % [:id :entity_id :name :type :collection_id :collection_name]))
       (sort-by (juxt :collection_name :name :id))
       vec))

(defn- action-collection
  "The collection whose readers can run `action`, an opted-in action: its id, or the root of the data actions namespace."
  [{:keys [collection_id]}]
  (or collection_id
      {:metabase.collections.models.collection.root/is-root? true
       :namespace                                            collections/data-actions-ns}))

(defn- resource-table-ids
  "The IDs of the tables that the cards and actions in the resource collection with `collection-id` and the opted-in
  actions with `action-ids` read, directly or through the cards, measures, segments and snippets they use, with a
  transform they name standing for its output."
  [collection-id action-ids]
  (let [nodes (models.dependency/entities->nodes {:card   (data-apps.db/collection-card-ids collection-id)
                                                  :action (into (data-apps.db/collection-action-ids collection-id)
                                                                action-ids)})
        graph (models.dependency/filtered-graph-dependencies nil {:types #{:action :card :measure :segment :snippet}})
        {:keys [table transform]} (models.dependency/group-nodes (graph/transitive graph (vec nodes)))
        outputs (->> (models.dependency/entities->nodes {:transform transform})
                     models.dependency/direct-dependents
                     vals
                     (apply concat)
                     models.dependency/group-nodes
                     :table)]
    (vec (into (set table) outputs))))

(defn permission-warnings
  "The tables that the groups with access to `app` can't view, and the actions it opts in to that they can't run, each
  including the access inherited from the matching tenancy."
  [{collection-id :resource_collection_id :as app}]
  (if-let [assigned-ids (seq (sort (access-group-ids app)))]
    (let [actions        (opted-in-actions app)
          tables         (table-details (resource-table-ids collection-id (map :id actions)))
          tenant-flags   (perms/group-tenant-flags (set assigned-ids))
          all-users-id   (:id (perms/all-users-group))
          all-tenants-id (:id (perms/all-external-users-group))
          group-ids      (into (set assigned-ids) [all-users-id all-tenants-id])
          table-access   (group-table-access group-ids tables)
          read-grants    (perms/collection-read-grants (vec group-ids) (into [] (comp (map action-collection) (distinct)) actions))]
      (into []
            (keep (fn [group-id]
                    (let [source-ids      [group-id (if (get tenant-flags group-id) all-tenants-id all-users-id)]
                          missing-tables  (filterv (fn [table]
                                                     (not-any? #(group-has-table-access? table-access % table) source-ids))
                                                   tables)
                          missing-actions (filterv (fn [action]
                                                     (not-any? #(contains? read-grants [% (action-collection action)]) source-ids))
                                                   actions)]
                      (when (or (seq missing-tables) (seq missing-actions))
                        {:group_id        group-id
                         :missing_tables  missing-tables
                         :missing_actions missing-actions}))))
            assigned-ids))
    []))
