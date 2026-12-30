import { useCallback } from "react";

import { useSkeletonMemory } from "metabase/common/components/Skeletons";
import {
  DASHBOARD_SKETCH_MEMORY,
  type DashboardSketch,
  toRememberedDashboardSketch,
} from "metabase/dashboard/dashboard-sketch";
import { getLastSeenDashboardSketch } from "metabase/dashboard/selectors";
import { useSelector } from "metabase/redux";
import type { DashboardId } from "metabase-types/api";

type UseDashboardSketchResult = {
  /** The layout to draw the dashboard's loading skeleton from, if known. */
  sketch: DashboardSketch | null;
  /** Remembers the dashboard as it is now, for later visits. */
  rememberSketch: () => void;
};

/**
 * A dashboard's layout as this user last saw it: as it is in this session
 * when it has been open since the page loaded, else as it was remembered on
 * an earlier visit.
 */
export function useDashboardSketch(
  dashboardId: DashboardId | null,
): UseDashboardSketchResult {
  const lastSeenSketch = useSelector((state) =>
    getLastSeenDashboardSketch(state, dashboardId),
  );
  const { remembered, remember } = useSkeletonMemory(
    DASHBOARD_SKETCH_MEMORY,
    dashboardId,
  );

  const rememberSketch = useCallback(() => {
    if (lastSeenSketch) {
      remember(toRememberedDashboardSketch(lastSeenSketch));
    }
  }, [lastSeenSketch, remember]);

  return { sketch: lastSeenSketch ?? remembered ?? null, rememberSketch };
}
