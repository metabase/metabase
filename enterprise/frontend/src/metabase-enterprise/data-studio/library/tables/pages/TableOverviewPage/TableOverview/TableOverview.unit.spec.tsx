import fetchMock from "fetch-mock";

import {
  getCallFirstStageFilters,
  setupAdhocQueryEndpoint,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import {
  createRequiredFilterDatabase,
  defaultFilterMatcher,
} from "metabase/querying/required-filter/test-utils";
import * as Urls from "metabase/urls";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import type { Table } from "metabase-types/api";
import {
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockNumericColumn,
  createMockUserListResult,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  SAMPLE_DB_ID,
} from "metabase-types/api/mocks/presets";

import { TableOverview } from "./TableOverview";

registerVisualizations();

const DEFAULT_FILTER_NOTE =
  "Showing rows where Created At is in the previous 30 days, the default filter for this table.";

const ORDERS_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createMockNumericColumn({ name: "ID", display_name: "ID" }),
      createMockColumn({
        name: "PRODUCT",
        display_name: "Product",
        base_type: "type/Text",
      }),
    ],
    rows: [[1, "Widget"]],
  }),
});

type SetupOpts = {
  ordersOpts?: Partial<Table>;
};

function setup({ ordersOpts }: SetupOpts = {}) {
  mockGetBoundingClientRect();
  const database = createRequiredFilterDatabase(ordersOpts);
  const table = checkNotNull(
    database.tables?.find((entry) => entry.id === ORDERS_ID),
  );
  setupUsersEndpoints([createMockUserListResult()]);
  setupAdhocQueryEndpoint(ORDERS_DATASET, { name: "dataset-post" });

  renderWithProviders(<TableOverview table={table} />, {
    withRouter: true,
    storeInitialState: createMockState({
      entities: createMockEntitiesState({ databases: [database] }),
    }),
  });

  return { table };
}

describe("TableOverview", () => {
  it("shows the required filter empty state with a query builder link and hides table metadata link when can_write is false", () => {
    setup({
      ordersOpts: {
        can_write: false,
        required_filter_default: null,
        default_segment_id: null,
      },
    });

    expect(screen.getByText("This table needs a filter")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Queries on Orders need a filter on Created At, and it has no default value.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Open in query builder" }),
    ).toHaveAttribute("href", Urls.queryBuilderTable(ORDERS_ID, SAMPLE_DB_ID));
    expect(
      screen.queryByRole("link", { name: "Configure table metadata" }),
    ).not.toBeInTheDocument();
    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);
  });

  it.each<{ schema: string | undefined; expectedSchemaSegment: string }>([
    { schema: "PUBLIC", expectedSchemaSegment: `${SAMPLE_DB_ID}:PUBLIC` },
    { schema: undefined, expectedSchemaSegment: `${SAMPLE_DB_ID}:` },
  ])(
    "links to the table metadata panel when can_write is true (schema=$schema)",
    ({ schema, expectedSchemaSegment }) => {
      setup({
        ordersOpts: {
          can_write: true,
          schema,
          required_filter_default: null,
          default_segment_id: null,
        },
      });

      expect(
        screen.getByRole("link", { name: "Open in query builder" }),
      ).toHaveAttribute(
        "href",
        Urls.queryBuilderTable(ORDERS_ID, SAMPLE_DB_ID),
      );
      expect(
        screen.getByRole("link", { name: "Configure table metadata" }),
      ).toHaveAttribute(
        "href",
        `/data-studio/data/database/${SAMPLE_DB_ID}/schema/${expectedSchemaSegment}/table/${ORDERS_ID}`,
      );
    },
  );

  it("still shows the required filter empty state and sends no query when a table has a default segment but its required filter has no default value", () => {
    setup({
      ordersOpts: {
        required_filter_default: null,
      },
    });

    expect(screen.getByText("This table needs a filter")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Queries on Orders need a filter on Created At, and it has no default value.",
      ),
    ).toBeInTheDocument();
    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);
  });

  it("does not apply the default segment when there is no required filter", async () => {
    setup({
      ordersOpts: {
        required_filter_field_id: null,
        required_filter_default: null,
        required_filter_set_at: null,
      },
    });

    expect(await screen.findByText("Widget")).toBeInTheDocument();
    expect(screen.queryByText(/Showing rows/)).not.toBeInTheDocument();

    const calls = fetchMock.callHistory.calls("dataset-post");
    expect(calls).toHaveLength(1);
    expect(getCallFirstStageFilters(calls[0])).toEqual([]);
  });

  it("applies only the required filter default and omits the default segment when both are configured", async () => {
    setup();

    expect(await screen.findByText("Widget")).toBeInTheDocument();
    expect(screen.getByText(DEFAULT_FILTER_NOTE)).toBeInTheDocument();

    const calls = fetchMock.callHistory.calls("dataset-post");
    expect(calls).toHaveLength(1);
    expect(getCallFirstStageFilters(calls[0])).toEqual([
      defaultFilterMatcher(ORDERS.CREATED_AT),
    ]);
  });
});
