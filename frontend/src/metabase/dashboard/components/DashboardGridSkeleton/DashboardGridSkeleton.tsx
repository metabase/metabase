import cx from "classnames";

import {
  MeasuredSkeleton,
  SKELETON_HINTS,
} from "metabase/common/components/Skeletons";
import type { DashboardSketchCard } from "metabase/dashboard/dashboard-sketch";
import { Box, Text } from "metabase/ui";
import {
  GRID_ASPECT_RATIO,
  GRID_MARGINS,
  GRID_WIDTH,
  MIN_ROW_HEIGHT,
} from "metabase/utils/dashboard_grid";
import { LEGEND_LABEL_FONT_SIZE } from "metabase/visualizations/components/legend/constants";
import ChartSkeleton from "metabase/visualizations/components/skeletons/ChartSkeleton";
import { isCardDisplayType } from "metabase-types/api";

import { FixedWidthContainer } from "../Dashboard/DashboardComponents";

import S from "./DashboardGridSkeleton.module.css";

/** The grid geometry react-grid-layout uses, handed to the CSS. */
const GRID_GEOMETRY_STYLE = {
  "--grid-columns": GRID_WIDTH,
  "--grid-aspect-ratio": GRID_ASPECT_RATIO,
  "--grid-min-row-height": `${MIN_ROW_HEIGHT}px`,
  "--grid-margin-x": `${GRID_MARGINS.desktop[0]}px`,
  "--grid-margin-y": `${GRID_MARGINS.desktop[1]}px`,
  "--grid-mobile-margin-y": `${GRID_MARGINS.mobile[1]}px`,
};

type SketchCardProps = {
  card: DashboardSketchCard;
};

function ChartCard({ card }: SketchCardProps) {
  const display = isCardDisplayType(card.display) ? card.display : undefined;
  // Number cards draw their title inside the chart, without a header row,
  // and their skeleton fills the card unpadded, as in DashCardLoadingView
  const isScalar = display === "scalar" || display === "smartscalar";
  const [title] = card.lines;

  return (
    <>
      {title && !isScalar && (
        <Text
          className={S.chartTitle}
          fw="bold"
          fz={LEGEND_LABEL_FONT_SIZE}
          truncate
        >
          {title}
        </Text>
      )}
      <Box
        {...SKELETON_HINTS.keep}
        className={cx(S.chart, { [S.padded]: !isScalar })}
      >
        <ChartSkeleton display={display} />
      </Box>
    </>
  );
}

function TextCard({ card }: SketchCardProps) {
  const isHeading = card.kind === "heading";

  return (
    <div
      className={cx(S.textContent, { [S.textContentHeading]: isHeading })}
      data-testid="dashboard-skeleton-text"
    >
      {card.lines.map((line, index) => (
        <Text
          key={index}
          className={S.textLine}
          fz="inherit"
          fw={isHeading ? "bold" : undefined}
        >
          {line}
        </Text>
      ))}
    </div>
  );
}

type DashboardGridSkeletonProps = {
  /** The cards of the tab the dashboard opens on, when its layout is known. */
  cards: DashboardSketchCard[];
  isFixedWidth: boolean;
};

/**
 * The dashboard's card grid while the dashboard loads. Cards are drawn where
 * the real grid will put them, each with its title and the outline of its
 * chart, once the dashboard's layout is known. Until then the grid stays empty
 * rather than showing cards the dashboard may not have.
 */
export function DashboardGridSkeleton({
  cards,
  isFixedWidth,
}: DashboardGridSkeletonProps) {
  const rows = cards.reduce(
    (count, { row, size_y }) => Math.max(count, row + size_y),
    0,
  );

  return (
    <FixedWidthContainer
      isFixedWidth={isFixedWidth}
      data-testid="dashboard-grid-skeleton"
    >
      <MeasuredSkeleton className={S.root}>
        {cards.length > 0 && (
          <Box
            className={S.grid}
            style={{ ...GRID_GEOMETRY_STYLE, "--skeleton-rows": rows }}
            data-testid="dashboard-grid-skeleton-cards"
          >
            {cards.map((card, index) => (
              <Box
                key={index}
                {...SKELETON_HINTS.frame}
                className={cx(S.card, {
                  [S.transparent]: card.kind !== "chart",
                })}
                style={{
                  "--skeleton-col": card.col,
                  "--skeleton-row": card.row,
                  "--skeleton-w": card.size_x,
                  "--skeleton-h": card.size_y,
                }}
              >
                {card.kind === "chart" ? (
                  <ChartCard card={card} />
                ) : (
                  <TextCard card={card} />
                )}
              </Box>
            ))}
          </Box>
        )}
      </MeasuredSkeleton>
    </FixedWidthContainer>
  );
}
