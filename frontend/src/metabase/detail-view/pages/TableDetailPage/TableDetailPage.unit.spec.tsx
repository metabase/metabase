import fetchMock, { type CallLog } from "fetch-mock";

import {
  getCallFirstStageFilters,
  setupAdhocQueryEndpoint,
  setupListDatabaseSchemasEndpoint,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  getIcon,
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import {
  DetailViewNav,
  getPkFilterValue,
} from "metabase/detail-view/test-utils";
import {
  RULE_SET_AT,
  createRequiredFilterRule,
  defaultFilterMatcher,
} from "metabase/querying/required-filter/test-utils";
import { Route } from "metabase/router";
import { registerVisualizations } from "metabase/visualizations/register";
import type { Dataset, RowValues, Table } from "metabase-types/api";
import {
  createMockDataset,
  createMockDatasetData,
  createMockForeignKey,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  REVIEWS,
  REVIEWS_ID,
  SAMPLE_DB_ID,
  createOrdersProductIdField,
  createOrdersTable,
  createProductsTable,
  createProductsTableDatasetColumns,
  createReviewsProductIdField,
  createReviewsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { TableDetailPage } from "./TableDetailPage";

registerVisualizations();

const SAMPLE_DATABASE = createSampleDatabase();

const PRODUCTS_TABLE = createProductsTable({
  db: createSampleDatabase({ tables: [] }),
});

const FOREIGN_KEYS = [
  createMockForeignKey({
    origin: createOrdersProductIdField({ table: createOrdersTable() }),
    origin_id: ORDERS.PRODUCT_ID,
    destination_id: PRODUCTS.ID,
  }),
  createMockForeignKey({
    origin: createReviewsProductIdField({ table: createReviewsTable() }),
    origin_id: REVIEWS.PRODUCT_ID,
    destination_id: PRODUCTS.ID,
  }),
];

const PRODUCT_ROW: RowValues = [
  1,
  "1018947080336",
  "Rustic Paper Wallet",
  "Gizmo",
  "Swaniawski, Casper and Hilll",
  29.46,
  4.6,
  "2026-07-19T19:44:56.582Z",
];

const RELATED_ROW_COUNTS: Record<number, number> = {
  [ORDERS_ID]: 93,
  [REVIEWS_ID]: 8,
};

const PRODUCT_ROWS: RowValues[] = [PRODUCT_ROW];

const RULE = createRequiredFilterRule({
  tableId: PRODUCTS_ID,
  fieldId: PRODUCTS.CREATED_AT,
});

interface SetupOpts {
  rowId: number;
  table?: Table;
}

function setup({ rowId, table = PRODUCTS_TABLE }: SetupOpts) {
  setupTableEndpoints(table, FOREIGN_KEYS);
  setupListDatabaseSchemasEndpoint(SAMPLE_DB_ID, ["PUBLIC"]);
  setupAdhocQueryEndpoint(getDatasetResponse);

  renderWithProviders(
    <Route
      path="/table/:tableId/detail/:rowId"
      element={
        <>
          <DetailViewNav />
          <TableDetailPage />
        </>
      }
    />,
    {
      withRouter: true,
      initialRoute: `/table/${PRODUCTS_ID}/detail/${rowId}`,
      storeInitialState: createMockState({
        entities: createMockEntitiesState({ databases: [SAMPLE_DATABASE] }),
      }),
    },
  );
}

// Like the backend, return only the rows that match the primary key filter.
function getDatasetResponse(call: CallLog): Dataset {
  const body = String(call.options.body);
  const isCountQuery = body.includes("aggregation");

  if (isCountQuery) {
    const sourceTableId = Object.keys(RELATED_ROW_COUNTS)
      .map(Number)
      .find((tableId) => body.includes(`"source-table":${tableId}`));
    const count = sourceTableId != null ? RELATED_ROW_COUNTS[sourceTableId] : 0;

    return createMockDataset({
      data: createMockDatasetData({ rows: [[count]] }),
    });
  }

  const pkFilterValue = getPkFilterValue(call, PRODUCTS.ID);

  return createMockDataset({
    data: createMockDatasetData({
      cols: createProductsTableDatasetColumns(),
      rows: PRODUCT_ROWS.filter(([pk]) => String(pk) === pkFilterValue),
    }),
  });
}

function getDetailRows() {
  return within(screen.getByTestId("object-details"))
    .getAllByTestId("object-details-row")
    .map((row) => [
      within(row).getByTestId("column-name").textContent,
      within(row).getByTestId("value").textContent,
    ]);
}

describe("TableDetailPage", () => {
  it("shows a loading indicator and then 'Row not found' for a missing row", async () => {
    setup({ rowId: 9999 });

    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    await waitForLoaderToBeRemoved();

    expect(
      await screen.findByRole("heading", { name: "Row not found" }),
    ).toBeInTheDocument();
    expect(
      await screen.findByRole("link", { name: /Sample Database/ }),
    ).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Products" })).toBeInTheDocument();
    expect(
      within(screen.getByTestId("detail-view-nav")).getByText("9999"),
    ).toBeInTheDocument();
  });

  it("shows the header, breadcrumbs, details and relationships of a row", async () => {
    setup({ rowId: 1 });

    expect(
      await screen.findByRole("heading", {
        name: "Rustic Paper Wallet",
        level: 1,
      }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("heading", { name: "1", level: 2 }),
    ).toBeInTheDocument();
    expect(getIcon("document")).toBeInTheDocument();

    expect(
      await screen.findByRole("link", { name: /Sample Database/ }),
    ).toHaveAttribute(
      "href",
      `/browse/databases/${SAMPLE_DB_ID}-sample-database`,
    );
    expect(screen.getByRole("link", { name: "Products" })).toHaveAttribute(
      "href",
      `/table/${PRODUCTS_ID}-products`,
    );
    expect(
      within(screen.getByTestId("detail-view-nav")).getByText(
        "Rustic Paper Wallet",
      ),
    ).toBeInTheDocument();

    expect(getDetailRows()).toEqual([
      ["ID", "1"],
      ["Ean", "1018947080336"],
      ["Title", "Rustic Paper Wallet"],
      ["Category", "Gizmo"],
      ["Vendor", "Swaniawski, Casper and Hilll"],
      ["Price", "29.46"],
      ["Rating", "4.6"],
      ["Created At", "July 19, 2026, 7:44 PM"],
    ]);

    const relationships = screen.getByTestId("relationships");
    expect(
      within(relationships).getByText("Rustic Paper Wallet"),
    ).toBeInTheDocument();
    expect(
      await within(relationships).findByRole("link", { name: "93 Orders" }),
    ).toBeInTheDocument();
    expect(
      await within(relationships).findByRole("link", { name: "8 Reviews" }),
    ).toBeInTheDocument();
    expect(screen.queryByText(/default filter/)).not.toBeInTheDocument();
  });

  it("looks the row up within the default filter of a Table with a required filter, and says so", async () => {
    setup({ rowId: 1, table: { ...PRODUCTS_TABLE, ...RULE } });

    expect(
      await screen.findByText(
        "Showing rows where Created At is in the previous 30 days, the default filter for this table.",
      ),
    ).toBeInTheDocument();
    const [rowCall] = fetchMock.callHistory
      .calls("path:/api/dataset")
      .filter((call) => !String(call.options.body).includes("aggregation"));
    expect(getCallFirstStageFilters(rowCall)).toEqual([
      ["=", expect.anything(), ["field", expect.anything(), PRODUCTS.ID], "1"],
      defaultFilterMatcher(PRODUCTS.CREATED_AT),
    ]);
  });

  it("shows that the table needs a filter and sends no query when the rule has no default value", async () => {
    setup({
      rowId: 1,
      table: { ...PRODUCTS_TABLE, ...RULE, required_filter_default: null },
    });

    expect(
      await screen.findByText("This table needs a filter"),
    ).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Products" })).toBeInTheDocument();
    expect(fetchMock.callHistory.calls("path:/api/dataset")).toHaveLength(0);
  });

  it.each<{
    label: string;
    required_filter_default: Table["required_filter_default"];
  }>([
    { label: "with no default", required_filter_default: null },
    {
      label: "with a default",
      required_filter_default: { type: "filter", operator: "=", args: [999] },
    },
  ])(
    "looks up the row without an empty state or duplicate default when the PK column is the required filter field $label",
    async ({ required_filter_default }) => {
      setup({
        rowId: 1,
        table: {
          ...PRODUCTS_TABLE,
          required_filter_field_id: PRODUCTS.ID,
          required_filter_default,
          required_filter_set_at: RULE_SET_AT,
        },
      });

      expect(
        await screen.findByRole("heading", {
          name: "Rustic Paper Wallet",
          level: 1,
        }),
      ).toBeInTheDocument();
      expect(
        screen.queryByText("This table needs a filter"),
      ).not.toBeInTheDocument();
      expect(screen.queryByText(/default filter/)).not.toBeInTheDocument();
      const [rowCall] = fetchMock.callHistory
        .calls("path:/api/dataset")
        .filter((call) => !String(call.options.body).includes("aggregation"));
      expect(getCallFirstStageFilters(rowCall)).toEqual([
        [
          "=",
          expect.anything(),
          ["field", expect.anything(), PRODUCTS.ID],
          "1",
        ],
      ]);
    },
  );
});
