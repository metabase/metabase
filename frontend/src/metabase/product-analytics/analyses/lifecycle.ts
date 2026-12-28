import { match } from "ts-pattern";
import { c, t } from "ttag";

import * as Lib from "metabase-lib";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import {
  LIFECYCLE_STATES,
  type ProductAnalysisGranularity,
} from "metabase-types/api";

import { getBreakoutName } from "../breakout";
import { LifecycleSetupSettings } from "../components/LifecycleSetupSettings";
import { getCountingName } from "../components/toolbar/CountingMenu";

import {
  getLifecycleStateColorKey,
  getLifecycleStateColorName,
  getLifecycleStateName,
} from "./lifecycle-states";
import { getAxisTitleSettings, getColorSettings } from "./series-settings";
import type { AnalysisConfig, ToolbarOptions } from "./types";

/** The planner's result columns. */
const PERIOD_COLUMN = "__mb_period";
const STATE_COLUMN = "__mb_state";
const VALUE_COLUMN = "__mb_value";
const BREAKOUT_COLUMN = "__mb_breakout";

const LIFECYCLE_OPTIONS: ToolbarOptions = {
  counting: ["person", "session", "event"],
  granularity: ["day", "week", "month"],
};

const describeState = (
  granularity: ProductAnalysisGranularity,
  state: string,
  period: string,
) =>
  match(granularity)
    .with(
      "day",
      () =>
        c("{0} is a group of people, like 'Came back', {1} is a date")
          .t`${state} on ${period}`,
    )
    .with(
      "week",
      () =>
        c("{0} is a group of people, like 'Came back', {1} is a date")
          .t`${state} in the week of ${period}`,
    )
    .with(
      "month",
      () =>
        c("{0} is a group of people, like 'Came back', {1} is a month")
          .t`${state} in ${period}`,
    )
    .exhaustive();

export const LIFECYCLE_CONFIG: AnalysisConfig<"lifecycle"> = {
  options: LIFECYCLE_OPTIONS,
  SetupSettings: LifecycleSetupSettings,
  getIncompleteMessage: (info) =>
    info["lifecycle.shown"].length === 0
      ? t`Pick at least one group to show.`
      : null,
  getTitle: () => t`Is the base growing or shrinking?`,
  getDisplay: () => "bar",
  getVizSettings: (info) => {
    const colors = info["display.colors"];
    const states = LIFECYCLE_STATES.map((state) => ({
      state,
      name: getLifecycleStateName(state),
      color: getColorSettings(getLifecycleStateColorName(state, colors)),
    }));
    return {
      "graph.dimensions": [PERIOD_COLUMN, STATE_COLUMN],
      "graph.metrics": [VALUE_COLUMN],
      // The states already use the stack, so each group gets its own chart.
      ...(info.breakout !== null && {
        "small_multiples.column": BREAKOUT_COLUMN,
      }),
      // People who went quiet aren't among the period's active people, so a
      // total of the stack, or a share of one, wouldn't mean anything.
      "graph.tooltip_show_stack_totals": false,
      series_settings: Object.fromEntries(
        states.map(({ state, name, color }) => [
          state,
          { title: name, ...color },
        ]),
      ),
      "graph.series_order_dimension": STATE_COLUMN,
      "graph.series_order": states.map(({ state, name, color }) => ({
        key: state,
        name,
        color: color.color,
        enabled: info["lifecycle.shown"].includes(state),
      })),
      ...getAxisTitleSettings({
        x: Lib.describeTemporalUnit(info.granularity),
        y: getCountingName(info.counting),
      }),
    };
  },
  getDefaultDisplaySettings: () => ({ "stackable.stack_type": "stacked" }),
  getColorSlots: (info) =>
    LIFECYCLE_STATES.map((state) => ({
      key: getLifecycleStateColorKey(state),
      label: getLifecycleStateName(state),
      colorName: getLifecycleStateColorName(state, info["display.colors"]),
    })),
  getDrillVizSettings: ({ granularity, breakout }, { breakoutQuery }) => ({
    column_settings: {
      [getColumnKey({ name: PERIOD_COLUMN })]: {
        column_title: Lib.describeTemporalUnit(granularity),
      },
      ...(breakout !== null && {
        [getColumnKey({ name: BREAKOUT_COLUMN })]: {
          column_title: getBreakoutName(breakoutQuery, breakout),
        },
      }),
    },
  }),
  describeDrill: ({ granularity }, values) => {
    const stateValue = values.get(STATE_COLUMN)?.value;
    const state = LIFECYCLE_STATES.find((state) => state === stateValue);
    const period = values.get(PERIOD_COLUMN)?.displayValue;
    if (state === undefined || period === undefined) {
      return null;
    }
    const people = describeState(
      granularity,
      getLifecycleStateName(state),
      period,
    );
    const group = values.get(BREAKOUT_COLUMN)?.displayValue;
    return group !== undefined ? `${people} · ${group}` : people;
  },
};
