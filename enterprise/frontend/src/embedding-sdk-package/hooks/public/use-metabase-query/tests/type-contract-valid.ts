import type { MetabaseCard } from "metabase/embedding-sdk/types/question";

import type { UseMetabaseQueryObjectResult } from "..";
import {
  aggregations,
  breakout,
  count,
  filter,
  orderBy,
  useMetabaseQuery,
  useMetabaseQueryObject,
} from "..";
import type {
  LegacyQuestionSource,
  MetabaseBreakout,
  MetabaseLocalFieldReference,
  MetabaseOrderBy,
  MetabaseQueryOptions,
} from "../../../../data-app";
import { defineAction, defineQuery } from "../../../../data-app";
import { useAction, useDataAppAction } from "../../use-action";

const ordersQuery = defineQuery({
  entityId: "ordersQuestionEntity1",
  columns: {
    ID: { type: "column", name: "ID", displayName: "ID", jsType: "number" },
    STATUS: {
      type: "column",
      name: "STATUS",
      displayName: "Status",
      jsType: "string",
    },
    AMOUNT: {
      type: "column",
      name: "AMOUNT",
      displayName: "Amount",
      jsType: "number",
    },
    CREATED_AT: {
      type: "column",
      name: "CREATED_AT",
      displayName: "Created At",
      jsType: "Date",
    },
  },
});

const _queryEntityId: "ordersQuestionEntity1" = ordersQuery.entityId;
const _queryColumnName: "STATUS" = ordersQuery.columns.STATUS.name;

const CreateOrder = defineAction({
  entityId: "createOrderEntity",
  kind: "row/create",
  parameters: {
    status: { jsType: "string", required: true },
    amount: { jsType: "number", required: false },
    note: { jsType: "unknown", required: false },
  },
});

const _actionEntityId: "createOrderEntity" = CreateOrder.entityId;

const UpdateOrder = defineAction({
  entityId: "updateOrderEntity",
  kind: "row/update",
  parameters: {
    id: { jsType: "number", required: true },
    status: { jsType: "string", required: false },
  },
});

// --------
// Compile-time contracts that must pass type-checking.
//
// IMPORTANT: Only include type constructs that are not already covered by unit tests.
// If the usage pattern is already covered by a unit test, do not add it here.
//
// Enforced by the TypeScript compiler.
// These fixtures never run.
// --------

const _validCardQuery = {
  query: {
    "lib/type": "mbql/query",
    database: 1,
    stages: [],
  },
} satisfies MetabaseCard;

// Only this value's type is used to verify the hook result can populate a card.
const hookResult = {} as UseMetabaseQueryObjectResult;
const _validHookResultCard = {
  query: hookResult.query,
} satisfies MetabaseCard;

function ValidTypeFixtures() {
  // A definition types `execute` and `result` on its own, no generics written.
  const createOrder = useDataAppAction(CreateOrder);

  void createOrder.execute({ status: "shipped" });
  void createOrder.execute({ status: "shipped", amount: 10, note: "Gift" });

  const createdRow = createOrder.result?.["created-row"];

  void createdRow;

  const updateOrder = useDataAppAction(UpdateOrder);

  void updateOrder.execute({ id: 1 });

  // The SDK hook takes a plain definition object, and a `defineAction` export too.
  const sdkCreateOrder = useAction({
    entityId: "createOrderEntity",
    kind: "row/create",
    parameters: { status: { jsType: "string", required: true } },
  });

  void sdkCreateOrder.execute({ status: "shipped" });
  void useAction(CreateOrder).execute({ status: "shipped" });

  const updatedCount: number | undefined = updateOrder.result?.["rows-updated"];

  void updatedCount;

  // A raw id types nothing, so the generics still stand in for a definition.
  const rawAction = useAction<{ status: string }, "create">(51);

  void rawAction.execute({ status: "shipped" });

  // A definition's columns type the rows of its question.
  const { data } = useMetabaseQuery(ordersQuery);
  const id: number | null | undefined = data?.rows[0]?.ID;
  const status: string | null | undefined = data?.rows[0]?.STATUS;
  const createdAt: string | null | undefined = data?.rows[0]?.CREATED_AT;

  void [id, status, createdAt];

  // Filtering alone leaves the question's rows in place.
  const filteredResult = useMetabaseQuery(ordersQuery, {
    filters: [
      filter(ordersQuery.columns.STATUS, "=", "paid"),
      filter({ type: "column", name: "STATUS" }, "contains", "p"),
      filter({ type: "column", name: "AMOUNT" }, ">", 1),
      filter({ type: "column", name: "CREATED_AT" }, "time-interval", [
        -24,
        "month",
      ]),
    ],
    orderBys: [
      orderBy(ordersQuery.columns.CREATED_AT, "desc"),
      { type: "column", name: "AMOUNT", direction: "asc" },
    ],
    limit: 10,
  });

  const filteredStatus: string | null | undefined =
    filteredResult.data?.rows[0]?.STATUS;

  void filteredStatus;

  useMetabaseQueryObject(ordersQuery, { limit: 10 });

  // Grouping in the dynamic stage re-keys the result rows.
  const groupedResult = useMetabaseQuery(ordersQuery, {
    aggregations: [count()],
    breakouts: [{ type: "column", name: "STATUS" }],
    orderBys: [{ type: "column", name: "count" }],
  });

  const groupedStatus: string | null | undefined =
    groupedResult.data?.rows[0]?.STATUS;
  const groupedCount: number | null | undefined =
    groupedResult.data?.rows[0]?.count;

  void [groupedStatus, groupedCount];

  const createdMonth = breakout(ordersQuery.columns.CREATED_AT, {
    unit: "month",
    name: "created_month",
  });
  const total = aggregations.sum(ordersQuery.columns.AMOUNT, { name: "total" });

  const regroupedResult = useMetabaseQuery(ordersQuery, {
    aggregations: [
      total,
      aggregations.max({ type: "column", name: "AMOUNT" }),
      aggregations.distinct(
        { type: "column", name: "STATUS" },
        { name: "statuses" },
      ),
    ],
    breakouts: [
      createdMonth,
      breakout(
        { type: "column", name: "CREATED_AT" },
        { unit: "year", name: "created_year" },
      ),
    ],
    orderBys: [orderBy(createdMonth, "desc"), orderBy(total, "desc")],
  });

  const regroupedMonth: string | null | undefined =
    regroupedResult.data?.rows[0]?.created_month;
  const regroupedYear: string | null | undefined =
    regroupedResult.data?.rows[0]?.created_year;
  const regroupedTotal: number | null | undefined =
    regroupedResult.data?.rows[0]?.total;
  const regroupedMax: number | null | undefined =
    regroupedResult.data?.rows[0]?.max;

  void [regroupedMonth, regroupedYear, regroupedTotal, regroupedMax];

  return null;
}

void ValidTypeFixtures;

for (const numBins of [10, 50, 100] as const) {
  breakout(ordersQuery.columns.AMOUNT, {
    binning: { strategy: "num-bins", numBins },
  });
}

// --------
// Compile-time contracts for the source of a data app written for the
// Metabase 65 and 66 packages. An upgraded package may deprecate these
// definitions, but it must still type-check them.
//
// Enforced by the TypeScript compiler.
// These fixtures never run.
// --------

// `metabase.schema.ts`, as the server generated it for those versions.
const schema = {
  tables: {
    scoreboardActions: {
      type: "table",
      id: 215,
      name: "Scoreboard Actions",
      fields: {
        createdAt: {
          type: "column",
          name: "created_at",
          slug: "created_at",
          jsType: "Date",
          fieldId: 2167,
          tableId: 215,
        },
        id: {
          type: "column",
          name: "id",
          slug: "id",
          jsType: "number",
          fieldId: 2163,
          tableId: 215,
        },
        score: {
          type: "column",
          name: "score",
          slug: "score",
          jsType: "number",
          fieldId: 2165,
          tableId: 215,
        },
        status: {
          type: "column",
          name: "status",
          slug: "status",
          jsType: "string",
          fieldId: 2166,
          tableId: 215,
        },
        teamName: {
          type: "column",
          name: "team_name",
          slug: "team_name",
          jsType: "string",
          fieldId: 2164,
          tableId: 215,
        },
      },
    },
  },
} as const;

const teams = schema.tables.scoreboardActions;

const teamList = defineQuery({
  entityId: "teamsAppTeamList00001",
  source: teams,
  fields: [teams.fields.teamName, teams.fields.score],
  orderBys: [orderBy(teams.fields.teamName, "asc")],
});

const createdMonth = breakout(teams.fields.createdAt, {
  unit: "month",
  name: "created_month",
});
const totalScore = aggregations.sum(teams.fields.score, {
  name: "total_score",
});

const activeScoreByMonth = defineQuery({
  entityId: "teamsAppScoreByMonth1",
  source: teams,
  filters: [filter(teams.fields.status, "=", "active")],
  aggregations: [totalScore],
  breakouts: [createdMonth],
  orderBys: [orderBy(createdMonth, "desc")],
  limit: 12,
});

const orderCount = defineQuery({
  source: { type: "card", entityId: "embeddedOrderCount001" },
});

const addTeam = defineAction({
  entityId: "teamsAppAddTeam000001",
  kind: "row/create",
  table: schema.tables.scoreboardActions,
});

const _orderCountSource: LegacyQuestionSource = {
  type: "card",
  entityId: "embeddedOrderCount001",
};
const _teamNameField: MetabaseLocalFieldReference = teams.fields.teamName;
const _byMonth: MetabaseBreakout = createdMonth;
const _byTeamName: MetabaseOrderBy = orderBy(teams.fields.teamName, "asc");
const _teamListOptions: MetabaseQueryOptions = {
  source: teams,
  fields: [teams.fields.teamName, teams.fields.score],
};

function OlderAppDefinitionsStillTypeCheck() {
  const teamsResult = useMetabaseQuery(teamList);
  const teamName: string | null | undefined =
    teamsResult.data?.rows[0]?.team_name;
  const score: number | null | undefined = teamsResult.data?.rows[0]?.score;

  void [teamName, score];

  const monthlyResult = useMetabaseQuery(activeScoreByMonth);
  const monthlyTotal: number | null | undefined =
    monthlyResult.data?.rows[0]?.total_score;

  void monthlyTotal;

  void useMetabaseQuery(orderCount).data?.rawRows?.[0]?.[0];

  void useAction(addTeam).execute({ team_name: "Blue" });
  void useAction(addTeam).execute({ team_name: "Blue", created_at: null });

  return null;
}

void OlderAppDefinitionsStillTypeCheck;
