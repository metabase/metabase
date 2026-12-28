import type {
  Card,
  CardDisplayType,
  DatasetColumn,
  RowValues,
  SingleSeries,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

export const PLAN_COLUMN = createMockColumn({
  name: "plan",
  display_name: "Plan",
  base_type: "type/Text",
  source: "breakout",
});
export const WEEK_COLUMN = createMockColumn({
  name: "week",
  display_name: "Week",
  base_type: "type/Text",
  source: "breakout",
});
export const STATE_COLUMN = createMockColumn({
  name: "state",
  display_name: "State",
  base_type: "type/Text",
  source: "breakout",
});
export const PEOPLE_COLUMN = createMockColumn({
  name: "people",
  display_name: "People",
  base_type: "type/Integer",
  semantic_type: "type/Quantity",
  source: "aggregation",
});

export const STATES_BY_PLAN_ROWS: RowValues[] = [
  ["Pro", "Week 1", "new", 3],
  ["Pro", "Week 2", "new", 4],
  ["Pro", "Week 2", "dormant", 1],
  ["Free", "Week 1", "new", 5],
  ["Free", "Week 2", "returning", 6],
];

export const STATES_BY_PLAN_SETTINGS: VisualizationSettings = {
  "small_multiples.column": "plan",
  "graph.dimensions": ["week", "state"],
  "graph.metrics": ["people"],
};

type SeriesOpts = {
  rows?: RowValues[];
  cols?: DatasetColumn[];
  settings?: VisualizationSettings;
  display?: CardDisplayType;
};

export const createSmallMultiplesSeries = ({
  rows = STATES_BY_PLAN_ROWS,
  cols = [PLAN_COLUMN, WEEK_COLUMN, STATE_COLUMN, PEOPLE_COLUMN],
  settings = STATES_BY_PLAN_SETTINGS,
  display = "bar",
}: SeriesOpts = {}): SingleSeries<Card> => ({
  card: createMockCard({
    name: "States by plan",
    display,
    visualization_settings: settings,
  }),
  data: createMockDatasetData({ cols, rows }),
});
