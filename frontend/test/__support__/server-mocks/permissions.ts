import fetchMock from "fetch-mock";

import type {
  CollectionPermissionsGraph,
  CopySandboxQuestionsResponse,
  Database,
  DatabasePermissions,
  Group,
  GroupId,
  GroupTableAccessPolicy,
  ListUserMembershipsResponse,
  PermissionsGraph,
  RereadSandboxSnapshotsResponse,
  SandboxUpgradeFailure,
  TranslateSandboxQueryRequest,
  TranslateSandboxQueryResponse,
} from "metabase-types/api";
import { createMockPermissionsGraph } from "metabase-types/api/mocks";

export const setupPermissionsGraphEndpoints = (
  groups: Omit<Group, "members">[],
  databases: Database[],
  permissionsByGroupId: Partial<
    Record<GroupId, Partial<DatabasePermissions>>
  > = {},
) => {
  fetchMock.get(
    "path:/api/permissions/graph",
    createMockPermissionsGraph({ groups, databases, permissionsByGroupId }),
  );

  groups.forEach((group) => {
    fetchMock.get(
      `path:/api/permissions/graph/group/${group.id}`,
      createMockPermissionsGraph({
        groups: [group],
        databases,
        permissionsByGroupId,
      }),
    );
  });

  databases.forEach((database) => {
    fetchMock.get(
      `path:/api/permissions/graph/db/${database.id}`,
      createMockPermissionsGraph({
        groups,
        databases: [database],
        permissionsByGroupId,
      }),
    );
  });
};

export const setupUpdatePermissionsGraphEndpoint = (
  graph: PermissionsGraph,
) => {
  fetchMock.put("path:/api/permissions/graph", graph);
};

// The real endpoint ignores a lone group_id or table_id and lists every policy
export const setupGroupTableAccessPoliciesEndpoint = (
  policies: GroupTableAccessPolicy[],
) => {
  fetchMock.get("path:/api/mt/gtap", policies);
};

export const setupSandboxUpgradeFailureEndpoint = (
  sandboxId: number,
  failure: SandboxUpgradeFailure,
) => {
  fetchMock.get(`path:/api/mt/gtap/${sandboxId}/failure`, failure);
};

export const setupCopySandboxQuestionsEndpoint = (
  response: CopySandboxQuestionsResponse,
) => {
  fetchMock.post("path:/api/mt/gtap/copy", response);
};

export const setupRereadSandboxSnapshotsEndpoint = (
  response: RereadSandboxSnapshotsResponse,
) => {
  fetchMock.post("path:/api/mt/gtap/reread", response);
};

/** Without `translate`, the query comes back as it was sent, with no cards. */
export const setupTranslateSandboxQueryEndpoint = (
  translate: (
    request: TranslateSandboxQueryRequest,
  ) => TranslateSandboxQueryResponse = ({ query }) => ({ query, cards: [] }),
) => {
  fetchMock.post("path:/api/mt/gtap/translate", (call) =>
    translate(JSON.parse(String(call.options.body))),
  );
};

export const setupValidateSandboxEndpoint = () => {
  fetchMock.post("path:/api/mt/gtap/validate", 204);
};

export const setupCollectionPermissionsGraphEndpoint = (
  permissionsGraph: CollectionPermissionsGraph,
) => {
  fetchMock.get("path:/api/collection/graph", permissionsGraph);
  fetchMock.put("path:/api/collection/graph", (call) => {
    // Unjustified type cast. FIXME
    const body = JSON.parse(call.options?.body as string);
    body.revision += 1;
    return body;
  });
};

export const setupPermissionMembershipEndpoint = (
  memberships: ListUserMembershipsResponse,
) => {
  fetchMock.get("path:/api/permissions/membership", memberships);
};
