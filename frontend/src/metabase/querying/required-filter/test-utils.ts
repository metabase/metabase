import { createMockMetadata } from "__support__/metadata";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import type { Database, FieldId, Table, TableId } from "metabase-types/api";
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

const DAY_MS = 24 * 60 * 60 * 1000;
export const BEFORE_RULE = new Date(
  Date.parse(RULE_SET_AT) - DAY_MS,
).toISOString();
export const AFTER_RULE = new Date(
  Date.parse(RULE_SET_AT) + DAY_MS,
).toISOString();

type RequiredFilterRuleOpts = {
  tableId: TableId;
  fieldId: FieldId;
};

/** A Table's required filter on `fieldId` with a previous-30-days default, and its default segment. */
export function createRequiredFilterRule({
  tableId,
  fieldId,
}: RequiredFilterRuleOpts): Partial<Table> {
  return {
    required_filter_field_id: fieldId,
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
        table_id: tableId,
      }),
    ],
  };
}

/** Matches the default filter of {@link createRequiredFilterRule} on `fieldId`, as a clause of a query's filters. */
export function defaultFilterMatcher(fieldId: FieldId) {
  return [
    "time-interval",
    expect.anything(),
    ["field", expect.anything(), fieldId],
    -30,
    "day",
  ];
}

/** The Sample Database, with a required filter on Orders.Created At and a default segment. */
export function createRequiredFilterDatabase(
  ordersOpts?: Partial<Table>,
): Database {
  return createSampleDatabase({
    tables: [
      createOrdersTable({
        ...createRequiredFilterRule({
          tableId: ORDERS_ID,
          fieldId: ORDERS.CREATED_AT,
        }),
        ...ordersOpts,
      }),
      createPeopleTable(),
      createProductsTable(),
      createReviewsTable(),
    ],
  });
}

/** A new question on Orders in {@link createRequiredFilterDatabase}, with the Table's defaults applied. */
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
  return { question };
}
