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
import { type Deferred, defer } from "metabase/utils/promise";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import {
  SAMPLE_METADATA,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  Dataset,
  DatasetQuery,
  RowValues,
  TestFilterSpec,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockSegment,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { isObject } from "metabase-types/guards";

import { Notebook } from "../Notebook";

registerVisualizations();

const DISCOUNT_IS_POSITIVE: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "DISCOUNT" },
    { type: "literal", value: 0 },
  ],
};

const TOTAL_ABOVE_100: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "TOTAL" },
    { type: "literal", value: 100 },
  ],
};

const SUBTOTAL_PLUS_TAX_ABOVE_100: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    {
      type: "operator",
      operator: "+",
      args: [
        { type: "column", name: "SUBTOTAL" },
        { type: "column", name: "TAX" },
      ],
    },
    { type: "literal", value: 100 },
  ],
};

type PreviewRequestKind = "matches" | "excluded";

type PreviewRequest = {
  kind: PreviewRequestKind;
  query: Lib.Query;
};

function createOrdersQuery(
  filters: TestFilterSpec[],
  provider = createMetadataProvider({ metadata: SAMPLE_METADATA }),
) {
  return Lib.createTestQuery(provider, {
    stages: [{ source: { type: "table", id: ORDERS_ID }, filters }],
  });
}

function isDatasetQuery(value: unknown): value is DatasetQuery {
  return isObject(value) && "database" in value;
}

/** The excluded rows' query has one `or` filter over the outcome columns. */
function getRequestKind(query: Lib.Query): PreviewRequestKind {
  const filters = Lib.filters(query, 0);
  const isExcluded =
    filters.length === 1 &&
    Lib.expressionParts(query, 0, filters[0]).operator === "or";
  return isExcluded ? "excluded" : "matches";
}

function getPreviewRequests(metadata: Lib.JsMetadata): PreviewRequest[] {
  const provider = createMetadataProvider({ metadata });
  return fetchMock.callHistory
    .calls("path:/api/dataset")
    .map((call): unknown => JSON.parse(String(call.options.body)))
    .filter(isDatasetQuery)
    .map((datasetQuery) => {
      const query = Lib.fromJsQuery(provider, datasetQuery);
      return { kind: getRequestKind(query), query };
    });
}

/** A result with the query's columns. Outcome columns are integers, as in SQLite. */
function createPreviewDataset(query: Lib.Query, rows: RowValues[]): Dataset {
  const cols = Lib.returnedColumns(query, 0).map((column) => {
    const { name, displayName, isCalculated } = Lib.displayInfo(
      query,
      0,
      column,
    );
    const ref = Lib.legacyRef(query, 0, column);
    return createMockColumn({
      id: ref[0] === "field" && typeof ref[1] === "number" ? ref[1] : undefined,
      name,
      display_name: displayName,
      base_type: isCalculated ? "type/Integer" : "type/Float",
      field_ref: isCalculated ? ["expression", name] : ref,
      source: "fields",
    });
  });
  return createMockDataset({ data: { cols, rows } });
}

type ResponseRows = Record<PreviewRequestKind, RowValues[]>;

const DISCOUNT_ROWS: ResponseRows = {
  matches: [[1, 5, 1]],
  excluded: [
    [2, null, null],
    [3, 0, 0],
  ],
};

/** Answers each request when the test decides, by its kind and run order. */
function createPreviewResponses(metadata: Lib.JsMetadata) {
  const responses: { request: PreviewRequest; response: Deferred<Dataset> }[] =
    [];
  const answeredIndexes = new Set<number>();
  return {
    getDataset: (body: unknown) => {
      const response = defer<Dataset>();
      if (isDatasetQuery(body)) {
        const provider = createMetadataProvider({ metadata });
        const query = Lib.fromJsQuery(provider, body);
        responses.push({
          request: { kind: getRequestKind(query), query },
          response,
        });
      }
      return response.promise;
    },
    getCount: () => responses.length,
    respond: async (index: number, getRows: (query: Lib.Query) => Dataset) => {
      await waitFor(() => expect(responses.length).toBeGreaterThan(index));
      await act(async () => {
        const { request, response } = responses[index];
        response.resolve(getRows(request.query));
        answeredIndexes.add(index);
        // a flush waits for every request, so it waits for the other half too
        if (answeredIndexes.size === responses.length) {
          await fetchMock.callHistory.flush(true);
        }
      });
    },
    getKind: (index: number) => responses[index].request.kind,
  };
}

type SetupOpts = {
  query: Lib.Query;
  metadata?: Lib.JsMetadata;
  getDataset?: (body: unknown) => Dataset | Promise<Dataset>;
};

function setup({ query, metadata = SAMPLE_METADATA, getDataset }: SetupOpts) {
  const updateQuestion = jest.fn<void, [Question]>();
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint(({ options }) => {
    const body: unknown = JSON.parse(String(options.body));
    if (getDataset) {
      return getDataset(body);
    }
    if (!isDatasetQuery(body)) {
      return createMockDataset();
    }
    const provider = createMetadataProvider({ metadata });
    const requestQuery = Lib.fromJsQuery(provider, body);
    return createPreviewDataset(
      requestQuery,
      DISCOUNT_ROWS[getRequestKind(requestQuery)],
    );
  });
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

  renderWithProviders(<StatefulNotebook />);
  return { updateQuestion };
}

function getFilterStep() {
  return screen.getByTestId("step-filter-0-0");
}

async function openStepPreview() {
  await userEvent.click(
    within(getFilterStep()).getByTestId("step-preview-button"),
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

async function runFormula(formula: string) {
  const input = await screen.findByTestId("custom-expression-query-editor");
  await userEvent.clear(input);
  await userEvent.click(input);
  await userEvent.paste(formula);
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
}

function getPreview() {
  return screen.getByTestId("custom-column-preview");
}

describe("Notebook > custom filter preview", () => {
  it("should show the key, the columns that the filter reads and the filter's outcome, matching rows first, from two requests", async () => {
    const { updateQuestion } = setup({
      query: createOrdersQuery([DISCOUNT_IS_POSITIVE]),
    });

    await openStepPreview();

    expect(await getPreviewHeaders()).toEqual([
      "ID",
      "Discount",
      "Discount is greater than 0",
    ]);
    // an empty discount has no cell text
    expect(getPreviewRows()).toEqual([
      ["1", "5", "Matches"],
      ["2", "Excluded"],
      ["3", "0", "Excluded"],
    ]);
    const requests = getPreviewRequests(SAMPLE_METADATA);
    expect(requests.map(({ kind }) => kind).sort()).toEqual([
      "excluded",
      "matches",
    ]);
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("should show whether each row is in the result after several filters", async () => {
    setup({
      query: createOrdersQuery([DISCOUNT_IS_POSITIVE, TOTAL_ABOVE_100]),
      getDataset: (body) => {
        if (!isDatasetQuery(body)) {
          return createMockDataset();
        }
        const provider = createMetadataProvider({ metadata: SAMPLE_METADATA });
        const query = Lib.fromJsQuery(provider, body);
        return createPreviewDataset(
          query,
          getRequestKind(query) === "matches"
            ? [[1, 5, 120, 1, 1]]
            : [[2, 5, 50, 1, 0]],
        );
      },
    });

    await openStepPreview();

    expect(await getPreviewHeaders()).toEqual([
      "ID",
      "Discount",
      "Total",
      "Discount is greater than 0",
      "Total is greater than 100",
      "In result",
    ]);
    expect(getPreviewRows()).toEqual([
      ["1", "5", "120", "Matches", "Matches", "Included"],
      ["2", "5", "50", "Matches", "Excluded", "Excluded"],
    ]);
  });

  it("should preview a Run of a filter draft without changing the question, and run both requests again on Refresh", async () => {
    const { updateQuestion } = setup({
      query: createOrdersQuery([
        DISCOUNT_IS_POSITIVE,
        SUBTOTAL_PLUS_TAX_ABOVE_100,
      ]),
      getDataset: (body) => {
        if (!isDatasetQuery(body)) {
          return createMockDataset();
        }
        const provider = createMetadataProvider({ metadata: SAMPLE_METADATA });
        const query = Lib.fromJsQuery(provider, body);
        const columnCount = Lib.returnedColumns(query, 0).length;
        return createPreviewDataset(query, [
          Array.from({ length: columnCount }, (_, index) => index + 1),
        ]);
      },
    });

    await userEvent.click(
      within(getFilterStep()).getByText("Subtotal + Tax is greater than 100"),
    );
    await runFormula("[Subtotal] + [Tax] > 200");

    expect(await getPreviewHeaders()).toContain(
      "Subtotal + Tax is greater than 200",
    );
    expect(getPreviewRequests(SAMPLE_METADATA)).toHaveLength(2);

    await userEvent.type(
      screen.getByTestId("custom-expression-query-editor"),
      "0",
    );
    expect(
      await screen.findByTestId("custom-column-preview-outdated"),
    ).toBeInTheDocument();
    await userEvent.click(
      within(getPreview()).getByRole("button", { name: "Refresh" }),
    );

    await waitFor(async () =>
      expect(await getPreviewHeaders()).toContain(
        "Subtotal + Tax is greater than 2000",
      ),
    );
    const kinds = getPreviewRequests(SAMPLE_METADATA).map(({ kind }) => kind);
    expect(kinds).toHaveLength(4);
    expect(kinds.slice(2).sort()).toEqual(["excluded", "matches"]);
    expect(updateQuestion).not.toHaveBeenCalled();
  });

  it("should show a failed half's error without waiting for the other half, and the rows of a Retry only when both halves load", async () => {
    const responses = createPreviewResponses(SAMPLE_METADATA);
    setup({
      query: createOrdersQuery([DISCOUNT_IS_POSITIVE]),
      getDataset: responses.getDataset,
    });
    const respondWithRows = (index: number) =>
      responses.respond(index, (query) =>
        createPreviewDataset(query, DISCOUNT_ROWS[responses.getKind(index)]),
      );

    await openStepPreview();
    await responses.respond(1, () =>
      createMockDataset({ error: "The query took too long." }),
    );

    expect(await within(getPreview()).findByRole("alert")).toHaveTextContent(
      "The query took too long.",
    );
    // the matching half of the failed run answers late, with rows that no other run has
    await responses.respond(0, (query) =>
      createPreviewDataset(query, [[901, 5, 1]]),
    );

    await userEvent.click(
      within(getPreview()).getByRole("button", { name: "Refresh" }),
    );
    await respondWithRows(3);
    expect(screen.queryByRole("grid")).not.toBeInTheDocument();
    await respondWithRows(2);

    await waitFor(() =>
      expect(getPreviewRows()).toEqual([
        ["1", "5", "Matches"],
        ["2", "Excluded"],
        ["3", "0", "Excluded"],
      ]),
    );
    expect(responses.getCount()).toBe(4);
  });

  it("should show Retry for a matching half whose error has no message, without waiting for the other half", async () => {
    const responses = createPreviewResponses(SAMPLE_METADATA);
    setup({
      query: createOrdersQuery([DISCOUNT_IS_POSITIVE]),
      getDataset: responses.getDataset,
    });

    await openStepPreview();
    await responses.respond(0, () => createMockDataset({ error: "" }));

    expect(await within(getPreview()).findByRole("alert")).toHaveTextContent(
      "Could not fetch preview",
    );
    expect(
      within(getPreview()).getByRole("button", { name: "Refresh" }),
    ).toBeInTheDocument();
    await responses.respond(1, (query) =>
      createPreviewDataset(query, DISCOUNT_ROWS.excluded),
    );
  });

  it("should ignore the responses of a run that a newer run replaced", async () => {
    const responses = createPreviewResponses(SAMPLE_METADATA);
    setup({
      query: createOrdersQuery([SUBTOTAL_PLUS_TAX_ABOVE_100]),
      getDataset: responses.getDataset,
    });
    const respondWithFirstId = (index: number, firstId: number) =>
      responses.respond(index, (query) =>
        createPreviewDataset(query, [[firstId, 1, 2, 1]]),
      );

    await userEvent.click(
      within(getFilterStep()).getByText("Subtotal + Tax is greater than 100"),
    );
    await runFormula("[Subtotal] + [Tax] > 200");
    await runFormula("[Subtotal] + [Tax] > 300");
    await respondWithFirstId(2, 301);
    await respondWithFirstId(3, 302);
    await waitFor(() =>
      expect(getPreviewRows().map(([id]) => id)).toEqual(["301", "302"]),
    );
    await respondWithFirstId(0, 201);
    await respondWithFirstId(1, 202);

    expect(getPreviewRows().map(([id]) => id)).toEqual(["301", "302"]);
  });

  it("should keep the standard preview of a step with a segment", async () => {
    const segment = createMockSegment({
      id: 1,
      table_id: ORDERS_ID,
      name: "Big orders",
    });
    const metadata = createMockMetadata({
      databases: [createSampleDatabase()],
      segments: [segment],
    });
    const provider = createMetadataProvider({ metadata });
    setup({
      query: Lib.createTestQuery(provider, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            filters: [
              DISCOUNT_IS_POSITIVE,
              { type: "segment", id: segment.id },
            ],
          },
        ],
      }),
      metadata,
      getDataset: () => createMockDataset(),
    });

    await openStepPreview();

    await waitFor(() => expect(getPreviewRequests(metadata)).toHaveLength(1));
    expect(
      screen.queryByTestId("custom-column-preview"),
    ).not.toBeInTheDocument();
  });
});
