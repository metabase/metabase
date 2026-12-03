import cx from "classnames";
import { useEffect, useMemo } from "react";

import {
  getIsLastSeenDashboardFixedWidth,
  getLastSeenDashboard,
  getLastSeenDashboardHeaderParameters,
} from "metabase/dashboard/selectors";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import { getVisibleParameters } from "metabase/parameters/utils/ui";
import { useSelector } from "metabase/redux";
import { FullWidthContainer } from "metabase/styled-components/layout/FullWidthContainer";
import { Flex, Skeleton } from "metabase/ui";
import type { DashboardId } from "metabase-types/api";

import {
  readCachedSkeletonLayout,
  writeCachedSkeletonLayout,
} from "../../skeleton-cache";
import DashboardS from "../Dashboard/Dashboard.module.css";
import { FixedWidthContainer } from "../Dashboard/DashboardComponents";

import S from "./DashboardParameterPanel.module.css";

/**
 * The dashboard's filter widgets as skeletons, shown while the dashboard
 * loads. Drawn from the in-memory Redux cache when available, falling back to
 * sessionStorage on cold reloads so filters paint together with tabs and cards.
 */
export const DashboardParameterPanelSkeleton = ({
  dashboardId,
  hideParameters,
}: {
  dashboardId: DashboardId | null;
  hideParameters?: string | null;
}) => {
  const lastSeenDashboard = useSelector((state) =>
    getLastSeenDashboard(state, dashboardId),
  );
  const reduxIsFixedWidth = useSelector((state) =>
    getIsLastSeenDashboardFixedWidth(state, dashboardId),
  );
  const headerParameters = useSelector((state) =>
    getLastSeenDashboardHeaderParameters(state, dashboardId),
  );
  const visibleParameters = getVisibleParameters(
    headerParameters,
    hideParameters,
  );
  const reduxParameterCount = visibleParameters.length;

  const cachedLayout = useMemo(
    () =>
      lastSeenDashboard == null ? readCachedSkeletonLayout(dashboardId) : null,
    [dashboardId, lastSeenDashboard],
  );

  useEffect(() => {
    if (lastSeenDashboard != null) {
      writeCachedSkeletonLayout(dashboardId, {
        isFixedWidth: reduxIsFixedWidth,
        parameterCount: reduxParameterCount,
      });
    }
  }, [dashboardId, lastSeenDashboard, reduxIsFixedWidth, reduxParameterCount]);

  const isFixedWidth =
    lastSeenDashboard != null
      ? reduxIsFixedWidth
      : (cachedLayout?.isFixedWidth ?? true);
  const parameterCount =
    lastSeenDashboard != null
      ? reduxParameterCount
      : (cachedLayout?.parameterCount ?? 0);

  if (parameterCount === 0) {
    return null;
  }

  return (
    <FullWidthContainer
      className={cx(S.ParametersWidgetContainer, {
        [S.isEmbeddingSdk]: isEmbeddingSdk(),
      })}
      aria-busy
      data-testid="dashboard-parameters-skeleton"
    >
      <FixedWidthContainer
        className={DashboardS.ParametersFixedWidthContainer}
        isFixedWidth={isFixedWidth}
      >
        <Flex
          align="center"
          gap="sm"
          data-testid="dashboard-parameters-skeleton-filters"
        >
          {Array.from({ length: parameterCount }, (_, index) => (
            <Skeleton key={index} height={24} width={160} radius="sm" />
          ))}
        </Flex>
      </FixedWidthContainer>
    </FullWidthContainer>
  );
};
