import type {
  PermissionDebugAnswer,
  PermissionDebugTable,
} from "metabase-types/api";

import {
  type TableStatus,
  getCollectionName,
  getTableStatus,
  getVerdict,
} from "./explain";
import {
  GROUP_TARGET,
  USER_TARGET,
  createAnswer,
  createCollection,
  createImpersonation,
  createSandbox,
  createTable,
} from "./fixtures";

const SANDBOXED = createTable({ sandboxes: [createSandbox()] });

const SQL_CARDS = [{ "card-id": 12, name: "Orders in SQL", "db-id": 1 }];

describe("getTableStatus", () => {
  it.each<{
    case: string;
    table: PermissionDebugTable;
    query: Partial<PermissionDebugAnswer>;
    status: TableStatus;
  }>([
    {
      case: "View data is blocked",
      table: createTable({ "view-data": { value: "blocked", groups: [] } }),
      query: {},
      status: "blocked",
    },
    {
      case: "a security rule filtered the query",
      table: SANDBOXED,
      query: { segment: ["sandboxed"] },
      status: "filtered",
    },
    {
      case: "a security rule applies and the query couldn't be prepared",
      table: SANDBOXED,
      query: { segment: [] },
      status: "filtered",
    },
    {
      case: "the person's other group lifts the rule",
      table: createTable({
        sandboxes: [createSandbox({ "enforced?": false })],
      }),
      query: {},
      status: "full-access",
    },
    {
      case: "only a question's SQL reads a table with a rule",
      table: createTable({
        sandboxes: [createSandbox()],
        "sql-only?": true,
      }),
      query: { reasons: { "sql-cards": SQL_CARDS } },
      status: "full-access",
    },
    {
      case: "a table with a rule is joined onto a SQL source",
      table: SANDBOXED,
      query: { reasons: { "sql-cards": SQL_CARDS } },
      status: "filtered",
    },
    {
      case: "impersonation is enforced on its database",
      table: createTable(),
      query: { reasons: { impersonations: [createImpersonation()] } },
      status: "filtered",
    },
    {
      case: "an enforced impersonation's attribute isn't set",
      table: createTable(),
      query: {
        reasons: {
          impersonations: [
            createImpersonation({ value: null, "missing?": true }),
          ],
        },
      },
      status: "filtered",
    },
  ])("is $status when $case", ({ table, query, status }) => {
    expect(getTableStatus(table, createAnswer(query))).toBe(status);
  });
});

describe("getVerdict", () => {
  it.each<{
    case: string;
    read: Partial<PermissionDebugAnswer>;
    query: Partial<PermissionDebugAnswer>;
    text: string;
  }>([
    {
      case: "can't open it",
      read: { decision: "denied" },
      query: {},
      text: "A member of Sales can't open this question.",
    },
    {
      case: "can't see its results",
      read: {},
      query: { decision: "denied" },
      text: "A member of Sales can open this question but can't see its results.",
    },
    {
      case: "can see it",
      read: {},
      query: {},
      text: "A member of Sales can see this question.",
    },
  ])(
    "says that a member of the previewed group $case",
    ({ read, query, text }) => {
      expect(
        getVerdict(GROUP_TARGET, {
          read: createAnswer(read),
          query: createAnswer(query),
        }).text,
      ).toBe(text);
    },
  );

  it("marks results filtered when a rule applies and the query couldn't be prepared", () => {
    expect(
      getVerdict(GROUP_TARGET, {
        read: createAnswer({}),
        query: createAnswer({ segment: [], reasons: { tables: [SANDBOXED] } }),
      }).kind,
    ).toBe("filtered");
  });
});

describe("getCollectionName", () => {
  it("calls the previewed person's own personal collection theirs", () => {
    expect(
      getCollectionName(
        createCollection({
          name: "Sandy Sales's Personal Collection",
          "personal?": true,
          "by-rule": true,
        }),
        USER_TARGET,
      ),
    ).toBe("Sandy Sales's personal collection");
  });

  it("keeps the name of someone else's personal collection", () => {
    expect(
      getCollectionName(
        createCollection({
          name: "Tina Tenant's Personal Collection",
          "personal?": true,
          value: "none",
        }),
        USER_TARGET,
      ),
    ).toBe("Tina Tenant's Personal Collection");
  });
});
