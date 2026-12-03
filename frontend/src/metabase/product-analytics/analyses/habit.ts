import { msgid, ngettext, t } from "ttag";

import type { SegmentedControlItem } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { HabitAnalysisValues } from "metabase-types/api";
import { isOneOf } from "metabase-types/guards";

import { getTableQuery } from "../base-query";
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
import type { AnalysisConfig, CommonSettingsOptions } from "./types";
import { withWidgetProps } from "./with-widget-props";

/** The planner's result columns. */
const PERIODS_COLUMN = "periods";
const PEOPLE_COLUMN = "people";

const HABIT_VALUES: readonly HabitAnalysisValues[] = ["count", "percent"];

const getHabitValuesItems = (): SegmentedControlItem<HabitAnalysisValues>[] => [
  { label: t`People`, value: "count" },
  { label: t`Percent of total`, value: "percent" },
];

const HABIT_OPTIONS: CommonSettingsOptions = {
  counting: ["person"],
  granularity: ["day", "week"],
};

/** A Habit chart's only dimension is the number of periods. */
const getDrillPeriods = ({
  dimensions: [periods, ...otherDimensions],
}: Lib.AnalysisDrill) =>
  otherDimensions.length === 0 ? periods?.value : undefined;

const isHabitDrillValid = (drill: Lib.AnalysisDrill) =>
  typeof getDrillPeriods(drill) === "number";

export const HABIT_CONFIG: AnalysisConfig<"habit"> = {
  options: HABIT_OPTIONS,
  settings: {
    ...getCommonSettings(HABIT_OPTIONS, isHabitDrillValid),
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
      getProps: () => ({ data: getHabitValuesItems() }),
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
      "graph.dimensions": [PERIODS_COLUMN],
      "graph.metrics": [PEOPLE_COLUMN],
      ...getSeriesSettings(
        PEOPLE_COLUMN,
        t`People`,
        settings["display.colors"],
      ),
      ...(isPercent ? getPercentColumnSettings(PEOPLE_COLUMN) : {}),
      ...getAxisTitleSettings({
        x: settings.granularity === "week" ? t`Weeks active` : t`Days active`,
        y: isPercent ? t`Percent of total` : t`People`,
      }),
    };
  },
  getColorSlots: (settings) => [getSeriesColorSlot(settings["display.colors"])],
  isDrillValid: isHabitDrillValid,
  describeDrill: ({ granularity }, drill) => {
    const periods = getDrillPeriods(drill);
    if (typeof periods !== "number") {
      throw new Error("A Habit drill needs a number of periods");
    }
    return granularity === "week"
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
  },
};
