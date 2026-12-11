import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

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
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Dataset, DatasetColumn, RowValues } from "metabase-types/api";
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
};

function setup({ query, getDataset }: SetupOpts) {
  const updateQuestion = jest.fn();
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint(() => getDataset());
  mockGetBoundingClientRect();

  renderWithProviders(
    <Notebook
      question={new Question(createMockCard(), SAMPLE_METADATA).setQuery(query)}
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

function getPreviewQueries() {
  return fetchMock.callHistory
    .calls("path:/api/dataset")
    .map((call) =>
      Lib.fromJsQuery(SAMPLE_PROVIDER, JSON.parse(String(call.options.body))),
    );
}

async function getPreviewHeaders() {
  const table = await screen.findByTestId("custom-column-preview-table");
  return within(table)
    .getAllByTestId("header-cell")
    .map((cell) => cell.textContent);
}

function getPreviewBodyRows() {
  const table = screen.getByTestId("custom-column-preview-table");
  return within(table).getAllByRole("row").slice(1);
}

describe("Notebook > custom column preview", () => {
  it("should preview a Run with the row key, the inputs and the calculated columns, and show the first 10 rows", async () => {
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
    expect(Lib.currentLimit(previewQuery, 1)).toBe(200);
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
});
