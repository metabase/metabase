import enterpriseOverrides from "ee-overrides";
import { PLUGIN_CUSTOM_VIZ } from "metabase/plugins/oss/custom-viz";
import { mutateColors } from "metabase/ui/colors/colors";
import { updateStartOfWeek } from "metabase/utils/i18n";
import MetabaseSettings from "metabase/utils/settings";
import {
  extendCardWithDashcardSettings,
  extractRemappings,
} from "metabase/viz-core";
import type {
  CustomVizPluginId,
  DashCardVisualizationSettings,
  RawSeries,
} from "metabase-types/api";

import type { RenderChartOptions, RenderedChart } from "../types";

/**
 * Initialize the static viz context: set settings and apply enterprise overrides.
 * Must be called before registerCustomVizPlugin so that the EE registry is active.
 */
export function initializeContext(options: RenderChartOptions) {
  MetabaseSettings.set("token-features", options.tokenFeatures);
  MetabaseSettings.set("application-colors", options.applicationColors);
  // The app loads the instance's colors from the page bootstrap, which this
  // context has no access to. Without them, a palette color looked up by name
  // would resolve to the default value rather than the instance's.
  mutateColors(options.applicationColors ?? {});

  if (typeof enterpriseOverrides === "function") {
    enterpriseOverrides();
  }

  MetabaseSettings.set("custom-formatting", options.customFormatting);
  MetabaseSettings.set("site-locale", options.locale ?? "en");
}

export function registerCustomVizPlugin(
  factory: Parameters<typeof PLUGIN_CUSTOM_VIZ.registerCustomVizPlugin>[0],
  identifier: string,
  pluginId: CustomVizPluginId,
) {
  PLUGIN_CUSTOM_VIZ.registerCustomVizPlugin(factory, identifier, pluginId);
}

/**
 * Apply the render's start of week, merge the dashcard's settings into the
 * main card, and extract remapped columns: the series a static render draws.
 */
export function prepareRawSeries(
  rawSeries: RawSeries,
  dashcardSettings: DashCardVisualizationSettings,
  options: RenderChartOptions,
) {
  updateStartOfWeek(options.startOfWeek);
  return extractRemappings(
    getRawSeriesWithDashcardSettings(rawSeries, dashcardSettings),
  );
}

function getRawSeriesWithDashcardSettings(
  rawSeries: RawSeries,
  dashcardSettings: DashCardVisualizationSettings,
): RawSeries {
  return rawSeries.map((series, index) => {
    const isMainCard = index === 0;
    if (isMainCard) {
      return {
        ...series,
        card: extendCardWithDashcardSettings(series.card, dashcardSettings),
      };
    }
    return series;
  });
}

export function toRenderedChart(content: string): RenderedChart {
  return { type: content.startsWith("<svg") ? "svg" : "html", content };
}
