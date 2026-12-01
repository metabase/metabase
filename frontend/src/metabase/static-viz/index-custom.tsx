import {
  prepareRawSeries,
  toRenderedChart,
} from "metabase/static-viz/lib/entrypoint";
import { renderCustomStaticVisualization } from "metabase/static-viz/lib/render-custom-static-visualization";
import { createStaticRenderingContext } from "metabase/static-viz/lib/rendering-context";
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

// The backend calls initializeContext before it registers the plugins, so
// this render doesn't repeat it.
function RenderChart(
  rawSeries: RawSeries,
  dashcardSettings: DashCardVisualizationSettings,
  options: RenderChartOptions,
) {
  const renderingContext = createStaticRenderingContext(
    options.applicationColors,
  );

  return (
    renderCustomStaticVisualization({
      rawSeries: prepareRawSeries(rawSeries, dashcardSettings, options),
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
