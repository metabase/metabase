import { createMockMetadata } from "__support__/metadata";
import { syncVizSettingsWithQuery } from "metabase/querying/viz-settings/utils/sync-viz-settings";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type {
  CardDisplayType,
  ColumnSettings,
  DatasetColumn,
  TestExpressionSpec,
  TestStageSpec,
  VisualizationSettings,
} from "metabase-types/api";
import { createMockCard, createMockColumn } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { getColumnTitleRename } from "./column-title-rename";

registerVisualizations();

const TOTAL_PLUS_ONE: TestExpressionSpec = {
  type: "operator",
  operator: "+",
  args: [
    { type: "column", name: "TOTAL" },
    { type: "literal", value: 1 },
  ],
};

const SHIFTED_DATE: TestExpressionSpec = {
  type: "operator",
  operator: "datetime-add",
  args: [
    { type: "column", name: "CREATED_AT" },
    { type: "literal", value: 1 },
    { type: "literal", value: "day" },
  ],
};

type SetupOpts = {
  stage: Omit<TestStageSpec, "source">;
  column: DatasetColumn;
  columnSettings: ColumnSettings;
  display?: CardDisplayType;
  settings?: VisualizationSettings;
  /** Gives the aggregations a custom name, by position. */
  aggregationNames?: string[];
};

function setup({
  stage,
  column,
  columnSettings,
  display = "table",
  settings,
  aggregationNames = [],
}: SetupOpts) {
  const baseQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID }, ...stage }],
  });
  const query = aggregationNames.reduce((query, name, index) => {
    const aggregation = Lib.aggregations(query, -1)[index];
    return Lib.replaceClause(
      query,
      -1,
      aggregation,
      Lib.withExpressionName(aggregation, name),
    );
  }, baseQuery);
  const question = new Question(
    createMockCard({
      display,
      dataset_query: Lib.toJsQuery(query),
      visualization_settings: {
        ...settings,
        column_settings: { [getColumnKey(column)]: columnSettings },
      },
    }),
    createMockMetadata({ databases: [createSampleDatabase()] }),
  );
  const rename = getColumnTitleRename(question, column);
  return { question, rename, nextQuestion: rename?.question ?? question };
}

const createExpressionColumn = (
  name: string,
  opts: Partial<DatasetColumn> = {},
) =>
  createMockColumn({
    id: undefined,
    table_id: undefined,
    name,
    display_name: name,
    source: "fields",
    field_ref: ["expression", name],
    ...opts,
  });

const createAggregationColumn = (name: string, index: number) =>
  createMockColumn({
    name,
    display_name: name,
    source: "aggregation",
    field_ref: ["aggregation", index],
  });

const getExpressionNames = (question: Question) =>
  Lib.expressions(question.query(), -1).map(
    (clause) => Lib.displayInfo(question.query(), -1, clause).displayName,
  );

const getAggregationNames = (question: Question) =>
  Lib.aggregations(question.query(), -1).map(
    (clause) => Lib.displayInfo(question.query(), -1, clause).displayName,
  );

/** The settings that `updateQuestion` stores for a change that keeps the column positions. */
const getSyncedSettings = (question: Question, nextQuestion: Question) =>
  syncVizSettingsWithQuery(
    nextQuestion.settings(),
    nextQuestion.query(),
    question.query(),
    { isInPlaceColumnChange: true },
  );

describe("getColumnTitleRename", () => {
  it("gives a custom column its title as the name and keeps its other column settings", () => {
    const { question, rename, nextQuestion } = setup({
      stage: { expressions: [{ name: "Bigger", value: TOTAL_PLUS_ONE }] },
      column: createExpressionColumn("Bigger"),
      columnSettings: { column_title: " Total plus one ", prefix: "£" },
    });

    expect(getExpressionNames(nextQuestion)).toEqual(["Total plus one"]);
    expect(rename?.renamedFormula).toEqual({
      name: "Bigger",
      nextName: "Total plus one",
    });
    expect(getSyncedSettings(question, nextQuestion).column_settings).toEqual({
      [getColumnKey({ name: "Total plus one" })]: { prefix: "£" },
    });
  });

  it("keeps the title as a display setting when another column has that name", () => {
    const { rename } = setup({
      stage: { expressions: [{ name: "Bigger", value: TOTAL_PLUS_ONE }] },
      column: createExpressionColumn("Bigger"),
      columnSettings: { column_title: "Total" },
    });

    expect(rename).toBeUndefined();
  });

  it.each([
    { title: "total", reason: "a table column has it in another letter case" },
    { title: "N".repeat(61), reason: "it has more than 60 bytes" },
    { title: "€".repeat(21), reason: "its characters take more than 60 bytes" },
  ])("keeps the title as a display setting when $reason", ({ title }) => {
    const { rename } = setup({
      stage: { expressions: [{ name: "Bigger", value: TOTAL_PLUS_ONE }] },
      column: createExpressionColumn("Bigger"),
      columnSettings: { column_title: title },
    });

    expect(rename).toBeUndefined();
  });

  it("renames a custom column to its own name in another letter case", () => {
    const { nextQuestion } = setup({
      stage: { expressions: [{ name: "Bigger", value: TOTAL_PLUS_ONE }] },
      column: createExpressionColumn("Bigger"),
      columnSettings: { column_title: "bigger" },
    });

    expect(getExpressionNames(nextQuestion)).toEqual(["bigger"]);
  });

  it("does not rename a custom column to a blank title", () => {
    const { rename } = setup({
      stage: { expressions: [{ name: "Bigger", value: TOTAL_PLUS_ONE }] },
      column: createExpressionColumn("Bigger"),
      columnSettings: { column_title: "  " },
    });

    expect(rename).toBeUndefined();
  });

  it("keeps the title of a Group by formula as a display setting when a summary value has that name", () => {
    const { rename } = setup({
      stage: {
        expressions: [{ name: "Bigger", value: TOTAL_PLUS_ONE }],
        aggregations: [{ type: "operator", operator: "count" }],
        breakouts: [{ type: "column", name: "Bigger" }],
      },
      column: createExpressionColumn("Bigger", { source: "breakout" }),
      columnSettings: { column_title: "Count" },
    });

    expect(rename).toBeUndefined();
  });

  it("keeps the title of a column that is not a formula as a display setting", () => {
    const { rename } = setup({
      stage: { aggregations: [{ type: "operator", operator: "count" }] },
      column: createAggregationColumn("count", 0),
      columnSettings: { column_title: "Orders" },
    });

    expect(rename).toBeUndefined();
  });

  describe("Group by formula with a unit", () => {
    const stage: SetupOpts["stage"] = {
      expressions: [{ name: "Shifted", value: SHIFTED_DATE }],
      aggregations: [{ type: "operator", operator: "count" }],
      breakouts: [{ type: "column", name: "Shifted", unit: "month" }],
    };
    const column = createExpressionColumn("Shifted", {
      display_name: "Shifted: Month",
      source: "breakout",
      unit: "month",
      field_ref: ["expression", "Shifted", { "temporal-unit": "month" }],
    });

    it("renames the formula and keeps the title, because the header also shows the unit", () => {
      const { question, nextQuestion } = setup({
        stage,
        column,
        columnSettings: { column_title: "Signup month" },
      });

      expect(getExpressionNames(nextQuestion)).toEqual(["Signup month"]);
      expect(getSyncedSettings(question, nextQuestion).column_settings).toEqual(
        {
          [getColumnKey({ name: "Signup month" })]: {
            column_title: "Signup month",
          },
        },
      );
    });

    it("does not rename the formula to the header text that the column already shows", () => {
      const { rename } = setup({
        stage,
        column,
        columnSettings: { column_title: "Shifted: Month" },
      });

      expect(rename).toBeUndefined();
    });
  });

  describe("Summarize by formula", () => {
    const stage: SetupOpts["stage"] = {
      aggregations: [
        {
          type: "operator",
          operator: "avg",
          args: [{ type: "column", name: "TOTAL" }],
        },
        { type: "operator", operator: "count" },
      ],
      breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
    };
    const column = createAggregationColumn("Avg total", 0);

    it("gives the formula its title as the name", () => {
      const { rename, nextQuestion } = setup({
        stage,
        aggregationNames: ["Avg total"],
        column,
        columnSettings: { column_title: "Average ticket" },
      });

      expect(getAggregationNames(nextQuestion)).toEqual([
        "Average ticket",
        "Count",
      ]);
      expect(rename?.renamedFormula).toBeUndefined();
    });

    it("keeps the title as a display setting when a column already has that name", () => {
      const { rename } = setup({
        stage,
        aggregationNames: ["Avg total"],
        column,
        columnSettings: { column_title: "Count" },
      });

      expect(rename).toBeUndefined();
    });

    it("keeps the renamed formula in its place in the pivot table", () => {
      const { question, nextQuestion } = setup({
        stage,
        aggregationNames: ["Avg total"],
        column,
        columnSettings: { column_title: "Average ticket" },
        display: "pivot",
        settings: {
          "pivot_table.column_split": {
            rows: ["CREATED_AT"],
            columns: [],
            values: ["Avg total", "count"],
          },
        },
      });

      expect(
        getSyncedSettings(question, nextQuestion)["pivot_table.column_split"],
      ).toEqual({
        rows: ["CREATED_AT"],
        columns: [],
        values: ["Average ticket", "count"],
      });
    });
  });

  it("keeps a renamed Group by formula in the columns of the pivot table", () => {
    const { question, nextQuestion } = setup({
      stage: {
        expressions: [{ name: "Bigger", value: TOTAL_PLUS_ONE }],
        aggregations: [{ type: "operator", operator: "count" }],
        breakouts: [
          { type: "column", name: "CREATED_AT", unit: "month" },
          { type: "column", name: "Bigger" },
        ],
      },
      column: createExpressionColumn("Bigger", { source: "breakout" }),
      columnSettings: { column_title: "Total plus one" },
      display: "pivot",
      settings: {
        "pivot_table.column_split": {
          rows: ["CREATED_AT"],
          columns: ["Bigger"],
          values: ["count"],
        },
      },
    });

    expect(
      getSyncedSettings(question, nextQuestion)["pivot_table.column_split"],
    ).toEqual({
      rows: ["CREATED_AT"],
      columns: ["Total plus one"],
      values: ["count"],
    });
  });
});
