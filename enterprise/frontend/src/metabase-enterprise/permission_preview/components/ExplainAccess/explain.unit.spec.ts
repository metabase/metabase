import type {
  PermissionDebugAnswer,
  PermissionDebugTable,
} from "metabase-types/api";

import {
  type TableStatus,
  getTableProblemNotes,
  getTableStatus,
} from "./explain";
import {
  createAnswer,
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
        "Sandy Sales",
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
        "Sandy Sales",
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
        "Sandy Sales",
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
        "Sandy Sales",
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
        "Sandy Sales",
      ),
    ).toEqual([
      "Sales needs the attributes region and state, which Sandy Sales doesn't have. Set them on Sandy Sales in Admin › People, or in their sign-in provider.",
    ]);
  });
});
