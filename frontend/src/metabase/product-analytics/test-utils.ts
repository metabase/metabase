import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { Card, RowValue, Table } from "metabase-types/api";
import { createMockCard, createMockColumn } from "metabase-types/api/mocks";
import { createOrdersTable } from "metabase-types/api/mocks/presets";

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

/** The unique key of the column `query` returns with this name. */
export function getColumnUniqueKey(
  query: Lib.Query,
  name: string,
): Lib.ColumnUniqueKey {
  return Lib.columnUniqueKey(checkNotNull(findReturnedColumn(query, name)));
}

/** The query of a Habit analysis of an event table, with default settings. */
export function getHabitQuery(
  table: Table,
  metadataProvider: Lib.MetadataProvider,
): Lib.Query {
  const settings = computeAnalysisSettings(
    "habit",
    { table, metadataProvider },
    {},
  );
  return Lib.buildProductAnalyticsQuery(
    getAnalysisState({
      kind: "habit",
      settings,
      table,
      baseQuery: Lib.fromJsQuery(metadataProvider, settings.base_query),
    }),
  );
}

/** The drill a click on the bar for `periods` in a Habit chart makes. */
export function getHabitDrill(
  habitQuery: Lib.Query,
  periods: RowValue,
): Lib.AnalysisDrill {
  return checkNotNull(
    getClickedDrill(habitQuery, {
      dimensions: [
        { column: createMockColumn({ name: "periods" }), value: periods },
      ],
    }),
  );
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
