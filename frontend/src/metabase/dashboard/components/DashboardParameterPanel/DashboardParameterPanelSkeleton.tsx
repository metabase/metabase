import cx from "classnames";

import {
  MeasuredSkeleton,
  SKELETON_HINTS,
} from "metabase/common/components/Skeletons";
import type { DashboardSketch } from "metabase/dashboard/dashboard-sketch";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import { buildHiddenParametersSlugSet } from "metabase/parameters/utils/ui";
import { FullWidthContainer } from "metabase/styled-components/layout/FullWidthContainer";
import { Flex, Text } from "metabase/ui";

import DashboardS from "../Dashboard/Dashboard.module.css";
import { FixedWidthContainer } from "../Dashboard/DashboardComponents";

import S from "./DashboardParameterPanel.module.css";

type DashboardParameterPanelSkeletonProps = {
  sketch: DashboardSketch | null;
  hideParameters?: string | null;
};

/**
 * The dashboard's filter widgets while the dashboard loads, one per filter in
 * its header. Nothing is drawn until the dashboard's layout is known.
 */
export function DashboardParameterPanelSkeleton({
  sketch,
  hideParameters,
}: DashboardParameterPanelSkeletonProps) {
  const hiddenSlugs = buildHiddenParametersSlugSet(hideParameters);
  const visibleParameters = (sketch?.parameters ?? []).filter(
    ({ slug }) => slug == null || !hiddenSlugs.has(slug),
  );

  if (!sketch || visibleParameters.length === 0) {
    return null;
  }

  return (
    <MeasuredSkeleton>
      <FullWidthContainer
        className={cx(S.ParametersWidgetContainer, {
          [S.isEmbeddingSdk]: isEmbeddingSdk(),
        })}
        data-testid="dashboard-parameters-skeleton"
      >
        <FixedWidthContainer
          className={DashboardS.ParametersFixedWidthContainer}
          isFixedWidth={sketch.isFixedWidth}
        >
          <Flex
            align="center"
            gap="sm"
            wrap="wrap"
            data-testid="dashboard-parameters-skeleton-filters"
          >
            {visibleParameters.map((parameter) => (
              <Flex
                key={parameter.id}
                {...SKELETON_HINTS.block}
                align="center"
                h={32}
                px="sm"
                bdrs="xs"
              >
                <Text size="sm" fw="bold">
                  {parameter.name}
                </Text>
              </Flex>
            ))}
          </Flex>
        </FixedWidthContainer>
      </FullWidthContainer>
    </MeasuredSkeleton>
  );
}
