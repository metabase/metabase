import {
  DataPermission,
  DataPermissionValue,
  type DatabaseId,
  type FieldId,
  type GroupId,
  type GroupPermissions,
  type GroupTableAccessPolicy,
  type GroupsPermissions,
  type TableId,
} from "metabase-types/api";

export interface UpdateTenantDataAccessOptions {
  /** Database IDs to enable connection impersonation for */
  impersonatedDatabaseIds?: DatabaseId[];

  /** Tables to enable sandboxing (row-level security) for */
  sandboxedTables?: SandboxedTableConfig[];
}

/** Input type for creating/updating sandbox policies via the API */
type SandboxPolicyInput = Partial<Pick<GroupTableAccessPolicy, "id">> &
  Omit<GroupTableAccessPolicy, "id" | "permission_id">;

type SandboxedTableConfig = {
  /**
   * Existing sandbox ID.
   * If provided, updates the existing sandbox.
   **/
  id?: number;

  tableId: TableId;
  databaseId: DatabaseId;
  schemaName: string;

  /** The field to use for tenant filtering */
  filterFieldId: FieldId;
};

/** All tables grouped by schema for each database */
export type AllSchemaTables = Record<DatabaseId, Record<string, TableId[]>>;

/**
 * Builds the permission graph structure for the API call.
 */
export function buildPermissionsGraph(
  groupId: GroupId,
  options: UpdateTenantDataAccessOptions,
  allSchemaTables?: AllSchemaTables,
  allDatabaseIds?: DatabaseId[],
): GroupsPermissions {
  const { impersonatedDatabaseIds = [], sandboxedTables = [] } = options;

  const groupGraph: GroupPermissions = {};

  // Add database-level impersonation permissions
  for (const databaseId of impersonatedDatabaseIds) {
    groupGraph[databaseId] = {
      [DataPermission.VIEW_DATA]: DataPermissionValue.IMPERSONATED,
      [DataPermission.CREATE_QUERIES]: DataPermissionValue.QUERY_BUILDER,
    };
  }

  // Add table-level sandbox permissions
  for (const table of sandboxedTables) {
    const { databaseId, schemaName, tableId } = table;
    const schema = schemaName ?? "";

    if (!groupGraph[databaseId]) {
      groupGraph[databaseId] = {
        [DataPermission.VIEW_DATA]: {},
        [DataPermission.CREATE_QUERIES]: DataPermissionValue.QUERY_BUILDER,
      };
    }

    const dbPerms = groupGraph[databaseId];
    const viewData =
      typeof dbPerms[DataPermission.VIEW_DATA] === "object"
        ? dbPerms[DataPermission.VIEW_DATA]
        : {};
    dbPerms[DataPermission.VIEW_DATA] = viewData;

    const schemaPerms =
      typeof viewData[schema] === "object" ? viewData[schema] : {};
    viewData[schema] = schemaPerms;

    schemaPerms[tableId] = DataPermissionValue.SANDBOXED;
  }

  // Block non-selected tables and schemas within databases that have sandboxed tables
  if (allSchemaTables) {
    for (const [dbIdStr, schemas] of Object.entries(allSchemaTables)) {
      const databaseId = Number(dbIdStr);

      if (!groupGraph[databaseId]) {
        continue;
      }

      const dbPerms = groupGraph[databaseId];
      const viewData = dbPerms[DataPermission.VIEW_DATA];
      if (typeof viewData !== "object") {
        continue;
      }

      for (const [schema, tableIds] of Object.entries(schemas)) {
        if (!viewData[schema]) {
          // Schema has no sandboxed tables — block the entire schema
          viewData[schema] = DataPermissionValue.BLOCKED;
        } else if (typeof viewData[schema] === "object") {
          // Schema has sandboxed tables — block all non-selected tables
          const schemaPerms = viewData[schema];
          for (const tableId of tableIds) {
            if (!schemaPerms[tableId]) {
              schemaPerms[tableId] = DataPermissionValue.BLOCKED;
            }
          }
        }
      }
    }
  }

  // Block entire databases that have no sandboxed tables and are not impersonated
  if (allDatabaseIds) {
    for (const databaseId of allDatabaseIds) {
      if (!groupGraph[databaseId]) {
        groupGraph[databaseId] = {
          [DataPermission.VIEW_DATA]: DataPermissionValue.BLOCKED,
          [DataPermission.CREATE_QUERIES]: DataPermissionValue.NO,
        };
      }
    }
  }

  return { [groupId]: groupGraph };
}

/**
 * Builds the sandbox policies array for the API call.
 */
export const buildSandboxPolicies = (
  groupId: GroupId,
  sandboxedTables: SandboxedTableConfig[] = [],
): SandboxPolicyInput[] =>
  sandboxedTables.map((table) => ({
    ...(table.id != null && { id: table.id }),
    table_id: Number(table.tableId),
    group_id: groupId,
    card_id: null,
    attribute_remappings: {
      organization_id: ["dimension", ["field", table.filterFieldId, null]],
    },
  }));
