import {
  getRawSeriesWithDashcardSettings,
  initializeContext,
  toRenderedChart,
} from "metabase/static-viz/lib/entrypoint";
import { renderCustomStaticVisualization } from "metabase/static-viz/lib/render-custom-static-visualization";
import { createStaticRenderingContext } from "metabase/static-viz/lib/rendering-context";
import { updateStartOfWeek } from "metabase/utils/i18n";
import { extractRemappings } from "metabase/viz-core";
import type {
  DashCardVisualizationSettings,
  RawSeries,
} from "metabase-types/api";

import type {
  IsomorphicChartInput,
  RenderChartOptions,
  RenderedChart,
} from "./types";

export type { RenderChartOptions, RenderedChart } from "./types";

export {
  initializeContext,
  registerCustomVizPlugin,
} from "metabase/static-viz/lib/entrypoint";

function RenderChart(
  rawSeries: RawSeries,
  dashcardSettings: DashCardVisualizationSettings,
  options: RenderChartOptions,
) {
  initializeContext(options);

  const renderingContext = createStaticRenderingContext(
    options.applicationColors,
  );

  updateStartOfWeek(options.startOfWeek);
  const rawSeriesWithDashcardSettings = getRawSeriesWithDashcardSettings(
    rawSeries,
    dashcardSettings,
  );
  const rawSeriesWithRemappings = extractRemappings(
    rawSeriesWithDashcardSettings,
  );

  return (
    renderCustomStaticVisualization({
      rawSeries: rawSeriesWithRemappings,
      renderingContext,
      width: options.width,
      height: options.height,
    }) ?? ""
  );
}

export function renderChart(input: IsomorphicChartInput): RenderedChart {
  return toRenderedChart(
    RenderChart(input.rawSeries, input.dashcardSettings, input.options),
  );
}
