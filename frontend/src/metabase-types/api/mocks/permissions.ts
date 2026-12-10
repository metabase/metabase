import {
  DataPermission,
  DataPermissionValue,
  type Database,
  type DatabasePermissions,
  type Group,
  type GroupId,
  type GroupTableAccessPolicy,
  type GroupsPermissions,
  type Impersonation,
  type PermissionsGraph,
  type SandboxQuestion,
  type SandboxUpgradeFailure,
} from "metabase-types/api";

export const createMockPermissionsGraph = ({
  groups,
  databases,
  permissionsByGroupId = {},
}: {
  groups: Omit<Group, "members">[];
  databases: Database[];
  /**
   * Per-group overrides merged over the unrestricted defaults, applied to every
   * database. Use it for groups the backend gives narrower access, such as a
   * tenant group that starts out blocked.
   */
  permissionsByGroupId?: Partial<Record<GroupId, Partial<DatabasePermissions>>>;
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
          ...permissionsByGroupId[group.id],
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

export const createMockSandboxQuestion = (
  opts?: Partial<SandboxQuestion>,
): SandboxQuestion => ({
  id: 1,
  name: "Sandbox question",
  type: "question",
  source_question_id: null,
  copied_at: "2026-01-01T00:00:00Z",
  query: null,
  question_ids: [],
  ...opts,
});

export const createMockSandboxUpgradeFailure = (
  opts?: Partial<Pick<SandboxUpgradeFailure, "message" | "source_question">>,
) =>
  ({
    reason: "unexpected-error",
    message: "The upgrade failed.",
    source_question: { id: 1, name: "Source question" },
    ...opts,
  }) satisfies SandboxUpgradeFailure;

export const createMockGroupTableAccessPolicy = (
  opts?: Partial<GroupTableAccessPolicy>,
): GroupTableAccessPolicy => ({
  id: 1,
  group_id: 1,
  table_id: 1,
  attribute_remappings: {},
  permission_id: null,
  questions: [],
  upgrade_failure: null,
  ...opts,
});
