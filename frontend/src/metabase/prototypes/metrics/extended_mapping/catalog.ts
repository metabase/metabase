import {
  COLUMNS,
  type ColumnSpec,
  MEASURE_TABLES,
  MEASURE_COLUMNS as SHARED_MEASURE_COLUMNS,
} from "../explorer_v3/catalog";
import type { Dimension } from "../explorer_v3/dimensions";
import type { MetricExample } from "../explorer_v3/examples";

const EVENTS = "Analytic Events";
const ACTIVE_USERS = "Active users";
const TOTAL_PAYMENTS = "Total payments";
const TOTAL_SEATS = "Total seats";

// The old names read as counts next to Orders and Reviews; earlier iterations keep them.
const NEW_NAMES: Record<string, string> = {
  Payments: TOTAL_PAYMENTS,
  Seats: TOTAL_SEATS,
};

const renamed = (byName: Record<string, string>) =>
  Object.fromEntries(
    Object.entries(byName).map(([name, value]) => [
      NEW_NAMES[name] ?? name,
      value,
    ]),
  );

/** The table under each measure the examples use, event log included. */
export const TABLES: Record<string, string> = {
  ...renamed(MEASURE_TABLES),
  [ACTIVE_USERS]: EVENTS,
};

/** The column each measure adds up. */
export const MEASURE_COLUMNS = renamed(SHARED_MEASURE_COLUMNS);

export type MeasureSpec = {
  operator: "sum" | "count" | "distinct";
  /** What it aggregates; none for a count. */
  field?: string;
};

/** How to create a measure the instance lacks. */
export const measureSpec = (name: string): MeasureSpec => {
  if (name === ACTIVE_USERS) {
    return { operator: "distinct", field: "Account ID" };
  }
  const field = MEASURE_COLUMNS[name];
  return field ? { operator: "sum", field } : { operator: "count" };
};

/** What one row of a table stands for. */
export const GRAINS: Record<string, string> = {
  Orders: "order",
  People: "customer",
  Products: "product",
  Accounts: "account",
  Invoices: "invoice",
  Reviews: "review",
  [EVENTS]: "event",
};

/**
 * A table whose rows each belong to one row of another: many invoices per
 * account. Only this pair, to leave the other examples as they were reviewed.
 */
export const PARENTS: Record<string, { table: string; via: string }> = {
  Invoices: { table: "Accounts", via: "Account" },
};

const OWN_COLUMNS: ColumnSpec[] = [
  ...COLUMNS,
  {
    label: "Timestamp",
    table: EVENTS,
    column: "Timestamp",
    kind: "date",
    field: `${EVENTS}.Timestamp`,
    semantic: "creation-date",
  },
  {
    label: "Event",
    table: EVENTS,
    column: "Event",
    kind: "string",
    values: ["Page Viewed", "Button Clicked"],
    field: `${EVENTS}.Event`,
  },
  {
    label: "Page URL",
    table: EVENTS,
    column: "Page URL",
    kind: "string",
    field: `${EVENTS}.Page URL`,
  },
  {
    label: "Plan",
    table: EVENTS,
    via: "Account",
    column: "Plan",
    kind: "string",
    values: ["Basic", "Business", "Premium"],
    field: "Accounts.Plan",
  },
  {
    label: "Country",
    table: EVENTS,
    via: "Account",
    column: "Country",
    kind: "string",
    field: "Accounts.Country",
  },
];

/** A parent's columns describe its children too, read through the foreign key. */
const INHERITED_COLUMNS = Object.entries(PARENTS).flatMap(
  ([table, parent]): ColumnSpec[] => {
    const own = OWN_COLUMNS.filter((column) => column.table === table);
    return OWN_COLUMNS.filter(
      (column) =>
        column.table === parent.table &&
        !column.via &&
        // A parent's date would chart its children by cohort: left to the author.
        column.kind !== "date" &&
        !own.some((other) => other.field === column.field),
    ).map((column) => ({
      ...column,
      table,
      via: parent.via,
      label: own.some((other) => other.label === column.label)
        ? `${parent.via} → ${column.label}`
        : column.label,
    }));
  },
);

/** Scripted value lists Iteration 2's catalog lacks, to tell when two columns share none. */
const VALUES: Record<string, string[]> = {
  "Accounts.Country": ["US", "DE", "BR", "GB", "FR", "IN", "CA", "JP"],
};

const capitalize = (text: string) =>
  text.charAt(0).toUpperCase() + text.slice(1);

/**
 * A table with a column of its own and its parent's of the same name: both
 * say whose it is, "Invoice → Plan" and "Account → Plan". An author can't
 * tell which of them is the table's own.
 */
const withOwner = (column: ColumnSpec): ColumnSpec => {
  const grain = GRAINS[column.table];
  const isShadowed =
    !column.via &&
    INHERITED_COLUMNS.some(
      (other) => other.table === column.table && other.column === column.column,
    );
  return isShadowed && grain
    ? { ...column, label: `${capitalize(grain)} → ${column.label}` }
    : column;
};

/** Iteration 2's catalog plus the event log, a source unrelated to payments. */
export const ALL_COLUMNS: ColumnSpec[] = [
  ...OWN_COLUMNS.map(withOwner),
  ...INHERITED_COLUMNS,
].map(
  (column): ColumnSpec => ({
    ...column,
    values: column.values ?? VALUES[column.field],
  }),
);

/** Scripted: what a few values of a column look like, by the column itself. */
const SAMPLES: Record<string, string> = {
  "Orders.Total": "$52.72, $118.40",
  "Orders.Subtotal": "$49.21, $110.93",
  "Orders.Tax": "$2.90, $6.10",
  "Orders.Discount": "$6.42, empty",
  "Orders.Quantity": "2, 5",
  "Reviews.Rating": "4, 5",
  "Accounts.Seats": "5, 12, 40",
  "Invoices.Payment": "$29.00, $290.00",
  [`${EVENTS}.Timestamp`]: "Oct 3, 2024, 2:15 PM",
  [`${EVENTS}.Page URL`]: "/pricing, /signup",
};

const KIND_SAMPLES: Partial<Record<ColumnSpec["kind"], string>> = {
  date: "Oct 3, 2024",
  boolean: "true, false",
};

const MAX_SAMPLE_VALUES = 3;

/** A few of the dimension's values, to tell what it holds and in what format. */
export const sampleOf = ({ columns: [column] }: Dimension) =>
  column &&
  (column.values?.slice(0, MAX_SAMPLE_VALUES).join(", ") ??
    SAMPLES[column.field] ??
    KIND_SAMPLES[column.kind]);

/** The dimensions a measure exposes. */
export const dimensionsOf = (table: string): Dimension[] =>
  ALL_COLUMNS.filter((column) => column.table === table).map((column) => ({
    id: `${column.table}/${column.label}`,
    label: column.label,
    kind: column.kind,
    values: column.values,
    tier: "field",
    columns: [column],
  }));

/**
 * A saved metric, with the dimensions its author matched across its measures
 * by hand, under the names they gave them.
 */
export type SavedMetric = MetricExample & { named?: Record<string, string> };

/** Saved metrics offered as terms: math over measures, used as one pill. */
export const SAVED_METRICS: SavedMetric[] = [
  {
    id: "average-order-value",
    name: "Average order value",
    hint: "",
    formula: ["Revenue", "÷", "Orders"],
    where: [],
  },
  // Over two tables each, so as a term neither has a table of its own.
  {
    id: "payments-per-seat",
    name: "Payments per seat",
    hint: "",
    formula: [TOTAL_PAYMENTS, "÷", TOTAL_SEATS],
    where: [],
    named: { "Accounts/Created At|Invoices/Date Received": "Date" },
  },
  {
    id: "seat-utilization",
    name: "Seat utilization",
    hint: "",
    formula: [ACTIVE_USERS, "÷", TOTAL_SEATS],
    where: [],
    named: { [`Accounts/Created At|${EVENTS}/Timestamp`]: "Date" },
  },
];

export const DEFAULT_EXAMPLE_ID = "revenue-per-active-user";

export const EXAMPLES: MetricExample[] = [
  {
    id: "net-revenue",
    name: "Net revenue",
    hint: "Three measures with the same dimensions: the metric gets them all, with nothing to match.",
    formula: ["Revenue", "−", "Discounts", "−", "Tax"],
    where: [],
  },
  {
    id: "discounted-large-order-share",
    name: "Share of large discounted orders",
    hint: "A filtered term is one pill: Orders filtered by two segments, over all Orders.",
    formula: [
      {
        measure: "Orders",
        filters: ["Discount is not empty", "Quantity ≥ 5"],
      },
      "÷",
      "Orders",
    ],
    where: [],
  },
  {
    id: "gizmo-average-order-value",
    name: "Gizmo average order value",
    hint: "A term can be a metric: Average order value, filtered by a segment.",
    formula: [
      { metric: "average-order-value", filters: ["Product category = Gizmo"] },
    ],
    where: [],
  },
  {
    id: "payments-per-new-account",
    name: "Total payments per new account",
    hint: "Two related sources whose dimensions differ: Plan and Country match by themselves, the dates are yours to match.",
    formula: [TOTAL_PAYMENTS, "÷", "New accounts"],
    where: [],
  },
  {
    id: "payments-per-seat",
    name: "Total payments per seat",
    hint: "Mixed grain: an account has many invoices. Total seats is per account, Total payments per invoice, so the account's dimensions fit both and the invoice's own don't.",
    formula: [TOTAL_PAYMENTS, "÷", TOTAL_SEATS],
    where: [],
  },
  {
    id: DEFAULT_EXAMPLE_ID,
    name: "Revenue per active user",
    hint: "Two unrelated sources, payments and an event log: their dimensions have to be matched.",
    formula: [TOTAL_PAYMENTS, "÷", ACTIVE_USERS],
    where: [],
  },
  {
    id: "seat-utilization",
    name: "Seat utilization",
    hint: "Two unrelated sources, an event log and accounts. Saved, it's one of the two terms of the next example.",
    formula: [ACTIVE_USERS, "÷", TOTAL_SEATS],
    where: [],
  },
  {
    id: "payments-per-utilized-seat",
    name: "Payments per utilized seat",
    hint: "Both terms are saved metrics over two tables each, three tables in all. A term has no table of its own, and each of its dimensions reads one column per table.",
    formula: [
      { metric: "payments-per-seat", filters: [] },
      "÷",
      { metric: "seat-utilization", filters: [] },
    ],
    where: [],
  },
];

// A metric built on metrics, after the two it uses.
const NESTED_EXAMPLE_IDS = [
  "payments-per-seat",
  "seat-utilization",
  "payments-per-utilized-seat",
];

/** The examples as the lines they're listed on: the nested ones on their own. */
export const EXAMPLE_ROWS: MetricExample[][] = [
  EXAMPLES.filter(({ id }) => !NESTED_EXAMPLE_IDS.includes(id)),
  NESTED_EXAMPLE_IDS.flatMap(
    (id) => EXAMPLES.find((example) => example.id === id) ?? [],
  ),
];

/** Every measure the example reads, also through the metrics it uses. */
export const measuresOf = (example: MetricExample): string[] => [
  ...new Set(
    example.formula.flatMap((part): string[] => {
      if (typeof part === "string") {
        return part in TABLES ? [part] : [];
      }
      if ("measure" in part) {
        return [part.measure];
      }
      const inner = SAVED_METRICS.find(({ id }) => id === part.metric);
      return inner ? measuresOf(inner) : [];
    }),
  ),
];
