/* eslint-disable @typescript-eslint/no-unsafe-argument -- FIXME: any-typed values */
import {
  type VisualizationSettingDefinition,
  getVisualization,
} from "metabase/viz-core";
import type { VisualizationDisplay } from "metabase-types/api";

import { DEFAULT_VISUALIZER_DISPLAY } from "../constants";

import { isVisualizerSupportedVisualization } from "./dashboard-card-supports-visualizer";

const isDataSetting = ({ widget }: VisualizationSettingDefinition) => {
  // TODO Come up with a better condition
  return widget === "field" || widget === "fields";
};

export function getColumnVizSettings(
  cardDisplay: VisualizationDisplay,
  { withOwnDisplay = false }: { withOwnDisplay?: boolean } = {},
) {
  const display =
    withOwnDisplay || isVisualizerSupportedVisualization(cardDisplay)
      ? cardDisplay
      : DEFAULT_VISUALIZER_DISPLAY;
  const visualization = getVisualization(display);
  const settings = visualization?.settings ?? {};

  // TODO Come up with a better condition
  return Object.keys(settings).filter((key) => {
    return isDataSetting(settings[key] ?? {});
  });
}
