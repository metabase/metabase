import type { ComponentType } from "react";

import {
  setupCollectionByIdEndpoint,
  setupForbiddenMeasureEndpoint,
  setupForbiddenSegmentEndpoint,
  setupMeasureEndpoint,
  setupSchemaEndpoints,
  setupSegmentEndpoint,
  setupTableEndpoints,
  setupTableQueryMetadataEndpointError,
  setupUpdateMeasureEndpoint,
  setupUpdateSegmentEndpoint,
} from "__support__/server-mocks";
import { mockGetBoundingClientRect, renderWithProviders } from "__support__/ui";
import { measureApi, segmentApi } from "metabase/api";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { MeasureTest, SegmentTest } from "metabase-types/api";
import {
  createMockCollection,
  createMockDatabase,
  createMockMeasure,
  createMockMeasureTest,
  createMockSegment,
  createMockSegmentTest,
  createMockTable,
} from "metabase-types/api/mocks";

import { MeasureTestOverviewPage } from "../../../pages/MeasureTestOverviewPage";
import { MeasureTestRunPage } from "../../../pages/MeasureTestRunPage";
import { MeasureTestRunsPage } from "../../../pages/MeasureTestRunsPage";
import { SegmentTestOverviewPage } from "../../../pages/SegmentTestOverviewPage";
import { SegmentTestRunPage } from "../../../pages/SegmentTestRunPage";
import { SegmentTestRunsPage } from "../../../pages/SegmentTestRunsPage";
import type { TableItemId, TableItemKind } from "../../../table-items";

export const DATABASE_ID = 1;
export const TABLE_ID = 42;
export const OTHER_TABLE_ID = 99;
export const ITEM_ID = 7;
export const FORBIDDEN_ITEM_ID = 8;
export const TEST_ID = 2;
export const MISSING_TEST_ID = 99;
export const SLOW_TEST_ID = 98;
export const SLOW_RESPONSE_DELAY = 500;

const DATA_MODEL_TABLE_PARAMS = {
  databaseId: DATABASE_ID,
  schemaName: "PUBLIC",
  tableId: TABLE_ID,
};

type View = "overview" | "runs" | "run";

type TestOpts = Partial<
  Pick<
    SegmentTest,
    "id" | "name" | "now" | "can_run" | "last_run" | "inputs" | "expectations"
  >
> & { itemId?: TableItemId };

type Store = ReturnType<typeof renderWithProviders>["store"];

export type TableItemFixture = {
  kind: TableItemKind;
  itemName: string;
  itemsPath: "segments" | "measures";
  itemIdParam: "segmentId" | "measureId";
  nowDescription: string;
  inputsDescription: string;
  outputDescription: string;
  pages: Record<View, ComponentType>;
  createTest: (opts?: TestOpts) => SegmentTest | MeasureTest;
  setupItemEndpoints: () => void;
  updateItem: (store: Store) => Promise<unknown>;
  getPublishedListUrl: () => string;
  getPublishedItemUrl: (tableId?: number, itemId?: TableItemId) => string;
  getDataModelItemUrl: () => string;
};

export const TABLE_ITEM_FIXTURES: TableItemFixture[] = [
  {
    kind: "segment",
    itemName: "Paid orders",
    itemsPath: "segments",
    itemIdParam: "segmentId",
    nowDescription:
      'The segment reads this as the current time, so relative dates, such as "last 30 days", count from it. SQL written in this test reads the real current time.',
    inputsDescription:
      "The segment reads this test data instead of the real tables.",
    outputDescription: "Checks on the rows the segment matches.",
    pages: {
      overview: SegmentTestOverviewPage,
      runs: SegmentTestRunsPage,
      run: SegmentTestRunPage,
    },
    createTest: ({ itemId = ITEM_ID, ...opts } = {}) =>
      createMockSegmentTest({ id: TEST_ID, segment_id: itemId, ...opts }),
    setupItemEndpoints: () => {
      const segment = createMockSegment({
        id: ITEM_ID,
        name: "Paid orders",
        table_id: TABLE_ID,
      });
      setupSegmentEndpoint(segment);
      setupForbiddenSegmentEndpoint(FORBIDDEN_ITEM_ID);
      setupUpdateSegmentEndpoint(segment);
    },
    updateItem: (store) =>
      store.dispatch(
        segmentApi.endpoints.updateSegment.initiate({
          id: ITEM_ID,
          name: "Paid",
          revision_message: "Rename",
        }),
      ),
    getPublishedListUrl: () => Urls.dataStudioTableSegments(TABLE_ID),
    getPublishedItemUrl: (tableId = TABLE_ID, itemId = ITEM_ID) =>
      Urls.dataStudioPublishedTableSegment(tableId, {
        id: itemId,
        name: "Paid orders",
      }),
    getDataModelItemUrl: () =>
      Urls.dataStudioDataModelSegment({
        ...DATA_MODEL_TABLE_PARAMS,
        segmentId: ITEM_ID,
        segmentName: "Paid orders",
      }),
  },
  {
    kind: "measure",
    itemName: "Total revenue",
    itemsPath: "measures",
    itemIdParam: "measureId",
    nowDescription:
      'The measure reads this as the current time, so relative dates, such as "last 30 days", count from it. SQL written in this test reads the real current time.',
    inputsDescription:
      "The measure reads this test data instead of the real tables.",
    outputDescription: "Checks on the value the measure computes.",
    pages: {
      overview: MeasureTestOverviewPage,
      runs: MeasureTestRunsPage,
      run: MeasureTestRunPage,
    },
    createTest: ({ itemId = ITEM_ID, ...opts } = {}) =>
      createMockMeasureTest({ id: TEST_ID, measure_id: itemId, ...opts }),
    setupItemEndpoints: () => {
      const measure = createMockMeasure({
        id: ITEM_ID,
        name: "Total revenue",
        table_id: TABLE_ID,
      });
      setupMeasureEndpoint(measure);
      setupForbiddenMeasureEndpoint(FORBIDDEN_ITEM_ID);
      setupUpdateMeasureEndpoint(measure);
    },
    updateItem: (store) =>
      store.dispatch(
        measureApi.endpoints.updateMeasure.initiate({
          id: ITEM_ID,
          name: "Paid",
          revision_message: "Rename",
        }),
      ),
    getPublishedListUrl: () => Urls.dataStudioTableMeasures(TABLE_ID),
    getPublishedItemUrl: (tableId = TABLE_ID, itemId = ITEM_ID) =>
      Urls.dataStudioPublishedTableMeasure(tableId, {
        id: itemId,
        name: "Total revenue",
      }),
    getDataModelItemUrl: () =>
      Urls.dataStudioDataModelMeasure({
        ...DATA_MODEL_TABLE_PARAMS,
        measureId: ITEM_ID,
        measureName: "Total revenue",
      }),
  },
];

export type TableItemLocation = "published-table" | "data-model";

export function getItemUrl(
  fixture: TableItemFixture,
  location: TableItemLocation = "published-table",
) {
  return location === "data-model"
    ? fixture.getDataModelItemUrl()
    : fixture.getPublishedItemUrl();
}

type SetupTableItemEndpointsOpts = {
  tableMetadataError?: string;
};

export function setupTableItemEndpoints(
  fixture: TableItemFixture,
  { tableMetadataError }: SetupTableItemEndpointsOpts = {},
) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  const database = createMockDatabase({ id: DATABASE_ID, name: "Warehouse" });
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupSchemaEndpoints(database);
  if (tableMetadataError) {
    setupTableQueryMetadataEndpointError(TABLE_ID, tableMetadataError);
  }
  setupTableEndpoints(
    createMockTable({
      id: TABLE_ID,
      db_id: DATABASE_ID,
      db: database,
      schema: "PUBLIC",
      display_name: "Orders",
    }),
  );
  fixture.setupItemEndpoints();
}

const VIEW_PATHS: Record<View, string> = {
  overview: "",
  runs: "/runs",
  run: "/runs/:runId",
};

export function renderTableItemTestPage(
  fixture: TableItemFixture,
  view: View,
  initialRoute: string,
) {
  const Page = fixture.pages[view];
  const itemPath = `${fixture.itemsPath}/:${fixture.itemIdParam}/tests/:testId${VIEW_PATHS[view]}`;

  return renderWithProviders(
    <>
      <Route
        path={`/data-studio/library/tables/:tableId/${itemPath}`}
        element={<Page />}
      />
      <Route
        path={`/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/${itemPath}`}
        element={<Page />}
      />
    </>,
    { withRouter: true, initialRoute },
  );
}
