import type { MetabaseCard } from "metabase/embedding-sdk/types/question";

import type { MetabaseQueryDefinition, UseMetabaseQueryObjectResult } from "..";
import {
  aggregations,
  breakout,
  count,
  filter,
  orderBy,
  useMetabaseQuery,
  useMetabaseQueryObject,
} from "..";
import { defineAction, defineQuery } from "../../../../data-app";
import { useAction, useDataAppAction } from "../../use-action";

import { TEST_SCHEMA } from "./fixtures";

const ORDERS_COLUMNS = {
  ID: { type: "column", name: "ID", jsType: "number" },
  STATUS: { type: "column", name: "STATUS", jsType: "string" },
  AMOUNT: { type: "column", name: "AMOUNT", jsType: "number" },
  CREATED_AT: { type: "column", name: "CREATED_AT", jsType: "Date" },
} as const;

// @ts-expect-error a question's entity ID is a string
defineQuery({ entityId: 54, columns: ORDERS_COLUMNS });

// @ts-expect-error query definitions need the entity ID of the question they run
defineQuery({ columns: ORDERS_COLUMNS });

// @ts-expect-error query definitions list the columns of the question
defineQuery({ entityId: "ordersQuestionEntity1" });

// @ts-expect-error a definition's columns are keyed by name
defineQuery({
  entityId: "ordersQuestionEntity1",
  columns: [ORDERS_COLUMNS.ID],
});

// @ts-expect-error an older app's table query groups only with an aggregation
defineQuery({
  source: TEST_SCHEMA.tables.orders,
  breakouts: [TEST_SCHEMA.tables.orders.fields.status],
});

defineQuery({
  entityId: "ordersQuestionEntity1",
  columns: ORDERS_COLUMNS,
  // @ts-expect-error the question holds the clauses; pass them as the dynamic query
  filters: [filter(ORDERS_COLUMNS.STATUS, "=", "paid")],
});

const actionWithInvalidEntityId = {
  entityId: true,
  kind: "row/create",
  parameters: {},
} as const;

// @ts-expect-error an action's entity ID is a string
defineAction(actionWithInvalidEntityId);

// @ts-expect-error action definitions list the parameters of the action
defineAction({ entityId: "ordersEntity", kind: "row/create" });

// @ts-expect-error action definitions need the entity ID of the action a production build runs
defineAction({ kind: "row/create", parameters: {} });

defineAction({
  entityId: "ordersEntity",
  // @ts-expect-error an implicit action creates, updates or deletes a row
  kind: "row/upsert",
  parameters: {},
});

defineAction({
  entityId: "ordersEntity",
  kind: "row/create",
  // @ts-expect-error a parameter's type is one of the JavaScript types of a column
  parameters: { status: { jsType: "text" } },
});

const CreateOrder = defineAction({
  entityId: "createOrderEntity",
  kind: "row/create",
  parameters: {
    status: { jsType: "string", required: true },
    amount: { jsType: "number", required: false },
  },
});

// --------
// Compile-time contracts that must **fail** type-checking.
//
// Enforced by the TypeScript compiler.
// These fixtures never run.
// --------

// Only this value's type is used to reject passing the entire hook result to a card.
const hookResult = {} as UseMetabaseQueryObjectResult;
const _invalidHookResultCard = {
  // @ts-expect-error pass useMetabaseQueryObject(...).query, not the whole hook result
  query: hookResult,
} satisfies MetabaseCard;

// @ts-expect-error a time interval takes an amount and a unit
filter(ORDERS_COLUMNS.CREATED_AT, "time-interval", -24);

// @ts-expect-error only a date dimension takes a time interval
filter(ORDERS_COLUMNS.STATUS, "time-interval", [-24, "month"]);

// @ts-expect-error `unit` buckets a date, so only a date dimension offers it
breakout(ORDERS_COLUMNS.STATUS, { unit: "month" });

// @ts-expect-error A bucketed orderBy takes the bucketed breakout instead of options
orderBy(ORDERS_COLUMNS.CREATED_AT, "desc", { unit: "month" });

const ordersQuery = defineQuery({
  entityId: "ordersQuestionEntity1",
  columns: ORDERS_COLUMNS,
});

function InvalidTypeFixtures() {
  const ordersResult = useMetabaseQuery(ordersQuery);
  // @ts-expect-error a query's rows hold only the columns of its definition
  const _missing = ordersResult.data?.rows[0]?.MISSING;

  // @ts-expect-error a "Date" column holds an ISO string, not a Date
  const _createdAt: Date | null | undefined =
    ordersResult.data?.rows[0]?.CREATED_AT;

  // @ts-expect-error a query is a `defineQuery` definition, never an inline object
  useMetabaseQuery({
    entityId: "ordersQuestionEntity1",
    columns: ORDERS_COLUMNS,
  });

  // @ts-expect-error a query is a `defineQuery` definition, never an inline object
  useMetabaseQueryObject({
    entityId: "ordersQuestionEntity1",
    columns: ORDERS_COLUMNS,
  });

  const plainQuery = {
    entityId: "ordersQuestionEntity1",
    columns: ORDERS_COLUMNS,
  } satisfies MetabaseQueryDefinition;

  // @ts-expect-error a typed query object is still not a `defineQuery` export
  useMetabaseQuery(plainQuery);

  // @ts-expect-error a typed query object is still not a `defineQuery` export
  useMetabaseQueryObject(plainQuery);

  // @ts-expect-error a copy of a definition is not the definition
  useMetabaseQuery({ ...ordersQuery });

  // @ts-expect-error a copy of a definition is not the definition
  useMetabaseQueryObject({ ...ordersQuery });

  // @ts-expect-error a data app's action is a `defineAction` definition, never an inline object
  useDataAppAction({
    entityId: "createOrderEntity",
    kind: "row/create",
    parameters: {},
  });

  // @ts-expect-error a copy of a definition is not the definition
  useDataAppAction({ ...CreateOrder });

  // @ts-expect-error a data app never names an action by id
  useDataAppAction(51);

  // @ts-expect-error pass the `defineAction` export, not a table
  useDataAppAction(TEST_SCHEMA.tables.orders);

  // @ts-expect-error the SDK hook takes a definition object or an id, not a table
  useAction(TEST_SCHEMA.tables.orders);

  // @ts-expect-error the definition's parameter names are the only keys
  useAction(CreateOrder).execute({ status: "shipped", stauts: "shipped" });

  // @ts-expect-error a parameter value is typed by its `jsType`
  useAction(CreateOrder).execute({ status: 1 });

  // @ts-expect-error a required parameter can't be left out
  useAction(CreateOrder).execute({ amount: 10 });

  // @ts-expect-error a required parameter takes a value, not null
  useAction(CreateOrder).execute({ status: null });

  // @ts-expect-error an optional parameter is left out, never null: the server ignores a null
  useAction(CreateOrder).execute({ status: "shipped", amount: null });

  // @ts-expect-error `result` is discriminated by the action's kind
  void useAction(CreateOrder).result?.["rows-updated"];

  useMetabaseQuery(ordersQuery, {
    // @ts-expect-error Segments belong to a table, so the dynamic stage
    // cannot resolve one. Filter the question with it instead.
    filters: [TEST_SCHEMA.tables.orders.segments.completed],
  });

  useMetabaseQuery(ordersQuery, {
    aggregations: [
      // @ts-expect-error Measures belong to a table, so the dynamic stage
      // cannot resolve one. Aggregate the question with it instead.
      TEST_SCHEMA.tables.orders.measures.revenue,
    ],
  });

  // @ts-expect-error grouped dynamic clauses must include an explicit aggregation
  useMetabaseQuery(ordersQuery, {
    breakouts: [ORDERS_COLUMNS.STATUS],
  });

  const groupedResult = useMetabaseQuery(ordersQuery, {
    aggregations: [count()],
    breakouts: [ORDERS_COLUMNS.STATUS],
  });

  // @ts-expect-error grouping in the dynamic stage drops the other columns
  void groupedResult.data?.rows[0]?.AMOUNT;

  const namedResult = useMetabaseQuery(ordersQuery, {
    aggregations: [aggregations.sum(ORDERS_COLUMNS.AMOUNT, { name: "total" })],
  });

  // @ts-expect-error a named aggregation's column takes its name, not `sum`
  void namedResult.data?.rows[0]?.sum;

  useMetabaseQuery(ordersQuery, {
    aggregations: [count()],
    breakouts: [ORDERS_COLUMNS.STATUS],
    // @ts-expect-error a grouping dynamic stage orders by its own breakouts and aggregations
    orderBys: [{ type: "column", name: "AMOUNT" }],
  });

  useMetabaseQueryObject(ordersQuery, {
    // @ts-expect-error the question returns no column of that name
    filters: [filter({ type: "column", name: "NOPE" }, "not-null")],
  });

  useMetabaseQueryObject(ordersQuery, {
    // @ts-expect-error the question returns no column of that name
    orderBys: [{ type: "column", name: "NOPE" }],
  });

  useMetabaseQuery(ordersQuery, {
    // @ts-expect-error a string column takes no numeric comparison
    filters: [filter({ type: "column", name: "STATUS" }, ">", 1)],
  });

  useMetabaseQuery(ordersQuery, {
    // @ts-expect-error a number column takes no string operator
    filters: [filter({ type: "column", name: "AMOUNT" }, "contains", "x")],
  });

  useMetabaseQuery(ordersQuery, {
    // @ts-expect-error a date column takes no string operator
    filters: [filter({ type: "column", name: "CREATED_AT" }, "contains", "x")],
  });

  // @ts-expect-error `unit` buckets a date, so a string column doesn't take it
  useMetabaseQuery(ordersQuery, {
    aggregations: [count()],
    breakouts: [breakout({ type: "column", name: "STATUS" }, { unit: "year" })],
  });

  useMetabaseQuery(ordersQuery, {
    aggregations: [
      // @ts-expect-error a sum takes a number column
      aggregations.sum({ type: "column", name: "STATUS" }),
    ],
  });

  return null;
}

void InvalidTypeFixtures;

breakout(ORDERS_COLUMNS.AMOUNT, {
  // @ts-expect-error Bin counts must be 10, 50, or 100.
  binning: { strategy: "num-bins", numBins: 20 },
});

const customBinCount: number = 20;

breakout(ORDERS_COLUMNS.AMOUNT, {
  // @ts-expect-error An arbitrary number is not a preset bin count.
  binning: { strategy: "num-bins", numBins: customBinCount },
});
