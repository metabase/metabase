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

import { getBreakoutName } from "../breakout";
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

/** People of a cohort who came back a number of periods after it. */
const describeCohortReturn = (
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

/** People of every cohort who came back a number of periods after their own. */
const describeAverageReturn = (
  granularity: ProductAnalysisGranularity,
  returnRule: CohortsReturnRule,
  offset: number,
) =>
  match([granularity, returnRule])
    .with(
      ["day", "exactly"],
      () =>
        c("{0} is how many periods after people started")
          .t`Came back on day ${offset}`,
    )
    .with(
      ["day", "or-later"],
      () =>
        c("{0} is how many periods after people started")
          .t`Came back on day ${offset} or later`,
    )
    .with(
      ["week", "exactly"],
      () =>
        c("{0} is how many periods after people started")
          .t`Came back in week ${offset}`,
    )
    .with(
      ["week", "or-later"],
      () =>
        c("{0} is how many periods after people started")
          .t`Came back in week ${offset} or later`,
    )
    .with(
      ["month", "exactly"],
      () =>
        c("{0} is how many periods after people started")
          .t`Came back in month ${offset}`,
    )
    .with(
      ["month", "or-later"],
      () =>
        c("{0} is how many periods after people started")
          .t`Came back in month ${offset} or later`,
    )
    .exhaustive();

/** People of a breakout's group who came back a number of periods after they started. */
const describeGroupReturn = (
  granularity: ProductAnalysisGranularity,
  returnRule: CohortsReturnRule,
  group: string,
  offset: number,
) =>
  match([granularity, returnRule])
    .with(
      ["day", "exactly"],
      () =>
        c(
          "{0} is a group of people, {1} is how many periods after they started",
        ).t`${group}, came back on day ${offset}`,
    )
    .with(
      ["day", "or-later"],
      () =>
        c(
          "{0} is a group of people, {1} is how many periods after they started",
        ).t`${group}, came back on day ${offset} or later`,
    )
    .with(
      ["week", "exactly"],
      () =>
        c(
          "{0} is a group of people, {1} is how many periods after they started",
        ).t`${group}, came back in week ${offset}`,
    )
    .with(
      ["week", "or-later"],
      () =>
        c(
          "{0} is a group of people, {1} is how many periods after they started",
        ).t`${group}, came back in week ${offset} or later`,
    )
    .with(
      ["month", "exactly"],
      () =>
        c(
          "{0} is a group of people, {1} is how many periods after they started",
        ).t`${group}, came back in month ${offset}`,
    )
    .with(
      ["month", "or-later"],
      () =>
        c(
          "{0} is a group of people, {1} is how many periods after they started",
        ).t`${group}, came back in month ${offset} or later`,
    )
    .exhaustive();

/** People of a cohort who came back in the period of a date. */
const describeDateReturn = (
  granularity: ProductAnalysisGranularity,
  cohort: string,
  date: string,
) =>
  match(granularity)
    .with(
      "day",
      () =>
        c("{0} is when a cohort started, {1} is a day")
          .t`Started ${cohort} and came back on ${date}`,
    )
    .with(
      "week",
      () =>
        c("{0} is when a cohort started, {1} is the first day of a week")
          .t`Started ${cohort} and came back in the week of ${date}`,
    )
    .with(
      "month",
      () =>
        c("{0} is when a cohort started, {1} is a month")
          .t`Started ${cohort} and came back in ${date}`,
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
  getDrillVizSettings: (info, { breakoutQuery, eventQuery }) => {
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
        // With a breakout, the cohort is the person's group.
        [getColumnKey({ name: COHORT_COLUMN })]:
          info.breakout !== null
            ? { column_title: getBreakoutName(breakoutQuery, info.breakout) }
            : { column_title: t`Cohort`, time_enabled: null },
        [getColumnKey({ name: OFFSET_COLUMN })]: {
          column_title: getOffsetTitle(info.granularity),
        },
        [getColumnKey({ name: EVENTS_COLUMN })]: {
          column_title: t`Return events`,
        },
        [getColumnKey({ name: DATE_COLUMN })]: {
          column_title: t`Came back`,
          time_enabled: null,
        },
      },
    };
  },
  describeDrill: (info, values) => {
    const cohort = values.get(COHORT_COLUMN)?.displayValue;
    const date = values.get(DATE_COLUMN)?.displayValue;
    if (cohort !== undefined && date !== undefined) {
      return describeDateReturn(info.granularity, cohort, date);
    }
    const offset = values.get(OFFSET_COLUMN)?.value;
    if (typeof offset !== "number") {
      return null;
    }
    const returnRule = info["cohorts.return_rule"];
    if (cohort === undefined) {
      // Only a point of the average has no cohort.
      return getCohortsLayout(info).isAverage
        ? describeAverageReturn(info.granularity, returnRule, offset)
        : null;
    }
    return info.breakout !== null
      ? describeGroupReturn(info.granularity, returnRule, cohort, offset)
      : describeCohortReturn(info.granularity, returnRule, cohort, offset);
  },
};
