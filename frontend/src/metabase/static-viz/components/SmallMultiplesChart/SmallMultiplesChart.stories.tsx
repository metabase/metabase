import { MAX_SMALL_MULTIPLES } from "metabase/viz-core";
import type {
  CardDisplayType,
  RawSeries,
  RowValues,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import { Template, renderingContext } from "../ComboChart/stories/shared";
import { StaticVisualization } from "../StaticVisualization";

const COLUMNS = [
  createMockColumn({
    name: "plan",
    display_name: "Plan",
    base_type: "type/Text",
    source: "breakout",
  }),
  createMockColumn({
    name: "week",
    display_name: "Week",
    base_type: "type/Text",
    source: "breakout",
  }),
  createMockColumn({
    name: "state",
    display_name: "State",
    base_type: "type/Text",
    source: "breakout",
  }),
  createMockColumn({
    name: "people",
    display_name: "People",
    base_type: "type/Integer",
    semantic_type: "type/Quantity",
    source: "aggregation",
  }),
];

const WEEKS = ["Week 1", "Week 2", "Week 3", "Week 4", "Week 5", "Week 6"];
const STATES = ["new", "returning", "resurrected", "dormant"];
const PLANS = ["Free", "Pro", "Team", "Enterprise", "Trial"];

// Pro has no rows for Week 3, so its chart shows the gap.
const createRows = (plans: string[], states: string[]): RowValues[] =>
  plans.flatMap((plan, planIndex) =>
    WEEKS.flatMap((week, weekIndex) =>
      states
        .filter(() => plan !== "Pro" || week !== "Week 3")
        .map((state, stateIndex) => [
          plan,
          week,
          state,
          20 +
            13 * planIndex +
            7 * weekIndex +
            (stateIndex + 1) * ((5 * planIndex + 3 * weekIndex) % 11),
        ]),
    ),
  );

interface SeriesOpts {
  display: CardDisplayType;
  rows: RowValues[];
  settings: VisualizationSettings;
}

const createSeries = ({ display, rows, settings }: SeriesOpts): RawSeries => [
  {
    card: createMockCard({
      display,
      visualization_settings: {
        "small_multiples.column": "plan",
        "graph.metrics": ["people"],
        ...settings,
      },
    }),
    data: createMockDatasetData({ cols: COLUMNS, rows }),
  },
];

const STATES_BY_PLAN_SETTINGS: VisualizationSettings = {
  "graph.dimensions": ["week", "state"],
  "stackable.stack_type": "stacked",
  "graph.split_panels": true,
};

export default {
  title: "Viz/Static Viz/SmallMultiplesChart",
  component: StaticVisualization,
};

// Like Habit broken out: the groups are the chart's series, so there is no legend.
export const GroupsAreTheSeries = {
  render: Template,
  args: {
    rawSeries: createSeries({
      display: "line",
      rows: createRows(PLANS.slice(0, 3), ["new"]),
      settings: { "graph.dimensions": ["week", "plan"] },
    }),
    renderingContext,
  },
};

// Like Lifecycle broken out: stacked states in every chart, under one legend.
export const StackedSeriesInEveryGroup = {
  render: Template,
  args: {
    rawSeries: createSeries({
      display: "bar",
      rows: createRows(PLANS.slice(0, 3), STATES),
      settings: STATES_BY_PLAN_SETTINGS,
    }),
    renderingContext,
  },
};

export const MoreGroupsThanTheLimit = {
  render: Template,
  args: {
    rawSeries: createSeries({
      display: "line",
      rows: createRows(
        Array.from(
          { length: MAX_SMALL_MULTIPLES + 3 },
          (_, index) => `Company ${index + 1}`,
        ),
        ["new"],
      ),
      settings: { "graph.dimensions": ["week", "plan"] },
    }),
    renderingContext,
  },
};

// A dashboard PDF gives the card a fixed cell.
export const FitWithinBounds = {
  render: Template,
  args: {
    rawSeries: createSeries({
      display: "bar",
      rows: createRows(PLANS, STATES),
      settings: STATES_BY_PLAN_SETTINGS,
    }),
    renderingContext,
    width: 700,
    height: 520,
    fitWithinBounds: true,
  },
};
