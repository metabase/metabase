import type { ReactFlowInstance } from "@xyflow/react";
import { useCallback, useLayoutEffect, useRef } from "react";

import type { SchemaViewerFlowEdge, SchemaViewerFlowNode } from "../types";
import {
  ZOOM_DURATION_MS,
  zoomToNode as zoomToNodeInternal,
} from "../utils/zoom";

type PendingZoomRequest =
  | { kind: "all" }
  | { kind: "node"; nodeId: string; retriesLeft: number };

// When `setNodes` and `zoomToNode` fire in the same useEffect, the ReactFlow
// store may not yet have the new node by the time the first rAF fires.
// We retry across a few frames so the zoom lands once the store has caught up.
const NODE_ZOOM_MAX_RETRIES = 8;

type SchemaViewerInstance = ReactFlowInstance<
  SchemaViewerFlowNode,
  SchemaViewerFlowEdge
>;

export type SchemaViewerZoomMethods = {
  zoomToNode: (nodeId: string) => void;
  zoomToCanvas: () => void;
  cancelZoom: () => void;
};

export function useSchemaViewerZoomMethods(
  instance: SchemaViewerInstance | null,
): SchemaViewerZoomMethods {
  const instanceRef = useRef(instance);

  const pendingZoomRequestRef = useRef<PendingZoomRequest | null>(null);
  const nextTickRef = useRef<number | null>(null);

  const scheduleZoom = useCallback(() => {
    if (nextTickRef.current != null) {
      return;
    }

    function drain() {
      nextTickRef.current = null;
      const pending = pendingZoomRequestRef.current;
      const instance = instanceRef.current;
      if (pending == null || instance == null) {
        return;
      }
      if (pending.kind === "all") {
        pendingZoomRequestRef.current = null;
        instance.fitView({ duration: ZOOM_DURATION_MS });
      } else if (
        zoomToNodeInternal(instance, pending.nodeId) ||
        pending.retriesLeft === 0
      ) {
        pendingZoomRequestRef.current = null;
      } else {
        pendingZoomRequestRef.current = {
          ...pending,
          retriesLeft: pending.retriesLeft - 1,
        };
        nextTickRef.current = requestAnimationFrame(drain);
      }
    }

    nextTickRef.current = requestAnimationFrame(drain);
  }, []);

  useLayoutEffect(() => {
    instanceRef.current = instance;
    if (instance != null && pendingZoomRequestRef.current != null) {
      scheduleZoom();
    }
  }, [instance, scheduleZoom]);

  const zoomToNode = useCallback(
    (nodeId: string) => {
      pendingZoomRequestRef.current = {
        kind: "node",
        nodeId,
        retriesLeft: NODE_ZOOM_MAX_RETRIES,
      };
      scheduleZoom();
    },
    [scheduleZoom],
  );

  const zoomToCanvas = useCallback(() => {
    pendingZoomRequestRef.current = { kind: "all" };
    scheduleZoom();
  }, [scheduleZoom]);

  const cancelZoom = useCallback(() => {
    pendingZoomRequestRef.current = null;
    if (nextTickRef.current != null) {
      cancelAnimationFrame(nextTickRef.current);
      nextTickRef.current = null;
    }
  }, []);

  useLayoutEffect(() => cancelZoom, [cancelZoom]);

  return { zoomToNode, zoomToCanvas, cancelZoom };
}
