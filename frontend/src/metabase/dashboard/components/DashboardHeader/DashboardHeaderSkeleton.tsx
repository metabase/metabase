import cx from "classnames";

import {
  MeasuredSkeleton,
  SKELETON_HINTS,
} from "metabase/common/components/Skeletons";
import CS from "metabase/css/core/index.css";
import type { DashboardSketch } from "metabase/dashboard/dashboard-sketch";
import {
  getIsAdditionalInfoVisible,
  getIsHeaderVisible,
} from "metabase/dashboard/selectors";
import { useSelector } from "metabase/redux";
import { FullWidthContainer } from "metabase/styled-components/layout/FullWidthContainer";
import { Box, Flex, Text } from "metabase/ui";

import { FixedWidthContainer } from "../Dashboard/DashboardComponents";

import S from "./DashboardHeaderView.module.css";

/** For a dashboard whose layout isn't known: a title of typical length. */
const DEFAULT_TITLE = "Xxxxxxxxx xxxxxxxx";

/** As long as a typical "Edited 3 days ago by Jane Doe" label. */
const LAST_EDIT_INFO = "Xxxxxx 0 xxxx xxx xx Xxxx Xxx";

/** Dashboards show a fixed row of action buttons in their header. */
const HEADER_ACTIONS = Array.from({ length: 6 });

type DashboardHeaderSkeletonProps = {
  sketch: DashboardSketch | null;
  titled: boolean;
};

/**
 * The dashboard header while the dashboard loads. It's built from the same
 * layout pieces as `DashboardHeaderView` and follows the same visibility
 * rules, so the header doesn't change height when the dashboard arrives. Once
 * the dashboard's layout is known, the title and tabs are as long as the real
 * ones, and the tab row only appears for a dashboard with more than one tab.
 */
export function DashboardHeaderSkeleton({
  sketch,
  titled,
}: DashboardHeaderSkeletonProps) {
  const isHeaderVisible = useSelector(getIsHeaderVisible);
  const isAdditionalInfoVisible = useSelector(getIsAdditionalInfoVisible);
  const isFixedWidth = sketch?.isFixedWidth ?? true;
  // Without a sketch, assume an edit history, as nearly every dashboard has
  const hasLastEditInfo = sketch?.hasLastEditInfo ?? true;
  const tabs = sketch?.tabs ?? [];

  return (
    <MeasuredSkeleton>
      <div
        className={S.DashboardHeader}
        data-testid="dashboard-header-skeleton"
      >
        <div className={S.HeaderContainer}>
          {isHeaderVisible && (
            <FullWidthContainer className={cx(CS.wrapper, S.HeaderRow)}>
              <FixedWidthContainer
                className={S.HeaderFixedWidthContainer}
                isFixedWidth={isFixedWidth}
              >
                {titled && (
                  // The real header mounts with its sub-header shown
                  <Box
                    className={cx(S.HeaderContent, S.showSubHeader)}
                    data-testid="dashboard-header-skeleton-title"
                  >
                    <Flex className={S.HeaderCaptionContainer}>
                      <div className={cx(S.HeaderCaption, S.SkeletonCaption)}>
                        {sketch?.title ?? DEFAULT_TITLE}
                      </div>
                    </Flex>
                    <Flex
                      className={S.HeaderBadges}
                      data-testid="dashboard-header-skeleton-badges"
                    >
                      {hasLastEditInfo && isAdditionalInfoVisible && (
                        <Text
                          className={S.HeaderLastEditInfoLabel}
                          size="sm"
                          fw="bold"
                        >
                          {LAST_EDIT_INFO}
                        </Text>
                      )}
                    </Flex>
                  </Box>
                )}
                <Flex className={S.HeaderButtonsContainer}>
                  <Flex
                    className={S.HeaderButtonSection}
                    data-testid="dashboard-header-skeleton-actions"
                  >
                    {HEADER_ACTIONS.map((_, index) => (
                      <Box
                        key={index}
                        {...SKELETON_HINTS.block}
                        w="2rem"
                        h="2rem"
                        bdrs="sm"
                      />
                    ))}
                  </Flex>
                </Flex>
              </FixedWidthContainer>
            </FullWidthContainer>
          )}
          {tabs.length > 1 && (
            <FullWidthContainer className={S.HeaderRow}>
              <FixedWidthContainer
                className={S.HeaderFixedWidthContainer}
                isFixedWidth={isFixedWidth}
              >
                <Flex
                  align="center"
                  gap="lg"
                  h="2.5rem"
                  data-testid="dashboard-header-skeleton-tabs"
                >
                  {tabs.map((tab) => (
                    <Text key={tab.id} fw="bold">
                      {tab.name}
                    </Text>
                  ))}
                </Flex>
              </FixedWidthContainer>
            </FullWidthContainer>
          )}
        </div>
      </div>
    </MeasuredSkeleton>
  );
}
