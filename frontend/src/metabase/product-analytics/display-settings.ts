import _ from "underscore";

import {
  extractRemappings,
  getComputedSettingsForSeries,
  getVisualizationTransformed,
} from "metabase/viz-core";
import type { RawSeries, VisualizationSettings } from "metabase-types/api";
import { isRecord } from "metabase-types/guards";

/** Whether a stored value can be the `display.settings` setting. */
export const isDisplaySettings = (value: unknown): boolean => isRecord(value);

/** Whether a stored value can be the `display.colors` setting. */
export const isDisplayColors = (value: unknown): boolean =>
  isRecord(value) &&
  Object.values(value).every((color) => typeof color === "string");

/**
 * The chart's settings: the user's display settings, with the ones the
 * analysis derives over them. The analysis keeps the settings it owns,
 * whatever the display settings hold.
 */
export const applyDisplaySettings = (
  derivedSettings: VisualizationSettings,
  displaySettings: VisualizationSettings,
): VisualizationSettings => ({ ...displaySettings, ...derivedSettings });

/** What the chart uses for a setting when `settings` doesn't set it. */
const getDefaultSetting = (
  series: RawSeries,
  settings: VisualizationSettings,
  key: string,
): unknown => {
  const seriesWithoutSetting = series.map((single) => ({
    ...single,
    card: { ...single.card, visualization_settings: _.omit(settings, key) },
  }));
  const { series: transformedSeries } = getVisualizationTransformed(
    extractRemappings(seriesWithoutSetting),
  );
  const defaultValue: unknown =
    getComputedSettingsForSeries(transformedSeries)[key];
  return defaultValue;
};

/**
 * The user's display settings, from the chart's settings after a change: the
 * settings the analysis doesn't derive, whose values differ from what the
 * chart uses without them. So undoing a change leaves nothing behind.
 */
export const getDisplaySettings = (
  series: RawSeries,
  settings: VisualizationSettings,
  derivedSettings: VisualizationSettings,
): VisualizationSettings => {
  const ownSettings: VisualizationSettings = _.omit(
    settings,
    Object.keys(derivedSettings),
  );
  return Object.keys(ownSettings).reduce((displaySettings, key) => {
    const value: unknown = displaySettings[key];
    const defaultValue = getDefaultSetting(
      series,
      applyDisplaySettings(derivedSettings, displaySettings),
      key,
    );
    return _.isEqual(value, defaultValue)
      ? _.omit(displaySettings, key)
      : displaySettings;
  }, ownSettings);
};
