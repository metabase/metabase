import fetchMock from "fetch-mock";

import type { ApplicationPermissions } from "metabase-enterprise/application_permissions/types/permissions";

type ApplicationPermissionsGraph = {
  groups: ApplicationPermissions;
  revision: number;
};

const isApplicationPermissionsGraph = (
  value: unknown,
): value is ApplicationPermissionsGraph =>
  typeof value === "object" &&
  value !== null &&
  "groups" in value &&
  typeof value.groups === "object" &&
  "revision" in value &&
  typeof value.revision === "number";

/**
 * GET returns `graph`. PUT stores the graph it receives with the next
 * revision, and returns it, as the backend does.
 */
export const setupApplicationPermissionsGraphEndpoints = (
  graph: ApplicationPermissionsGraph,
) => {
  let storedGraph = graph;

  fetchMock.get(
    "path:/api/ee/advanced-permissions/application/graph",
    () => storedGraph,
  );
  fetchMock.put(
    "path:/api/ee/advanced-permissions/application/graph",
    (call) => {
      const body: unknown = JSON.parse(String(call.options.body));
      if (!isApplicationPermissionsGraph(body)) {
        return { status: 400 };
      }
      storedGraph = { groups: body.groups, revision: body.revision + 1 };
      return storedGraph;
    },
  );
};
