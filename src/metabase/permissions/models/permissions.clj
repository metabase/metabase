(ns metabase.permissions.models.permissions
  "Low-level Metabase permissions system definition and utility functions.

  The Metabase permissions system is based around permissions *paths* that are granted to individual
  [[metabase.permissions.models.permissions-group]]s.

  ### Core concepts

  Permissions are granted to individual [[metabase.permissions.models.permissions-group]]s, and Users are members of one or more
  Permissions Groups. Permissions Groups are like 'roles' in other permissions systems. There are a few 'magic'
  Permissions Groups: the [[metabase.permissions.models.permissions-group/all-users]] Group, of which every User is a member and
  cannot be removed; and the [[metabase.permissions.models.permissions-group/admin]] Group, of which every superuser (i.e., every
  User with `is_superuser`) is a member.

  The permissions needed to perform an action are represented as slash-delimited path strings, for example
  `/db/1/schema/PUBLIC/`. Each slash represents a different part of the permissions path, and each permissions path
  must start and end with a slash. Permissions use the same path representation for both the permissions required to
  perform an action and the permissions granted to individual Groups.

  Permissions paths use a prefix system where a User is normally allowed to perform any action if one of their Groups
  has *any* permissions entry that is a prefix for the permission required to perform that action. For example, if
  reading Database 1 requires the permission `/db/1/read/`, then the current User may perform that action if they have
  `/db/1/read/` permissions, or if they have `/db/1/`, or even full `/` superuser permissions.

  This prefix system allows us to easily and efficiently query the application database to find relevant matching
  permissions matching an path or path using `LIKE`; see [[metabase.warehouses.models.database/pre-delete]] for
  an example of the sort of efficient queries the prefix system facilitates.

  A User's permissions are answered by the bulk functions of [[metabase.permissions.collection-permissions]],
  [[metabase.permissions.application-permissions]] and the data permission namespaces, which read the rows of the
  groups they are a member of every time they are asked.

  ### Different types of permissions

  There are two main types of permissions:

  * _data permissions_ -- permissions to view, update, or run ad-hoc or SQL queries against a Database or Table.

  * _Collection permissions_ -- permissions to view/curate/etc. an
  individual [[metabase.collections.models.collection]] and the items inside it. Collection permissions apply to
  individual Collections and to any non-Collection items inside that Collection. Child Collections get their own
  permissions. Many objects such as Cards (a.k.a. *Saved Questions*) and Dashboards get their permissions from the
  Collection in which they live.

  ### Enterprise-only permissions and \"anti-permissions\"

  In addition to data permissions and Collection permissions, a User can also be granted four additional types of
  permissions.

  * _root permissions_ -- permissions for `/`, i.e. full access for everything. Automatically granted to
    the [[metabase.permissions.models.permissions-group/admin]] group that gets created on first launch. Because `/` is a prefix
    for every permissions path, admins have permissions to do everything.

  * _segmented permissions_ -- a special grant for a Table that applies sandboxing, a.k.a. row-level permissions,
    a.k.a. segmented permissions, to any queries ran by the User when that User does not have full data permissions.
    Segmented permissions allow a User to run ad-hoc MBQL queries against the Table in question; regardless of whether
    they have relevant Collection permissions, queries against the sandboxed Table are rewritten to replace the Table
    itself with a special type of nested query called a
    [[metabase-enterprise.sandbox.models.sandbox]], or _GTAP_. Note that segmented permissions are
    both additive and subtractive -- they are additive because they grant (sandboxed) ad-hoc query access for a Table,
    but subtractive in that any access thru a Saved Question will now be sandboxed as well.

    Additional things to know:

    * Sandboxed permissions are only available in Metabase® Enterprise Edition™.

    * Only one GTAP may defined per-Group per-Table (this is an application-DB-level constraint). A User may have
      multiple applicable GTAPs if they are members of multiple groups that have sandboxed anti-perms for that Table; in
      that case, the QP signals an error if multiple GTAPs apply to a given Table for the current User (see
      [[metabase-enterprise.sandbox.query-processor.middleware.sandboxing/assert-one-gtap-per-table]]).

    * Segmented (sandboxing) permissions and GTAPs are tied together, and a Group should be given both (or both
      should be deleted) at the same time. This is *not* currently enforced as a hard application DB constraint, but is
      done in the respective Toucan pre-delete actions. The QP will signal an error if the current user has segmented
      permissions but no matching GTAP exists.

    * Segmented permissions can also be used to enforce column-level permissions -- any column not returned by the
      underlying GTAP query is not allowed to be referenced by the parent query thru other means such as filter clauses.

    * GTAPs are not allowed to add columns not present in the original Table, or change their effective type to
      something incompatible (this constraint is in place so we other things continue to work transparently regardless
      of whether the Table is swapped out.) See
      [[metabase-enterprise.sandbox.models.sandbox/check-columns-match-table]]

  * *block \"anti-permissions\"* are per-Group, per-Table grants that tell Metabase to disallow running Saved
    Questions unless the User has data permissions (in other words, disregard Collection permissions). These are
    referred to as \"anti-permissions\" because they are subtractive grants that take away permissions from what the
    User would otherwise have. See the `Determining query permissions` section below for more details. As with
    segmented permissions, block anti-permissions are only available in Metabase® Enterprise Edition™.

  * _Application permissions_ -- are per-Group permissions that give non-admin users access to features like:
    change instance's Settings; access Audit, Tools, Troubleshooting ...

  ### Determining CRUD permissions in the REST API

  REST API permissions checks are generally done in various `metabase.api.*` namespaces. Whether the current User can
  perform various CRUD actions are defined by [[metabase.models.interface/can-read?]] (in the API sense, not in the
  run-query sense) and [[metabase.models.interface/can-write?]] as well as the
  newer [[metabase.models.interface/can-create?]] and [[metabase.models.interface/can-update?]] methods.
  Implementations for these methods live in `metabase.models.*` namespaces.

  The implementation of these methods is up to individual models, which hydrate `:can_read` and `:can_write` in
  batches from the bulk permission functions.

  ### Determining query permissions

  Normally, a User is allowed to view (i.e., run the query for) a Saved Question if they have read permissions for the
  Collection in which Saved Question lives, **or** if they have data permissions for the Database and Table(s) the
  Question accesses. The main idea here is that some Users with more permissions can go create a curated set of Saved
  Questions they deem appropriate for less-privileged Users to see, and put them in a Collection they can see. These
  Users would still be prevented from poking around things on their own, however.

  The Query Processor middleware in [[metabase.query-processor.middleware.permissions]],
  [[metabase-enterprise.sandbox.query-processor.middleware.sandboxing]], and
  [[metabase-enterprise.advanced-permissions.models.permissions.block-permissions]] determines whether the current
  User has permissions to run the current query. Permissions are as follows:

  | Data perms? | Coll perms? | Block? | Segmented? | Can run? |
  | ----------- | ----------- | ------ | ---------- | -------- |
  |          no |          no |     no |         no |       ⛔ |
  |          no |          no |     no |        yes |       ⚠️ |
  |          no |          no |    yes |         no |       ⛔ |
  |          no |          no |    yes |        yes |       ⚠️ |
  |          no |         yes |     no |         no |       ✅ |
  |          no |         yes |     no |        yes |       ⚠️ |
  |          no |         yes |    yes |         no |       ⛔ |
  |          no |         yes |    yes |        yes |       ⚠️ |
  |         yes |          no |     no |         no |       ✅ |
  |         yes |          no |     no |        yes |       ✅ |
  |         yes |          no |    yes |         no |       ✅ |
  |         yes |          no |    yes |        yes |       ✅ |
  |         yes |         yes |     no |         no |       ✅ |
  |         yes |         yes |     no |        yes |       ✅ |
  |         yes |         yes |    yes |         no |       ✅ |
  |         yes |         yes |    yes |        yes |       ✅ |

  (`⚠️` = runs in sandboxed mode)

  ### Known Permissions Paths

  See [[metabase.permissions.util/path-regex-v1]] for an always-up-to-date list of permissions paths.

    /collection/:id/                                ; read-write perms for a Coll and its non-Coll children
    /collection/:id/read/                           ; read-only  perms for a Coll and its non-Coll children
    /collection/root/                               ; read-write perms for the Root Coll and its non-Coll children
    /colllection/root/read/                         ; read-only  perms for the Root Coll and its non-Coll children
    /collection/namespace/:namespace/root/          ; read-write perms for the Root Coll of a non-default namespace (e.g. SQL Snippets)
    /collection/namespace/:namespace/root/read/     ; read-only  perms for the Root Coll of a non-default namespace (e.g. SQL Snippets)
    /db/:id/                                        ; full perms for a Database
    /db/:id/native/                                 ; ad-hoc native query perms for a Database
    /db/:id/schema/                                 ; ad-hoc MBQL query perms for all schemas in DB (does not include native queries)
    /db/:id/schema/:name/                           ; ad-hoc MBQL query perms for a specific schema
    /db/:id/schema/:name/table/:id/                 ; full perms for a Table
    /db/:id/schema/:name/table/:id/read/            ; perms to fetch info about this Table from the DB
    /db/:id/schema/:name/table/:id/query/           ; ad-hoc MBQL query perms for a Table
    /db/:id/schema/:name/table/:id/query/segmented/ ; allow ad-hoc MBQL queries. Sandbox all queries against this Table.
    /block/db/:id/                                  ; disallow queries against this DB unless User has data perms.
    /                                               ; full root perms"
  (:require
   [clojure.string :as str]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.config.core :as config]
   [metabase.models.interface :as mi]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.db :as permissions.db]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.path :as permissions.path]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.permissions.util :as perms.u]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                    UTIL FNS                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

;;; -------------------------------------------------- Dynamic Vars --------------------------------------------------

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^Boolean *allow-root-entries*
  "Should we allow permissions entries like `/`? By default, this is disallowed, but you can temporarily disable it here
   when creating the default entry for `Admin`."
  false)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^Boolean *allow-admin-permissions-changes*
  "Should we allow changes to be made to permissions belonging to the Admin group? By default this is disabled to
   prevent accidental tragedy, but you can enable it here when creating the default entry for `Admin`."
  false)

;;; --------------------------------------------------- Assertions ---------------------------------------------------

(defn- assert-not-admin-group
  "Check to make sure the `:group_id` for `permissions` entry isn't the admin group."
  [{:keys [group_id]}]
  (when (and (= group_id (:id (perms-group/admin)))
             (not *allow-admin-permissions-changes*))
    (throw (ex-info (tru "You cannot create or revoke permissions for the ''Admin'' group.")
                    {:status-code 400}))))

(defn- assert-valid-object
  "Check to make sure the value of `:object` for `permissions` entry is valid."
  [{:keys [object]}]
  (when (and object
             (not (perms.u/valid-path? object))
             (or (not= object "/")
                 (not *allow-root-entries*)))
    (throw (ex-info (tru "Invalid permissions object path: ''{0}''." object)
                    {:status-code 400, :path object}))))

;;; -------------------------------------------- Permissions Checking Fns --------------------------------------------

(mu/defn collection-read-access-group-ids :- [:set ms/PositiveInt]
  "Set of `PermissionsGroup` ids holding a stored read (or read-write) permission row for the collection with
  `collection-id`, or for the Root Collection when `collection-id` is `nil`. Reflects explicit grant rows only, so
  groups whose access is implicit don't appear: the Administrators group never does (it has no stored collection
  rows in normal operation), and collections that don't use grant rows at all (personal collections and their
  descendants, trash) return an empty set."
  [collection-id :- [:maybe ms/PositiveInt]]
  (let [collection-or-root (or collection-id
                               {:metabase.collections.models.collection.root/is-root? true})]
    (or (permissions.db/group-ids-with-permission-objects
         [(permissions.path/collection-read-path collection-or-root)
          (permissions.path/collection-readwrite-path collection-or-root)])
        #{})))

(mu/defn collection-read-grants :- [:set [:tuple ms/PositiveInt permissions.path/CollectionOrID]]
  "The `[group-id collection-or-id]` pairs of `group-ids` and `collections-or-ids` in which the group holds a stored read
  or read-write permission row for the collection, read at once. Reflects explicit grant rows only, like
  [[collection-read-access-group-ids]]."
  [group-ids          :- [:sequential ms/PositiveInt]
   collections-or-ids :- [:sequential permissions.path/CollectionOrID]]
  (if (and (seq group-ids) (seq collections-or-ids))
    (let [object->collection (into {}
                                   (mapcat (fn [collection-or-id]
                                             [[(permissions.path/collection-read-path collection-or-id) collection-or-id]
                                              [(permissions.path/collection-readwrite-path collection-or-id) collection-or-id]]))
                                   collections-or-ids)]
      (into #{}
            (map (fn [[group-id object]] [group-id (object->collection object)]))
            (permissions.db/held-permission-pairs group-ids (vec (keys object->collection)))))
    #{}))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               ENTITY + LIFECYCLE                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(methodical/defmethod t2/table-name :model/Permissions [_model] :permissions)

(derive :model/Permissions :metabase/model)
(defn- maybe-break-out-permission-data
  "Given a `Permissions` model, add `:collection_id`, `:perm_type`, and `:perm_value` iff we know how to break that out."
  [permissions]
  (let [[match? coll-id-str read?] (re-matches #"^/collection/(\d+)/(read/)?" (:object permissions))]
    (cond-> permissions
      match? (assoc :collection_id (parse-long coll-id-str)
                    :perm_type :perms/collection-access
                    :perm_value (if read?
                                  :read
                                  :read-and-write)))))

(defn- tenant-group-grant-error
  "The message refusing the grant of `object` to a tenant group, or nil when tenant groups may hold it: no write access to
  any Collection, and no application permission other than subscriptions."
  [object]
  (cond
    (nil? object)
    nil

    (and (str/starts-with? object "/collection/") (not (str/ends-with? object "/read/")))
    (tru "Tenant groups cannot have write access to any collections.")

    (and (str/starts-with? object "/application/")
         (not= object (permissions.path/application-perms-path :subscription)))
    (tru "Cannot grant application permission to a tenant group.")))

(t2/define-before-insert :model/Permissions
  [permissions]
  (u/prog1 (maybe-break-out-permission-data permissions)
    (assert-valid-object permissions)
    (log/debug (u/format-color :green "Granting permissions for group %s: %s" (:group_id permissions) (:object permissions)))))

(t2/deftransforms :model/Permissions
  {:perm_type mi/transform-keyword
   :perm_value mi/transform-keyword})

(t2/define-before-update :model/Permissions
  [_]
  (throw (ex-info (tru "You cannot update a permissions entry! Delete it and create a new one.") {:status-code 400})))

;;; --------------------------------------------------- Helper Fns ---------------------------------------------------

(declare create-permissions! delete-permissions!)

(mu/defn delete-related-permissions!
  "Delete all 'related' permissions for `group-or-id` (i.e., perms that grant you full or partial access to `path`).
  This includes *both* ancestor and descendant paths. For example:

  Suppose we asked this functions to delete related permissions for `/db/1/schema/PUBLIC/`. Depending on the
  permissions the group has, it could end up doing something like:

    *  deleting `/db/1/` permissions (because the ancestor perms implicitly grant you full perms for `schema/PUBLIC`)
    *  deleting perms for `/db/1/schema/PUBLIC/table/2/` (because Table 2 is a descendant of `schema/PUBLIC`)

  In short, it will delete any permissions that contain `/db/1/schema/` as a prefix, or that themeselves are prefixes
  for `/db/1/schema/`.

  NOTE: This function is meant for internal usage in this namespace only; use one of the other functions like
  `revoke-data-perms!` elsewhere instead of calling this directly."
  [group-or-id :- permissions.path/GroupOrID path :- perms.u/PathSchema]
  (let [group-id (u/the-id group-or-id)
        paths    (conj (perms.u/->v2-path path) path)]
    (when-let [revoked (permissions.db/related-permission-objects group-id path paths)]
      (log/debug (u/format-color 'red "Revoking permissions for group %d: %s" group-id revoked))
      (delete-permissions! (permissions.db/related-permission-ids group-id path paths)))))

(defn grant-permissions!
  "Grant the permissions `path` gives to `group-or-id`, returning nil."
  [group-or-id path]
  (try
    (create-permissions! (map (fn [path-object]
                                {:group_id (u/the-id group-or-id) :object path-object})
                              (distinct (conj (perms.u/->v2-path path) path))))
    nil
    ;; on some occasions through weirdness we might accidentally try to insert a key that's already been inserted
    (catch Throwable e
      (log/error (u/format-color 'red "Failed to grant permissions: %s" (ex-message e)))
      ;; if we're running tests, we're doing something wrong here if duplicate permissions are getting assigned,
      ;; mostly likely because tests aren't properly cleaning up after themselves, and possibly causing other tests
      ;; to pass when they shouldn't. Don't allow this during tests
      (when config/is-test?
        (throw e)))))

;;;; Audit Permissions helper fns

(def namespace-clause
  "SQL clause to filter namespaces depending on if audit app is enabled or not, and if the namespace is the default one."
  permissions.db/namespace-clause)

(defn revoke-application-permissions!
  "Remove all permissions entries for a Group to access a Application permissions"
  [group-or-id perm-type]
  (delete-related-permissions! group-or-id (permissions.path/application-perms-path perm-type)))

(defn grant-application-permissions!
  "Grant full permissions for a group to access a Application permissions."
  [group-or-id perm-type]
  (when (and (perms-group/is-tenant-group? group-or-id)
             (not= perm-type :subscription))
    (throw (ex-info (tru "Cannot grant application permission to a tenant group.") {})))
  (grant-permissions! group-or-id (permissions.path/application-perms-path perm-type)))

(defn- check-application-access-changes
  "Throws as [[grant-application-permissions!]] and [[revoke-application-permissions!]] would for the first of
  `changes`, `[group-id perm-type value]` triples, that they refuse, where the groups with `revoking-group-ids` hold
  rows a revoke deletes, with the groups read once."
  [changes revoking-group-ids]
  (let [granting-ids (into #{} (keep (fn [[group-id perm-type value]]
                                       (when (and (= value :yes) (not= perm-type :subscription))
                                         group-id)))
                           changes)
        tenant?      (when (seq granting-ids)
                       (permissions.db/group-tenant-flags granting-ids))]
    (doseq [[group-id perm-type value] changes]
      (case value
        :yes (when (and (get tenant? group-id) (not= perm-type :subscription))
               (throw (ex-info (tru "Cannot grant application permission to a tenant group.") {})))
        :no  (when (contains? revoking-group-ids group-id)
               (assert-not-admin-group {:group_id group-id}))))))

(defn- grant-paths!
  "Grants each `[group-id path]` of `grants` with one call, or one at a time as [[grant-permissions!]] does when that
  call fails."
  [grants]
  (when (seq grants)
    (try
      (create-permissions! (for [[group-id path] grants
                                 object (distinct (conj (perms.u/->v2-path path) path))]
                             {:group_id group-id :object object}))
      (catch Throwable _
        (doseq [[group-id path] grants]
          (grant-permissions! group-id path))))))

(mu/defn update-application-accesses!
  "Grants (`:yes`) or revokes (`:no`) the application permission of each of `changes`, `[group-id perm-type value]`
  triples, as [[grant-application-permissions!]] and [[revoke-application-permissions!]] would one triple at a time,
  with the same refusals before any write."
  [changes :- [:sequential [:tuple ms/PositiveInt [:enum :setting :monitoring :subscription] [:enum :yes :no]]]]
  (let [paths   (for [[group-id perm-type value] changes]
                  [group-id (permissions.path/application-perms-path perm-type) value])
        related (for [[group-id path value] paths
                      :when (= value :no)]
                  [group-id path (conj (perms.u/->v2-path path) path)])
        rows    (when (seq related)
                  (permissions.db/related-permission-rows related))]
    (check-application-access-changes changes (into #{} (map :group_id) rows))
    (doseq [[group-id group-rows] (group-by :group_id rows)]
      (log/debug (u/format-color 'red "Revoking permissions for group %d: %s" group-id (into #{} (map :object) group-rows))))
    (when (seq rows)
      (delete-permissions! (mapv :id rows)))
    (grant-paths! (for [[group-id path value] paths
                        :when (= value :yes)]
                    [group-id path]))))

;; TODO: We really have to figure out a better solution to these circular dependencies than this
(defn- is-personal-collection-or-descendant-of-one? [collection]
  ((requiring-resolve 'metabase.collections.models.collection/is-personal-collection-or-descendant-of-one?) collection))

(defn- is-trash-or-descendant? [collection]
  ((requiring-resolve 'metabase.collections.models.collection/is-trash-or-descendant?) collection))

(defn- shared-tenant-collection?
  [collection]
  ((requiring-resolve 'metabase.collections.models.collection/shared-tenant-collection?) collection))

(defn- data-actions-collection?
  "Whether `collection`, a Collection or the root of a namespace, is in the data actions namespace."
  [collection]
  (= @(requiring-resolve 'metabase.collections.models.collection/data-actions-ns)
     (some-> (:namespace collection) keyword)))

(defn- ^:private collection-or-id->collection
  [collection-or-id]
  (if (map? collection-or-id)
    collection-or-id
    (permissions.db/collection (u/the-id collection-or-id))))

(defn- check-modifiable
  "Throws unless `collection` can have its permissions modified, where `personal?` answers whether a Collection is a
  Personal Collection or a descendant of one."
  [collection personal?]
  ;; Check whether the collection is the Trash collection or a descendant thereof; if so, throw an Exception. This
  ;; is done because you can't modify the permissions of things in the Trash, you need to untrash them first.
  (when (is-trash-or-descendant? collection)
    (throw (ex-info (tru "You cannot edit permissions for the Trash collection or its descendants.") {})))
  ;; Check whether the collection is a personal collection or a descendant thereof; if so, throw an Exception.
  ;; This is done because we *should* never be editing granting/etc. permissions for *Personal* Collections to
  ;; entire Groups! Their owner will get implicit permissions automatically, and of course admins will be able to
  ;; see them,but a whole group should never be given some sort of access.
  (when (personal? collection)
    (throw (ex-info (tru "You cannot edit permissions for a Personal Collection or its descendants.") {}))))

(mu/defn- check-is-modifiable-collection
  "Check whether `collection-or-id` refers to a collection that can have permissions modified. Personal collections, the
  Trash, and descendants of those can't have their permissions modified."
  [collection-or-id :- permissions.path/CollectionOrID]
  ;; skip the whole thing for the root collection, we know it's not a personal collection, trash, or descendant of one
  ;; of them.
  (when-not (:metabase.collections.models.collection.root/is-root? collection-or-id)
    (check-modifiable (collection-or-id->collection collection-or-id) is-personal-collection-or-descendant-of-one?)))

(defn- check-tenant-group-collection-grant
  "Throws when a group, a tenant group when `tenant?`, may not receive `access`, `:read` or `:write`, on `collection`."
  [tenant? collection access]
  (when tenant?
    (case access
      :write
      (throw (ex-info (tru "Tenant groups cannot have write access to any collections.") {}))

      :read
      (when-not (or (shared-tenant-collection? collection)
                    ;; Tenant groups access data apps through read grants on its resource collection,
                    (and (pos-int? (:id collection))
                         (data-perms/collection-owned-by-data-app? (:id collection)))
                    ;; and run the actions an app lists through read grants on their data actions collections.
                    (data-actions-collection? collection))
        (throw (ex-info (tru "Tenant groups cannot receive access to non-tenant collections.") {}))))))

(mu/defn revoke-collection-permissions!
  "Revoke all access for `group-or-id` to a Collection."
  [group-or-id :- permissions.path/GroupOrID collection-or-id :- permissions.path/CollectionOrID]
  (check-is-modifiable-collection collection-or-id)
  (delete-related-permissions! group-or-id (permissions.path/collection-readwrite-path collection-or-id)))

(mu/defn grant-collection-readwrite-permissions!
  "Grant full access to a Collection, which means a user can view all Cards in the Collection and add/remove Cards."
  [group-or-id :- permissions.path/GroupOrID collection-or-id :- permissions.path/CollectionOrID]
  (check-is-modifiable-collection collection-or-id)
  (check-tenant-group-collection-grant (perms-group/is-tenant-group? group-or-id) nil :write)
  (grant-permissions! (u/the-id group-or-id) (permissions.path/collection-readwrite-path collection-or-id)))

(defn- collection-access-path
  "The permissions path that grants `access`, `:write` or `:read`, on `collection-or-id`."
  [collection-or-id access]
  (case access
    :write (permissions.path/collection-readwrite-path collection-or-id)
    :read  (permissions.path/collection-read-path collection-or-id)))

(defn- check-collection-access-changes
  "Throws as [[revoke-collection-permissions!]] and the grant functions would for the first of `changes`, `[group-id
  collection-or-id access]` triples, that they refuse, with the Collections and groups read once."
  [changes]
  (let [ids        (into [] (comp (map second) (remove :metabase.collections.models.collection.root/is-root?)
                                  (map u/the-id) (distinct))
                         changes)
        collection (when (seq ids) (permissions.db/collections-by-id ids))
        personal   (permissions.db/personal-or-descendant-collection-ids (set ids))
        tenant?    (permissions.db/group-tenant-flags (into #{} (map first) changes))]
    (doseq [[group-id collection-or-id access] changes
            :let [root?    (:metabase.collections.models.collection.root/is-root? collection-or-id)
                  resolved (if root? collection-or-id (get collection (u/the-id collection-or-id)))]]
      (when-not root?
        (check-modifiable resolved #(contains? personal (:id %))))
      (when (#{:read :write} access)
        (check-tenant-group-collection-grant (get tenant? group-id) resolved access)))))

(mu/defn grant-collection-read-permissions-to-groups!
  "Grant read access, as [[grant-collection-read-permissions!]] does, for each `[group-id collection-or-id]` of
  `grants`: every pair is checked before anything is written, then the rows that the groups do not hold yet are
  inserted at once."
  [grants :- [:sequential [:tuple ms/PositiveInt permissions.path/CollectionOrID]]]
  (when (seq grants)
    (check-collection-access-changes (map (fn [[group-id collection-or-id]] [group-id collection-or-id :read]) grants))
    (let [wanted (distinct (for [[group-id collection-or-id] grants
                                 :let [path (permissions.path/collection-read-path collection-or-id)]
                                 object (distinct (conj (perms.u/->v2-path path) path))]
                             [group-id object]))
          held   (permissions.db/held-permission-pairs (into [] (comp (map first) (distinct)) wanted)
                                                       (into [] (comp (map second) (distinct)) wanted))]
      (when-let [missing (seq (remove held wanted))]
        (try
          (create-permissions! (for [[group-id object] missing]
                                 {:group_id group-id :object object}))
          (catch Throwable e
            (log/error (u/format-color 'red "Failed to grant permissions: %s" (ex-message e)))
            (when config/is-test?
              (throw e)))))))
  nil)

(mu/defn grant-collection-read-permissions!
  "Grant read access to a Collection, which means a user can view all Cards in the Collection."
  [group-or-id :- permissions.path/GroupOrID collection-or-id :- permissions.path/CollectionOrID]
  (grant-collection-read-permissions-to-groups! [[(u/the-id group-or-id) collection-or-id]]))

(defn- revoke-collection-accesses!
  "Deletes the Permissions rows related to the read-write path of each of `changes`, as
  [[revoke-collection-permissions!]] does for one, reading them together."
  [changes]
  (when-let [related (seq (for [[group-id collection-or-id] changes
                                :let [path (permissions.path/collection-readwrite-path collection-or-id)]]
                            [group-id path (conj (perms.u/->v2-path path) path)]))]
    (let [rows (permissions.db/related-permission-rows related)]
      (doseq [[group-id group-rows] (group-by :group_id rows)]
        (log/debug (u/format-color 'red "Revoking permissions for group %d: %s" group-id (into #{} (map :object) group-rows))))
      (when (seq rows)
        (delete-permissions! (mapv :id rows))))))

(defn- grant-collection-accesses!
  "Grants each of `changes` whose access is `:write` or `:read` with one call, or one at a time as
  [[grant-permissions!]] does when that call fails."
  [changes]
  (let [grants (for [[group-id collection-or-id access] changes
                     :when (#{:read :write} access)]
                 [group-id (collection-access-path collection-or-id access)])]
    (when (seq grants)
      (try
        (create-permissions! (for [[group-id path] grants
                                   object (distinct (conj (perms.u/->v2-path path) path))]
                               {:group_id group-id :object object}))
        (catch Throwable _
          (doseq [[group-id path] grants]
            (grant-permissions! group-id path)))))))

(mu/defn update-collection-accesses!
  "Replaces the access of each group to each Collection of `changes`, `[group-id collection-or-id access]` triples where
  `access` is `:write`, `:read` or `:none`, as [[revoke-collection-permissions!]] and then the matching grant would one
  triple at a time, with the same refusals, before any write."
  [changes :- [:sequential [:tuple ms/PositiveInt permissions.path/CollectionOrID [:enum :write :read :none]]]]
  (when (seq changes)
    (check-collection-access-changes changes)
    (revoke-collection-accesses! changes)
    (grant-collection-accesses! changes)))

(defenterprise current-user-has-application-permissions?
  "Check if `*current-user*` has permissions for a application permissions of type `perm-type`.
  This is a paid feature so it's `false` for OSS instances."
  metabase-enterprise.advanced-permissions.common
  [_instance]
  false)

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- check-tenant-group-grants
  "Throws a 400 unless every one of `rows` satisfies these rules, with the groups read once and the message of the
  first that breaks one:

  - a tenant group holds no write access to a Collection
  - a tenant group holds no application permission other than subscriptions"
  [rows]
  (when-let [refusable (seq (filter (comp tenant-group-grant-error :object) rows))]
    (let [group-id->tenant? (permissions.db/group-tenant-flags (into #{} (map :group_id) refusable))]
      (doseq [{:keys [group_id object]} refusable]
        (when (get group-id->tenant? group_id)
          (throw (ex-info (tenant-group-grant-error object) {:status-code 400 :group-id group_id :object object})))))))

(defn- check-main-app-collections
  "Throws a 400 unless every one of `rows` satisfies these rules:

  - the Collection it grants access to is of the default worktree, since every worktree shares the Permissions"
  [rows]
  (when-let [collection-ids (seq (keep (comp :collection_id maybe-break-out-permission-data) rows))]
    (when-not (permissions.db/default-worktree-collections-exist? collection-ids)
      (throw (ex-info (tru "Permissions can only be granted on a Collection of the default worktree.")
                      {:status-code 400})))))

(defn- create-permissions-batch!
  "Check and insert `rows`, one batch of a call, returning the number inserted."
  [rows]
  (check-main-app-collections rows)
  (check-tenant-group-grants rows)
  (run! assert-not-admin-group rows)
  (permissions.db/insert-permissions! rows))

(mu/defn create-permissions! :- ms/IntGreaterThanOrEqualToZero
  "Insert the Permissions `rows` in one transaction and return the number inserted; a row for the Admin group, or one
  granting a tenant group what tenant groups cannot hold, is a 400."
  [rows :- [:sequential ::permissions.schema/permissions.create]]
  (t2/with-transaction [_conn]
    (transduce (map (comp create-permissions-batch! vec)) + 0 (partition-all app-db/create-partition-size rows))))

(defn- check-permissions-deletable
  "Throws a 400 when one of the Permissions `rows` is a row of the Admin group."
  [rows]
  (run! #(assert-not-admin-group {:group_id %}) (into #{} (map :group_id) rows)))

(mu/defn delete-permissions! :- :nil
  "Delete the Permissions rows with `ids` in one transaction; a row of the Admin group among them is a 400 and deletes
  nothing."
  [ids :- [:maybe [:sequential ms/PositiveInt]]]
  (app-db/delete-batched! :model/Permissions ids {:before-delete check-permissions-deletable}))

(def collection-permission-ids
  "The ids of the Permissions rows of a Collection, see [[permissions.db/collection-permission-ids]]."
  permissions.db/collection-permission-ids)

(def database-permission-ids
  "The ids of the Permissions rows under a Database, see [[permissions.db/database-permission-ids]]."
  permissions.db/database-permission-ids)

(mu/defn delete-permissions-for-objects! :- [:maybe :int]
  "Delete every Permissions row for `objects`, in one raw statement per `app-db/delete-partition-size` objects,
  returning the number deleted; unlike [[delete-permissions!]] it deletes the Admin group's rows too, since a
  Collection that moves into the tenant-specific namespace keeps no Permissions rows at all."
  [objects :- [:sequential :string]]
  (t2/with-transaction [_conn]
    (permissions.db/delete-permissions-with-objects! objects)))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Permissions [_model]
  {:skip? false})
