import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import { setupCardDataset } from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import { getFirstStageFilters } from "metabase/detail-view/test-utils";
import { createRequiredFilterDatabase } from "metabase/querying/required-filter/test-utils";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { Database, Table } from "metabase-types/api";
import { ORDERS, ORDERS_ID } from "metabase-types/api/mocks/presets";

import { PreviewStep } from "./PreviewStep";

const NOTE =
  "Showing rows where Created At is in the previous 30 days, the default filter for this table.";

const TOTAL_FILTER = [
  ">",
  expect.anything(),
  ["field", expect.anything(), ORDERS.TOTAL],
  10,
];

type SetupOpts = {
  ordersOpts?: Partial<Table>;
};

function setup({ ordersOpts }: SetupOpts = {}) {
  const database: Database = createRequiredFilterDatabase(ordersOpts);
  const metadata = createMockMetadata({ databases: [database] });
  const provider = Lib.metadataProvider(database.id, metadata);
  const tableQuery = Lib.queryFromTableOrCardMetadata(
    provider,
    checkNotNull(Lib.tableOrCardMetadata(provider, ORDERS_ID)),
  );
  const total = checkNotNull(
    Lib.filterableColumns(tableQuery, 0).find(
      (column) => Lib.displayInfo(tableQuery, 0, column).name === "TOTAL",
    ),
  );
  const segmentQuery = Lib.filter(
    tableQuery,
    0,
    Lib.numberFilterClause({ operator: ">", column: total, values: [10] }),
  );

  setupCardDataset({ dataset: { data: { rows: [[7]] } } });
  renderWithProviders(<PreviewStep query={segmentQuery} stageIndex={0} />, {
    storeInitialState: createMockState({
      entities: createMockEntitiesState({ databases: [database] }),
    }),
  });
}

function getCountQueryFilters() {
  const [call] = fetchMock.callHistory.calls("dataset-post");
  return getFirstStageFilters(JSON.parse(String(call.options.body)));
}

describe("PreviewStep", () => {
  it("counts the segment's rows within the default filter of its Table, and says so", async () => {
    setup();

    expect(await screen.findByText("7 rows")).toBeInTheDocument();
    expect(screen.getByText(NOTE)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Preview" })).toBeInTheDocument();
    expect(getCountQueryFilters()).toEqual([
      TOTAL_FILTER,
      [
        "time-interval",
        expect.anything(),
        ["field", expect.anything(), ORDERS.CREATED_AT],
        -30,
        "day",
      ],
    ]);
  });

  it("shows that the table needs a filter, disables Preview and sends no query when the rule has no default value", () => {
    setup({ ordersOpts: { required_filter_default: null } });

    expect(screen.getByText("This table needs a filter")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Preview" })).toBeDisabled();
    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);
  });

  it("counts the segment's rows as before on a Table with no rule", async () => {
    setup({
      ordersOpts: {
        required_filter_field_id: null,
        required_filter_default: null,
        required_filter_set_at: null,
      },
    });

    expect(await screen.findByText("7 rows")).toBeInTheDocument();
    expect(screen.queryByText(NOTE)).not.toBeInTheDocument();
    expect(getCountQueryFilters()).toEqual([TOTAL_FILTER]);
  });
});
