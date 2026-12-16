import { msgid, ngettext, t } from "ttag";

import type { SegmentedControlItem } from "metabase/ui";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type {
  HabitAnalysisValues,
  ProductAnalysisGranularity,
} from "metabase-types/api";
import { isOneOf } from "metabase-types/guards";

import { getTableQuery } from "../base-query";
import { getBreakout, getBreakoutName } from "../breakout";
import { SegmentedControlWidget } from "../components/SegmentedControlWidget";
import { EventDefinitionWidget } from "../components/event-definition/EventDefinitionWidget";
import { isJsEventDefinition } from "../event-definition";

import { getCommonSettings } from "./common-settings";
import {
  getAxisTitleSettings,
  getPercentColumnSettings,
  getSeriesColorSlot,
  getSeriesSettings,
} from "./series-settings";
import type {
  AnalysisConfig,
  CommonSettingsOptions,
  HabitSettings,
} from "./types";
import { withWidgetProps } from "./with-widget-props";

/** The planner's result columns. */
const PERIODS_COLUMN = "periods";
const PEOPLE_COLUMN = "people";
const BREAKOUT_COLUMN = "breakout";

const HABIT_VALUES: readonly HabitAnalysisValues[] = ["count", "percent"];

const getPercentLabel = ({ breakout }: Pick<HabitSettings, "breakout">) =>
  breakout !== null ? t`Percent of the group` : t`Percent of total`;

const getHabitValuesItems = (
  settings: Pick<HabitSettings, "breakout">,
): SegmentedControlItem<HabitAnalysisValues>[] => [
  { label: t`People`, value: "count" },
  { label: getPercentLabel(settings), value: "percent" },
];

const HABIT_OPTIONS: CommonSettingsOptions = {
  counting: ["person"],
  granularity: ["day", "week"],
};

const getPeriodsTitle = (granularity: ProductAnalysisGranularity) =>
  granularity === "week" ? t`Weeks active` : t`Days active`;

const describePeriods = (
  granularity: ProductAnalysisGranularity,
  periods: number,
) =>
  granularity === "week"
    ? ngettext(
        msgid`People active in ${periods} week`,
        `People active in ${periods} weeks`,
        periods,
      )
    : ngettext(
        msgid`People active on ${periods} day`,
        `People active on ${periods} days`,
        periods,
      );

export const HABIT_CONFIG: AnalysisConfig<"habit"> = {
  options: HABIT_OPTIONS,
  settings: {
    ...getCommonSettings(HABIT_OPTIONS),
    "habit.active": withWidgetProps("habit.active", {
      getTitle: () => t`What event counts as showing up?`,
      widget: EventDefinitionWidget,
      getDefault: () => null,
      isValid: (_context, settings) =>
        settings["habit.active"] === null ||
        isJsEventDefinition(settings["habit.active"]),
      getProps: ({ table, metadataProvider }) => ({
        tableQuery: getTableQuery(metadataProvider, table.id),
        emptyLabel: t`Any event`,
      }),
    }),
    "habit.values": withWidgetProps("habit.values", {
      getTitle: () => t`What value do you want to see?`,
      widget: SegmentedControlWidget,
      getDefault: (): HabitAnalysisValues => "count",
      isValid: (_context, settings) =>
        isOneOf(HABIT_VALUES, settings["habit.values"]),
      getProps: (_context, settings) => ({
        data: getHabitValuesItems(settings),
      }),
    }),
  },
  getTitle: ({ granularity }) =>
    granularity === "week"
      ? t`How many weeks did people show up?`
      : t`How many days did people show up?`,
  getDisplay: () => "bar",
  getVizSettings: (settings) => {
    const isPercent = settings["habit.values"] === "percent";
    return {
      "graph.dimensions":
        settings.breakout !== null
          ? [PERIODS_COLUMN, BREAKOUT_COLUMN]
          : [PERIODS_COLUMN],
      "graph.metrics": [PEOPLE_COLUMN],
      ...(settings.breakout === null
        ? getSeriesSettings(
            PEOPLE_COLUMN,
            t`People`,
            settings["display.colors"],
          )
        : {}),
      ...(isPercent ? getPercentColumnSettings(PEOPLE_COLUMN) : {}),
      ...getAxisTitleSettings({
        x: getPeriodsTitle(settings.granularity),
        y: isPercent ? getPercentLabel(settings) : t`People`,
      }),
    };
  },
  getDefaultDisplaySettings: ({ breakout }) =>
    breakout !== null ? { "small_multiples.column": BREAKOUT_COLUMN } : {},
  // A breakout's series are its groups, which the palette colors.
  getColorSlots: (settings) =>
    settings.breakout !== null
      ? []
      : [getSeriesColorSlot(settings["display.colors"])],
  getDrillVizSettings: (
    { granularity, breakout: storedBreakout },
    baseQuery,
  ) => {
    const breakout =
      storedBreakout !== null ? getBreakout(baseQuery, storedBreakout) : null;
    return {
      column_settings: {
        [getColumnKey({ name: PERIODS_COLUMN })]: {
          column_title: getPeriodsTitle(granularity),
        },
        ...(breakout !== null && {
          [getColumnKey({ name: BREAKOUT_COLUMN })]: {
            column_title: getBreakoutName(breakout),
          },
        }),
      },
    };
  },
  describeDrill: ({ granularity }, values) => {
    const periods = values.get(PERIODS_COLUMN)?.value;
    if (typeof periods !== "number") {
      return null;
    }
    const people = describePeriods(granularity, periods);
    const group = values.get(BREAKOUT_COLUMN)?.displayValue;
    return group !== undefined ? `${people} · ${group}` : people;
  },
};
