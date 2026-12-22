import { match } from "ts-pattern";
import { c, t } from "ttag";

import * as Lib from "metabase-lib";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type {
  CohortsReturnRule,
  ProductAnalysisGranularity,
} from "metabase-types/api";

import { findColumnByUniqueKey } from "../columns";
import {
  CohortsAdvancedSettings,
  CohortsSetupSettings,
} from "../components/CohortsSetupSettings";

import type { AnalysisConfig, ToolbarOptions } from "./types";

/** The planner's result columns. */
const COHORT_COLUMN = "cohort";
const OFFSET_COLUMN = "offset";
const AVG_EVENTS_COLUMN = "avg_events";
/** A column of the planner's drill result. */
const EVENTS_COLUMN = "events";

const COHORTS_OPTIONS: ToolbarOptions = {
  granularity: ["day", "week", "month"],
};

const getOffsetTitle = (granularity: ProductAnalysisGranularity) =>
  match(granularity)
    .with("day", () => t`Days since start`)
    .with("week", () => t`Weeks since start`)
    .with("month", () => t`Months since start`)
    .exhaustive();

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
  AdvancedSettings: CohortsAdvancedSettings,
  getTitle: () => t`Do people keep coming back?`,
  getDisplay: () => "cohort",
  getVizSettings: () => ({
    "cohort.tooltip_columns": [AVG_EVENTS_COLUMN],
    column_settings: {
      [getColumnKey({ name: AVG_EVENTS_COLUMN })]: {
        column_title: t`Events per returning person`,
      },
    },
  }),
  getDefaultDisplaySettings: () => ({}),
  // The cohort table has its own base color, among its display settings.
  getColorSlots: () => [],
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
