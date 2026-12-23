import type {
  DatasetColumn,
  RawSeries,
  RowValues,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
  createMockNumericColumn,
} from "metabase-types/api/mocks";

const DAY_MS = 24 * 60 * 60 * 1000;
const FIRST_DAY = Date.UTC(2026, 0, 4);

const VALUE_COLUMNS = [
  createMockNumericColumn({ name: "offset", display_name: "Offset" }),
  createMockNumericColumn({ name: "cohort_size", display_name: "Cohort size" }),
  createMockNumericColumn({ name: "retained", display_name: "Retained" }),
];

const getPeriodColumn = (unit: "day" | "week") =>
  createMockColumn({
    name: "cohort",
    display_name: "Cohort",
    base_type: "type/DateTime",
    effective_type: "type/DateTime",
    unit,
  });

const GROUP_COLUMN = createMockColumn({
  name: "cohort",
  display_name: "Plan",
  base_type: "type/Text",
  effective_type: "type/Text",
});

const getCohortRows = (
  cohort: string | null,
  size: number,
  offsetCount: number,
  decay: number,
): RowValues[] =>
  Array.from({ length: offsetCount }, (_, offset) => [
    cohort,
    offset,
    size,
    Math.round(size / (1 + offset * decay)),
  ]);

const getPeriodRows = (cohortCount: number, periodDays: number) =>
  Array.from({ length: cohortCount }, (_, index) =>
    getCohortRows(
      new Date(FIRST_DAY + index * periodDays * DAY_MS).toISOString(),
      400 + ((index * 37) % 90),
      cohortCount - index,
      0.4 + ((index * 3) % 7) / 10,
    ),
  )
    .reverse()
    .flat();

const createSeries = (
  cohortColumn: DatasetColumn,
  rows: RowValues[],
  settings: VisualizationSettings = {},
): RawSeries => [
  {
    card: createMockCard({
      display: "cohort",
      visualization_settings: settings,
    }),
    data: createMockDatasetData({
      cols: [cohortColumn, ...VALUE_COLUMNS],
      rows,
    }),
  },
];

export const createWeeklySeries = (
  cohortCount: number,
  settings?: VisualizationSettings,
) =>
  createSeries(
    getPeriodColumn("week"),
    getPeriodRows(cohortCount, 7),
    settings,
  );

export const createDailySeries = (
  cohortCount: number,
  settings?: VisualizationSettings,
) =>
  createSeries(getPeriodColumn("day"), getPeriodRows(cohortCount, 1), settings);

export const createGroupSeries = (settings?: VisualizationSettings) =>
  createSeries(
    GROUP_COLUMN,
    [
      ...getCohortRows("Free", 700, 12, 0.9),
      ...getCohortRows("Starter", 310, 12, 0.6),
      ...getCohortRows("Pro", 170, 12, 0.3),
      ...getCohortRows(null, 40, 12, 1.2),
    ],
    { "cohort.period_unit": "week", ...settings },
  );
