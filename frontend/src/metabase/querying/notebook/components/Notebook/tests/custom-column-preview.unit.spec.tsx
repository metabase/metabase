import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import {
  setupAdhocQueryEndpoint,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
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
  getDataset: () => Dataset;
  database?: Database;
  metadata?: Lib.JsMetadata;
};

function setup({
  query,
  getDataset,
  database = createSampleDatabase(),
  metadata = SAMPLE_METADATA,
}: SetupOpts) {
  const updateQuestion = jest.fn<Promise<void>, [Question]>();
  setupDatabasesEndpoints([database]);
  setupAdhocQueryEndpoint(() => getDataset());
  // the grid renders only the rows that fit its viewport
  mockGetBoundingClientRect({ height: 1000 });

  renderWithProviders(
    <Notebook
      question={new Question(createMockCard(), metadata).setQuery(query)}
      reportTimezone="UTC"
      isDirty={false}
      isRunnable={false}
      isResultDirty={false}
      hasVisualizeButton={false}
      runQuestionQuery={async () => undefined}
      updateQuestion={updateQuestion}
    />,
  );

  return { updateQuestion };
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
  it("should preview a Run with the primary key, the inputs and the calculated columns, and show the first 10 rows", async () => {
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
    await userEvent.click(await screen.findByRole("button", { name: "Run" }));

    expect(
      await within(
        await screen.findByTestId("custom-column-preview"),
      ).findByText("Could not fetch preview"),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Done" })).toBeEnabled();
    expect(screen.getByTestId("step-expression-0-0")).toBeInTheDocument();
  });
});
