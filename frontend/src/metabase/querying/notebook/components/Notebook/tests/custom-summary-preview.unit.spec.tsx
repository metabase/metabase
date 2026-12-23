import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import {
  setupAdhocQueryEndpoint,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import type { ExpressionPartsPrinter } from "metabase/querying/expressions";
import * as formatterModule from "metabase/querying/expressions/formatter/formatter";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  Dataset,
  DatasetColumn,
  DatasetQuery,
  RowValues,
  TestAggregationSpec,
  TestBreakoutSpec,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { isObject } from "metabase-types/guards";

import { Notebook } from "../Notebook";

import {
  getSummarizeStep,
  openClause,
  openNewClause,
  run,
  typeFormula,
} from "./custom-filter-and-summary-setup";

registerVisualizations();

const AVERAGE_ORDER: TestAggregationSpec = {
  type: "operator",
  operator: "/",
  args: [
    {
      type: "operator",
      operator: "sum",
      args: [{ type: "column", name: "TOTAL" }],
    },
    { type: "operator", operator: "count" },
  ],
};

const COUNT: TestAggregationSpec = { type: "operator", operator: "count" };

const BY_MONTH: TestBreakoutSpec = {
  type: "column",
  name: "CREATED_AT",
  unit: "month",
};

function createOrdersQuery(aggregations: TestAggregationSpec[]) {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        aggregations,
        breakouts: [BY_MONTH],
      },
    ],
  });
}

function isDatasetQuery(value: unknown): value is DatasetQuery {
  return isObject(value) && "database" in value;
}

function getPreviewQueries() {
  return fetchMock.callHistory
    .calls("path:/api/dataset")
    .map((call): unknown => JSON.parse(String(call.options.body)))
    .filter(isDatasetQuery)
    .map((datasetQuery) => Lib.fromJsQuery(SAMPLE_PROVIDER, datasetQuery));
}

/**
 * The result of a summarized stage: a row per month with the groupings, then the
 * aggregations in query order. Aggregation `i` of row `r` is `(i + 1) * 100 + r`.
 */
function createSummaryDataset(datasetQuery: DatasetQuery, rowCount: number) {
  const query = Lib.fromJsQuery(SAMPLE_PROVIDER, datasetQuery);
  const breakoutCols = Lib.breakouts(query, 0).map((breakout) => {
    const bucket = checkNotNull(Lib.temporalBucket(breakout));
    const { shortName: unit, displayName: unitName } = Lib.displayInfo(
      query,
      0,
      bucket,
    );
    return createMockColumn({
      id: ORDERS.CREATED_AT,
      name: "CREATED_AT",
      display_name: `Created At: ${unitName}`,
      base_type: "type/DateTime",
      unit,
      field_ref: ["field", ORDERS.CREATED_AT, { "temporal-unit": unit }],
      source: "breakout",
    });
  });
  const aggregationCols = Lib.aggregations(query, 0).map((aggregation, index) =>
    createMockColumn({
      name: `aggregation_${index}`,
      display_name: Lib.displayInfo(query, 0, aggregation).displayName,
      base_type: "type/Integer",
      field_ref: ["aggregation", index],
      source: "aggregation",
    }),
  );
  const cols: DatasetColumn[] = [...breakoutCols, ...aggregationCols];
  const rows: RowValues[] = Array.from({ length: rowCount }, (_, row) => [
    ...breakoutCols.map(() => `2025-${String(row + 1).padStart(2, "0")}-01`),
    ...aggregationCols.map((_, index) => (index + 1) * 100 + row),
  ]);
  return createMockDataset({ data: { cols, rows } });
}

type SetupOpts = {
  query: Lib.Query;
  rowCount?: number;
  getDataset?: (datasetQuery: DatasetQuery) => Dataset;
};

function setup({
  query,
  rowCount = 3,
  getDataset = (datasetQuery) => createSummaryDataset(datasetQuery, rowCount),
}: SetupOpts) {
  const updateQuestion = jest.fn<void, [Question]>();
  let setHostQuestion: (
    update: (question: Question) => Question,
  ) => void = () => undefined;
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint(({ options }) => {
    const body: unknown = JSON.parse(String(options.body));
    return isDatasetQuery(body) ? getDataset(body) : createMockDataset();
  });
  // the grid renders only the rows that fit its viewport
  mockGetBoundingClientRect({ height: 1000 });

  function StatefulNotebook() {
    const [question, setQuestion] = useState(() =>
      new Question(createMockCard(), SAMPLE_METADATA).setQuery(query),
    );
    setHostQuestion = setQuestion;
    return (
      <Notebook
        question={question}
        reportTimezone="UTC"
        isDirty={false}
        isRunnable={false}
        isResultDirty={false}
        hasVisualizeButton={false}
        runQuestionQuery={async () => undefined}
        updateQuestion={async (question) => {
          updateQuestion(question);
          setQuestion(question);
        }}
      />
    );
  }

  renderWithProviders(<StatefulNotebook />);

  /** Changes the query from outside the notebook, as another view of the question can. */
  function changeHostQuery(change: (query: Lib.Query) => Lib.Query) {
    act(() =>
      setHostQuestion((question) =>
        question.setQuery(change(question.query())),
      ),
    );
  }

  return { updateQuestion, changeHostQuery };
}

function withWeeklyGrouping(query: Lib.Query) {
  const [breakout] = Lib.breakouts(query, 0);
  const column = checkNotNull(Lib.breakoutColumn(query, 0, breakout));
  const week = checkNotNull(
    Lib.availableTemporalBuckets(query, 0, column).find(
      (bucket) => Lib.displayInfo(query, 0, bucket).shortName === "week",
    ),
  );
  return Lib.replaceClause(
    query,
    0,
    breakout,
    Lib.withTemporalBucket(column, week),
  );
}

async function openStepPreview() {
  await userEvent.click(
    within(getSummarizeStep()).getByTestId("step-preview-button"),
  );
}

async function getPreviewHeaders() {
  const table = await screen.findByRole("grid", { name: "Preview" });
  return within(table)
    .getAllByTestId("header-cell")
    .map((cell) => cell.textContent);
}

function getPreviewRows() {
  const table = screen.getByTestId("custom-column-preview-table");
  return within(table)
    .getAllByRole("row")
    .slice(1)
    .map((row) =>
      within(row)
        .getAllByTestId("cell-data")
        .map((cell) => cell.textContent),
    );
}

describe("Notebook > custom summary preview", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("should preview a Run with the groupings, the aggregations inside the summary and the summary, for at most 10 groups", async () => {
    const { updateQuestion } = setup({
      query: createOrdersQuery([AVERAGE_ORDER]),
      rowCount: 10,
    });

    const input = await openClause(getSummarizeStep(), "Sum of Total ÷ Count");
    await typeFormula(input, "Sum([Subtotal] * 1.5) / Count()");
    await run();

    expect(await getPreviewHeaders()).toEqual([
      "Created At: Month",
      "Sum([Subtotal] * 1.5)",
      "Count()",
      "Sum of (Subtotal × 1.5) ÷ Count",
    ]);
    const rows = getPreviewRows();
    expect(rows).toHaveLength(10);
    // the summary is aggregation 0 of the query, and the sum and the count follow it
    expect(rows[0]).toEqual(["January 2025", "200", "300", "100"]);

    const [previewQuery] = getPreviewQueries();
    expect(Lib.currentLimit(previewQuery, 0)).toBe(10);
    expect(Lib.breakouts(previewQuery, 0)).toHaveLength(1);
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("should open the preview of a summary step with its groupings before plain summaries, with one request", async () => {
    setup({ query: createOrdersQuery([COUNT]) });

    await openStepPreview();

    expect(await getPreviewHeaders()).toEqual(["Created At: Month", "Count"]);
    expect(getPreviewRows()).toEqual([
      ["January 2025", "100"],
      ["February 2025", "101"],
      ["March 2025", "102"],
    ]);
    expect(getPreviewQueries()).toHaveLength(1);
  });

  it("should show the remapped values of a grouping", async () => {
    setup({
      query: Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [COUNT],
            breakouts: [{ type: "column", name: "PRODUCT_ID" }],
          },
        ],
      }),
      getDataset: () =>
        createMockDataset({
          data: {
            cols: [
              createMockColumn({
                id: ORDERS.PRODUCT_ID,
                name: "PRODUCT_ID",
                display_name: "Product ID",
                base_type: "type/Integer",
                semantic_type: "type/FK",
                field_ref: ["field", ORDERS.PRODUCT_ID, null],
                source: "breakout",
                remapped_to: "TITLE",
              }),
              createMockColumn({
                name: "count",
                display_name: "Count",
                base_type: "type/Integer",
                field_ref: ["aggregation", 0],
                source: "aggregation",
              }),
              createMockColumn({
                name: "TITLE",
                display_name: "Product → Title",
                base_type: "type/Text",
                field_ref: ["field", "TITLE", { "base-type": "type/Text" }],
                remapped_from: "PRODUCT_ID",
              }),
            ],
            rows: [[12, 31, "Blue widget"]],
          },
        }),
    });

    await openStepPreview();

    expect(await getPreviewHeaders()).toEqual(["Product → Title", "Count"]);
    expect(getPreviewRows()).toEqual([["Blue widget", "31"]]);
  });

  it("should dim the rows when the grouping changes, and load the new grouping on Refresh", async () => {
    const { changeHostQuery } = setup({
      query: createOrdersQuery([AVERAGE_ORDER]),
    });

    await openStepPreview();
    expect(await getPreviewHeaders()).toEqual([
      "Created At: Month",
      "Sum([Total])",
      "Count()",
      "Sum of Total ÷ Count",
    ]);

    changeHostQuery(withWeeklyGrouping);
    expect(
      await screen.findByTestId("custom-column-preview-outdated"),
    ).toBeInTheDocument();
    expect(getPreviewQueries()).toHaveLength(1);

    await userEvent.click(
      within(screen.getByTestId("custom-column-preview")).getByRole("button", {
        name: "Refresh",
      }),
    );

    await waitFor(() =>
      expect(
        screen.queryByTestId("custom-column-preview-outdated"),
      ).not.toBeInTheDocument(),
    );
    expect(await getPreviewHeaders()).toEqual([
      "Created At: Week",
      "Sum([Total])",
      "Count()",
      "Sum of Total ÷ Count",
    ]);
    const lastQuery = checkNotNull(getPreviewQueries().at(-1));
    const [breakout] = Lib.breakouts(lastQuery, 0);
    const bucket = Lib.temporalBucket(breakout);
    expect(bucket && Lib.displayInfo(lastQuery, 0, bucket).shortName).toBe(
      "week",
    );
  });

  it("should run the draft again on Refresh when the grouping changes before Done", async () => {
    const { changeHostQuery } = setup({
      query: createOrdersQuery([AVERAGE_ORDER]),
    });

    const input = await openClause(getSummarizeStep(), "Sum of Total ÷ Count");
    await typeFormula(input, "Sum([Subtotal]) / Count()");
    await run();
    expect(await getPreviewHeaders()).toContain("Sum of Subtotal ÷ Count");

    changeHostQuery(withWeeklyGrouping);
    await userEvent.click(
      await within(screen.getByTestId("custom-column-preview")).findByRole(
        "button",
        { name: "Refresh" },
      ),
    );

    await waitFor(async () =>
      expect(await getPreviewHeaders()).toEqual([
        "Created At: Week",
        "Sum([Subtotal])",
        "Count()",
        "Sum of Subtotal ÷ Count",
      ]),
    );
  });

  it("should dim the rows when a new summary is renamed after a Run, show the new name on Refresh, and apply the name with the grouping on Done", async () => {
    const { updateQuestion } = setup({ query: createOrdersQuery([COUNT]) });

    const input = await openNewClause(getSummarizeStep());
    await typeFormula(input, "Sum([Subtotal]) / Count()");
    await run();
    expect(await getPreviewHeaders()).toContain("Sum of Subtotal ÷ Count");

    const pill = within(getSummarizeStep()).getByRole("group", {
      name: "New summary",
    });
    act(() => pill.focus());
    await userEvent.keyboard("{F2}");
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename New summary" }),
      "Revenue{Enter}",
    );

    expect(
      await screen.findByTestId("custom-column-preview-outdated"),
    ).toBeInTheDocument();
    expect(getPreviewQueries()).toHaveLength(1);

    await userEvent.click(
      within(screen.getByTestId("custom-column-preview")).getByRole("button", {
        name: "Refresh",
      }),
    );
    await waitFor(() =>
      expect(
        screen.queryByTestId("custom-column-preview-outdated"),
      ).not.toBeInTheDocument(),
    );
    expect(await getPreviewHeaders()).toContain("Revenue");
    expect(getPreviewQueries()).toHaveLength(2);

    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    await waitFor(() => expect(updateQuestion).toHaveBeenCalledTimes(1));
    const [question] = checkNotNull(updateQuestion.mock.lastCall);
    const updatedQuery = question.query();
    expect(
      Lib.aggregations(updatedQuery, 0).map(
        (aggregation) =>
          Lib.displayInfo(updatedQuery, 0, aggregation).displayName,
      ),
    ).toEqual(["Count", "Revenue"]);
    expect(
      Lib.breakouts(updatedQuery, 0).map(
        (breakout) => Lib.displayInfo(updatedQuery, 0, breakout).displayName,
      ),
    ).toEqual(["Created At: Month"]);
  });

  it("should send one request once the formula printer loads, and none after the preview closes while it loads", async () => {
    const realLoadPrinter = formatterModule.loadExpressionPartsPrinter;
    const printers = [
      defer<ExpressionPartsPrinter>(),
      defer<ExpressionPartsPrinter>(),
    ];
    jest
      .spyOn(formatterModule, "loadExpressionPartsPrinter")
      .mockReturnValueOnce(printers[0].promise)
      .mockReturnValueOnce(printers[1].promise);
    setup({ query: createOrdersQuery([AVERAGE_ORDER]) });

    await openStepPreview();
    await userEvent.click(
      within(screen.getByTestId("preview-root")).getByLabelText("close icon"),
    );
    await act(async () => printers[0].resolve(await realLoadPrinter()));
    expect(screen.queryByTestId("preview-root")).not.toBeInTheDocument();

    await openStepPreview();
    expect(screen.getByTestId("custom-column-preview")).toBeInTheDocument();
    await act(async () => printers[1].resolve(await realLoadPrinter()));
    expect(await getPreviewHeaders()).toHaveLength(4);
    expect(getPreviewQueries()).toHaveLength(1);
  });

  it("should show the standard preview of a summary step when the formula printer fails to load", async () => {
    jest
      .spyOn(formatterModule, "loadExpressionPartsPrinter")
      .mockRejectedValue(new Error("Chunk load failed"));
    setup({ query: createOrdersQuery([AVERAGE_ORDER]) });

    await openStepPreview();

    await waitFor(() => expect(getPreviewQueries()).toHaveLength(1));
    expect(
      screen.queryByTestId("custom-column-preview"),
    ).not.toBeInTheDocument();
    const [previewQuery] = getPreviewQueries();
    expect(Lib.aggregations(previewQuery, 0)).toHaveLength(1);
  });
});
