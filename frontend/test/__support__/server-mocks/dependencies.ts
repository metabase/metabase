import fetchMock, { type UserRouteConfig } from "fetch-mock";

import type {
  DependencyCountsResponse,
  DependencyGraph,
  DependencyNode,
  ListBreakingGraphNodesResponse,
  ListUnreferencedGraphNodesResponse,
} from "metabase-types/api";

import type { MockResponse } from "./types";

export function setupDependencyCountsEndpoint(
  response: MockResponse<DependencyCountsResponse> = {
    breaking: 0,
    unreferenced: 0,
  },
  options?: UserRouteConfig,
) {
  fetchMock.get("path:/api/ee/dependencies/counts", response, options);
}

export function setupDependencyCountsErrorEndpoint() {
  fetchMock.get("path:/api/ee/dependencies/counts", { status: 500 });
}

export function setupListGraphNodeDependentsEndpoint(nodes: DependencyNode[]) {
  fetchMock.get("path:/api/ee/dependencies/graph/dependents", nodes);
}

export function setupListBreakingGraphNodesEndpoint(
  response: ListBreakingGraphNodesResponse,
) {
  fetchMock.get("path:/api/ee/dependencies/graph/breaking", response);
}

export function setupListBrokenGraphNodesEndpoint(nodes: DependencyNode[]) {
  fetchMock.get("path:/api/ee/dependencies/graph/broken", nodes);
}

export function setupListUnreferencedGraphNodesEndpoint(
  response: ListUnreferencedGraphNodesResponse,
) {
  fetchMock.get("path:/api/ee/dependencies/graph/unreferenced", response);
}

export function setupDependencyGraphEndpoint(response: DependencyGraph) {
  fetchMock.get("path:/api/ee/dependencies/graph", response);
}

/**
 * Answers the graph request of each entity with its graph, and any other
 * entity with a 404. The route is named "dependency-graph".
 */
export function setupDependencyGraphsEndpoint(
  graphs: {
    entity: Pick<DependencyNode, "id" | "type">;
    graph: DependencyGraph;
  }[],
) {
  fetchMock.get(
    "path:/api/ee/dependencies/graph",
    (call) => {
      const params = new URL(call.url).searchParams;
      const match = graphs.find(
        ({ entity }) =>
          String(entity.id) === params.get("id") &&
          entity.type === params.get("type"),
      );
      return match?.graph ?? { status: 404 };
    },
    { name: "dependency-graph" },
  );
}
