import { createMockMetadata } from "__support__/metadata";
import { fireEvent } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type {
  Card,
  DatabaseFeature,
  DatetimeUnit,
  GetFieldValuesResponse,
  JsProductAnalysis,
  RowValue,
  TableId,
  TestFilterSpec,
} from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockCard,
  createMockColumn,
  createMockSegment,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { findReturnedColumn } from "./columns";
import { getClickedDrill } from "./drills/drill";
import { type EventNames, getEventNames } from "./event-names";
import { createNewAnalysis } from "./new-analysis";

/** The sample database's Orders table, set up as an event table. */
export const ORDERS_EVENT_TABLE = createOrdersTable({
  entity_type: "entity/EventTable",
  event_settings: {
    "columns.timestamp": "CREATED_AT",
    "columns.person": "USER_ID",
  },
});

/** The sample database, with `ORDERS_EVENT_TABLE` as its Orders table. */
export const EVENTS_PROVIDER = createMetadataProvider({
  metadata: createMockMetadata({
    databases: [
      createSampleDatabase({
        tables: [
          ORDERS_EVENT_TABLE,
          createPeopleTable(),
          createProductsTable(),
        ],
      }),
    ],
  }),
});

/**
 * The sample database's Products table, set up as an event table whose events
 * are named by category.
 */
export const PRODUCTS_EVENT_TABLE = createProductsTable({
  entity_type: "entity/EventTable",
  event_settings: {
    "columns.timestamp": "CREATED_AT",
    "columns.person": "ID",
    "columns.event_name": "CATEGORY",
  },
});

/** The sample database, with `PRODUCTS_EVENT_TABLE` as its Products table. */
export const EVENT_NAMES_PROVIDER = createMetadataProvider({
  metadata: createMockMetadata({
    databases: [
      createSampleDatabase({
        tables: [
          createOrdersTable(),
          createPeopleTable(),
          PRODUCTS_EVENT_TABLE,
        ],
      }),
    ],
  }),
});

/** The event names of a query on `PRODUCTS_EVENT_TABLE`. */
export const createEventNames = (
  query: Lib.Query,
  values: GetFieldValuesResponse["values"],
): EventNames => ({
  eventQuery: query,
  column: checkNotNull(findReturnedColumn(query, "CATEGORY")),
  names: getEventNames(values),
  isLoading: false,
  shouldSearchOnServer: false,
});

/** A filter on `PRODUCTS_EVENT_TABLE` that keeps the events with these names. */
export const createEventNameFilter = (...values: string[]): TestFilterSpec => ({
  type: "operator",
  operator: "=",
  args: [
    { type: "column", fieldId: PRODUCTS.CATEGORY },
    ...values.map((value) => ({ type: "literal" as const, value })),
  ],
});

/** A filter on `PRODUCTS_EVENT_TABLE` that isn't about the event name. */
export const PRICE_ABOVE_10: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "PRICE" },
    { type: "literal", value: 10 },
  ],
};

/** The names of the query's filters. */
export const getFilterNames = (query: Lib.Query) =>
  Lib.filters(query, -1).map(
    (filter) => Lib.displayInfo(query, -1, filter).displayName,
  );

/** A segment of the sample database's Orders table. */
export const DISCOUNTED_ORDERS_SEGMENT = createMockSegment({
  id: 1,
  table_id: ORDERS_ID,
  name: "Discounted",
  description: "Orders with a discount",
  definition: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        filters: [
          {
            type: "operator",
            operator: "not-null",
            args: [{ type: "column", fieldId: ORDERS.DISCOUNT }],
          },
        ],
      },
    ],
  }),
});

/** The sample database, with `DISCOUNTED_ORDERS_SEGMENT` on its Orders table. */
export const SEGMENTS_PROVIDER = createMetadataProvider({
  metadata: createMockMetadata({
    databases: [
      createSampleDatabase({
        tables: [
          createOrdersTable({ segments: [DISCOUNTED_ORDERS_SEGMENT] }),
          createPeopleTable(),
          createProductsTable(),
        ],
      }),
    ],
  }),
});

/** What a database needs to run a Cohorts analysis. The mock databases lack it. */
export const COHORTS_DATABASE_FEATURES: DatabaseFeature[] = [
  ...COMMON_DATABASE_FEATURES,
  ...LibAnalysis.requiredFeatures("cohorts"),
];

/** A query on the table with nothing added. Throws when the table isn't in the metadata provider. */
export const getTableQuery = (
  metadataProvider: Lib.MetadataProvider,
  tableId: TableId,
): Lib.Query => {
  const tableMetadata = Lib.tableOrCardMetadata(metadataProvider, tableId);
  if (tableMetadata === null) {
    throw new Error(`No metadata for table ${tableId}`);
  }
  return Lib.queryFromTableOrCardMetadata(metadataProvider, tableMetadata);
};

/** The unique key of the column `query` returns with this name. */
export function getColumnUniqueKey(
  query: Lib.Query,
  name: string,
): Lib.ColumnUniqueKey {
  return Lib.columnUniqueKey(checkNotNull(findReturnedColumn(query, name)));
}

/**
 * A breakout by the column `query` can break out by with this long name, like
 * "Product → Category", in `temporalUnit` if given.
 */
export function getBreakoutClause(
  query: Lib.Query,
  longDisplayName: string,
  temporalUnit?: DatetimeUnit,
): Lib.BreakoutClause {
  const column = checkNotNull(
    Lib.breakoutableColumns(query, -1).find(
      (column) =>
        Lib.displayInfo(query, -1, column).longDisplayName === longDisplayName,
    ),
  );
  const bucket =
    temporalUnit !== undefined
      ? Lib.availableTemporalBuckets(query, -1, column).find(
          (bucket) =>
            Lib.displayInfo(query, -1, bucket).shortName === temporalUnit,
        )
      : undefined;
  const queryWithBreakout = Lib.breakout(
    query,
    -1,
    bucket !== undefined ? Lib.withTemporalBucket(column, bucket) : column,
  );
  const [clause] = Lib.breakouts(queryWithBreakout, -1);
  return checkNotNull(clause);
}

/** A new Habit analysis of an event table, with `changes`. */
export function createHabitAnalysis(
  tableId: TableId,
  metadataProvider: Lib.MetadataProvider,
  changes: LibAnalysis.AnalysisChanges = {},
): LibAnalysis.Analysis {
  return LibAnalysis.updateAnalysis(
    createNewAnalysis("habit", tableId, metadataProvider),
    changes,
  );
}

/** The display info of a Habit analysis. Throws for another kind. */
export function getHabitInfo(
  analysis: LibAnalysis.Analysis,
): LibAnalysis.HabitAnalysisDisplayInfo {
  const info = LibAnalysis.displayInfo(analysis);
  if (info.kind !== "habit") {
    throw new Error(`Not a Habit analysis: ${info.kind}`);
  }
  return info;
}

/** The display info of a Cohorts analysis. Throws for another kind. */
export function getCohortsInfo(
  analysis: LibAnalysis.Analysis,
): LibAnalysis.CohortsAnalysisDisplayInfo {
  const info = LibAnalysis.displayInfo(analysis);
  if (info.kind !== "cohorts") {
    throw new Error(`Not a Cohorts analysis: ${info.kind}`);
  }
  return info;
}

/** `createHabitAnalysis` as JSON, as a saved card holds it. */
export function createJsHabitAnalysis(
  tableId: TableId,
  metadataProvider: Lib.MetadataProvider,
  changes: LibAnalysis.AnalysisChanges = {},
): JsProductAnalysis {
  return LibAnalysis.toJsAnalysis(
    createHabitAnalysis(tableId, metadataProvider, changes),
  );
}

/** The query of `createHabitAnalysis`. */
export function getHabitQuery(
  tableId: TableId,
  metadataProvider: Lib.MetadataProvider,
  changes: LibAnalysis.AnalysisChanges = {},
): Lib.Query {
  return LibAnalysis.buildQuery(
    createHabitAnalysis(tableId, metadataProvider, changes),
  );
}

/**
 * The drill a click on the bar for `periods` in a Habit chart makes, in the
 * `group` of a broken-out chart if given.
 */
export function getHabitDrill(
  habitQuery: Lib.Query,
  periods: RowValue,
  group?: RowValue,
): LibAnalysis.AnalysisDrill {
  const dimensions = [
    { column: createMockColumn({ name: "periods" }), value: periods },
  ];
  if (group !== undefined) {
    dimensions.push({
      column: createMockColumn({ name: "breakout" }),
      value: group,
    });
  }
  return checkNotNull(getClickedDrill(habitQuery, { dimensions }));
}

export const createMockAnalysisCard = (opts: Partial<Card> = {}): Card =>
  createMockCard({
    id: 7,
    name: "Weekly habit",
    type: "product-analysis",
    display: "bar",
    can_write: true,
    ...opts,
  });

/**
 * Presses on a draggable element at 0, 0 and moves to the point, without
 * dropping. jsdom has no layout, so mock where the drop targets are.
 */
export const dragTo = (element: Element, x: number, y: number) => {
  fireEvent.mouseDown(element, { clientX: 0, clientY: 0 });
  // Far enough that the press becomes a drag.
  fireEvent.mouseMove(document, { clientX: 20, clientY: 20 });
  fireEvent.mouseMove(document, { clientX: x, clientY: y });
};
