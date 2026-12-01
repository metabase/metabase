import type { RenderingContext as CustomVizRenderingContext } from "custom-viz";

import { PLUGIN_CUSTOM_VIZ } from "metabase/plugins/oss/custom-viz";
import {
  type StaticVisualizationProps,
  getComputedSettingsForSeries,
  getVisualizationTransformed,
} from "metabase/viz-core";
import { isCustomVizDisplay } from "metabase-types/guards";

/**
 * Markup for a custom viz card, rendered by the plugin with its own React: the
 * host's React can't render elements that another copy of React created.
 * Returns null when no registered plugin can render the display statically, so
 * the backend falls back to a table. Throws the plugin's `checkRenderable`
 * error, which the backend turns into an error card.
 */
export function renderCustomStaticVisualization({
  rawSeries,
  renderingContext,
  width,
  height,
}: StaticVisualizationProps): string | null {
  const display = rawSeries[0].card.display;

  if (!isCustomVizDisplay(display)) {
    throw new Error(
      `Unsupported display type for custom static visualization: ${display}`,
    );
  }

  const renderStatic =
    PLUGIN_CUSTOM_VIZ.customVizRegistry.get(display)?.renderStatic;

  if (!renderStatic) {
    return null;
  }

  const { series: transformedSeries, visualization } =
    getVisualizationTransformed(rawSeries);
  const settings = getComputedSettingsForSeries(transformedSeries);
  // Like the interactive path; a failed check reaches the backend as an error card.
  visualization?.checkRenderable(transformedSeries, settings);

  const customVizRenderingContext: CustomVizRenderingContext = {
    getColor: renderingContext.getColor,
    measureText: (text, style) => {
      const fullStyle = {
        ...style,
        family: style.family ?? renderingContext.fontFamily,
      };
      return {
        width: renderingContext.measureText(text, fullStyle),
        height: renderingContext.measureTextHeight(text, fullStyle),
      };
    },
    fontFamily: renderingContext.fontFamily,
    colorScheme: "light",
  };

  return renderStatic({
    series: rawSeries,
    renderingContext: customVizRenderingContext,
    settings,
    width,
    height,
  });
}
