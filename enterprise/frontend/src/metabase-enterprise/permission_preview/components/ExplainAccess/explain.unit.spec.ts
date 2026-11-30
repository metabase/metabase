import type {
  PermissionDebugAnswer,
  PermissionDebugTable,
} from "metabase-types/api";

import {
  type TableStatus,
  getCollectionName,
  getTableProblemNotes,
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
      case: "the person's other group lifts the rule",
      table: createTable({
        sandboxes: [createSandbox({ "enforced?": false })],
      }),
      query: {},
      status: "full-access",
    },
    {
      case: "a SQL question reads a table with a rule",
      table: SANDBOXED,
      query: { reasons: { "sql-cards": SQL_CARDS } },
      status: "full-access",
    },
    {
      case: "a failing SQL question reads a table with a rule",
      table: SANDBOXED,
      query: { outcome: "broken", reasons: { "sql-cards": SQL_CARDS } },
      status: "full-access",
    },
    {
      case: "another cause fails a query-builder question",
      table: SANDBOXED,
      query: { outcome: "broken" },
      status: "filtered",
    },
    {
      case: "impersonation is enforced on its database",
      table: createTable(),
      query: { reasons: { impersonations: [createImpersonation()] } },
      status: "filtered",
    },
    {
      case: "a problem names its database",
      table: SANDBOXED,
      query: {
        outcome: "broken",
        reasons: {
          problems: [{ type: "query-error", "db-id": 1, message: "No role" }],
        },
      },
      status: "cant-load",
    },
  ])("is $status when $case", ({ table, query, status }) => {
    expect(getTableStatus(table, createAnswer(query))).toBe(status);
  });
});

describe("getTableProblemNotes", () => {
  it("explains two groups' row and column security on one table, with the fix", () => {
    const table = createTable({
      sandboxes: [
        createSandbox(),
        createSandbox({ "group-id": 10, "group-name": "Support" }),
      ],
    });

    expect(
      getTableProblemNotes(
        table,
        {
          problems: [
            {
              type: "conflicting-sandboxes",
              "table-id": 1,
              "group-ids": [9, 10],
            },
          ],
        },
        USER_TARGET,
      ),
    ).toEqual([
      "Sales and Support both set row and column security on Orders. Keep one policy, or give one of the groups Can view on Orders.",
    ]);
  });

  it("explains row and column security with connection impersonation on one database", () => {
    expect(
      getTableProblemNotes(
        createTable(),
        {
          problems: [
            {
              type: "sandbox-and-impersonation",
              "db-id": 1,
              "sandbox-group-names": ["Sales"],
              "impersonation-group-names": ["Support"],
            },
          ],
        },
        USER_TARGET,
      ),
    ).toEqual([
      "Row and column security from Sales and connection impersonation from Support both apply on Sample Database. Keep one of the two policies.",
    ]);
  });

  it("names the attribute a user lacks for connection impersonation on a database", () => {
    expect(
      getTableProblemNotes(
        createTable(),
        {
          impersonations: [
            createImpersonation({ value: null, "missing?": true }),
          ],
          problems: [
            { type: "missing-attribute", attribute: "db_role", "db-id": 1 },
          ],
        },
        USER_TARGET,
      ),
    ).toEqual([
      "Sales needs the attribute db_role, which Sandy Sales doesn't have. Set it on Sandy Sales in Admin › People, or in their sign-in provider.",
    ]);
  });

  it("gives the query's own error when no rule explains it", () => {
    expect(
      getTableProblemNotes(
        createTable(),
        {
          problems: [
            {
              type: "query-error",
              "db-id": 1,
              message: "Invalid role: Sales Reader",
            },
          ],
        },
        USER_TARGET,
      ),
    ).toEqual(["Invalid role: Sales Reader"]);
  });

  it("names the attributes a user lacks, by the group that needs them, and where to set them", () => {
    const filter = { value: null, column: "Orders.State", "missing?": true };
    const table = createTable({
      sandboxes: [
        createSandbox({
          filters: [
            { ...filter, attribute: "region" },
            { ...filter, attribute: "state" },
          ],
        }),
      ],
    });

    expect(
      getTableProblemNotes(
        table,
        {
          problems: [
            { type: "missing-attribute", attribute: "region", "table-id": 1 },
            { type: "missing-attribute", attribute: "state", "table-id": 1 },
          ],
        },
        USER_TARGET,
      ),
    ).toEqual([
      "Sales needs the attributes region and state, which Sandy Sales doesn't have. Set them on Sandy Sales in Admin › People, or in their sign-in provider.",
    ]);
  });

  it("asks for a value picked in the preview when a group preview lacks one another group's rule needs", () => {
    expect(
      getTableProblemNotes(
        createTable(),
        {
          impersonations: [
            createImpersonation({
              "group-id": 10,
              "group-name": "Support",
              value: null,
              "missing?": true,
            }),
          ],
          problems: [
            { type: "missing-attribute", attribute: "db_role", "db-id": 1 },
          ],
        },
        GROUP_TARGET,
      ),
    ).toEqual([
      "Members of Sales need the attribute db_role (rule set by Support). Pick a value for it in the preview to see their view.",
    ]);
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
      case: "gets failing queries",
      read: {},
      query: { outcome: "broken" },
      text: "Queries fail for a member of Sales.",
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
