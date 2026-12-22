import fetchMock from "fetch-mock";

import { getMainStore } from "__support__/entities-store";
import { createMockMetadata } from "__support__/metadata";
import {
  getCallFirstStageFilters,
  setupAdhocQueryMetadataEndpoint,
  setupCardDataset,
  setupTableQueryMetadataEndpoint,
} from "__support__/server-mocks";
import { createMockQueryBuilderState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { waitFor } from "__support__/ui";
import {
  RULE_SET_AT,
  createRequiredFilterRule,
  defaultFilterMatcher,
} from "metabase/querying/required-filter/test-utils";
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
  ORDERS_ID,
  PRODUCTS,
  PRODUCTS_ID,
  createOrdersProductIdField,
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createReviewsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  followForeignKey,
  loadObjectDetailFKReferences,
} from "./object-detail";

const RULE = createRequiredFilterRule({
  tableId: ORDERS_ID,
  fieldId: ORDERS.CREATED_AT,
});

type SetupOpts = {
  ordersOpts?: Partial<Table>;
};

function setupStore({ ordersOpts }: SetupOpts = {}) {
  const ordersTable = createOrdersTable(ordersOpts);
  const fk = createMockForeignKey({
    origin: createOrdersProductIdField({ table: ordersTable }),
    origin_id: ORDERS.PRODUCT_ID,
    destination_id: PRODUCTS.ID,
  });
  const productsTable = createProductsTable({ fks: [fk] });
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
  setupAdhocQueryMetadataEndpoint({
    cards: [],
    databases: [database],
    tables: [ordersTable, productsTable],
    fields: [...(ordersTable.fields ?? []), ...(productsTable.fields ?? [])],
  });
  const store = getMainStore({
    entities: createMockEntitiesState({ databases: [database] }),
    qb: createMockQueryBuilderState({
      card,
      queryResults: [createMockDataset()],
    }),
  });
  return { store, fk };
}

async function setup(opts: SetupOpts = {}) {
  const { store } = setupStore(opts);
  await store.dispatch(loadObjectDetailFKReferences({ objectId: 1 }));
}

function getDatasetQueryFilters() {
  const [call] = fetchMock.callHistory.calls("dataset-post");
  return getCallFirstStageFilters(call);
}

const PRODUCT_ID_FILTER = [
  "=",
  expect.anything(),
  ["field", expect.anything(), ORDERS.PRODUCT_ID],
  1,
];

const FK_REQUIRED_DEFAULTS: Array<{
  label: string;
  required_filter_default: Table["required_filter_default"];
}> = [
  { label: "with no default", required_filter_default: null },
  {
    label: "with a default",
    required_filter_default: { type: "filter", operator: "=", args: [999] },
  },
];

describe("loadObjectDetailFKReferences", () => {
  it("counts the related rows within the related Table's default filter", async () => {
    await setup({ ordersOpts: RULE });

    expect(getDatasetQueryFilters()).toEqual([
      PRODUCT_ID_FILTER,
      defaultFilterMatcher(ORDERS.CREATED_AT),
    ]);
  });

  it("sends no count query when the related Table's rule has no default value", async () => {
    await setup({ ordersOpts: { ...RULE, required_filter_default: null } });

    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);
  });

  it.each(FK_REQUIRED_DEFAULTS)(
    "counts related rows without adding a duplicate default when the FK column is the required filter field $label",
    async ({ required_filter_default }) => {
      await setup({
        ordersOpts: {
          required_filter_field_id: ORDERS.PRODUCT_ID,
          required_filter_default,
          required_filter_set_at: RULE_SET_AT,
        },
      });

      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1);
      expect(getDatasetQueryFilters()).toEqual([PRODUCT_ID_FILTER]);
    },
  );

  it("counts the related rows as before when the related Table has no rule", async () => {
    await setup();

    expect(getDatasetQueryFilters()).toEqual([PRODUCT_ID_FILTER]);
    expect(
      fetchMock.callHistory
        .calls()
        .filter(({ url }) => url.includes("/api/table/")),
    ).toHaveLength(0);
  });
});

describe("followForeignKey", () => {
  it("applies the related Table's default filter when following a foreign key", async () => {
    const { store, fk } = setupStore({ ordersOpts: RULE });

    await store.dispatch(followForeignKey({ objectId: 1, fk }));

    await waitFor(() =>
      expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1),
    );
    expect(getDatasetQueryFilters()).toEqual([
      PRODUCT_ID_FILTER,
      defaultFilterMatcher(ORDERS.CREATED_AT),
    ]);
  });

  it("does not run an unfiltered query when following a foreign key to a Table with no default value", async () => {
    const { store, fk } = setupStore({
      ordersOpts: { ...RULE, required_filter_default: null },
    });

    await store.dispatch(followForeignKey({ objectId: 1, fk }));

    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);
  });

  it.each(FK_REQUIRED_DEFAULTS)(
    "runs the query without adding a duplicate default when the FK column is the required filter field $label",
    async ({ required_filter_default }) => {
      const { store, fk } = setupStore({
        ordersOpts: {
          required_filter_field_id: ORDERS.PRODUCT_ID,
          required_filter_default,
          required_filter_set_at: RULE_SET_AT,
        },
      });

      await store.dispatch(followForeignKey({ objectId: 1, fk }));

      await waitFor(() =>
        expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1),
      );
      expect(getDatasetQueryFilters()).toEqual([PRODUCT_ID_FILTER]);
    },
  );
});
