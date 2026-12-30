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
      status: "sandboxed",
    },
    {
      case: "a security rule applies and the query couldn't be prepared",
      table: SANDBOXED,
      query: { segment: [] },
      status: "sandboxed",
    },
    {
      case: "another of the person's groups lifts the rule",
      table: createTable({
        sandboxes: [createSandbox({ "enforced?": false })],
      }),
      query: {},
      status: "can-view",
    },
    {
      case: "a SQL question reads a table with a rule",
      table: SANDBOXED,
      query: { reasons: { "sql-cards": SQL_CARDS } },
      status: "sandboxed",
    },
    {
      case: "View data is the deprecated No self-service",
      table: createTable({
        "view-data": { value: "legacy-no-self-service", groups: [] },
      }),
      query: {},
      status: "no-self-service",
    },
    {
      case: "impersonation is enforced on its database",
      table: createTable(),
      query: { reasons: { impersonations: [createImpersonation()] } },
      status: "impersonated",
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
      status: "impersonated",
    },
  ])("marks a table $status when $case", ({ table, query, status }) => {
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

  it("returns undetermined for a dashboard with an undecided card, citing the cards as the reason", () => {
    expect(
      getVerdict(
        GROUP_TARGET,
        {
          read: createAnswer({}),
          query: createAnswer({ decision: "undecided" }),
        },
        "dashboard",
      ),
    ).toEqual({
      kind: "unknown",
      text: "Can't tell if a member of Sales can see this dashboard.",
      examplesIntro:
        "Permission settings don't always give the answer, such as when one of its cards:",
    });
  });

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
  it("shortens the previewed person's collection to \"Sandy Sales's personal collection\"", () => {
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
