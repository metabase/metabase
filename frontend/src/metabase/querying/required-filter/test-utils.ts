import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import type { Database, Table } from "metabase-types/api";
import { createMockCard, createMockSegment } from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createReviewsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

export const DEFAULT_SEGMENT_ID = 100;
export const RULE_SET_AT = "2026-12-11T10:00:00Z";

/** The Sample Database, with a required filter on Orders.Created At and a default segment. */
export function createRequiredFilterDatabase(
  ordersOpts?: Partial<Table>,
): Database {
  return createSampleDatabase({
    tables: [
      createOrdersTable({
        required_filter_field_id: ORDERS.CREATED_AT,
        required_filter_default: {
          type: "relative-date",
          value: -30,
          unit: "day",
        },
        required_filter_set_at: RULE_SET_AT,
        default_segment_id: DEFAULT_SEGMENT_ID,
        segments: [
          createMockSegment({
            id: DEFAULT_SEGMENT_ID,
            name: "Big orders",
            table_id: ORDERS_ID,
          }),
        ],
        ...ordersOpts,
      }),
      createPeopleTable(),
      createProductsTable(),
      createReviewsTable(),
    ],
  });
}

/**
 * A new question on Orders in {@link createRequiredFilterDatabase}, with the Table's defaults applied. `tableQuery`
 * is the plain query on Orders.
 */
export function createNewRequiredFilterQuestion(ordersOpts?: Partial<Table>) {
  const database = createRequiredFilterDatabase(ordersOpts);
  const metadata = createMockMetadata({ databases: [database] });
  const provider = Lib.metadataProvider(database.id, metadata);
  const tableQuery = Lib.queryFromTableOrCardMetadata(
    provider,
    checkNotNull(Lib.tableOrCardMetadata(provider, ORDERS_ID)),
  );
  const question = new Question(
    createMockCard({ id: undefined }),
    metadata,
  ).setQuery(Lib.applyNewQueryDefaults(tableQuery).query);
  return { metadata, tableQuery, question };
}
