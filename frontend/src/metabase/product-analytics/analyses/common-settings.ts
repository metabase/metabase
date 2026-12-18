import * as Lib from "metabase-lib";
import { isOneOf } from "metabase-types/guards";

import { getTableQuery, readBaseQuery } from "../base-query";
import { getTableRoleColumnKey } from "../columns";
import { parseDateRange } from "../date-range";
import { isDisplayColors, isDisplaySettings } from "../display-settings";
import { isAnalysisDrill } from "../drills/drill";

import type {
  AnalysisSettingDefinitions,
  CommonSettings,
  CommonSettingsOptions,
} from "./types";

const DEFAULT_DATE_RANGE = "past90days";

/**
 * The section of a setting the date range's popover shows. Its changes are
 * applied with the date range.
 */
export const DATE_RANGE_SECTION = "date-range";

/** The settings every analysis has, with the options its kind allows. */
export const getCommonSettings = ({
  counting,
  granularity,
  defaultGranularity,
  breakout,
}: CommonSettingsOptions): AnalysisSettingDefinitions<CommonSettings> => ({
  base_query: {
    getDefault: ({ table, metadataProvider }) =>
      Lib.toJsQuery(getTableQuery(metadataProvider, table.id)),
    isValid: ({ metadataProvider }, settings) =>
      readBaseQuery(metadataProvider, settings.base_query) !== null,
  },
  // A saved analysis keeps the columns it was saved with after the table's
  // settings change. When one of them is gone, the analysis fails rather than
  // quietly using the table's.
  "columns.person": {
    getDefault: (context) =>
      getTableRoleColumnKey({ ...context, roleKey: "columns.person" }),
    isValid: (_context, settings) =>
      Lib.isColumnUniqueKey(settings["columns.person"]),
  },
  "columns.timestamp": {
    getDefault: (context) =>
      getTableRoleColumnKey({ ...context, roleKey: "columns.timestamp" }),
    isValid: (_context, settings) =>
      Lib.isColumnUniqueKey(settings["columns.timestamp"]),
  },
  date_range: {
    getDefault: () => DEFAULT_DATE_RANGE,
    isValid: (_context, settings) =>
      parseDateRange(settings.date_range) !== undefined,
  },
  counting: {
    getDefault: () => counting[0],
    isValid: (_context, settings) => isOneOf(counting, settings.counting),
  },
  granularity: {
    getDefault: () => defaultGranularity,
    isValid: (_context, settings) => isOneOf(granularity, settings.granularity),
  },
  breakout: {
    getDefault: () => null,
    isValid: (_context, settings) =>
      settings.breakout === null ||
      (breakout && Lib.fromJsBreakoutClause(settings.breakout) !== null),
  },
  "display.settings": {
    getDefault: () => ({}),
    isValid: (_context, settings) =>
      isDisplaySettings(settings["display.settings"]),
  },
  "display.colors": {
    getDefault: () => ({}),
    isValid: (_context, settings) =>
      isDisplayColors(settings["display.colors"]),
  },
  drill: {
    getDefault: () => null,
    isValid: (_context, settings) =>
      settings.drill === null || isAnalysisDrill(settings.drill),
  },
});
