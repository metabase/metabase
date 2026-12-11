import { c, t } from "ttag";

import type { SegmentedControlItem } from "metabase/ui";
import * as Lib from "metabase-lib";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type {
  CohortsReturnRule,
  ProductAnalysisGranularity,
} from "metabase-types/api";
import { isOneOf } from "metabase-types/guards";

import { getTableQuery } from "../base-query";
import { findColumnByUniqueKey } from "../columns";
import { SegmentedControlWidget } from "../components/SegmentedControlWidget";
import { EventDefinitionWidget } from "../components/event-definition/EventDefinitionWidget";
import { isJsEventDefinition, readEventDefinition } from "../event-definition";

import { getCommonSettings } from "./common-settings";
import type {
  AnalysisConfig,
  AnalysisContext,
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

const getUnitName = (granularity: ProductAnalysisGranularity) =>
  Lib.describeTemporalUnit(granularity).toLowerCase();

const getReturnRuleItems = (
  granularity: ProductAnalysisGranularity,
): SegmentedControlItem<CohortsReturnRule>[] => {
  const unit = getUnitName(granularity);
  return [
    {
      label: c("{0} is a time unit, e.g. week or month").t`In that ${unit}`,
      value: "exactly",
    },
    {
      label: c("{0} is a time unit, e.g. week or month")
        .t`In that ${unit} or later`,
      value: "or-later",
    },
  ];
};

const getEventWidgetProps = ({ table, metadataProvider }: AnalysisContext) => ({
  tableQuery: getTableQuery(metadataProvider, table.id),
  emptyLabel: t`Any event`,
});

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
      readDependencies: ["granularity"],
    }),
  },
  getPlannerState: (settings, commonState) => ({
    ...commonState,
    kind: "cohorts",
    "cohorts.start": readEventDefinition(settings["cohorts.start"]),
    "cohorts.return": readEventDefinition(settings["cohorts.return"]),
    "cohorts.return_rule": settings["cohorts.return_rule"],
  }),
  getTitle: () => t`Do people keep coming back?`,
  getDisplay: () => "cohort",
  getVizSettings: () => ({
    "cohort.tooltip_columns": [
      { name: AVG_EVENTS_COLUMN, title: t`Events per returning person` },
    ],
  }),
  // The cohort table has its own base color, among its display settings.
  getColorSlots: () => [],
  getDrillVizSettings: (settings, baseQuery) => {
    const units = Lib.describeTemporalUnit(settings.granularity, 2);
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
          column_title: c("{0} is a plural time unit, e.g. Weeks")
            .t`${units} since start`,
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
    const unit = getUnitName(settings.granularity);
    return settings["cohorts.return_rule"] === "exactly"
      ? c(
          "{0} is a period like a week, {1} is a time unit like week, {2} is how many of them after the start",
        ).t`Started ${cohort} and came back in ${unit} ${offset}`
      : c(
          "{0} is a period like a week, {1} is a time unit like week, {2} is how many of them after the start",
        ).t`Started ${cohort} and came back in ${unit} ${offset} or later`;
  },
};
