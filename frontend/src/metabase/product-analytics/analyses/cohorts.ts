import { match } from "ts-pattern";
import { c, t } from "ttag";

import type { SegmentedControlItem } from "metabase/ui";
import * as Lib from "metabase-lib";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type {
  CohortsAnalysis,
  CohortsReturnRule,
  ProductAnalysisGranularity,
} from "metabase-types/api";
import { isOneOf } from "metabase-types/guards";

import { getTableQuery } from "../base-query";
import { findColumnByUniqueKey } from "../columns";
import { SegmentedControlWidget } from "../components/SegmentedControlWidget";
import { SwitchWidget } from "../components/SwitchWidget";
import { EventDefinitionWidget } from "../components/event-definition/EventDefinitionWidget";
import { getDateRangeFilter, parseDateRange } from "../date-range";
import { isJsEventDefinition, readEventDefinition } from "../event-definition";

import { DATE_RANGE_SECTION, getCommonSettings } from "./common-settings";
import type {
  AnalysisConfig,
  AnalysisContext,
  CohortsSettings,
  CommonSettingsOptions,
} from "./types";
import { withWidgetProps } from "./with-widget-props";

/** The planner's result columns. */
const COHORT_COLUMN = "cohort";
const OFFSET_COLUMN = "offset";
const AVG_EVENTS_COLUMN = "avg_events";
/** A column of the planner's drill result. */
const EVENTS_COLUMN = "events";

const RETURN_RULES: readonly CohortsReturnRule[] = ["exactly", "or-later"];

const COHORTS_OPTIONS: CommonSettingsOptions = {
  counting: ["person"],
  granularity: ["day", "week", "month"],
  defaultGranularity: "week",
  breakout: false,
};

type ReturnRuleLabels = Record<CohortsReturnRule, string>;

const getReturnRuleLabels = (granularity: ProductAnalysisGranularity) =>
  match(granularity)
    .returnType<ReturnRuleLabels>()
    .with("day", () => ({
      exactly: t`In that day`,
      "or-later": t`In that day or later`,
    }))
    .with("week", () => ({
      exactly: t`In that week`,
      "or-later": t`In that week or later`,
    }))
    .with("month", () => ({
      exactly: t`In that month`,
      "or-later": t`In that month or later`,
    }))
    .exhaustive();

const getReturnRuleItems = (
  granularity: ProductAnalysisGranularity,
): SegmentedControlItem<CohortsReturnRule>[] => {
  const labels = getReturnRuleLabels(granularity);
  return RETURN_RULES.map((value) => ({ label: labels[value], value }));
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

const getEventWidgetProps = ({ table, metadataProvider }: AnalysisContext) => ({
  tableQuery: getTableQuery(metadataProvider, table.id),
  emptyLabel: t`Any event`,
});

// Without bounds, the planner always ends the table at the last period that
// has an event, whatever the setting says.
const hasDateRangeBounds = (
  { table, metadataProvider }: AnalysisContext,
  settings: CohortsSettings,
): boolean => {
  const query = getTableQuery(metadataProvider, table.id);
  const timestamp = findColumnByUniqueKey(query, settings["columns.timestamp"]);
  return (
    timestamp !== undefined &&
    // A range that is still being picked can be one that can't be stored.
    parseDateRange(settings.date_range) !== undefined &&
    Lib.productAnalyticsDateRangeHasBounds(
      query,
      getDateRangeFilter(timestamp, settings.date_range),
    )
  );
};

export const COHORTS_CONFIG: AnalysisConfig<"cohorts"> = {
  options: COHORTS_OPTIONS,
  settings: {
    ...getCommonSettings(COHORTS_OPTIONS),
    "cohorts.start": withWidgetProps("cohorts.start", {
      getTitle: () => t`What marks the start of a cohort?`,
      widget: EventDefinitionWidget,
      getDefault: () => null,
      isValid: (_context, settings) =>
        settings["cohorts.start"] === null ||
        isJsEventDefinition(settings["cohorts.start"]),
      getProps: getEventWidgetProps,
    }),
    "cohorts.return": withWidgetProps("cohorts.return", {
      getTitle: () => t`What do they have to do to count as returning?`,
      widget: EventDefinitionWidget,
      getDefault: () => null,
      isValid: (_context, settings) =>
        settings["cohorts.return"] === null ||
        isJsEventDefinition(settings["cohorts.return"]),
      getProps: getEventWidgetProps,
    }),
    "cohorts.return_rule": withWidgetProps("cohorts.return_rule", {
      getTitle: () => t`Counts as retained if they return…`,
      widget: SegmentedControlWidget,
      getDefault: (): CohortsReturnRule => "exactly",
      isValid: (_context, settings) =>
        isOneOf(RETURN_RULES, settings["cohorts.return_rule"]),
      getProps: (_context, settings) => ({
        data: getReturnRuleItems(settings.granularity),
      }),
    }),
    "cohorts.show_empty_periods": withWidgetProps(
      "cohorts.show_empty_periods",
      {
        widget: SwitchWidget,
        getSection: () => DATE_RANGE_SECTION,
        getDefault: () => false,
        isValid: (_context, settings) =>
          typeof settings["cohorts.show_empty_periods"] === "boolean",
        getHidden: (context, settings) =>
          !hasDateRangeBounds(context, settings),
        getProps: () => ({
          label: t`Show periods after the last event`,
          description: t`The table ends at the last period that has any event. Turn this on if the data really stops there, for example when a filter leaves out everyone after some date. The zeros after it are then real.`,
        }),
      },
    ),
  },
  getPlannerState: (settings, commonState) => ({
    ...commonState,
    kind: "cohorts",
    "cohorts.start": readEventDefinition(settings["cohorts.start"]),
    "cohorts.return": readEventDefinition(settings["cohorts.return"]),
    "cohorts.return_rule": settings["cohorts.return_rule"],
    "cohorts.show_empty_periods": settings["cohorts.show_empty_periods"],
  }),
  // The return type is spelled out so that a key the analysis doesn't have is
  // an error: a returned object is only checked for extra keys against one.
  getProductAnalysis: (settings, commonAnalysis): CohortsAnalysis => ({
    ...commonAnalysis,
    kind: "cohorts",
    "cohorts.start": settings["cohorts.start"],
    "cohorts.return": settings["cohorts.return"],
    "cohorts.return_rule": settings["cohorts.return_rule"],
    "cohorts.show_empty_periods": settings["cohorts.show_empty_periods"],
  }),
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
  getDrillVizSettings: (settings, baseQuery) => {
    const person = findColumnByUniqueKey(baseQuery, settings["columns.person"]);
    const personInfo =
      person !== undefined ? Lib.displayInfo(baseQuery, -1, person) : null;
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
          column_title: getOffsetTitle(settings.granularity),
        },
        [getColumnKey({ name: EVENTS_COLUMN })]: {
          column_title: t`Return events`,
        },
      },
    };
  },
  describeDrill: (settings, values) => {
    const cohort = values.get(COHORT_COLUMN)?.displayValue;
    const offset = values.get(OFFSET_COLUMN)?.value;
    if (cohort === undefined || typeof offset !== "number") {
      return null;
    }
    return describeReturn(
      settings.granularity,
      settings["cohorts.return_rule"],
      cohort,
      offset,
    );
  },
};
