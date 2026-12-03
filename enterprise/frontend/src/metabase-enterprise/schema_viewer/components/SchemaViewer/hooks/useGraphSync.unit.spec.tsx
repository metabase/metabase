import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useState } from "react";

import { render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import {
  createMockErdNode,
  createMockErdResponse,
} from "metabase-types/api/mocks";

import type { SchemaViewerFlowEdge, SchemaViewerFlowNode } from "../types";
import { toFlowGraph } from "../utils";

import { useGraphSync } from "./useGraphSync";

const initialGraph = toFlowGraph(
  createMockErdResponse({ nodes: [createMockErdNode({ table_id: 1 })] }),
);
const expandedGraph = {
  nodes: [
    ...initialGraph.nodes,
    ...toFlowGraph(
      createMockErdResponse({ nodes: [createMockErdNode({ table_id: 2 })] }),
    ).nodes,
  ],
  edges: [{ id: "foreign-key", source: "table-1", target: "table-2" }],
};

interface SetupOpts {
  zoomToNode: (nodeId: string) => void;
  suspend: () => never;
}

function TestCanvas({ zoomToNode, suspend }: SetupOpts) {
  const [context, setContext] = useState<"1__public" | "2__public">(
    "1__public",
  );
  const [graph, setGraph] = useState(initialGraph);
  const [nodes, setNodes] = useState<SchemaViewerFlowNode[]>([]);
  const [edges, setEdges] = useState<SchemaViewerFlowEdge[]>([]);
  const [, setExpandingTableIds] = useState(() => new Set<number>());
  const { registerPendingExpansion } = useGraphSync({
    contextKey: context,
    graph,
    nodes,
    setNodes,
    setEdges,
    setExpandingTableIds,
    hasDbSelected: true,
    error: null,
    isFetching: false,
    zoomToNode,
    zoomToCanvas: noop,
  });

  if (context === "2__public") {
    suspend();
  }

  return (
    <>
      <button onClick={() => registerPendingExpansion(2, ["foreign-key"])}>
        Expand foreign key
      </button>
      <button onClick={() => startTransition(() => setContext("2__public"))}>
        Switch database
      </button>
      <button onClick={() => setGraph(expandedGraph)}>Finish expansion</button>
      {edges.some((edge) => edge.selected) && <span>Foreign key selected</span>}
    </>
  );
}

function noop() {}

it("keeps the pending foreign key expansion when another database has not committed", async () => {
  const zoomToNode = jest.fn<void, [string]>();
  const { promise } = defer<void>();
  const suspend = jest.fn(() => {
    throw promise;
  });
  render(
    <Suspense fallback="Loading other database">
      <TestCanvas zoomToNode={zoomToNode} suspend={suspend} />
    </Suspense>,
  );

  await userEvent.click(
    screen.getByRole("button", { name: "Expand foreign key" }),
  );
  await userEvent.click(
    screen.getByRole("button", { name: "Switch database" }),
  );
  expect(suspend).toHaveBeenCalled();
  expect(screen.queryByText("Loading other database")).not.toBeInTheDocument();
  await userEvent.click(
    screen.getByRole("button", { name: "Finish expansion" }),
  );

  expect(screen.getByText("Foreign key selected")).toBeInTheDocument();
  expect(zoomToNode).toHaveBeenCalledTimes(1);
  expect(zoomToNode).toHaveBeenCalledWith(expandedGraph.nodes[1].id);
});
