import { screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  getCallFirstStageFilters,
  setupCardDataset,
  setupTableQueryMetadataEndpoint,
  setupTableQueryMetadataEndpointError,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, waitForLoaderToBeRemoved } from "__support__/ui";
import {
  createRequiredFilterRule,
  defaultFilterMatcher,
} from "metabase/querying/required-filter/test-utils";
import { Route } from "metabase/router";
import type { Table } from "metabase-types/api";
import { createMockForeignKey } from "metabase-types/api/mocks";
import {
  type MockDatasetOpts,
  createMockColumn,
} from "metabase-types/api/mocks/dataset";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  createOrdersProductIdField,
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { Relationship } from "./Relationship";

const ORDERS_TABLE = createOrdersTable();

const COUNT_COLUMN = createMockColumn({
  id: 1,
  display_name: "Count",
  name: "count",
  base_type: "type/Integer",
});

const FK = createMockForeignKey({
  origin: createOrdersProductIdField({
    table: ORDERS_TABLE,
  }),
  origin_id: ORDERS.PRODUCT_ID,
  destination_id: PRODUCTS.ID,
});

const DATASET: MockDatasetOpts = {
  data: {
    rows: [[5]],
    cols: [COUNT_COLUMN],
  },
};

const ROW_ID = 123;

interface SetupOpts {
  dataset?: MockDatasetOpts;
  table?: Table;
}

function setup({ dataset = DATASET, table }: SetupOpts = {}) {
  const onClick = jest.fn();
  const fk =
    table == null
      ? FK
      : { ...FK, origin: createOrdersProductIdField({ table }) };

  const TestComponent = () => (
    <Relationship fk={fk} rowId={ROW_ID} onClick={onClick} />
  );

  setupCardDataset({ dataset });
  if (table != null) {
    setupTableQueryMetadataEndpoint(table);
  }

  renderWithProviders(<Route path="/" element={<TestComponent />} />, {
    withRouter: true,
    storeInitialState: createMockState({
      entities: createMockEntitiesState({
        databases: [createSampleDatabase()],
      }),
    }),
  });

  return { onClick };
}

describe("Relationship", () => {
  it("should render loading state initially", async () => {
    setup();

    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    await waitForLoaderToBeRemoved();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
  });

  it("should render clickable count and relationship name when data is loaded", async () => {
    const { onClick } = setup();
    await waitForLoaderToBeRemoved();

    expect(screen.getByText("5")).toBeInTheDocument();
    expect(screen.getByText("Orders")).toBeInTheDocument();
    expect(screen.getByRole("link")).toBeInTheDocument();
    await userEvent.click(screen.getByText("5"));
    expect(onClick).toHaveBeenCalled();
  });

  it("loads no related Table metadata when the related Table has no rule", async () => {
    setup();
    await waitForLoaderToBeRemoved();

    expect(
      fetchMock.callHistory
        .calls()
        .filter(({ url }) => url.includes("/api/table/")),
    ).toHaveLength(0);
  });

  it("should render non-clickable zero count when no related records", async () => {
    const { onClick } = setup({
      dataset: {
        data: {
          rows: [[0]],
          cols: [COUNT_COLUMN],
        },
      },
    });
    await waitForLoaderToBeRemoved();

    expect(screen.getByText("0")).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    await userEvent.click(screen.getByText("0"));
    expect(onClick).not.toHaveBeenCalled();
  });

  it("should handle empty rows array gracefully", async () => {
    const { onClick } = setup({
      dataset: {
        data: {
          rows: [],
          cols: [COUNT_COLUMN],
        },
      },
    });
    await waitForLoaderToBeRemoved();

    expect(screen.getByText("0")).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    await userEvent.click(screen.getByText("0"));
    expect(onClick).not.toHaveBeenCalled();
  });

  it("should handle errors gracefully", async () => {
    const { onClick } = setup();

    fetchMock.modifyRoute("dataset-post", {
      response: { status: 500 },
    });

    await waitForLoaderToBeRemoved();

    expect(screen.getByText("Unknown")).toBeInTheDocument();
    expect(screen.getByText("Orders")).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    await userEvent.click(screen.getByText("Unknown"));
    expect(onClick).not.toHaveBeenCalled();
  });

  it("should render singular relationship names correctly", async () => {
    setup({
      dataset: {
        data: {
          rows: [[1]],
          cols: [COUNT_COLUMN],
        },
      },
    });
    await waitForLoaderToBeRemoved();

    expect(screen.getByText("1")).toBeInTheDocument();
    expect(screen.getByText("Order")).toBeInTheDocument();
    expect(screen.queryByText("Orders")).not.toBeInTheDocument();
  });

  describe("on a related Table with a required filter", () => {
    const RULE = createRequiredFilterRule({
      tableId: ORDERS_ID,
      fieldId: ORDERS.CREATED_AT,
    });

    it("counts within the related Table's default filter and names it", async () => {
      setup({ table: createOrdersTable(RULE) });
      await waitForLoaderToBeRemoved();

      const [call] = fetchMock.callHistory.calls("dataset-post");
      expect(getCallFirstStageFilters(call)).toEqual([
        [
          "=",
          expect.anything(),
          ["field", expect.anything(), ORDERS.PRODUCT_ID],
          ROW_ID,
        ],
        defaultFilterMatcher(ORDERS.CREATED_AT),
      ]);
      await userEvent.hover(screen.getByText("5"));
      expect(
        await screen.findByText(
          "Counts rows where Created At is in the previous 30 days, the default filter for this table.",
        ),
      ).toBeInTheDocument();
    });

    it("sends no count query when the rule has no default value", async () => {
      setup({
        table: createOrdersTable({ ...RULE, required_filter_default: null }),
      });
      await waitForLoaderToBeRemoved();

      expect(screen.getByText("Unknown")).toBeInTheDocument();
      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);
      await userEvent.hover(screen.getByText("Unknown"));
      expect(
        await screen.findByText(
          "Queries on Orders need a filter on Created At, and it has no default value.",
        ),
      ).toBeInTheDocument();
    });

    it("skips the count query and shows an accessible retryable error when related table metadata fails to load", async () => {
      const ordersTable = createOrdersTable(RULE);
      setupTableQueryMetadataEndpointError(ORDERS_ID, "Metadata unavailable", {
        once: true,
      });

      setup({ table: ordersTable });
      await waitForLoaderToBeRemoved();

      expect(screen.getByText("Unknown")).toBeInTheDocument();
      expect(screen.queryByText("undefined")).not.toBeInTheDocument();
      expect(screen.getByRole("alert")).toHaveTextContent(
        "Metadata unavailable",
      );
      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);

      const retryButton = screen.getByRole("button", {
        name: "Retry loading Orders",
      });
      expect(retryButton).toHaveAccessibleDescription("Metadata unavailable");
      await userEvent.click(retryButton);

      expect(await screen.findByText("5")).toBeInTheDocument();
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1);
    });
  });
});
