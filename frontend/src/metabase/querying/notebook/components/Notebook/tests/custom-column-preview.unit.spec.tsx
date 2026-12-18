import { QueryStatus } from "@reduxjs/toolkit/query";
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import { createMockMetadata } from "__support__/metadata";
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
import { Api } from "metabase/api";
import { type Deferred, defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import {
  SAMPLE_METADATA,
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  Database,
  Dataset,
  DatasetColumn,
  DatasetQuery,
  RowValues,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockField,
  createMockTable,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { isObject } from "metabase-types/guards";

import * as columnPreviewDataModule from "../../NotebookStep/NotebookStepPreview/CustomColumnPreview/column-preview-data";
import { Notebook } from "../Notebook";

registerVisualizations();

function createOrdersQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: [
          {
            name: "Tax plus one",
            value: {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "TAX" },
                { type: "literal", value: 1 },
              ],
            },
          },
          {
            name: "Double subtotal",
            value: {
              type: "operator",
              operator: "*",
              args: [
                { type: "column", name: "SUBTOTAL" },
                { type: "literal", value: 2 },
              ],
            },
          },
        ],
      },
    ],
  });
}

function createSummarizedOrdersQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        filters: [
          {
            type: "operator",
            operator: ">",
            args: [
              { type: "column", name: "TOTAL" },
              { type: "literal", value: 100 },
            ],
          },
        ],
        aggregations: [{ type: "operator", operator: "count", args: [] }],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
      {
        expressions: [
          {
            name: "Double count",
            value: {
              type: "operator",
              operator: "*",
              args: [
                { type: "column", name: "count" },
                { type: "literal", value: 2 },
              ],
            },
          },
          {
            name: "Double count plus one",
            value: {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "Double count" },
                { type: "literal", value: 1 },
              ],
            },
          },
        ],
      },
    ],
  });
}

const ORDER_LINES_ID = 100;
const ORDER_LINES = { ORDER_ID: 1001, LINE: 1002, PRICE: 1003 };

function createOrderLinesDatabase() {
  const createField = (field: {
    id: number;
    name: string;
    displayName: string;
    position: number;
    semanticType: string | null;
  }) =>
    createMockField({
      id: field.id,
      table_id: ORDER_LINES_ID,
      name: field.name,
      display_name: field.displayName,
      position: field.position,
      base_type: "type/Integer",
      effective_type: "type/Integer",
      semantic_type: field.semanticType,
    });
  return createSampleDatabase({
    tables: [
      createMockTable({
        id: ORDER_LINES_ID,
        db_id: SAMPLE_DB_ID,
        name: "ORDER_LINES",
        display_name: "Order lines",
        fields: [
          createField({
            id: ORDER_LINES.ORDER_ID,
            name: "ORDER_ID",
            displayName: "Order ID",
            position: 0,
            semanticType: "type/PK",
          }),
          createField({
            id: ORDER_LINES.LINE,
            name: "LINE",
            displayName: "Line",
            position: 1,
            semanticType: "type/PK",
          }),
          createField({
            id: ORDER_LINES.PRICE,
            name: "PRICE",
            displayName: "Price",
            position: 2,
            semanticType: null,
          }),
        ],
      }),
    ],
  });
}

function createFieldColumn(id: number, name: string, displayName: string) {
  return createMockColumn({
    id,
    name,
    display_name: displayName,
    base_type: "type/Float",
    field_ref: ["field", id, null],
    source: "fields",
  });
}

function createExpressionColumn(name: string) {
  return createMockColumn({
    name,
    display_name: name,
    base_type: "type/Float",
    field_ref: ["expression", name],
    source: "fields",
  });
}

function createDataset(cols: DatasetColumn[], rows: RowValues[]) {
  return createMockDataset({ data: { cols, rows } });
}

type SetupOpts = {
  query: Lib.Query;
  getDataset: () => Dataset | Promise<Dataset>;
  database?: Database;
  metadata?: Lib.JsMetadata;
};

function setup({
  query,
  getDataset,
  database = createSampleDatabase(),
  metadata = SAMPLE_METADATA,
}: SetupOpts) {
  const updateQuestion = jest.fn<void, [Question]>();
  setupDatabasesEndpoints([database]);
  setupAdhocQueryEndpoint(() => getDataset());
  // the grid renders only the rows that fit its viewport
  mockGetBoundingClientRect({ height: 1000 });

  function StatefulNotebook() {
    const [question, setQuestion] = useState(() =>
      new Question(createMockCard(), metadata).setQuery(query),
    );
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

  const { store } = renderWithProviders(<StatefulNotebook />);

  /** Waits until the app has handled every answered request, as a late response needs. */
  async function waitForSettledRequests() {
    const hasPendingQuery = () =>
      Object.values(store.getState()[Api.reducerPath].queries).some(
        (query) => query?.status === QueryStatus.pending,
      );
    await waitFor(() => expect(hasPendingQuery()).toBe(false));
  }

  return { updateQuestion, waitForSettledRequests };
}

function isDatasetQuery(value: unknown): value is DatasetQuery {
  return isObject(value) && "database" in value;
}

function getPreviewQueries(provider = SAMPLE_PROVIDER) {
  return fetchMock.callHistory
    .calls("path:/api/dataset")
    .map((call): unknown => JSON.parse(String(call.options.body)))
    .filter(isDatasetQuery)
    .map((datasetQuery) => Lib.fromJsQuery(provider, datasetQuery));
}

function getReturnedColumnNames(query: Lib.Query, stageIndex: number) {
  return Lib.returnedColumns(query, stageIndex).map(
    (column) => Lib.displayInfo(query, stageIndex, column).displayName,
  );
}

async function getPreviewHeaders() {
  const table = await screen.findByRole("grid", { name: "Preview" });
  return within(table)
    .getAllByTestId("header-cell")
    .map((cell) => cell.textContent);
}

function getPreviewBodyRows() {
  const table = screen.getByTestId("custom-column-preview-table");
  return within(table).getAllByRole("row").slice(1);
}

describe("Notebook > custom column preview", () => {
  it("should preview a Run with the primary key, the inputs and the calculated columns, and show 10 of the candidate rows", async () => {
    const candidateRows = Array.from({ length: 25 }, (_, index) => [
      index + 1,
      index,
      index + 1,
      (index + 1) * 2,
    ]);
    const { updateQuestion } = setup({
      query: createOrdersQuery(),
      getDataset: () =>
        createDataset(
          [
            createFieldColumn(ORDERS.ID, "ID", "ID"),
            createFieldColumn(ORDERS.TAX, "TAX", "Tax"),
            createExpressionColumn("Tax plus one"),
            createExpressionColumn("Double subtotal"),
          ],
          candidateRows,
        ),
    });

    await userEvent.click(screen.getByText("Double subtotal"));
    const input = await screen.findByTestId("custom-expression-query-editor");
    await userEvent.clear(input);
    await userEvent.click(input);
    await userEvent.paste("[Tax plus one] * 2");
    await userEvent.click(screen.getByRole("button", { name: "Run" }));

    expect(await getPreviewHeaders()).toEqual([
      "ID",
      "Tax",
      "Tax plus one",
      "Double subtotal",
    ]);
    expect(getPreviewBodyRows()).toHaveLength(10);
    const [previewQuery] = getPreviewQueries();
    expect(getReturnedColumnNames(previewQuery, 0)).toEqual([
      "ID",
      "Tax",
      "Tax plus one",
      "Double subtotal",
    ]);
    expect(Lib.currentLimit(previewQuery, 0)).toBe(200);
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("should preview a custom column that reads another one after a filter in an earlier stage", async () => {
    setup({
      query: createSummarizedOrdersQuery(),
      getDataset: () =>
        createDataset(
          [
            createMockColumn({
              name: "count",
              display_name: "Count",
              base_type: "type/Integer",
              field_ref: ["field", "count", { "base-type": "type/Integer" }],
              source: "fields",
            }),
            createExpressionColumn("Double count"),
            createExpressionColumn("Double count plus one"),
          ],
          [[5, 10, 11]],
        ),
    });

    await userEvent.click(
      within(await screen.findByTestId("step-expression-1-0")).getByTestId(
        "step-preview-button",
      ),
    );

    expect(await getPreviewHeaders()).toEqual([
      "Count",
      "Double count",
      "Double count plus one",
    ]);
    await waitFor(() => expect(getPreviewQueries()).toHaveLength(1));
    const [previewQuery] = getPreviewQueries();
    expect(Lib.filters(previewQuery, 0)).toHaveLength(1);
    expect(getReturnedColumnNames(previewQuery, 1)).toEqual([
      "Count",
      "Double count",
      "Double count plus one",
    ]);
    expect(Lib.currentLimit(previewQuery, 1)).toBe(200);
  });

  it("should project and show every column of a composite primary key before the inputs", async () => {
    const database = createOrderLinesDatabase();
    const metadata = createMockMetadata({ databases: [database] });
    const provider = createMetadataProvider({ metadata });
    const query = Lib.createTestQuery(provider, {
      stages: [
        {
          source: { type: "table", id: ORDER_LINES_ID },
          expressions: [
            {
              name: "Plus one",
              value: {
                type: "operator",
                operator: "+",
                args: [
                  { type: "column", name: "PRICE" },
                  { type: "literal", value: 1 },
                ],
              },
            },
            {
              name: "Price per line",
              value: {
                type: "operator",
                operator: "/",
                args: [
                  { type: "column", name: "PRICE" },
                  { type: "column", name: "LINE" },
                ],
              },
            },
          ],
        },
      ],
    });
    setup({
      query,
      database,
      metadata,
      getDataset: () =>
        createDataset(
          [
            createExpressionColumn("Plus one"),
            createFieldColumn(ORDER_LINES.PRICE, "PRICE", "Price"),
            createExpressionColumn("Price per line"),
            createFieldColumn(ORDER_LINES.LINE, "LINE", "Line"),
            createFieldColumn(ORDER_LINES.ORDER_ID, "ORDER_ID", "Order ID"),
          ],
          [
            [11, 10, 10, 1, 1],
            [11, 10, 5, 2, 1],
          ],
        ),
    });

    await userEvent.click(
      within(await screen.findByTestId("step-expression-0-0")).getByTestId(
        "step-preview-button",
      ),
    );

    expect(await getPreviewHeaders()).toEqual([
      "Order ID",
      "Line",
      "Price",
      "Plus one",
      "Price per line",
    ]);
    expect(
      getPreviewBodyRows().map((row) =>
        within(row)
          .getAllByTestId("cell-data")
          .map((cell) => cell.textContent),
      ),
    ).toEqual([
      ["1", "1", "10", "11", "10"],
      ["1", "2", "10", "11", "5"],
    ]);
    await waitFor(() => expect(getPreviewQueries(provider)).toHaveLength(1));
    const [previewQuery] = getPreviewQueries(provider);
    expect(getReturnedColumnNames(previewQuery, 0)).toEqual([
      "Order ID",
      "Line",
      "Price",
      "Plus one",
      "Price per line",
    ]);
  });

  it("should show the error of a preview query that the user can't run", async () => {
    setup({
      query: createOrdersQuery(),
      getDataset: () =>
        createMockDataset({
          error: "You do not have permissions to run this query.",
        }),
    });

    await userEvent.click(
      within(screen.getByTestId("step-expression-0-0")).getByTestId(
        "step-preview-button",
      ),
    );

    expect(
      await within(
        await screen.findByTestId("custom-column-preview"),
      ).findByText("You do not have permissions to run this query."),
    ).toBeInTheDocument();
  });

  it("should show No results when the preview query returns no rows", async () => {
    setup({
      query: createOrdersQuery(),
      getDataset: () =>
        createDataset(
          [
            createFieldColumn(ORDERS.ID, "ID", "ID"),
            createExpressionColumn("Tax plus one"),
            createExpressionColumn("Double subtotal"),
          ],
          [],
        ),
    });

    await userEvent.click(
      within(screen.getByTestId("step-expression-0-0")).getByTestId(
        "step-preview-button",
      ),
    );

    expect(
      await within(
        await screen.findByTestId("custom-column-preview"),
      ).findByText("No results"),
    ).toBeInTheDocument();
  });

  it("should show an error and keep the editor usable when the result has no column for a custom column", async () => {
    setup({
      query: createOrdersQuery(),
      getDataset: () =>
        createDataset(
          [
            createMockColumn({
              name: "count",
              display_name: "Count",
              field_ref: ["aggregation", 0],
              source: "aggregation",
            }),
          ],
          [[5]],
        ),
    });

    await userEvent.click(screen.getByText("Double subtotal"));
    await userEvent.click(await getFormulaInput());
    await userEvent.keyboard("{Control>}{Enter}{/Control}");

    expect(
      await within(
        await screen.findByTestId("custom-column-preview"),
      ).findByText("Could not fetch preview"),
    ).toBeInTheDocument();
    expect(
      within(screen.getByTestId("custom-column-preview")).queryByRole(
        "button",
        { name: "Refresh" },
      ),
    ).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Done" })).toBeEnabled();
    expect(screen.getByTestId("step-expression-0-0")).toBeInTheDocument();
  });
});

const ORDERS_PREVIEW_COLUMNS = [
  createFieldColumn(ORDERS.ID, "ID", "ID"),
  createFieldColumn(ORDERS.TAX, "TAX", "Tax"),
  createExpressionColumn("Tax plus one"),
  createExpressionColumn("Double subtotal"),
];

function createOrdersPreviewDataset(
  firstId: number,
  cols = ORDERS_PREVIEW_COLUMNS,
) {
  return createDataset(
    cols,
    [0, 1, 2].map((index) => [
      firstId + index,
      ...cols.slice(1).map((_, colIndex) => index * (colIndex + 1)),
    ]),
  );
}

/** Answers preview requests one by one, when the test decides. */
function createPreviewResponses() {
  const responses: Deferred<Dataset>[] = [];
  return {
    getDataset: () => {
      const response = defer<Dataset>();
      responses.push(response);
      return response.promise;
    },
    getCount: () => responses.length,
    respond: async (index: number, dataset: Dataset) => {
      await waitFor(() => expect(responses.length).toBeGreaterThan(index));
      await act(async () => {
        responses[index].resolve(dataset);
        await fetchMock.callHistory.flush(true);
      });
    },
  };
}

function getShownIds() {
  return getPreviewBodyRows().map(
    (row) => within(row).getAllByTestId("cell-data")[0].textContent,
  );
}

async function getFormulaInput() {
  return screen.findByTestId("custom-expression-query-editor");
}

async function runFormula(formula: string) {
  const input = await getFormulaInput();
  await userEvent.clear(input);
  await userEvent.click(input);
  await userEvent.paste(formula);
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
}

async function typeInFormula(text: string) {
  await userEvent.type(await getFormulaInput(), text);
}

function getPreviewStatus() {
  // the grid adds its own drag and drop live region after the preview's status
  const [status] = within(
    screen.getByTestId("custom-column-preview"),
  ).getAllByRole("status");
  return status;
}

function getLastDoubleSubtotalParts() {
  const query = getPreviewQueries().at(-1);
  expect(query).toBeDefined();
  const expression =
    query &&
    Lib.expressions(query, 0).find(
      (clause) =>
        Lib.displayInfo(query, 0, clause).displayName === "Double subtotal",
    );
  expect(expression).toBeDefined();
  return query && expression ? Lib.expressionParts(query, 0, expression) : null;
}

function getRefreshButton() {
  return within(screen.getByTestId("custom-column-preview")).getByRole(
    "button",
    { name: "Refresh" },
  );
}

describe("Notebook > custom column preview > sample", () => {
  it("should show the same rows in the same order when the same result loads again", async () => {
    setup({
      query: createOrdersQuery(),
      getDataset: () =>
        createDataset(
          ORDERS_PREVIEW_COLUMNS,
          Array.from({ length: 40 }, (_, index) => [
            index + 1,
            index,
            index % 4,
            (index % 3) * 2,
          ]),
        ),
    });
    const previewButton = within(
      screen.getByTestId("step-expression-0-0"),
    ).getByTestId("step-preview-button");

    await userEvent.click(previewButton);
    await screen.findByTestId("custom-column-preview-table");
    const firstIds = getShownIds();
    await userEvent.click(
      within(screen.getByTestId("preview-root")).getByLabelText("close icon"),
    );
    await userEvent.click(previewButton);
    await waitFor(() => expect(getPreviewQueries()).toHaveLength(2));
    await screen.findByTestId("custom-column-preview-table");

    expect(firstIds).toHaveLength(10);
    expect(getShownIds()).toEqual(firstIds);
  });
});

describe("Notebook > custom column preview > refresh", () => {
  it("should dim the rows when the draft changes, and run the draft on Refresh", async () => {
    const responses = createPreviewResponses();
    const { updateQuestion } = setup({
      query: createOrdersQuery(),
      getDataset: responses.getDataset,
    });

    await userEvent.click(screen.getByText("Double subtotal"));
    await runFormula("[Tax plus one] * 3");
    await responses.respond(0, createOrdersPreviewDataset(1));
    await screen.findByTestId("custom-column-preview-table");
    expect(
      screen.queryByTestId("custom-column-preview-outdated"),
    ).not.toBeInTheDocument();

    const scrollContainer = screen.getByTestId("table-scroll-container");

    await typeInFormula(" + 1");
    expect(
      await screen.findByTestId("custom-column-preview-outdated"),
    ).toBeInTheDocument();
    expect(getShownIds()).toEqual(["1", "2", "3"]);
    expect(getPreviewStatus()).toHaveTextContent("The preview is out of date");
    // the same scroll container stays and isn't inert, so a wide grid keeps its scroll
    // position and still scrolls
    expect(screen.getByTestId("table-scroll-container")).toBe(scrollContainer);
    expect(scrollContainer).not.toHaveAttribute("inert");
    expect(within(scrollContainer).getByTestId("table-header")).toHaveAttribute(
      "inert",
    );
    expect(within(scrollContainer).getByTestId("table-body")).toHaveAttribute(
      "inert",
    );

    await userEvent.click(getRefreshButton());
    await waitFor(() =>
      expect(
        screen.getByTestId("custom-column-preview-outdated"),
      ).toHaveAttribute("aria-busy", "true"),
    );
    expect(getShownIds()).toEqual(["1", "2", "3"]);
    expect(getPreviewStatus()).toHaveTextContent("Loading…");
    await responses.respond(1, createOrdersPreviewDataset(101));

    await waitFor(() => expect(getShownIds()).toEqual(["101", "102", "103"]));
    expect(screen.getByTestId("table-scroll-container")).not.toBe(
      scrollContainer,
    );
    expect(
      screen.queryByTestId("custom-column-preview-outdated"),
    ).not.toBeInTheDocument();
    expect(getPreviewStatus()).toHaveTextContent("");
    expect(screen.getByTestId("custom-column-preview")).toHaveFocus();
    expect(getLastDoubleSubtotalParts()).toMatchObject({
      operator: "+",
      args: [expect.objectContaining({ operator: "*" }), 1],
    });
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("should keep the last rows dimmed while a run loads, and ignore its response after the draft changes", async () => {
    const responses = createPreviewResponses();
    const { waitForSettledRequests } = setup({
      query: createOrdersQuery(),
      getDataset: responses.getDataset,
    });

    await userEvent.click(screen.getByText("Double subtotal"));
    await runFormula("[Tax plus one] * 3");
    await responses.respond(0, createOrdersPreviewDataset(1));
    await screen.findByTestId("custom-column-preview-table");

    await runFormula("[Tax plus one] * 4");
    await waitFor(() => expect(responses.getCount()).toBe(2));
    expect(
      screen.getByTestId("custom-column-preview-outdated"),
    ).toHaveAttribute("aria-busy", "true");
    expect(getShownIds()).toEqual(["1", "2", "3"]);

    await typeInFormula(" + 1");
    await responses.respond(1, createOrdersPreviewDataset(101));
    await waitForSettledRequests();

    expect(getShownIds()).toEqual(["1", "2", "3"]);
    expect(getRefreshButton()).toBeEnabled();
  });

  it("should keep the preview stale after the formula is deleted, and ignore a pending response", async () => {
    const responses = createPreviewResponses();
    const { waitForSettledRequests } = setup({
      query: createOrdersQuery(),
      getDataset: responses.getDataset,
    });

    await userEvent.click(screen.getByText("Double subtotal"));
    await runFormula("[Tax plus one] * 3");
    await responses.respond(0, createOrdersPreviewDataset(1));
    await screen.findByTestId("custom-column-preview-table");
    await runFormula("[Tax plus one] * 4");
    await userEvent.clear(await getFormulaInput());
    await responses.respond(1, createOrdersPreviewDataset(101));
    await waitForSettledRequests();

    expect(getShownIds()).toEqual(["1", "2", "3"]);
    expect(getRefreshButton()).toBeEnabled();
  });

  it("should show the newest run when an older response arrives last", async () => {
    const responses = createPreviewResponses();
    const { waitForSettledRequests } = setup({
      query: createOrdersQuery(),
      getDataset: responses.getDataset,
    });

    await userEvent.click(screen.getByText("Double subtotal"));
    await runFormula("[Tax plus one] * 3");
    await runFormula("[Tax plus one] * 4");
    await responses.respond(1, createOrdersPreviewDataset(201));
    await waitFor(() => expect(getShownIds()).toEqual(["201", "202", "203"]));
    await responses.respond(0, createOrdersPreviewDataset(101));
    await waitForSettledRequests();

    expect(getShownIds()).toEqual(["201", "202", "203"]);
  });

  it("should show the last Run again when the preview opens after it was hidden", async () => {
    const responses = createPreviewResponses();
    setup({ query: createOrdersQuery(), getDataset: responses.getDataset });

    await userEvent.click(screen.getByText("Double subtotal"));
    await runFormula("[Tax plus one] * 3");
    await responses.respond(0, createOrdersPreviewDataset(1));
    await screen.findByTestId("custom-column-preview-table");
    await userEvent.click(
      within(screen.getByTestId("preview-root")).getByLabelText("close icon"),
    );
    await userEvent.click(
      within(screen.getByTestId("step-expression-0-0")).getByTestId(
        "step-preview-button",
      ),
    );
    await responses.respond(1, createOrdersPreviewDataset(101));

    await waitFor(() => expect(getShownIds()).toEqual(["101", "102", "103"]));
    expect(
      screen.queryByTestId("custom-column-preview-outdated"),
    ).not.toBeInTheDocument();
    expect(getLastDoubleSubtotalParts()).toMatchObject({
      operator: "*",
      args: [expect.anything(), 3],
    });
  });

  it("should keep a hidden preview hidden when the draft is discarded", async () => {
    const responses = createPreviewResponses();
    setup({ query: createOrdersQuery(), getDataset: responses.getDataset });

    await userEvent.click(
      within(screen.getByTestId("step-expression-0-0")).getByTestId(
        "step-preview-button",
      ),
    );
    await responses.respond(0, createOrdersPreviewDataset(1));
    await userEvent.click(
      within(screen.getByRole("group", { name: "Double subtotal" })).getByText(
        "Double subtotal",
      ),
    );
    await runFormula("[Tax plus one] * 3");
    await responses.respond(1, createOrdersPreviewDataset(101));
    await waitFor(() => expect(getShownIds()).toEqual(["101", "102", "103"]));
    await userEvent.click(
      within(screen.getByTestId("preview-root")).getByLabelText("close icon"),
    );
    await userEvent.click(await getFormulaInput());
    await userEvent.keyboard("{Escape}");
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() =>
      expect(
        screen.queryByTestId("custom-expression-query-editor"),
      ).not.toBeInTheDocument(),
    );
    expect(screen.queryByTestId("preview-root")).not.toBeInTheDocument();
  });

  it("should keep a preview that was opened again after a hide open when the draft is discarded", async () => {
    const responses = createPreviewResponses();
    setup({ query: createOrdersQuery(), getDataset: responses.getDataset });
    const getPreviewButton = () =>
      within(screen.getByTestId("step-expression-0-0")).getByTestId(
        "step-preview-button",
      );

    await userEvent.click(getPreviewButton());
    await responses.respond(0, createOrdersPreviewDataset(1));
    await userEvent.click(
      within(screen.getByRole("group", { name: "Double subtotal" })).getByText(
        "Double subtotal",
      ),
    );
    await runFormula("[Tax plus one] * 3");
    await responses.respond(1, createOrdersPreviewDataset(101));
    await waitFor(() => expect(getShownIds()).toEqual(["101", "102", "103"]));
    await userEvent.click(
      within(screen.getByTestId("preview-root")).getByLabelText("close icon"),
    );
    await userEvent.click(getPreviewButton());
    await responses.respond(2, createOrdersPreviewDataset(201));
    await waitFor(() => expect(getShownIds()).toEqual(["201", "202", "203"]));
    await userEvent.click(await getFormulaInput());
    await userEvent.keyboard("{Escape}");
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() =>
      expect(
        screen.queryByTestId("custom-expression-query-editor"),
      ).not.toBeInTheDocument(),
    );
    expect(screen.getByTestId("preview-root")).toBeInTheDocument();
  });

  it("should reuse a pending request when the draft changes back to the same formula", async () => {
    const responses = createPreviewResponses();
    setup({ query: createOrdersQuery(), getDataset: responses.getDataset });

    await userEvent.click(screen.getByText("Double subtotal"));
    await runFormula("[Tax plus one] * 3");
    await waitFor(() => expect(responses.getCount()).toBe(1));
    await typeInFormula(" + 1");
    await screen.findByTestId("custom-column-preview-outdated");
    await typeInFormula("{Backspace}{Backspace}{Backspace}{Backspace}");
    await waitFor(() =>
      expect(
        screen.queryByTestId("custom-column-preview-outdated"),
      ).not.toBeInTheDocument(),
    );
    expect(responses.getCount()).toBe(1);
    await responses.respond(0, createOrdersPreviewDataset(1));

    await waitFor(() => expect(getShownIds()).toEqual(["1", "2", "3"]));
    expect(responses.getCount()).toBe(1);
  });

  it("should keep the draft after a failed run, and retry from the keyboard with the focus kept in the preview", async () => {
    const responses = createPreviewResponses();
    const { updateQuestion } = setup({
      query: createOrdersQuery(),
      getDataset: responses.getDataset,
    });

    await userEvent.click(screen.getByText("Double subtotal"));
    await runFormula("[Tax plus one] * 3");
    await responses.respond(0, createOrdersPreviewDataset(1));
    await screen.findByTestId("custom-column-preview-table");
    await runFormula("[Tax plus one] * 4");
    await responses.respond(
      1,
      createMockDataset({ error: "The query took too long." }),
    );

    expect(
      await within(screen.getByTestId("custom-column-preview")).findByRole(
        "alert",
      ),
    ).toHaveTextContent("The query took too long.");
    expect(await getFormulaInput()).toHaveValue("[Tax plus one] * 4");

    act(() => getRefreshButton().focus());
    await userEvent.keyboard("{Enter}");
    await responses.respond(2, createOrdersPreviewDataset(101));

    await waitFor(() => expect(getShownIds()).toEqual(["101", "102", "103"]));
    expect(screen.getByTestId("custom-column-preview")).toHaveFocus();
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("should dim the rows when the draft column is renamed after a Run, and show the new name on Refresh", async () => {
    const responses = createPreviewResponses();
    const createNewColumnDataset = (name: string, firstId: number) =>
      createOrdersPreviewDataset(firstId, [
        ...ORDERS_PREVIEW_COLUMNS,
        createExpressionColumn(name),
      ]);
    setup({ query: createOrdersQuery(), getDataset: responses.getDataset });

    await userEvent.click(
      screen.getByRole("button", { name: "Add a custom column" }),
    );
    await runFormula("[Tax] * 3");
    await responses.respond(0, createNewColumnDataset("Tax * 3", 1));
    expect(await getPreviewHeaders()).toContain("Tax * 3");

    await userEvent.dblClick(
      within(screen.getByRole("group", { name: "Tax * 3" })).getByText(
        "Tax * 3",
      ),
    );
    const nameInput = screen.getByRole("textbox", { name: "Rename Tax * 3" });
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Triple tax{Enter}");
    expect(
      await screen.findByTestId("custom-column-preview-outdated"),
    ).toBeInTheDocument();

    await userEvent.click(getRefreshButton());
    await responses.respond(1, createNewColumnDataset("Triple tax", 101));

    await waitFor(() => expect(getShownIds()).toEqual(["101", "102", "103"]));
    expect(await getPreviewHeaders()).toContain("Triple tax");
    expect(
      screen.queryByTestId("custom-column-preview-outdated"),
    ).not.toBeInTheDocument();
  });

  it("should dim the rows that a Run opened when its column is renamed, and load the renamed column on Refresh", async () => {
    const responses = createPreviewResponses();
    setup({ query: createOrdersQuery(), getDataset: responses.getDataset });

    await userEvent.click(screen.getByText("Double subtotal"));
    await userEvent.click(await getFormulaInput());
    await userEvent.keyboard("{Control>}{Enter}{/Control}");
    await responses.respond(0, createOrdersPreviewDataset(1));
    expect(await getPreviewHeaders()).toContain("Double subtotal");

    await userEvent.dblClick(
      within(screen.getByRole("group", { name: "Double subtotal" })).getByText(
        "Double subtotal",
      ),
    );
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename Double subtotal" }),
      " v2{Enter}",
    );

    expect(
      await screen.findByTestId("custom-column-preview-outdated"),
    ).toBeInTheDocument();
    expect(getShownIds()).toEqual(["1", "2", "3"]);
    expect(await getPreviewHeaders()).toContain("Double subtotal");

    await userEvent.click(getRefreshButton());
    await responses.respond(
      1,
      createOrdersPreviewDataset(101, [
        createFieldColumn(ORDERS.ID, "ID", "ID"),
        createFieldColumn(ORDERS.TAX, "TAX", "Tax"),
        createExpressionColumn("Tax plus one"),
        createExpressionColumn("Double subtotal v2"),
      ]),
    );

    await waitFor(() => expect(getShownIds()).toEqual(["101", "102", "103"]));
    expect(await getPreviewHeaders()).toContain("Double subtotal v2");
  });

  it("should run an edited draft when the preview button opens the preview", async () => {
    const responses = createPreviewResponses();
    setup({ query: createOrdersQuery(), getDataset: responses.getDataset });

    await userEvent.click(screen.getByText("Double subtotal"));
    const input = await getFormulaInput();
    await userEvent.clear(input);
    await userEvent.click(input);
    await userEvent.paste("50 + 3");
    await userEvent.click(
      within(screen.getByTestId("step-expression-0-0")).getByTestId(
        "step-preview-button",
      ),
    );
    await responses.respond(0, createOrdersPreviewDataset(1));

    await waitFor(() => expect(getShownIds()).toEqual(["1", "2", "3"]));
    expect(
      screen.queryByTestId("custom-column-preview-outdated"),
    ).not.toBeInTheDocument();
    expect(responses.getCount()).toBe(1);
    expect(getLastDoubleSubtotalParts()).toMatchObject({
      operator: "+",
      args: [50, 3],
    });
  });

  it("should dim the rows after a column is renamed, and load the renamed column on Refresh", async () => {
    const responses = createPreviewResponses();
    setup({ query: createOrdersQuery(), getDataset: responses.getDataset });

    await userEvent.click(
      within(screen.getByTestId("step-expression-0-0")).getByTestId(
        "step-preview-button",
      ),
    );
    await responses.respond(0, createOrdersPreviewDataset(1));
    await screen.findByTestId("custom-column-preview-table");

    await userEvent.dblClick(
      within(screen.getByRole("group", { name: "Tax plus one" })).getByText(
        "Tax plus one",
      ),
    );
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename Tax plus one" }),
      " v2{Enter}",
    );

    expect(
      await screen.findByTestId("custom-column-preview-outdated"),
    ).toBeInTheDocument();
    expect(getShownIds()).toEqual(["1", "2", "3"]);
    expect(responses.getCount()).toBe(1);

    await userEvent.click(getRefreshButton());
    await responses.respond(
      1,
      createOrdersPreviewDataset(101, [
        createFieldColumn(ORDERS.ID, "ID", "ID"),
        createFieldColumn(ORDERS.TAX, "TAX", "Tax"),
        createExpressionColumn("Tax plus one v2"),
        createExpressionColumn("Double subtotal"),
      ]),
    );

    await waitFor(() => expect(getShownIds()).toEqual(["101", "102", "103"]));
    expect(await getPreviewHeaders()).toContain("Tax plus one v2");
  });
});

describe("Notebook > step preview > recovery", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("should offer Refresh on a filter preview after an earlier step changes, and load the changed query", async () => {
    const ordersQuery = createOrdersQuery();
    const taxPlusOne = checkNotNull(
      Lib.filterableColumns(ordersQuery, 0).find(
        (column) =>
          Lib.displayInfo(ordersQuery, 0, column).displayName ===
          "Tax plus one",
      ),
    );
    // the filter reads the renamed column, so the rename changes the filter preview
    const query = Lib.filter(
      ordersQuery,
      0,
      Lib.expressionClause(">", [taxPlusOne, 1]),
    );
    setup({ query, getDataset: () => createMockDataset() });

    await userEvent.click(
      within(screen.getByTestId("step-filter-0-0")).getByTestId(
        "step-preview-button",
      ),
    );
    // the matching rows and the excluded rows
    await waitFor(() => expect(getPreviewQueries()).toHaveLength(2));
    await userEvent.dblClick(
      within(screen.getByRole("group", { name: "Tax plus one" })).getByText(
        "Tax plus one",
      ),
    );
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename Tax plus one" }),
      " v2{Enter}",
    );
    const refreshButton = await within(
      screen.getByTestId("preview-root"),
    ).findByRole("button", { name: "Refresh" });
    expect(getPreviewQueries()).toHaveLength(2);

    await userEvent.click(refreshButton);

    await waitFor(() => expect(getPreviewQueries()).toHaveLength(4));
    const refreshedQuery = getPreviewQueries()[3];
    expect(
      Lib.expressions(refreshedQuery, 0).map(
        (clause) => Lib.displayInfo(refreshedQuery, 0, clause).displayName,
      ),
    ).toContain("Tax plus one v2");
    expect(
      within(screen.getByTestId("preview-root")).queryByRole("button", {
        name: "Refresh",
      }),
    ).not.toBeInTheDocument();
  });

  it("should show an error for a preview that crashes, and the rows of the next run", async () => {
    fetchMock.post("path:/api/frontend-errors", 200);
    // React and the error boundary log the crash
    jest.spyOn(console, "error").mockImplementation(() => undefined);
    const crash = jest
      .spyOn(columnPreviewDataModule, "getColumnPreviewData")
      .mockImplementation(() => {
        throw new Error("Preview crash");
      });
    setup({
      query: createOrdersQuery(),
      getDataset: () => createOrdersPreviewDataset(1),
    });

    await userEvent.click(screen.getByText("Double subtotal"));
    await runFormula("[Tax plus one] * 3");
    // the crash replaces the loading preview, so the error is looked up in the document
    expect(
      await screen.findByText("Could not fetch preview"),
    ).toBeInTheDocument();

    crash.mockRestore();
    await runFormula("[Tax plus one] * 4");

    await waitFor(() => expect(getShownIds()).toEqual(["1", "2", "3"]));
  });
});
