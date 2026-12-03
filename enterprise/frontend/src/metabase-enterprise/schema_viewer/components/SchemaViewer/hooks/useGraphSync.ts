import {
  type Dispatch,
  type SetStateAction,
  useCallback,
  useLayoutEffect,
  useRef,
} from "react";

import type { DatabaseId, SchemaName, TableId } from "metabase-types/api";

import type { SchemaViewerFlowEdge, SchemaViewerFlowNode } from "../types";
import { applyLayout, getNodeId } from "../utils";

type UseGraphSyncArgs = {
  hasDbSelected: boolean;
  error: unknown;
  isFetching: boolean;
  // Normalized /erd response.
  graph: {
    nodes: SchemaViewerFlowNode[];
    edges: SchemaViewerFlowEdge[];
  } | null;
  // Nodes from useNodesState (already positioned on the canvas) — needed for incremental position merge.
  nodes: SchemaViewerFlowNode[];
  contextKey: `${DatabaseId}__${SchemaName}` | null;
  setNodes: (nodes: SchemaViewerFlowNode[]) => void;
  setEdges: (edges: SchemaViewerFlowEdge[]) => void;
  setExpandingTableIds: Dispatch<SetStateAction<Set<TableId>>>;
  zoomToNode: (nodeId: string) => void;
  zoomToCanvas: () => void;
};

type PendingExpansion = {
  // Node ID of the table the user expanded into — zoom target.
  targetNodeId: string;
  // Edge IDs to auto-select when node is rendered.
  candidateEdgeIds: readonly string[];
};

const clearExpandingTableIds = (prev: Set<TableId>) =>
  prev.size === 0 ? prev : new Set<TableId>();

function markPendingEdgeSelected(
  edges: SchemaViewerFlowEdge[],
  pending: PendingExpansion | null,
) {
  if (pending == null || pending.candidateEdgeIds.length === 0) {
    return edges;
  }

  const matchedId = pending.candidateEdgeIds.find((candidate) =>
    edges.some((edge) => edge.id === candidate),
  );

  if (matchedId == null) {
    return edges;
  }

  return edges.map((edge) =>
    edge.id === matchedId ? { ...edge, selected: true } : edge,
  );
}

function getExpandingTableIds(
  currentExpandingTableIds: Set<TableId>,
  visibleNodes: SchemaViewerFlowNode[],
) {
  if (currentExpandingTableIds.size === 0) {
    return currentExpandingTableIds;
  }

  const visibleIds = new Set(visibleNodes.map((node) => node.data.table_id));
  let hasChanges = false;
  const newExpandingTableIds = new Set<TableId>();

  for (const id of currentExpandingTableIds) {
    if (visibleIds.has(id)) {
      hasChanges = true;
    } else {
      newExpandingTableIds.add(id);
    }
  }

  return hasChanges ? newExpandingTableIds : currentExpandingTableIds;
}

function getMergedGraphLayout({
  graph,
  currentNodes,
}: {
  graph: NonNullable<UseGraphSyncArgs["graph"]>;
  currentNodes: SchemaViewerFlowNode[];
}) {
  return applyLayout({
    mode: "merge",
    incoming: graph.nodes,
    current: currentNodes,
    edges: graph.edges,
  });
}

function focusSyncedGraph({
  layout,
  pendingExpansionRef,
  zoomToNode,
  zoomToCanvas,
}: {
  layout: ReturnType<typeof applyLayout>;
  pendingExpansionRef: { current: PendingExpansion | null };
  zoomToNode: (nodeId: string) => void;
  zoomToCanvas: () => void;
}) {
  const pending = pendingExpansionRef.current;

  if (layout.preservedExistingPositions) {
    // Incremental add: zoom onto the user-requested target if it's now in
    // the graph.
    if (
      pending != null &&
      layout.nodes.some((node) => node.id === pending.targetNodeId)
    ) {
      zoomToNode(pending.targetNodeId);
      pendingExpansionRef.current = null;
    }
  } else {
    // Fresh layout: fit the whole canvas.
    zoomToCanvas();
    pendingExpansionRef.current = null;
  }
}

/**
 * Owns the data → React Flow state sync for the schema viewer:
 *
 *  - Clears the canvas immediately on context change (database/schema swap).
 *  - When ERD response arrives: either lays out a fresh canvas or merges incoming nodes with the
 *    current canvas to preserve positions of tables that were already
 *    placed.
 *  - On FK expansion: once the new graph arrives, auto-selects the FK edge
 *    that triggered the expansion AND zooms onto the new target table.
 */
export function useGraphSync({
  hasDbSelected,
  error,
  isFetching,
  graph,
  nodes,
  contextKey,
  setNodes,
  setEdges,
  setExpandingTableIds,
  zoomToNode,
  zoomToCanvas,
}: UseGraphSyncArgs) {
  /**
   * Register the FK-expansion target. Once the next ERD response includes
   * a node for `targetTableId`, graph sync auto-selects the connecting
   * edge (from `candidateEdgeIds`) and zooms onto that node.
   *
   * `candidateEdgeIds` should include both source-first and target-first
   * orderings since the backend's source/target convention isn't fixed.
   */
  const pendingExpansionRef = useRef<PendingExpansion | null>(null);
  const registerPendingExpansion = useCallback(
    (targetTableId: TableId, candidateEdgeIds?: readonly string[]) => {
      pendingExpansionRef.current = {
        targetNodeId: getNodeId({ table_id: targetTableId }),
        candidateEdgeIds: candidateEdgeIds ?? [],
      };
    },
    [],
  );

  const committedNodesRef = useRef(nodes);
  useLayoutEffect(() => {
    committedNodesRef.current = nodes;
  }, [nodes]);

  const committedContextRef = useRef(contextKey);
  const shouldClearCanvas = !hasDbSelected || error != null;
  const renderedGraph = shouldClearCanvas || isFetching ? null : graph;

  useLayoutEffect(() => {
    const contextChanged = committedContextRef.current !== contextKey;
    committedContextRef.current = contextKey;

    if (contextChanged || shouldClearCanvas) {
      setNodes([]);
      setEdges([]);
      setExpandingTableIds(clearExpandingTableIds);
      pendingExpansionRef.current = null;
    }

    if (renderedGraph == null) {
      return;
    }

    const layout = getMergedGraphLayout({
      graph: renderedGraph,
      currentNodes: contextChanged ? [] : committedNodesRef.current,
    });

    setEdges(
      markPendingEdgeSelected(renderedGraph.edges, pendingExpansionRef.current),
    );
    setNodes(layout.nodes);
    setExpandingTableIds((prev) =>
      getExpandingTableIds(prev, renderedGraph.nodes),
    );
    focusSyncedGraph({
      layout,
      pendingExpansionRef,
      zoomToNode,
      zoomToCanvas,
    });
  }, [
    contextKey,
    renderedGraph,
    shouldClearCanvas,
    setEdges,
    setExpandingTableIds,
    setNodes,
    zoomToCanvas,
    zoomToNode,
  ]);

  return { registerPendingExpansion };
}
