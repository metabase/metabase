import { match } from "ts-pattern";
import { c, t } from "ttag";

import * as Lib from "metabase-lib";
import type { CohortsAnalysisDisplayInfo } from "metabase-lib/analysis";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type {
  CohortsReturnRule,
  ProductAnalysisGranularity,
  VisualizationSettings,
} from "metabase-types/api";

import { findColumnByUniqueKey } from "../columns";
import { CohortsSetupSettings } from "../components/CohortsSetupSettings";

import {
  type CohortsLayout,
  getCohortsLayout,
  getOffsetTitle,
} from "./cohorts-layout";
import {
  getAxisTitleSettings,
  getSeriesColorSlot,
  getSeriesSettings,
} from "./series-settings";
import type { AnalysisConfig, ToolbarOptions } from "./types";

/** The planner's result columns. */
const COHORT_COLUMN = "cohort";
const OFFSET_COLUMN = "offset";
const DATE_COLUMN = "date";
const COHORT_SIZE_COLUMN = "cohort_size";
const RETAINED_COLUMN = "retained";
const RETENTION_COLUMN = "retention";
const AVG_EVENTS_COLUMN = "avg_events";
/** A column of the planner's drill result. */
const EVENTS_COLUMN = "events";

const COHORTS_OPTIONS: ToolbarOptions = {
  granularity: ["day", "week", "month"],
};

const getTableSettings = (
  info: CohortsAnalysisDisplayInfo,
  { isPercent }: CohortsLayout,
): VisualizationSettings => ({
  "cohort.value_format": isPercent ? "percent" : "counts",
  // A breakout's cohort column has the breakout's unit, or none.
  "cohort.period_unit": info.granularity,
  "cohort.tooltip_columns": [AVG_EVENTS_COLUMN],
  column_settings: {
    [getColumnKey({ name: AVG_EVENTS_COLUMN })]: {
      column_title: t`Events per returning person`,
    },
  },
});

const getCurvesSettings = (
  info: CohortsAnalysisDisplayInfo,
  { isPercent, isAverage, isByDate }: CohortsLayout,
): VisualizationSettings => {
  const metric = isPercent ? RETENTION_COLUMN : RETAINED_COLUMN;
  const otherValue = isPercent ? RETAINED_COLUMN : RETENTION_COLUMN;
  const yTitle = isPercent ? t`Retained` : t`Retained people`;
  return {
    "graph.dimensions": isAverage
      ? [OFFSET_COLUMN]
      : [isByDate ? DATE_COLUMN : OFFSET_COLUMN, COHORT_COLUMN],
    "graph.metrics": [metric],
    "graph.x_axis.scale": isByDate ? "timeseries" : "ordinal",
    "graph.tooltip_columns": [COHORT_SIZE_COLUMN, otherValue].map((name) =>
      getColumnKey({ name }),
    ),
    // Counts by date add up to the people who came back in each period.
    ...(isByDate && !isPercent && { "stackable.stack_type": "stacked" }),
    ...(isAverage &&
      getSeriesSettings(metric, t`All cohorts`, info["display.colors"])),
    ...(isByDate
      ? {
          "graph.x_axis.labels_enabled": false,
          "graph.y_axis.title_text": yTitle,
        }
      : getAxisTitleSettings({
          x: getOffsetTitle(info.granularity),
          y: yTitle,
        })),
    column_settings: {
      // A cohort is the start of a period, so its time of day says nothing.
      [getColumnKey({ name: COHORT_COLUMN })]: {
        column_title: t`Cohort`,
        time_enabled: null,
      },
      [getColumnKey({ name: OFFSET_COLUMN })]: {
        column_title: getOffsetTitle(info.granularity),
      },
      [getColumnKey({ name: DATE_COLUMN })]: { column_title: t`Date` },
      [getColumnKey({ name: COHORT_SIZE_COLUMN })]: {
        column_title: t`Cohort size`,
      },
      [getColumnKey({ name: RETAINED_COLUMN })]: {
        column_title: t`Retained people`,
      },
      [getColumnKey({ name: RETENTION_COLUMN })]: {
        column_title: t`Retained`,
        number_style: "percent",
      },
    },
  };
};

const describeReturn = (
  granularity: ProductAnalysisGranularity,
  returnRule: CohortsReturnRule,
  cohort: string,
  offset: number,
) =>
  match([granularity, returnRule])
    .with(
      ["day", "exactly"],
      () =>
        c("{0} is when a cohort started, {1} is how many periods later")
          .t`Started ${cohort} and came back on day ${offset}`,
    )
    .with(
      ["day", "or-later"],
      () =>
        c("{0} is when a cohort started, {1} is how many periods later")
          .t`Started ${cohort} and came back on day ${offset} or later`,
    )
    .with(
      ["week", "exactly"],
      () =>
        c("{0} is when a cohort started, {1} is how many periods later")
          .t`Started ${cohort} and came back in week ${offset}`,
    )
    .with(
      ["week", "or-later"],
      () =>
        c("{0} is when a cohort started, {1} is how many periods later")
          .t`Started ${cohort} and came back in week ${offset} or later`,
    )
    .with(
      ["month", "exactly"],
      () =>
        c("{0} is when a cohort started, {1} is how many periods later")
          .t`Started ${cohort} and came back in month ${offset}`,
    )
    .with(
      ["month", "or-later"],
      () =>
        c("{0} is when a cohort started, {1} is how many periods later")
          .t`Started ${cohort} and came back in month ${offset} or later`,
    )
    .exhaustive();

export const COHORTS_CONFIG: AnalysisConfig<"cohorts"> = {
  options: COHORTS_OPTIONS,
  SetupSettings: CohortsSetupSettings,
  getTitle: () => t`Do people keep coming back?`,
  getDisplay: (info) => {
    const { isCurves, isByDate, isPercent } = getCohortsLayout(info);
    if (!isCurves) {
      return "cohort";
    }
    return isByDate && !isPercent ? "area" : "line";
  },
  getVizSettings: (info) => {
    const layout = getCohortsLayout(info);
    return layout.isCurves
      ? getCurvesSettings(info, layout)
      : getTableSettings(info, layout);
  },
  getDefaultDisplaySettings: () => ({}),
  // Only the average is a single series. The palette colors the cohorts'
  // lines, and the cohort table has its own base color among its display
  // settings.
  getColorSlots: (info) =>
    getCohortsLayout(info).isAverage
      ? [getSeriesColorSlot(info["display.colors"])]
      : [],
  getDrillVizSettings: (info, { eventQuery }) => {
    const person = findColumnByUniqueKey(eventQuery, info["columns.person"]);
    const personInfo =
      person !== undefined ? Lib.displayInfo(eventQuery, -1, person) : null;
    return {
      column_settings: {
        // The planner joins the people in, and a joined column's own title
        // starts with the name of its join.
        ...(personInfo !== null && {
          [getColumnKey({ name: personInfo.name })]: {
            column_title: personInfo.displayName,
          },
        }),
        // A cohort is the start of a period, so its time of day says nothing.
        [getColumnKey({ name: COHORT_COLUMN })]: {
          column_title: t`Cohort`,
          time_enabled: null,
        },
        [getColumnKey({ name: OFFSET_COLUMN })]: {
          column_title: getOffsetTitle(info.granularity),
        },
        [getColumnKey({ name: EVENTS_COLUMN })]: {
          column_title: t`Return events`,
        },
      },
    };
  },
  describeDrill: (info, values) => {
    const cohort = values.get(COHORT_COLUMN)?.displayValue;
    const offset = values.get(OFFSET_COLUMN)?.value;
    if (cohort === undefined || typeof offset !== "number") {
      return null;
    }
    return describeReturn(
      info.granularity,
      info["cohorts.return_rule"],
      cohort,
      offset,
    );
  },
};
