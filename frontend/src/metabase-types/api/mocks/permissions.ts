import {
  DataPermission,
  DataPermissionValue,
  type Database,
  type FailedSandbox,
  type Group,
  type GroupTableAccessPolicy,
  type GroupsPermissions,
  type Impersonation,
  type PermissionsGraph,
} from "metabase-types/api";

export const createMockPermissionsGraph = ({
  groups,
  databases,
}: {
  groups: Omit<Group, "members">[];
  databases: Database[];
}): PermissionsGraph => {
  const permissionGroups: GroupsPermissions = {};

  for (const group of groups) {
    for (const database of databases) {
      permissionGroups[group.id] = {
        [database.id]: {
          [DataPermission.VIEW_DATA]: DataPermissionValue.UNRESTRICTED,
          [DataPermission.CREATE_QUERIES]:
            DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
          [DataPermission.DOWNLOAD]: {
            native: DataPermissionValue.FULL,
            schemas: DataPermissionValue.FULL,
          },
        },
      };
    }
  }

  return {
    groups: permissionGroups,
    revision: 1,
  };
};

export const createMockImpersonation = (
  data: Partial<Impersonation>,
): Impersonation => {
  return {
    db_id: 1,
    group_id: 1,
    attribute: "foo",
    ...data,
  };
};

export const createMockGroupTableAccessPolicy = (
  opts?: Partial<GroupTableAccessPolicy>,
): GroupTableAccessPolicy => ({
  id: 1,
  group_id: 1,
  table_id: 1,
  source_question_id: null,
  dataset_query: null,
  result_metadata: null,
  content_hash: null,
  conversion_state: "closed",
  query_updated_at: null,
  attribute_remappings: {},
  permission_id: null,
  ...opts,
});

export const createMockFailedSandbox = (
  opts?: Partial<FailedSandbox>,
): FailedSandbox => ({
  id: 1,
  group_id: 1,
  group_name: "Sales",
  table_id: 1,
  table_name: "Orders",
  database_id: 1,
  schema: "PUBLIC",
  ...opts,
});
