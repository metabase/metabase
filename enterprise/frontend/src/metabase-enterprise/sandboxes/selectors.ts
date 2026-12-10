import { createSelector } from "@reduxjs/toolkit";
import _ from "underscore";

import { getFieldsPermission } from "metabase/permissions";
import type { State } from "metabase/redux/store";
import {
  DataPermission,
  DataPermissionValue,
  type GroupTableAccessPolicyWrite,
  type GroupsPermissions,
  type TableEntityId,
} from "metabase-types/api";

import type {
  GroupTableAccessPolicyParams,
  SandboxDraft,
  SandboxesState,
} from "./types";
import {
  getPolicyKey,
  getPolicyKeyFromParams,
  setsSandboxQuery,
} from "./utils";

const getPluginState = (state: State) =>
  // the plugin slice is registered by initializePlugin, so it is present
  // whenever these selectors run
  (state as SandboxesState).plugins.sandboxingPlugin;

export const getSandboxDraft = (
  state: State,
  { params }: { params: GroupTableAccessPolicyParams },
): SandboxDraft | undefined => {
  const key = getPolicyKeyFromParams(params);

  return getPluginState(state).groupTableAccessPolicies[key];
};

export const getDraftPolicies = createSelector(
  (state: State) => getPluginState(state).groupTableAccessPolicies,
  (drafts) => Object.values(drafts).map((draft) => draft.write),
);

export const hasPolicyChanges = createSelector(
  getDraftPolicies,
  (policies) => policies != null && policies.length > 0,
);

export const getStagedQueryKeys = createSelector(
  getDraftPolicies,
  (writes) => new Set(writes.filter(setsSandboxQuery).map(getPolicyKey)),
);

/** The entity of the table with `tableId` that `permissions` sandboxes for the group, or `null`. */
const findSandboxedTable = (
  permissions: GroupsPermissions,
  { group_id, table_id }: PolicyTarget,
): TableEntityId | null => {
  for (const [databaseId, permission] of Object.entries(
    permissions[group_id] ?? {},
  )) {
    const schemas = permission[DataPermission.VIEW_DATA];
    for (const [schemaName, tables] of Object.entries(
      _.isObject(schemas) ? schemas : {},
    )) {
      if (
        _.isObject(tables) &&
        tables[table_id] === DataPermissionValue.SANDBOXED
      ) {
        return {
          databaseId: parseInt(databaseId, 10),
          schemaName,
          tableId: table_id,
        };
      }
    }
  }
  return null;
};

type PolicyTarget = Pick<GroupTableAccessPolicyWrite, "group_id" | "table_id">;

/**
 * A function that says whether the unsaved changes of the permissions page take the table of a sandbox away from row
 * and column security.
 */
export const getIsUnsandboxed = createSelector(
  (state: State) => state.admin.permissions.originalDataPermissions,
  (state: State) => state.admin.permissions.dataPermissions,
  (original, current) =>
    (policy: PolicyTarget): boolean => {
      const entityId =
        original != null && current != null
          ? findSandboxedTable(original, policy)
          : null;
      return (
        entityId != null &&
        current != null &&
        getFieldsPermission(
          current,
          policy.group_id,
          entityId,
          DataPermission.VIEW_DATA,
        ) !== DataPermissionValue.SANDBOXED
      );
    },
);
