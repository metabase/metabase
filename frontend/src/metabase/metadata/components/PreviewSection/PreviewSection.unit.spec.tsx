import userEvent from "@testing-library/user-event";
import fetchMock, { type CallLog } from "fetch-mock";
import { useState } from "react";

import {
  getCallFirstStageFilters,
  setupAdhocQueryEndpoint,
  setupCardDataset,
  setupTableQueryMetadataEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { tableApi } from "metabase/api";
import {
  createRequiredFilterDatabase,
  createRequiredFilterRule,
  defaultFilterMatcher,
} from "metabase/querying/required-filter/test-utils";
import { defer } from "metabase/utils/promise";
import { registerVisualizations } from "metabase/visualizations/register";
import type {
  Database,
  DatasetColumn,
  RowValue,
  Table,
} from "metabase-types/api";
import { createMockColumn, createMockDataset } from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  createOrdersTable,
  createOrdersTotalField,
  createProductsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import { isObject } from "metabase-types/guards";

import { PreviewSection } from "./PreviewSection";
import type { PreviewType } from "./types";

registerVisualizations();

const table = createOrdersTable();
const field = createOrdersTotalField();

function TestComponent({
  initialPreviewType = "table",
  onPreviewTypeChange,
}: {
  initialPreviewType?: PreviewType;
  onPreviewTypeChange: (value: PreviewType) => void;
}) {
  const [previewType, setPreviewType] =
    useState<PreviewType>(initialPreviewType);

  function handlePreviewTypeChange(previewType: PreviewType) {
    onPreviewTypeChange(previewType);
    setPreviewType(previewType);
  }

  return (
    <PreviewSection
      field={field}
      table={table}
      previewType={previewType}
      onPreviewTypeChange={handlePreviewTypeChange}
      onClose={jest.fn()}
    />
  );
}

function setup({ status = 200 }: { status?: number } = {}) {
  setupCardDataset({ status });
  return renderPreviewSection();
}

// TOTAL is not the first field of ORDERS, so a query built for the wrong field
// (or for the whole table) would not match the routes below.
const ID_COLUMN = createMockColumn({
  id: ORDERS.ID,
  name: "ID",
  display_name: "ID",
  base_type: "type/BigInteger",
  semantic_type: "type/PK",
});
const TOTAL_COLUMN = createMockColumn({
  id: ORDERS.TOTAL,
  name: "TOTAL",
  display_name: "Total",
  base_type: "type/Float",
});
const TOTAL_VALUE = 39.72;
const PREVIEW_LIMIT = 50;

type PreviewMode = "table" | "detail";

function getFieldId(clause: unknown): unknown {
  return Array.isArray(clause) && clause[0] === "field" ? clause[2] : undefined;
}

function isNotNullFilterOnTotal(filters: unknown) {
  if (!Array.isArray(filters) || filters.length !== 1) {
    return false;
  }
  const [filter] = filters;
  return (
    Array.isArray(filter) &&
    filter[0] === "not-null" &&
    getFieldId(filter[2]) === ORDERS.TOTAL
  );
}

function getPreviewMode(callLog: CallLog): PreviewMode | undefined {
  const body: unknown = JSON.parse(String(callLog.options.body));
  if (!isObject(body) || !Array.isArray(body.stages)) {
    return undefined;
  }
  const [stage] = body.stages;
  if (
    !isObject(stage) ||
    stage["source-table"] !== ORDERS_ID ||
    !isNotNullFilterOnTotal(stage.filters)
  ) {
    return undefined;
  }

  const isTotalOnly =
    Array.isArray(stage.fields) &&
    stage.fields.length === 1 &&
    getFieldId(stage.fields[0]) === ORDERS.TOTAL;
  if (isTotalOnly && stage.limit === PREVIEW_LIMIT) {
    return "table";
  }
  if (stage.fields === undefined && stage.limit === undefined) {
    return "detail";
  }
  return undefined;
}

function setupPreviewDatasetEndpoint(
  mode: PreviewMode,
  cols: DatasetColumn[],
  rows: RowValue[][],
) {
  setupAdhocQueryEndpoint(createMockDataset({ data: { cols, rows } }), {
    name: `preview-${mode}`,
    matcherFunction: (callLog) => getPreviewMode(callLog) === mode,
    delay: 300,
  });
}

function setupWithData({ hasRows }: { hasRows: boolean }) {
  setupPreviewDatasetEndpoint(
    "table",
    [TOTAL_COLUMN],
    hasRows ? [[TOTAL_VALUE]] : [],
  );
  setupPreviewDatasetEndpoint(
    "detail",
    [ID_COLUMN, TOTAL_COLUMN],
    hasRows ? [[1, TOTAL_VALUE]] : [],
  );
  return renderPreviewSection();
}

type SetupOpts = {
  database?: Database;
  initialPreviewType?: PreviewType;
};

function renderPreviewSection({
  database = createSampleDatabase(),
  initialPreviewType = "table",
}: SetupOpts = {}) {
  const onPreviewTypeChange = jest.fn();

  const view = renderWithProviders(
    <TestComponent
      initialPreviewType={initialPreviewType}
      onPreviewTypeChange={onPreviewTypeChange}
    />,
    {
      // the preview query is built from the metadata store, so an empty store
      // means no request is ever issued
      storeInitialState: createMockState({
        entities: createMockEntitiesState({
          databases: [database],
        }),
      }),
    },
  );

  return { ...view, onPreviewTypeChange };
}

describe("PreviewSection", () => {
  it("should be possible to change the preview type", async () => {
    const { onPreviewTypeChange } = setup();

    await userEvent.click(screen.getByLabelText("Detail"));
    expect(onPreviewTypeChange).toHaveBeenCalledWith("detail");

    await userEvent.click(screen.getByLabelText("Filtering"));
    expect(onPreviewTypeChange).toHaveBeenCalledWith("filtering");

    await userEvent.click(screen.getByLabelText("Table"));
    expect(onPreviewTypeChange).toHaveBeenCalledWith("table");
  });

  describe("error handling", () => {
    it("shows an error in the table preview when the query fails", async () => {
      setup({ status: 500 });

      expect(await screen.findByText("Something went wrong")).toBeVisible();
    });

    it("shows an error in the object detail preview when the query fails", async () => {
      setup({ status: 500 });

      await userEvent.click(screen.getByLabelText("Detail"));

      expect(await screen.findByText("Something went wrong")).toBeVisible();
    });
  });

  describe("empty data", () => {
    it("shows an empty state in the table and detail previews when the table has no rows", async () => {
      setupWithData({ hasRows: false });

      expect(await screen.findByText("No data to show")).toBeVisible();
      expect(fetchMock.callHistory.calls("preview-table")).toHaveLength(1);

      await userEvent.click(screen.getByLabelText("Detail"));

      await waitFor(() =>
        expect(fetchMock.callHistory.calls("preview-detail")).toHaveLength(1),
      );
      expect(await screen.findByText("No data to show")).toBeVisible();
      expect(screen.queryByText("Total")).not.toBeInTheDocument();
    });

    it("shows the value in the table and detail previews when the table has a row", async () => {
      setupWithData({ hasRows: true });

      // jsdom has no layout, so the virtualized grid renders no cells;
      // the table root still reports how many rows it received
      expect(await screen.findByRole("grid")).toBeInTheDocument();
      expect(screen.getByTestId("table-root")).toHaveAttribute(
        "data-rows-count",
        "1",
      );
      expect(fetchMock.callHistory.calls("preview-table")).toHaveLength(1);
      expect(screen.queryByText("No data to show")).not.toBeInTheDocument();
      expect(screen.queryByText(/default filter/)).not.toBeInTheDocument();

      await userEvent.click(screen.getByLabelText("Detail"));

      await waitFor(() =>
        expect(fetchMock.callHistory.calls("preview-detail")).toHaveLength(1),
      );
      expect(await screen.findByText(String(TOTAL_VALUE))).toBeVisible();
      expect(screen.queryByText("No data to show")).not.toBeInTheDocument();
    });
  });
});

type PreviewStore = ReturnType<typeof renderPreviewSection>["store"];

const DEFAULT_FILTER_NOTE =
  "Showing rows where Created At is in the previous 30 days, the default filter for this table.";

const metadataByStore = new WeakMap<PreviewStore, Map<Table["id"], Table>>();

async function refetchTableMetadata(store: PreviewStore, nextTable: Table) {
  let tableById = metadataByStore.get(store);
  if (!tableById) {
    tableById = new Map();
    metadataByStore.set(store, tableById);
  }
  const hasRoute = tableById.has(nextTable.id);
  tableById.set(nextTable.id, nextTable);
  if (!hasRoute) {
    setupTableQueryMetadataEndpoint(nextTable, {
      response: () => tableById.get(nextTable.id) ?? nextTable,
    });
  }
  await act(async () => {
    await store.dispatch(
      tableApi.endpoints.getTableQueryMetadata.initiate(
        { id: nextTable.id },
        { forceRefetch: true },
      ),
    );
  });
}

describe("PreviewSection on a Table with a required filter", () => {
  it("adds the default filter, and no segment, to the table and detail previews and says so", async () => {
    setupCardDataset({
      dataset: { data: { cols: [TOTAL_COLUMN], rows: [[TOTAL_VALUE]] } },
    });
    renderPreviewSection({ database: createRequiredFilterDatabase() });

    expect(await screen.findByText(DEFAULT_FILTER_NOTE)).toBeInTheDocument();
    await userEvent.click(screen.getByLabelText("Detail"));
    expect(await screen.findByText(DEFAULT_FILTER_NOTE)).toBeInTheDocument();

    const calls = fetchMock.callHistory.calls("dataset-post");
    expect(calls).toHaveLength(2);
    for (const call of calls) {
      expect(getCallFirstStageFilters(call)).toEqual([
        defaultFilterMatcher(ORDERS.CREATED_AT),
        [
          "not-null",
          expect.anything(),
          ["field", expect.anything(), ORDERS.TOTAL],
        ],
      ]);
    }
  });

  it("still shows the default filter note when the filtered preview has zero rows", async () => {
    setupCardDataset({
      dataset: { data: { cols: [TOTAL_COLUMN], rows: [] } },
    });
    renderPreviewSection({ database: createRequiredFilterDatabase() });

    expect(await screen.findByText("No data to show")).toBeVisible();
    expect(screen.getByText(DEFAULT_FILTER_NOTE)).toBeInTheDocument();

    await userEvent.click(screen.getByLabelText("Detail"));
    expect(await screen.findByText("No data to show")).toBeVisible();
    expect(screen.getByText(DEFAULT_FILTER_NOTE)).toBeInTheDocument();
  });

  it("shows that the table needs a filter and sends no query when the rule has no default value", async () => {
    setupCardDataset();
    renderPreviewSection({
      database: createRequiredFilterDatabase({ required_filter_default: null }),
    });

    expect(screen.getByText("This table needs a filter")).toBeInTheDocument();
    await userEvent.click(screen.getByLabelText("Detail"));
    expect(screen.getByText("This table needs a filter")).toBeInTheDocument();
    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);
  });

  it.each<{ previewType: PreviewType }>([
    { previewType: "table" },
    { previewType: "detail" },
  ])(
    "waits for async table query metadata before running the $previewType preview with the default filter",
    async ({ previewType }) => {
      const ordersTable = createOrdersTable(
        createRequiredFilterRule({
          tableId: ORDERS_ID,
          fieldId: ORDERS.CREATED_AT,
        }),
      );
      const tableMetadata = defer<Table>();
      setupTableQueryMetadataEndpoint(ordersTable, {
        response: () => tableMetadata.promise,
      });
      setupCardDataset({
        dataset: { data: { cols: [TOTAL_COLUMN], rows: [[TOTAL_VALUE]] } },
      });

      const { store } = renderPreviewSection({
        database: createSampleDatabase({ tables: [] }),
        initialPreviewType: previewType,
      });

      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);

      let metadataRequest: ReturnType<typeof store.dispatch> | undefined;
      act(() => {
        metadataRequest = store.dispatch(
          tableApi.endpoints.getTableQueryMetadata.initiate({ id: ORDERS_ID }),
        );
      });
      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(
            `path:/api/table/${ORDERS_ID}/query_metadata`,
          ),
        ).toBe(true),
      );
      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);

      await act(async () => {
        tableMetadata.resolve(ordersTable);
        await metadataRequest;
      });

      expect(await screen.findByText(DEFAULT_FILTER_NOTE)).toBeInTheDocument();
      const calls = fetchMock.callHistory.calls("dataset-post");
      expect(calls).toHaveLength(1);
      expect(getCallFirstStageFilters(calls[0])).toEqual([
        defaultFilterMatcher(ORDERS.CREATED_AT),
        [
          "not-null",
          expect.anything(),
          ["field", expect.anything(), ORDERS.TOTAL],
        ],
      ]);
    },
  );

  it.each<{ previewType: PreviewType }>([
    { previewType: "table" },
    { previewType: "detail" },
  ])(
    "updates the $previewType preview when the table's required filter rule changes in Redux",
    async ({ previewType }) => {
      const rule = createRequiredFilterRule({
        tableId: ORDERS_ID,
        fieldId: ORDERS.CREATED_AT,
      });
      setupCardDataset({
        dataset: { data: { cols: [TOTAL_COLUMN], rows: [[TOTAL_VALUE]] } },
      });

      const { store } = renderPreviewSection({
        database: createRequiredFilterDatabase(),
        initialPreviewType: previewType,
      });

      expect(await screen.findByText(DEFAULT_FILTER_NOTE)).toBeInTheDocument();
      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1);

      await refetchTableMetadata(
        store,
        createOrdersTable({
          ...rule,
          required_filter_default: {
            type: "filter",
            operator: "time-interval",
            args: [-7, "day"],
          },
        }),
      );

      expect(
        await screen.findByText(
          "Showing rows where Created At is in the previous 7 days, the default filter for this table.",
        ),
      ).toBeInTheDocument();
      const callsAfter7Days = fetchMock.callHistory.calls("dataset-post");
      expect(callsAfter7Days).toHaveLength(2);
      expect(getCallFirstStageFilters(callsAfter7Days[1])).toEqual([
        [
          "time-interval",
          expect.anything(),
          ["field", expect.anything(), ORDERS.CREATED_AT],
          -7,
          "day",
        ],
        [
          "not-null",
          expect.anything(),
          ["field", expect.anything(), ORDERS.TOTAL],
        ],
      ]);

      await refetchTableMetadata(
        store,
        createOrdersTable({
          ...rule,
          required_filter_default: null,
        }),
      );

      expect(
        await screen.findByText("This table needs a filter"),
      ).toBeInTheDocument();
      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(2);
    },
  );

  it.each<{ previewType: PreviewType }>([
    { previewType: "table" },
    { previewType: "detail" },
  ])(
    "does not refetch the $previewType preview when an unrelated table's metadata changes",
    async ({ previewType }) => {
      setupCardDataset({
        dataset: { data: { cols: [TOTAL_COLUMN], rows: [[TOTAL_VALUE]] } },
      });

      const { store } = renderPreviewSection({
        database: createRequiredFilterDatabase(),
        initialPreviewType: previewType,
      });

      expect(await screen.findByText(DEFAULT_FILTER_NOTE)).toBeInTheDocument();
      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1);

      await refetchTableMetadata(
        store,
        createProductsTable({
          description: "Updated unrelated table description",
        }),
      );

      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1);
    },
  );
});
