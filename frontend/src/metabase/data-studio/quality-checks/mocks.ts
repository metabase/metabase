import { dayjs } from "metabase/dayjs";

import type {
  QualityCheck,
  QualityCheckOwner,
  QualityCheckResult,
  QualityCheckRun,
  QualityCheckSchedule,
  QualityCheckTable,
  QualityCheckType,
} from "./types";

// PROTOTYPE: mocked
export const MOCK_LOAD_DELAY_MS = 900;

// PROTOTYPE: mocked
export const MOCK_MUTATION_DELAY_MS = 500;

// PROTOTYPE: mocked
export const MOCK_RUN_DELAY_MS = 1500;

// PROTOTYPE: mocked
export const MOCK_SERVER_ERROR = {
  status: 500,
  data: { message: "Couldn't reach the quality checks service" },
};

type MockDatabase = Pick<QualityCheckTable, "db_id" | "database_name">;

// PROTOTYPE: mocked
const MOCK_SAMPLE_DATABASE: MockDatabase = {
  db_id: 1,
  database_name: "Sample Database",
};

// PROTOTYPE: mocked
const MOCK_WAREHOUSE: MockDatabase = {
  db_id: 2,
  database_name: "Analytics Warehouse",
};

// PROTOTYPE: mocked
export const MOCK_TABLES: QualityCheckTable[] = [
  mockTable(1, "Orders", "PUBLIC", MOCK_SAMPLE_DATABASE),
  mockTable(2, "People", "PUBLIC", MOCK_SAMPLE_DATABASE),
  mockTable(3, "Products", "PUBLIC", MOCK_SAMPLE_DATABASE),
  mockTable(4, "Reviews", "PUBLIC", MOCK_SAMPLE_DATABASE),
  mockTable(5, "Accounts", "PUBLIC", MOCK_SAMPLE_DATABASE),
  mockTable(6, "Invoices", "PUBLIC", MOCK_SAMPLE_DATABASE),
  mockTable(7, "Order Facts", "analytics", MOCK_WAREHOUSE),
  mockTable(8, "Customers", "analytics", MOCK_WAREHOUSE),
  mockTable(9, "Subscriptions", "analytics", MOCK_WAREHOUSE),
  mockTable(10, "Payments", "staging", MOCK_WAREHOUSE),
  mockTable(11, "Events", "staging", MOCK_WAREHOUSE),
  mockTable(12, "Daily Revenue", "finance", MOCK_WAREHOUSE),
];

// PROTOTYPE: mocked
const MOCK_OWNERS: QualityCheckOwner[] = [
  { id: 1, common_name: "Ana Souza", email: "ana.souza@example.com" },
  { id: 2, common_name: "Kofi Mensah", email: "kofi.mensah@example.com" },
  { id: 3, common_name: "Priya Raman", email: "priya.raman@example.com" },
  { id: 4, common_name: "Tomás Herrera", email: "tomas.herrera@example.com" },
  { id: 5, common_name: "Yuki Tanaka", email: "yuki.tanaka@example.com" },
];

type MockCheckSeed = {
  name: string;
  tableId: number;
  type: QualityCheckType;
  schedule: QualityCheckSchedule;
  /** Index into MOCK_OWNERS, or null for a check whose owner was removed */
  owner: number | null;
  /** One letter per run, newest first: P passed, F failed, W warning. Empty for never run. */
  results: string;
  description?: string;
};

// PROTOTYPE: mocked
const MOCK_CHECK_SEEDS: MockCheckSeed[] = [
  {
    name: "Orders have a customer",
    tableId: 1,
    type: "not_null",
    schedule: "hourly",
    owner: 0,
    results: "PPPPPPPP",
    description: "Every order should be linked to the person who placed it.",
  },
  {
    name: "Order IDs are unique",
    tableId: 1,
    type: "unique",
    schedule: "daily",
    owner: 0,
    results: "PPPPPP",
  },
  {
    name: "Orders loaded in the last hour",
    tableId: 1,
    type: "freshness",
    schedule: "hourly",
    owner: 1,
    results: "FFPPPPPP",
    description:
      "The orders sync runs every 30 minutes. If this fails, check the ingestion job first.",
  },
  {
    name: "Order status is a known value",
    tableId: 1,
    type: "accepted_values",
    schedule: "daily",
    owner: 2,
    results: "WPPPWP",
    description: "Accepted values: pending, paid, shipped, refunded.",
  },
  {
    name: "Daily order volume is in range",
    tableId: 1,
    type: "row_count",
    schedule: "daily",
    owner: 1,
    results: "PPPPPPP",
  },
  {
    name: "People have an email",
    tableId: 2,
    type: "not_null",
    schedule: "daily",
    owner: 3,
    results: "WWPPP",
  },
  {
    name: "Emails are unique",
    tableId: 2,
    type: "unique",
    schedule: "weekly",
    owner: 3,
    results: "FPPP",
    description: "Duplicate emails break the marketing sync.",
  },
  {
    name: "Product categories are valid",
    tableId: 3,
    type: "accepted_values",
    schedule: "weekly",
    owner: 2,
    results: "PPPP",
  },
  {
    name: "Product SKUs are unique",
    tableId: 3,
    type: "unique",
    schedule: "daily",
    owner: 2,
    results: "PPPPPP",
  },
  {
    name: "Reviews have a rating",
    tableId: 4,
    type: "not_null",
    schedule: "daily",
    owner: 4,
    results: "PPPPP",
  },
  {
    name: "Ratings are between 1 and 5",
    tableId: 4,
    type: "accepted_values",
    schedule: "daily",
    owner: 4,
    results: "FFFPP",
    description: "Ratings outside this range skew the product scorecards.",
  },
  {
    name: "Accounts have a plan",
    tableId: 5,
    type: "not_null",
    schedule: "weekly",
    owner: 0,
    results: "PPP",
  },
  {
    name: "Account plan is a known value",
    tableId: 5,
    type: "accepted_values",
    schedule: "monthly",
    owner: null,
    results: "PP",
  },
  {
    name: "Invoices loaded today",
    tableId: 6,
    type: "freshness",
    schedule: "daily",
    owner: 1,
    results: "PPPPPPP",
  },
  {
    name: "Invoice numbers are unique",
    tableId: 6,
    type: "unique",
    schedule: "daily",
    owner: 1,
    results: "",
    description: "Finance asked for this before the next close.",
  },
  {
    name: "Order facts row count is stable",
    tableId: 7,
    type: "row_count",
    schedule: "hourly",
    owner: 0,
    results: "WPPPPPPP",
    description: "Warns on a 10% drop and fails on a 50% drop.",
  },
  {
    name: "Order facts refreshed in the last 2 hours",
    tableId: 7,
    type: "freshness",
    schedule: "hourly",
    owner: 0,
    results: "PPPPPPPP",
  },
  {
    name: "One row per customer",
    tableId: 8,
    type: "unique",
    schedule: "daily",
    owner: 2,
    results: "PPPPP",
  },
  {
    name: "Customers have a signup date",
    tableId: 8,
    type: "not_null",
    schedule: "daily",
    owner: 2,
    results: "FPPPP",
  },
  {
    name: "Subscription status is a known value",
    tableId: 9,
    type: "accepted_values",
    schedule: "daily",
    owner: 3,
    results: "WPPPP",
  },
  {
    name: "Payments loaded in the last day",
    tableId: 10,
    type: "freshness",
    schedule: "daily",
    owner: 4,
    results: "FFFFP",
    description: "Depends on the nightly export from the payment processor.",
  },
  {
    name: "Payments have an amount",
    tableId: 10,
    type: "not_null",
    schedule: "hourly",
    owner: 4,
    results: "PPPPPPPP",
  },
  {
    name: "Events row count is stable",
    tableId: 11,
    type: "row_count",
    schedule: "hourly",
    owner: 1,
    results: "",
  },
  {
    name: "One row per day of revenue",
    tableId: 12,
    type: "unique",
    schedule: "monthly",
    owner: 3,
    results: "PP",
  },
  {
    name: "Daily revenue refreshed this week",
    tableId: 12,
    type: "freshness",
    schedule: "weekly",
    owner: null,
    results: "",
  },
];

// PROTOTYPE: mocked
const MOCK_RESULTS_BY_LETTER: Record<string, QualityCheckResult> = {
  P: "passed",
  F: "failed",
  W: "warning",
};

// PROTOTYPE: mocked
const MOCK_HOURS_BETWEEN_RUNS: Record<QualityCheckSchedule, number> = {
  hourly: 1,
  daily: 24,
  weekly: 24 * 7,
  monthly: 24 * 30,
};

// PROTOTYPE: mocked
const MOCK_RUN_MESSAGES: Record<
  QualityCheckType,
  Record<Exclude<QualityCheckResult, "passed">, string>
> = {
  not_null: {
    failed: "412 rows are missing a value",
    warning: "7 rows are missing a value",
  },
  unique: {
    failed: "38 values appear more than once",
    warning: "2 values appear more than once",
  },
  freshness: {
    failed: "Last updated 3 days ago",
    warning: "Last updated 26 hours ago",
  },
  accepted_values: {
    failed: "214 rows have a value outside the accepted list",
    warning: "5 rows have a value outside the accepted list",
  },
  row_count: {
    failed: "Row count dropped 62% since the previous run",
    warning: "Row count dropped 12% since the previous run",
  },
};

// PROTOTYPE: mocked
function mockTable(
  id: number,
  displayName: string,
  schema: string,
  database: MockDatabase,
): QualityCheckTable {
  return { id, schema, display_name: displayName, ...database };
}

// PROTOTYPE: mocked
function mockRun(
  type: QualityCheckType,
  result: QualityCheckResult,
  startedAt: string,
): QualityCheckRun {
  return {
    result,
    started_at: startedAt,
    message: result === "passed" ? null : MOCK_RUN_MESSAGES[type][result],
  };
}

// PROTOTYPE: mocked
function mockRuns(seed: MockCheckSeed): QualityCheckRun[] {
  const hoursBetweenRuns = MOCK_HOURS_BETWEEN_RUNS[seed.schedule];
  return [...seed.results].flatMap((letter, index) => {
    const result = MOCK_RESULTS_BY_LETTER[letter];
    if (result === undefined) {
      return [];
    }
    const startedAt = dayjs()
      .subtract(index * hoursBetweenRuns, "hour")
      .subtract(20 + seed.tableId, "minute")
      .toISOString();
    return [mockRun(seed.type, result, startedAt)];
  });
}

// PROTOTYPE: mocked
export function createMockQualityChecks(): QualityCheck[] {
  return MOCK_CHECK_SEEDS.flatMap((seed, index) => {
    const table = MOCK_TABLES.find(({ id }) => id === seed.tableId);
    if (table === undefined) {
      return [];
    }
    return [
      {
        id: index + 1,
        name: seed.name,
        description: seed.description ?? null,
        type: seed.type,
        table,
        schedule: seed.schedule,
        owner: seed.owner === null ? null : (MOCK_OWNERS[seed.owner] ?? null),
        runs: mockRuns(seed),
      },
    ];
  });
}

// PROTOTYPE: mocked
export function createMockRun(type: QualityCheckType): QualityCheckRun {
  return mockRun(type, mockRunResult(Math.random()), dayjs().toISOString());
}

// PROTOTYPE: mocked
function mockRunResult(roll: number): QualityCheckResult {
  if (roll < 0.7) {
    return "passed";
  }
  return roll < 0.85 ? "warning" : "failed";
}
