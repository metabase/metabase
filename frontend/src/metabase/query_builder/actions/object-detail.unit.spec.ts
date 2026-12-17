import fetchMock from "fetch-mock";

import { getMainStore } from "__support__/entities-store";
import { createMockMetadata } from "__support__/metadata";
import {
  setupCardDataset,
  setupTableQueryMetadataEndpoint,
} from "__support__/server-mocks";
import { createMockQueryBuilderState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { getFirstStageFilters } from "metabase/detail-view/test-utils";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { Table } from "metabase-types/api";
import {
  createMockCard,
  createMockDataset,
  createMockForeignKey,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  PRODUCTS,
  PRODUCTS_ID,
  createOrdersProductIdField,
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createReviewsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { loadObjectDetailFKReferences } from "./object-detail";

const RULE = {
  required_filter_field_id: ORDERS.CREATED_AT,
  required_filter_default: { type: "relative-date", value: -30, unit: "day" },
  required_filter_set_at: "2026-12-11T10:00:00Z",
} satisfies Partial<Table>;

type SetupOpts = {
  ordersOpts?: Partial<Table>;
};

async function setup({ ordersOpts }: SetupOpts = {}) {
  const ordersTable = createOrdersTable(ordersOpts);
  const productsTable = createProductsTable({
    fks: [
      createMockForeignKey({
        origin: createOrdersProductIdField({ table: ordersTable }),
        origin_id: ORDERS.PRODUCT_ID,
        destination_id: PRODUCTS.ID,
      }),
    ],
  });
  const database = createSampleDatabase({
    tables: [
      ordersTable,
      productsTable,
      createPeopleTable(),
      createReviewsTable(),
    ],
  });
  const metadata = createMockMetadata({ databases: [database] });
  const provider = Lib.metadataProvider(database.id, metadata);
  const productsQuery = Lib.queryFromTableOrCardMetadata(
    provider,
    checkNotNull(Lib.tableOrCardMetadata(provider, PRODUCTS_ID)),
  );
  const card = createMockCard({ dataset_query: Lib.toJsQuery(productsQuery) });

  setupCardDataset({ dataset: { data: { rows: [[3]] } } });
  setupTableQueryMetadataEndpoint(ordersTable);
  const store = getMainStore({
    entities: createMockEntitiesState({ databases: [database] }),
    qb: createMockQueryBuilderState({
      card,
      queryResults: [createMockDataset()],
    }),
  });
  await store.dispatch(loadObjectDetailFKReferences({ objectId: 1 }));
}

function getCountQueryFilters() {
  const [call] = fetchMock.callHistory.calls("dataset-post");
  return getFirstStageFilters(JSON.parse(String(call.options.body)));
}

const PRODUCT_ID_FILTER = [
  "=",
  expect.anything(),
  ["field", expect.anything(), ORDERS.PRODUCT_ID],
  1,
];

describe("loadObjectDetailFKReferences", () => {
  it("counts the related rows within the related Table's default filter", async () => {
    await setup({ ordersOpts: RULE });

    expect(getCountQueryFilters()).toEqual([
      [
        "time-interval",
        expect.anything(),
        ["field", expect.anything(), ORDERS.CREATED_AT],
        -30,
        "day",
      ],
      PRODUCT_ID_FILTER,
    ]);
  });

  it("sends no count query when the related Table's rule has no default value", async () => {
    await setup({ ordersOpts: { ...RULE, required_filter_default: null } });

    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);
  });

  it("counts the related rows as before when the related Table has no rule", async () => {
    await setup();

    expect(getCountQueryFilters()).toEqual([PRODUCT_ID_FILTER]);
    expect(
      fetchMock.callHistory
        .calls()
        .filter(({ url }) => url.includes("/api/table/")),
    ).toHaveLength(0);
  });
});
