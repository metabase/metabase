import { measureTextWidth } from "metabase/static-viz/lib/text";
import { STATIC_CARTESIAN_CHART_SIZE } from "metabase/static-viz/lib/utils";
import {
  type SmallMultiples,
  getSharedLegendItems,
  getSmallMultiplesNote,
  truncateText,
} from "metabase/viz-core";

import { ComboChart } from "../ComboChart";
import { Legend } from "../Legend";
import { LEGEND_PADDING } from "../Legend/constants";
import { calculateBottomLegend } from "../Legend/layout";
import type { StaticChartProps } from "../StaticVisualization/types";
import { Text } from "../Text";

import { LABEL_HEIGHT, NOTE_HEIGHT, getSmallMultiplesLayout } from "./layout";

const LABEL_FONT_SIZE = 14;
const LABEL_FONT_WEIGHT = 700;
const NOTE_FONT_SIZE = 12;

type SmallMultiplesChartProps = Omit<
  StaticChartProps,
  "gridSize" | "hideLegend"
> & {
  smallMultiples: SmallMultiples;
};

export const SmallMultiplesChart = ({
  smallMultiples: { charts, groupCount, column },
  rawSeries,
  settings,
  renderingContext,
  width = STATIC_CARTESIAN_CHART_SIZE.width,
  height,
  fitWithinBounds = false,
  isStorybook,
  hasDevWatermark,
}: SmallMultiplesChartProps) => {
  const contentWidth = width - LEGEND_PADDING * 2;
  const legend = calculateBottomLegend({
    items: getSharedLegendItems({
      rawSeries,
      settings,
      column,
      renderingContext,
    }),
    chartWidth: width,
    plot: { left: LEGEND_PADDING, width: contentWidth },
    isReversed: settings["legend.is_reversed"] === true,
  });
  const layout = getSmallMultiplesLayout({
    chartCount: charts.length,
    groupCount,
    legendHeight: legend.height,
    height,
    fitWithinBounds,
  });
  const visibleCharts = charts.slice(0, layout.chartCount);
  const slotHeight = LABEL_HEIGHT + layout.chartHeight;

  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      width={width}
      height={layout.height}
    >
      <Legend items={legend.items} />
      {visibleCharts.map((chart, index) => (
        <g
          key={index}
          transform={`translate(0, ${legend.height + index * slotHeight})`}
        >
          <Text
            x={LEGEND_PADDING}
            y={LABEL_HEIGHT / 2}
            verticalAnchor="middle"
            fontSize={LABEL_FONT_SIZE}
            fontWeight={LABEL_FONT_WEIGHT}
            fill={renderingContext.getColor("text-primary")}
          >
            {truncateText(
              chart.label,
              contentWidth,
              (text, style) =>
                measureTextWidth(
                  text,
                  Number(style.size),
                  Number(style.weight),
                ),
              {
                size: LABEL_FONT_SIZE,
                weight: LABEL_FONT_WEIGHT,
                family: "Lato",
              },
            )}
          </Text>
          <g transform={`translate(0, ${LABEL_HEIGHT})`}>
            {/* TODO: give the charts one y-axis scale, so the groups compare by height. */}
            <ComboChart
              rawSeries={chart.series}
              settings={settings}
              renderingContext={renderingContext}
              width={width}
              height={layout.chartHeight}
              fitWithinBounds
              hideLegend
              isStorybook={isStorybook}
              hasDevWatermark={hasDevWatermark}
            />
          </g>
        </g>
      ))}
      {layout.hasNote && (
        <Text
          x={width / 2}
          y={layout.height - NOTE_HEIGHT / 2}
          textAnchor="middle"
          verticalAnchor="middle"
          fontSize={NOTE_FONT_SIZE}
          fill={renderingContext.getColor("text-secondary")}
        >
          {getSmallMultiplesNote(visibleCharts.length, groupCount)}
        </Text>
      )}
    </svg>
  );
};
