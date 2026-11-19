import fetchMock from "fetch-mock";

import type {
  CloseGroupTableAccessPolicyResponse,
  CollectionPermissionsGraph,
  Database,
  FailedSandbox,
  Group,
  ListFailedSandboxesResponse,
  ListUserMembershipsResponse,
} from "metabase-types/api";
import { createMockPermissionsGraph } from "metabase-types/api/mocks";

export const setupPermissionsGraphEndpoints = (
  groups: Omit<Group, "members">[],
  databases: Database[],
) => {
  fetchMock.get(
    "path:/api/permissions/graph",
    createMockPermissionsGraph({ groups, databases }),
  );

  groups.forEach((group) => {
    fetchMock.get(
      `path:/api/permissions/graph/group/${group.id}`,
      createMockPermissionsGraph({ groups: [group], databases }),
    );
  });

  databases.forEach((database) => {
    fetchMock.get(
      `path:/api/permissions/graph/db/${database.id}`,
      createMockPermissionsGraph({ groups, databases: [database] }),
    );
  });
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

const FAILED_SANDBOXES_ROUTE = "failed-sandboxes";

export const setupFailedSandboxesEndpoint = (sandboxes: FailedSandbox[]) => {
  fetchMock.removeRoute(FAILED_SANDBOXES_ROUTE);
  fetchMock.get(
    "path:/api/mt/gtap/failed",
    (call): ListFailedSandboxesResponse => {
      const limit = new URL(call.url).searchParams.get("limit");
      return {
        total: sandboxes.length,
        data: limit == null ? sandboxes : sandboxes.slice(0, Number(limit)),
      };
    },
    { name: FAILED_SANDBOXES_ROUTE },
  );
};

export const setupCloseGroupTableAccessPolicyEndpoint = (
  response: CloseGroupTableAccessPolicyResponse,
) => {
  fetchMock.post("path:/api/mt/gtap/close", response);
};
