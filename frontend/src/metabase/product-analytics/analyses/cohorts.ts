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
import {
  CohortsAdvancedSettings,
  CohortsSetupSettings,
  getOffsetTitle,
} from "../components/CohortsSetupSettings";

import { getSeriesColorSlot, getSeriesSettings } from "./series-settings";
import type { AnalysisConfig, ToolbarOptions } from "./types";

/** The planner's result columns. */
/** A copy of the Person column, which the planner makes when its name isn't unique. */
const PERSON_COPY_COLUMN = "__mb_person";
const COHORT_COLUMN = "__mb_cohort";
const OFFSET_COLUMN = "__mb_offset";
const DATE_COLUMN = "__mb_date";
const COHORT_SIZE_COLUMN = "__mb_cohort_size";
const RETAINED_COLUMN = "__mb_retained";
const RETENTION_COLUMN = "__mb_retention";
const AVG_EVENTS_COLUMN = "__mb_avg_events";
/** A column of the planner's drill result. */
const EVENTS_COLUMN = "__mb_events";

const COHORTS_OPTIONS: ToolbarOptions = {
  counting: ["person"],
  granularity: ["day", "week", "month"],
};

const isCurves = (info: CohortsAnalysisDisplayInfo) =>
  info["cohorts.view"] === "curves";

const isPercent = (info: CohortsAnalysisDisplayInfo) =>
  info["cohorts.values"] === "percent";

const isAverage = (info: CohortsAnalysisDisplayInfo) =>
  info["cohorts.lines"] === "average";

const isByDate = (info: CohortsAnalysisDisplayInfo) =>
  info["cohorts.x_axis"] === "date";

// Counts by date add up to the people who came back in each period.
const isStackedArea = (info: CohortsAnalysisDisplayInfo) =>
  isByDate(info) && !isPercent(info);

const getTableSettings = (
  info: CohortsAnalysisDisplayInfo,
): VisualizationSettings => ({
  // A breakout's cohort column has the breakout's unit, or none.
  "cohort.period_unit": info.granularity,
  "cohort.tooltip_columns": [AVG_EVENTS_COLUMN],
  column_settings: {
    [getColumnKey({ name: AVG_EVENTS_COLUMN })]: {
      column_title: t`Events per returning person`,
    },
  },
});

const getCurvesDimensions = (info: CohortsAnalysisDisplayInfo) => {
  if (isAverage(info)) {
    return [OFFSET_COLUMN];
  }
  return [isByDate(info) ? DATE_COLUMN : OFFSET_COLUMN, COHORT_COLUMN];
};

const getCurvesSettings = (
  info: CohortsAnalysisDisplayInfo,
): VisualizationSettings => {
  const metric = isPercent(info) ? RETENTION_COLUMN : RETAINED_COLUMN;
  return {
    "graph.dimensions": getCurvesDimensions(info),
    "graph.metrics": [metric],
    "graph.x_axis.scale": isByDate(info) ? "timeseries" : "ordinal",
    "graph.y_axis.title_text": isPercent(info)
      ? t`Retained`
      : t`Retained people`,
    // Dates need no title.
    ...(isByDate(info)
      ? { "graph.x_axis.labels_enabled": false }
      : { "graph.x_axis.title_text": getOffsetTitle(info.granularity) }),
    ...(isAverage(info) &&
      getSeriesSettings(metric, t`All cohorts`, info["display.colors"])),
    // Titles for the tooltip's rows. A chart reads no other column's title.
    column_settings: {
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

const describeDateReturn = (
  granularity: ProductAnalysisGranularity,
  returnRule: CohortsReturnRule,
  cohort: string,
  date: string,
) =>
  match([granularity, returnRule])
    .with(
      ["day", "exactly"],
      () =>
        c("{0} is when a cohort started, {1} is a day")
          .t`Started ${cohort} and came back on ${date}`,
    )
    .with(
      ["day", "or-later"],
      () =>
        c("{0} is when a cohort started, {1} is a day")
          .t`Started ${cohort} and came back on ${date} or later`,
    )
    .with(
      ["week", "exactly"],
      () =>
        c("{0} is when a cohort started, {1} is the first day of a week")
          .t`Started ${cohort} and came back in the week of ${date}`,
    )
    .with(
      ["week", "or-later"],
      () =>
        c("{0} is when a cohort started, {1} is the first day of a week")
          .t`Started ${cohort} and came back in the week of ${date} or later`,
    )
    .with(
      ["month", "exactly"],
      () =>
        c("{0} is when a cohort started, {1} is a month")
          .t`Started ${cohort} and came back in ${date}`,
    )
    .with(
      ["month", "or-later"],
      () =>
        c("{0} is when a cohort started, {1} is a month")
          .t`Started ${cohort} and came back in ${date} or later`,
    )
    .exhaustive();

export const COHORTS_CONFIG: AnalysisConfig<"cohorts"> = {
  options: COHORTS_OPTIONS,
  SetupSettings: CohortsSetupSettings,
  AdvancedSettings: CohortsAdvancedSettings,
  getIncompleteMessage: () => null,
  getTitle: () => t`Do people keep coming back?`,
  getDisplay: (info) => {
    if (!isCurves(info)) {
      return "cohort";
    }
    return isStackedArea(info) ? "area" : "line";
  },
  getVizSettings: (info) =>
    isCurves(info) ? getCurvesSettings(info) : getTableSettings(info),
  getDefaultDisplaySettings: (info) => {
    if (!isCurves(info)) {
      return { "cohort.value_format": isPercent(info) ? "percent" : "counts" };
    }
    const otherValue = isPercent(info) ? RETAINED_COLUMN : RETENTION_COLUMN;
    return {
      "graph.tooltip_columns": [COHORT_SIZE_COLUMN, otherValue].map((name) =>
        getColumnKey({ name }),
      ),
      ...(isStackedArea(info) && { "stackable.stack_type": "stacked" }),
    };
  },
  // Only the average is a single series. The palette colors the cohorts'
  // lines, and the cohort table has its own base color among its display
  // settings.
  getColorSlots: (info) =>
    isAverage(info) ? [getSeriesColorSlot(info["display.colors"])] : [],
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
          [getColumnKey({ name: PERSON_COPY_COLUMN })]: {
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
          column_title:
            info["cohorts.return_rule"] === "or-later"
              ? t`Came back on or after`
              : t`Came back`,
          time_enabled: null,
        },
      },
    };
  },
  describeDrill: (info, values) => {
    const returnRule = info["cohorts.return_rule"];
    const cohort = values.get(COHORT_COLUMN)?.displayValue;
    const date = values.get(DATE_COLUMN)?.displayValue;
    if (cohort !== undefined && date !== undefined) {
      return describeDateReturn(info.granularity, returnRule, cohort, date);
    }
    const offset = values.get(OFFSET_COLUMN)?.value;
    if (typeof offset !== "number") {
      return null;
    }
    if (cohort === undefined) {
      // Only a point of the average has no cohort.
      return isAverage(info)
        ? describeAverageReturn(info.granularity, returnRule, offset)
        : null;
    }
    return info.breakout !== null
      ? describeGroupReturn(info.granularity, returnRule, cohort, offset)
      : describeCohortReturn(info.granularity, returnRule, cohort, offset);
  },
};
