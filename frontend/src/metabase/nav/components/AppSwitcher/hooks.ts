import { useMemo } from "react";

import { canAccessDataStudio as canAccessDataStudioSelector } from "metabase/common/data-studio/selectors";
import { canAccessEmbeddingHub as canAccessEmbeddingHubSelector } from "metabase/common/embedding-hub/selectors";
import { canAccessMonitor as canAccessMonitorSelector } from "metabase/common/monitor/selectors";
import { useSelector } from "metabase/redux";
import { useLocation } from "metabase/router";
import { getAdminPaths } from "metabase/selectors/admin";

import { getAppSwitcherApps, getCurrentApp } from "./utils";

export function useAppSwitcherApps() {
  const canAccessAdminSettings = useSelector(
    (state) => getAdminPaths(state).length > 0,
  );
  const canAccessDataStudio = useSelector(canAccessDataStudioSelector);
  const canAccessMonitor = useSelector(canAccessMonitorSelector);
  const canAccessEmbeddingHub = useSelector(canAccessEmbeddingHubSelector);

  return useMemo(
    () =>
      getAppSwitcherApps({
        canAccessAdminSettings,
        canAccessDataStudio,
        canAccessMonitor,
        canAccessEmbeddingHub,
      }),
    [
      canAccessAdminSettings,
      canAccessDataStudio,
      canAccessMonitor,
      canAccessEmbeddingHub,
    ],
  );
}

export function useCurrentApp() {
  const { pathname } = useLocation();
  return getCurrentApp(pathname);
}
