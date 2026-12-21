(ns metabase-enterprise.workspaces.init
  "Loader for the workspaces EE module. Requires namespaces that register
   `defenterprise` overrides, so that the EE behavior is in place before a
   query, a transform run or a model lifecycle hook needs it."
  (:require
   [metabase-enterprise.workspaces.models.table-remapping]
   [metabase-enterprise.workspaces.models.workspace]
   [metabase-enterprise.workspaces.models.workspace-database]
   [metabase-enterprise.workspaces.query-processor.middleware]
   [metabase-enterprise.workspaces.settings]
   [metabase-enterprise.workspaces.table-remapping]
   [metabase-enterprise.workspaces.transform-hooks]))
