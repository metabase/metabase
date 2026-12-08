import type { JSX } from "react";

import { resolveGoalSettings } from "metabase/static-viz/lib/resolve-goal-settings";
import { registerStaticVisualizations } from "metabase/static-viz/register";
import {
  type StaticVisualizationProps,
  getComputedSettingsForSeries,
  getSmallMultiples,
  getSmallMultiplesColumn,
  getVisualizationTransformed,
  withoutSplitPanels,
} from "metabase/viz-core";
import type { RawSeries } from "metabase-types/api";

import { BoxPlotChart } from "../BoxPlotChart/BoxPlotChart";
import { ComboChart } from "../ComboChart";
import { FunnelBarChart } from "../FunnelBarChart";
import { PieChart } from "../PieChart/PieChart";
import { ProgressBar } from "../ProgressBar";
import { SankeyChart } from "../SankeyChart";
import { ScalarChart } from "../ScalarChart";
import { ScatterPlot } from "../ScatterPlot/ScatterPlot";
import { SmallMultiplesChart } from "../SmallMultiplesChart";
import { MAX_STATIC_SMALL_MULTIPLES } from "../SmallMultiplesChart/layout";
import { SmartScalar } from "../SmartScalar";
import { TreemapChart } from "../TreemapChart";
import { WaterfallChart } from "../WaterfallChart/WaterfallChart";

registerStaticVisualizations();

const SMALL_MULTIPLES_DISPLAYS: ReadonlySet<string> = new Set([
  "line",
  "area",
  "bar",
  "combo",
]);

const getSettings = (rawSeries: RawSeries) =>
  resolveGoalSettings(
    rawSeries[0],
    getComputedSettingsForSeries(getVisualizationTransformed(rawSeries).series),
  );

const getSmallMultiplesProps = (rawSeries: RawSeries) => {
  const [{ card }] = rawSeries;
  if (
    !SMALL_MULTIPLES_DISPLAYS.has(card.display) ||
    getSmallMultiplesColumn(card.visualization_settings) === null
  ) {
    return null;
  }
  const chartSeries = rawSeries.map(withoutSplitPanels);
  const settings = getSettings(chartSeries);
  const smallMultiples = getSmallMultiples(
    chartSeries,
    settings,
    MAX_STATIC_SMALL_MULTIPLES,
  );
  return smallMultiples && { rawSeries: chartSeries, settings, smallMultiples };
};

export const StaticVisualization = ({
  rawSeries,
  renderingContext,
  isStorybook,
  hasDevWatermark,
  width,
  height,
  fitWithinBounds,
  gridSize,
}: StaticVisualizationProps): JSX.Element => {
  const sharedProps = {
    renderingContext,
    isStorybook,
    hasDevWatermark,
    width,
    height,
    fitWithinBounds,
  };
  const smallMultiplesProps = getSmallMultiplesProps(rawSeries);
  if (smallMultiplesProps !== null) {
    return <SmallMultiplesChart {...sharedProps} {...smallMultiplesProps} />;
  }

  const display = rawSeries[0].card.display;
  const props = {
    ...sharedProps,
    rawSeries,
    settings: getSettings(rawSeries),
    gridSize,
  };

  switch (display) {
    case "line":
    case "area":
    case "bar":
    case "combo":
    case "row":
      return <ComboChart {...props} />;
    case "scatter":
      return <ScatterPlot {...props} />;
    case "boxplot":
      return <BoxPlotChart {...props} />;
    case "waterfall":
      return <WaterfallChart {...props} />;
    case "funnel":
      return <FunnelBarChart {...props} />;
    case "scalar":
      return <ScalarChart {...props} />;
    case "smartscalar":
      return <SmartScalar {...props} />;
    case "pie":
      return <PieChart {...props} />;
    case "sankey":
      return <SankeyChart {...props} />;
    case "treemap":
      return <TreemapChart {...props} />;
    case "progress":
      return <ProgressBar {...props} />;
  }

  throw new Error(`Unsupported display type: ${display}`);
};
