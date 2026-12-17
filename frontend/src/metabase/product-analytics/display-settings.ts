import _ from "underscore";

import type { VisualizationSettings } from "metabase-types/api";
import { isRecord } from "metabase-types/guards";

/** Whether a stored value can be the `display.settings` setting. */
export const isDisplaySettings = (value: unknown): boolean => isRecord(value);

/** Whether a stored value can be the `display.colors` setting. */
export const isDisplayColors = (value: unknown): boolean =>
  isRecord(value) &&
  Object.values(value).every((color) => typeof color === "string");

/** The chart settings an analysis gives its chart. */
export type AnalysisChartSettings = {
  /** The settings the analysis starts with, which the user can change. */
  defaultSettings: VisualizationSettings;
  /** The settings the analysis derives, which the user can't change. */
  derivedSettings: VisualizationSettings;
};

/**
 * The chart's settings: the user's display settings, over the defaults and
 * under the ones the analysis derives. The analysis keeps the settings it
 * owns, whatever the display settings hold.
 */
export const applyDisplaySettings = (
  { defaultSettings, derivedSettings }: AnalysisChartSettings,
  displaySettings: VisualizationSettings,
): VisualizationSettings => ({
  ...defaultSettings,
  ...displaySettings,
  ...derivedSettings,
});

/**
 * The user's display settings, from the chart's settings after a change: the
 * settings the analysis doesn't derive, without the defaults.
 */
export const getDisplaySettings = (
  settings: VisualizationSettings,
  { defaultSettings, derivedSettings }: AnalysisChartSettings,
): VisualizationSettings =>
  _.omit(
    settings,
    (value: unknown, key: string) =>
      _.has(derivedSettings, key) ||
      (_.has(defaultSettings, key) && _.isEqual(value, defaultSettings[key])),
  );
