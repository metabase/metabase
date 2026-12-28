import { msgid, ngettext, t } from "ttag";

import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { ProductAnalysisGranularity } from "metabase-types/api";

import { getBreakoutName } from "../breakout";
import {
  HabitSetupSettings,
  getPercentLabel,
} from "../components/HabitSetupSettings";

import {
  getAxisTitleSettings,
  getPercentColumnSettings,
  getSeriesColorSlot,
  getSeriesSettings,
} from "./series-settings";
import type { AnalysisConfig, ToolbarOptions } from "./types";

/** The planner's result columns. */
const PERIODS_COLUMN = "__mb_periods";
const PEOPLE_COLUMN = "__mb_people";
const BREAKOUT_COLUMN = "__mb_breakout";

const HABIT_OPTIONS: ToolbarOptions = {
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
  SetupSettings: HabitSetupSettings,
  getIncompleteMessage: () => null,
  getTitle: ({ granularity }) =>
    granularity === "week"
      ? t`How many weeks did people show up?`
      : t`How many days did people show up?`,
  getDisplay: () => "bar",
  getVizSettings: (info) => {
    const isPercent = info["habit.values"] === "percent";
    return {
      "graph.dimensions":
        info.breakout !== null
          ? [PERIODS_COLUMN, BREAKOUT_COLUMN]
          : [PERIODS_COLUMN],
      "graph.metrics": [PEOPLE_COLUMN],
      ...(info.breakout === null
        ? getSeriesSettings(PEOPLE_COLUMN, t`People`, info["display.colors"])
        : {}),
      ...(isPercent ? getPercentColumnSettings(PEOPLE_COLUMN) : {}),
      ...getAxisTitleSettings({
        x: getPeriodsTitle(info.granularity),
        y: isPercent ? getPercentLabel(info) : t`People`,
      }),
    };
  },
  getDefaultDisplaySettings: ({ breakout }) =>
    breakout !== null ? { "small_multiples.column": BREAKOUT_COLUMN } : {},
  // A breakout's series are its groups, which the palette colors.
  getColorSlots: (info) =>
    info.breakout !== null ? [] : [getSeriesColorSlot(info["display.colors"])],
  getDrillVizSettings: ({ granularity, breakout }, { breakoutQuery }) => ({
    column_settings: {
      [getColumnKey({ name: PERIODS_COLUMN })]: {
        column_title: getPeriodsTitle(granularity),
      },
      ...(breakout !== null && {
        [getColumnKey({ name: BREAKOUT_COLUMN })]: {
          column_title: getBreakoutName(breakoutQuery, breakout),
        },
      }),
    },
  }),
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
