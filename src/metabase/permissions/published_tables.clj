(ns metabase.permissions.published-tables
  "Published tables permission functions.
  Published tables are an EE feature (data-studio) that allows tables to be placed in collections
  and accessed via collection permissions instead of data permissions.

  This namespace contains OSS stubs that return false/nil. The EE implementations in
  `metabase-enterprise.data-studio.permissions.published-tables` provide the actual functionality."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

;;; ---------------------------------------- Permission Check Functions ------------------------------------------------

(defenterprise published-table-permissions
  "The `perm-type` value that publishing grants the user of `user-info` on each of the Tables with `table-ids`, as
  `{table-id value}` holding only the Tables it grants one: `:query-builder` for `:perms/create-queries` on a Table
  published into a Collection they read. OSS implementation returns nil, since published Tables grant access on EE
  only."
  metabase-enterprise.data-studio.permissions.published-tables
  [_user-info _perm-type _table-ids]
  nil)

(defenterprise published-table-collection-ids
  "The Collection id of each published Table among `table-ids`, as `{table-id collection-id}`, nil for the root
  Collection. A user who reads that Collection gets `:query-builder` for `:perms/create-queries` on the Table, as
  [[published-table-permissions]] gives it. OSS implementation returns nil, since published Tables grant access on EE
  only."
  metabase-enterprise.data-studio.permissions.published-tables
  [_table-ids]
  nil)

(defenterprise user-has-any-published-table-permission?
  "Returns true if user has access to any published table via collection permissions.
  OSS implementation always returns false - published tables only grant access in EE."
  metabase-enterprise.data-studio.permissions.published-tables
  []
  false)

(defenterprise user-has-published-table-permission-for-database?
  "Returns true if user has access to any published table in the given database via collection permissions.
  OSS implementation always returns false - published tables only grant access in EE."
  metabase-enterprise.data-studio.permissions.published-tables
  [_database-id]
  false)

(defenterprise can-access-via-collection?
  "Returns true if the user can access this published table via collection read permissions.
  OSS implementation always returns false - published tables only grant access in EE."
  metabase-enterprise.data-studio.permissions.published-tables
  [_table]
  false)

(defenterprise published-table-clause
  "A HoneySQL clause holding when the Table aliased `table-alias` is published into a Collection the user of
  `user-info` can read, which grants `:perms/create-queries :query-builder`, or nil when nothing does.
  With `:use-grant-sets?`, it checks membership in the set of published Table IDs instead of using EXISTS, which
  lowers the planner cost estimate.
  The OSS implementation returns nil."
  metabase-enterprise.data-studio.permissions.published-tables
  [_user-info _table-alias & _options]
  nil)
