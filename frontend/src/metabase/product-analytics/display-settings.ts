import _ from "underscore";

import type { VisualizationSettings } from "metabase-types/api";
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

/**
 * The user's display settings, from the chart's settings after a change: the
 * settings the analysis doesn't derive.
 */
export const getDisplaySettings = (
  settings: VisualizationSettings,
  derivedSettings: VisualizationSettings,
): VisualizationSettings => _.omit(settings, Object.keys(derivedSettings));
