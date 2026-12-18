import cx from "classnames";
import { useRef } from "react";

import { MeasuredSkeleton } from "metabase/common/components/Skeletons";
import { useDashboardContext } from "metabase/dashboard/context";
import { useDashboardSketch } from "metabase/dashboard/dashboard-sketch";
import { useIsParameterPanelSticky } from "metabase/dashboard/hooks/use-is-parameter-panel-sticky";
import { getDashboardHeaderValuePopulatedParameters } from "metabase/dashboard/selectors";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import { getVisibleParameters } from "metabase/parameters/utils/ui";
import { useSelector } from "metabase/redux";
import { FullWidthContainer } from "metabase/styled-components/layout/FullWidthContainer";
import { isSmallScreen } from "metabase/utils/dom";
import { DASHBOARD_HEADER_PARAMETERS_PDF_EXPORT_NODE_ID } from "metabase/visualizations/lib/save-dashboard-pdf";

import { CollapsibleParametersRow } from "../CollapsibleParametersRow";
import DashboardS from "../Dashboard/Dashboard.module.css";
import { FixedWidthContainer } from "../Dashboard/DashboardComponents";
import { ParametersList } from "../Dashboard/components";
import {
  DashboardParametersSample,
  getSketchVisibleParameters,
} from "../DashboardSketchSamples";

import S from "./DashboardParameterPanel.module.css";
import { DashboardParameterPanelSkeleton } from "./DashboardParameterPanelSkeleton";

export function DashboardParameterPanel() {
  const parameters = useSelector(getDashboardHeaderValuePopulatedParameters);

  const { dashboard, dashboardId, hideParameters, isEditing } =
    useDashboardContext();
  const sketch = useDashboardSketch(dashboardId);

  const visibleParameters = getVisibleParameters(parameters, hideParameters);
  const hasVisibleParameters = visibleParameters.length > 0;

  const parameterPanelRef = useRef<HTMLElement>(null);
  const allowSticky = isParametersWidgetContainersSticky(
    visibleParameters.length,
  );
  const { isSticky } = useIsParameterPanelSticky({
    parameterPanelRef,
    disabled: !allowSticky || !hasVisibleParameters,
  });

  if (!dashboard) {
    const classicSkeleton = (
      <DashboardParameterPanelSkeleton
        dashboardId={dashboardId}
        hideParameters={hideParameters}
      />
    );

    // Skullet draws the filters while loading, but doesn't stay around them
    // to crossfade them in: its wrapper would bound the panel's sticky
    // positioning to the panel's own height.
    return sketch &&
      getSketchVisibleParameters(sketch, hideParameters).length > 0 ? (
      <MeasuredSkeleton loading alwaysFromSample classic={classicSkeleton}>
        <DashboardParametersSample
          sketch={sketch}
          hideParameters={hideParameters}
        />
      </MeasuredSkeleton>
    ) : (
      classicSkeleton
    );
  }

  if (!hasVisibleParameters) {
    return null;
  }

  if (isEditing) {
    return (
      <span ref={parameterPanelRef}>
        <FullWidthContainer
          className={cx(
            S.ParametersWidgetContainer,
            S.allowSticky,
            S.isSticky,
            {
              [S.isEmbeddingSdk]: isEmbeddingSdk(),
            },
          )}
          data-testid="edit-dashboard-parameters-widget-container"
        >
          <FixedWidthContainer
            isFixedWidth={dashboard?.width === "fixed"}
            data-testid="fixed-width-filters"
          >
            <ParametersList />
          </FixedWidthContainer>
        </FullWidthContainer>
      </span>
    );
  }

  return (
    <span ref={parameterPanelRef}>
      <FullWidthContainer
        className={cx(S.ParametersWidgetContainer, {
          [S.allowSticky]: allowSticky,
          [S.isSticky]: isSticky,
          [S.isEmbeddingSdk]: isEmbeddingSdk(),
        })}
        data-testid="dashboard-parameters-widget-container"
      >
        <FixedWidthContainer
          className={DashboardS.ParametersFixedWidthContainer}
          id={DASHBOARD_HEADER_PARAMETERS_PDF_EXPORT_NODE_ID}
          isFixedWidth={dashboard?.width === "fixed"}
          data-testid="fixed-width-filters"
        >
          <CollapsibleParametersRow parameters={visibleParameters}>
            {({ listRef, listClassName, hiddenParameterIds }) => (
              <ParametersList
                ref={listRef}
                className={listClassName}
                hiddenParameterIds={hiddenParameterIds}
              />
            )}
          </CollapsibleParametersRow>
        </FixedWidthContainer>
      </FullWidthContainer>
    </span>
  );
}

function isParametersWidgetContainersSticky(parameterCount: number) {
  if (!isSmallScreen()) {
    return true;
  }

  // Sticky header with more than 5 parameters
  // takes too much space on small screens
  return parameterCount <= 5;
}
