import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type {
  Card,
  DatabaseFeature,
  DatetimeUnit,
  JsBreakoutClause,
  RowValue,
  Table,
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
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { computeAnalysisSettings } from "./analyses/config";
import { getAnalysisState } from "./analysis-state";
import { findReturnedColumn } from "./columns";
import { getClickedDrill } from "./drills/drill";

/** The sample database's Orders table, set up as an event table. */
export const ORDERS_EVENT_TABLE = createOrdersTable({
  entity_type: "entity/EventTable",
  event_settings: {
    "columns.timestamp": "CREATED_AT",
    "columns.person": "USER_ID",
  },
});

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
  "expressions/datetime",
  "now",
  "row-generators",
  "stage-ctes",
  "window-functions",
];

/** The unique key of the column `query` returns with this name. */
export function getColumnUniqueKey(
  query: Lib.Query,
  name: string,
): Lib.ColumnUniqueKey {
  return Lib.columnUniqueKey(checkNotNull(findReturnedColumn(query, name)));
}

/**
 * A stored breakout by the column `query` can break out by with this long
 * name, like "Product → Category", in `temporalUnit` if given.
 */
export function getJsBreakout(
  query: Lib.Query,
  longDisplayName: string,
  temporalUnit?: DatetimeUnit,
): JsBreakoutClause {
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
  return Lib.toJsBreakoutClause(checkNotNull(clause));
}

/**
 * The query of a Habit analysis of an event table, with default settings and
 * `breakout`.
 */
export function getHabitQuery(
  table: Table,
  metadataProvider: Lib.MetadataProvider,
  breakout: JsBreakoutClause | null = null,
): Lib.Query {
  const settings = computeAnalysisSettings(
    "habit",
    { table, metadataProvider },
    { breakout },
  );
  return Lib.buildProductAnalyticsQuery(
    getAnalysisState({
      kind: "habit",
      settings,
      baseQuery: Lib.fromJsQuery(metadataProvider, settings.base_query),
    }),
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
): Lib.AnalysisDrill {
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
