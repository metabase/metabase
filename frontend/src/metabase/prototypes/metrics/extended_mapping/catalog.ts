import {
  COLUMNS,
  type ColumnSpec,
  MEASURE_COLUMNS,
  MEASURE_TABLES,
} from "../explorer_v3/catalog";
import type { Dimension } from "../explorer_v3/dimensions";
import type { MetricExample } from "../explorer_v3/examples";

const EVENTS = "Analytic Events";
const ACTIVE_USERS = "Active users";

/** The table under each measure the examples use, event log included. */
export const TABLES: Record<string, string> = {
  ...MEASURE_TABLES,
  [ACTIVE_USERS]: EVENTS,
};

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

/** Iteration 2's catalog plus the event log, a source unrelated to payments. */
export const ALL_COLUMNS: ColumnSpec[] = [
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

/** Saved metrics offered as terms: math over measures, used as one pill. */
export const SAVED_METRICS: MetricExample[] = [
  {
    id: "average-order-value",
    name: "Average order value",
    hint: "",
    formula: ["Revenue", "÷", "Orders"],
    where: [],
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
    name: "Payments per new account",
    hint: "Two related sources whose dimensions differ: Plan and Country match by themselves, the dates are yours to match.",
    formula: ["Payments", "÷", "New accounts"],
    where: [],
  },
  {
    id: DEFAULT_EXAMPLE_ID,
    name: "Revenue per active user",
    hint: "Two unrelated sources, payments and an event log: their dimensions have to be matched.",
    formula: ["Payments", "÷", ACTIVE_USERS],
    where: [],
  },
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
