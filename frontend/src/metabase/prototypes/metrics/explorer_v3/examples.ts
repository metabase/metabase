import type {
  BooleanFilterOperator,
  NumberFilterOperator,
  StringFilterOperator,
} from "metabase-lib/common";
import * as LibMetric from "metabase-lib/metric";
import type { IconName } from "metabase-types/api";

import { type BarItem, DRAFT_PREFIX, matchesItem } from "./TokenBar";
import { COLUMNS, type ColumnSpec, type Kind, MEASURE_TABLES } from "./catalog";
import { type Dimension, EMPTY_MAPPING } from "./dimensions";
import {
  type FormulaToken,
  type MetricDraft,
  type Op,
  newKey,
} from "./formula";

export { MEASURE_TABLES };

/** Dates are dimensions too, but this bar has no operators for them yet. */
type FilterKind = Exclude<Kind, "date">;

/** What the bar needs of a column or a dimension to filter by it. */
type FilterField = { label: string; kind: FilterKind; values?: string[] };

type FilterColumn = ColumnSpec & { kind: FilterKind };

const FILTER_COLUMNS: FilterColumn[] = COLUMNS.flatMap((column) =>
  column.kind === "date" ? [] : [{ ...column, kind: column.kind }],
);

type OpSpec = {
  /** What the pill shows, like "≥". */
  symbol: string;
  label: string;
  /** Typed shortcuts, like ">=". */
  aliases?: string[];
  operator: {
    string?: StringFilterOperator;
    number?: NumberFilterOperator;
    boolean?: BooleanFilterOperator;
  };
  hasValue: boolean;
};

const OPERATORS: OpSpec[] = [
  {
    symbol: "=",
    label: "is",
    operator: { string: "=", number: "=", boolean: "=" },
    hasValue: true,
  },
  {
    symbol: "≠",
    label: "is not",
    aliases: ["!="],
    operator: { string: "!=", number: "!=" },
    hasValue: true,
  },
  {
    symbol: ">",
    label: "is greater than",
    operator: { number: ">" },
    hasValue: true,
  },
  {
    symbol: "≥",
    label: "is greater than or equal to",
    aliases: [">="],
    operator: { number: ">=" },
    hasValue: true,
  },
  {
    symbol: "<",
    label: "is less than",
    operator: { number: "<" },
    hasValue: true,
  },
  {
    symbol: "≤",
    label: "is less than or equal to",
    aliases: ["<="],
    operator: { number: "<=" },
    hasValue: true,
  },
  {
    symbol: "contains",
    label: "contains",
    operator: { string: "contains" },
    hasValue: true,
  },
  {
    symbol: "is empty",
    label: "is empty",
    operator: { string: "is-empty", number: "is-null" },
    hasValue: false,
  },
  {
    symbol: "is not empty",
    label: "is not empty",
    operator: { string: "not-empty", number: "not-null" },
    hasValue: false,
  },
];

const KIND_ICONS: Record<FilterKind, IconName> = {
  string: "string",
  number: "int",
  boolean: "io",
};

const normalize = (text: string) =>
  text.replace(/>=/g, "≥").replace(/<=/g, "≤").replace(/!=/g, "≠");

/** Words need a break after them ("Plan" isn't "Planet"); symbols don't. */
const startsWithWord = (text: string, word: string) =>
  text.toLowerCase().startsWith(word.toLowerCase()) &&
  (!/[a-z]$/i.test(word) ||
    text.length === word.length ||
    /^[\s=≠<>≤≥]/.test(text.slice(word.length)));

type Draft<T extends FilterField> = {
  column?: T;
  op?: OpSpec;
  /** The text after the column, or after the operator. */
  rest: string;
};

/** Reads typed text, like "Total > 1", into its parts as far as they go. */
function parseDraft<T extends FilterField>(
  columns: T[],
  query: string,
): Draft<T> {
  const text = normalize(query).trimStart();
  const column = [...columns]
    .sort((a, b) => b.label.length - a.label.length)
    .find((candidate) => startsWithWord(text, candidate.label));
  if (!column) {
    return { rest: text };
  }
  const afterColumn = text.slice(column.label.length).trimStart();
  const op = OPERATORS.filter((candidate) => candidate.operator[column.kind])
    .sort((a, b) => b.symbol.length - a.symbol.length)
    .find((candidate) => startsWithWord(afterColumn, candidate.symbol));
  if (!op) {
    return { column, rest: afterColumn };
  }
  return { column, op, rest: afterColumn.slice(op.symbol.length).trim() };
}

const labelOf = (column: FilterField, op: OpSpec, value = "") =>
  op.hasValue
    ? `${column.label} ${op.symbol} ${value}`
    : `${column.label} ${op.symbol}`;

type SuggestOptions = {
  /** The dimension to offer first, like the column a measure adds up. */
  first?: string;
  /** Another text that finds the first dimension, like the measure's name. */
  alias?: string;
  /** A heading above the dimensions. */
  section?: string;
  /** A line under the dimensions, on why there aren't more. */
  hint?: string;
  /** Dimensions only some pills have: typing one says where to filter it. */
  unshared?: { label: string; pills: string[] }[];
};

/**
 * The dropdown for a filter being typed, as in the filter bar: a dimension,
 * then an operator, then a value. Picking a dimension or an operator fills
 * the input.
 */
export function suggestFilters(
  dimensions: Dimension[],
  query: string,
  exclude: string[] = [],
  { first, alias, section, hint, unshared = [] }: SuggestOptions = {},
): BarItem[] {
  const columns = dimensions.flatMap((dimension): FilterField[] =>
    dimension.kind === "date"
      ? []
      : [
          {
            label: dimension.label,
            kind: dimension.kind,
            values: dimension.values,
          },
        ],
  );
  const { column, op, rest } = parseDraft(columns, query);

  if (!column) {
    const ordered = [
      ...columns.filter((c) => c.label === first),
      ...columns.filter((c) => c.label !== first),
    ];
    const items = ordered
      .map(
        (c): BarItem => ({
          id: `${DRAFT_PREFIX}${c.label} `,
          label: c.label,
          icon: KIND_ICONS[c.kind],
          aliases: c.label === first && alias ? [alias] : [],
          section,
          sectionIcon: "table",
        }),
      )
      // The heading is the same for all of them, so it mustn't match.
      .filter((item) => matchesItem({ ...item, section: undefined }, rest));
    const elsewhere = unshared
      .filter(
        ({ label }) =>
          rest !== "" &&
          (startsWithWord(rest, label) ||
            label.toLowerCase().startsWith(rest.toLowerCase())),
      )
      .map(
        ({ label, pills }): BarItem => ({
          id: `hint:unshared:${label}`,
          label: `${label} is only on ${pills.join(" and ")}. Filter that measure instead.`,
          disabled: true,
        }),
      );
    const why: BarItem[] = hint
      ? [{ id: "hint:dimensions", label: hint, disabled: true }]
      : [];
    return [...items, ...elsewhere, ...why];
  }

  if (!op) {
    return OPERATORS.filter((candidate) => candidate.operator[column.kind])
      .map(
        (candidate): BarItem => ({
          id: candidate.hasValue
            ? `${DRAFT_PREFIX}${labelOf(column, candidate)}`
            : labelOf(column, candidate),
          label: candidate.label,
          hint: candidate.symbol.length <= 2 ? candidate.symbol : undefined,
          aliases: [candidate.symbol, ...(candidate.aliases ?? [])],
          section: column.label,
          sectionIcon: KIND_ICONS[column.kind],
        }),
      )
      .filter(
        (item) =>
          !exclude.includes(item.id) &&
          (rest === "" || matchesItem({ ...item, section: undefined }, rest)),
      );
  }

  if (!op.hasValue) {
    const id = labelOf(column, op);
    return exclude.includes(id) ? [] : [{ id, label: id, icon: "filter" }];
  }

  const known =
    column.kind === "boolean" ? ["true", "false"] : (column.values ?? []);
  const valueItems = known
    .filter((value) => value.toLowerCase().includes(rest.toLowerCase()))
    .map(
      (value): BarItem => ({
        id: labelOf(column, op, value),
        label: value,
        section: `${column.label} ${op.label}`,
        sectionIcon: "filter",
      }),
    );
  const isTyped =
    rest !== "" &&
    !known.some((value) => value.toLowerCase() === rest.toLowerCase()) &&
    (column.kind !== "number" || !Number.isNaN(Number(rest)));
  const typedItem: BarItem[] = isTyped
    ? [
        {
          id: labelOf(column, op, rest),
          label: labelOf(column, op, rest),
          icon: "filter",
        },
      ]
    : [];
  const items = [...typedItem, ...valueItems].filter(
    (item) => !exclude.includes(item.id),
  );
  return items.length > 0
    ? items
    : [
        {
          id: "hint:value",
          label: column.kind === "number" ? "Type a number" : "Type a value",
          disabled: true,
        },
      ];
}

const isSpecDimension = (
  definition: LibMetric.MetricDefinition,
  dimension: LibMetric.DimensionMetadata,
  spec: ColumnSpec,
) => {
  const info = LibMetric.displayInfo(definition, dimension);
  const sameColumn =
    info.displayName.toLowerCase() === spec.column.toLowerCase();
  const sameGroup =
    spec.via == null
      ? info.group?.type !== "connection"
      : info.group?.displayName.toLowerCase() === spec.via.toLowerCase();
  return sameColumn && sameGroup;
};

const buildClause = (
  column: FilterColumn,
  op: OpSpec,
  value: string,
  dimension: LibMetric.DimensionMetadata,
) => {
  const values = op.hasValue ? [value] : [];
  switch (column.kind) {
    case "string":
      return LibMetric.stringFilterClause({
        operator: op.operator.string ?? "=",
        dimension,
        values,
        options: {},
      });
    case "number":
      return LibMetric.numberFilterClause({
        operator: op.operator.number ?? "=",
        dimension,
        values: values.map(Number),
      });
    case "boolean":
      return LibMetric.booleanFilterClause({
        operator: op.operator.boolean ?? "=",
        dimension,
        values: values.map((v) => v === "true"),
      });
  }
};

/**
 * The definition with the labelled filters added, read like "Total > 1". A
 * filter on a column the measure's table doesn't have is skipped.
 */
export function applyFilters(
  definition: LibMetric.MetricDefinition,
  labels: string[],
): LibMetric.MetricDefinition {
  return labels.reduce((current, label) => {
    const dimensions = LibMetric.filterableDimensions(current);
    const columns = FILTER_COLUMNS.filter((column) =>
      dimensions.some((d) => isSpecDimension(current, d, column)),
    );
    const { column, op, rest } = parseDraft(columns, label);
    const dimension =
      column &&
      dimensions.find((candidate) =>
        isSpecDimension(current, candidate, column),
      );
    if (!column || !op || !dimension || (op.hasValue && rest === "")) {
      return current;
    }
    return LibMetric.filter(current, buildClause(column, op, rest, dimension));
  }, definition);
}

/**
 * A measure by name, an operator, a parenthesis, a measure with filters, or
 * another example used as a pill, by id.
 */
type Part =
  | string
  | { measure: string; filters: string[] }
  | { metric: string; filters: string[] };

export type MetricExample = {
  id: string;
  name: string;
  /** What the example shows, on hover. */
  hint: string;
  formula: Part[];
  where: string[];
  /**
   * The date column it counts by, when its tables have several. Without it
   * the viewer picks one, like a customer's Birth Date next to an order's
   * Created At.
   */
  date?: string;
};

export const EXAMPLES: MetricExample[] = [
  {
    id: "net-revenue",
    name: "Net revenue",
    hint: "Math over three measures from one table.",
    formula: ["Revenue", "−", "Discounts", "−", "Tax"],
    where: [],
  },
  {
    id: "gross-billings",
    name: "Gross billings",
    hint: "Mixed operators: adds one measure, subtracts another.",
    formula: ["Revenue", "+", "Tax", "−", "Discounts"],
    where: [],
  },
  {
    id: "average-order-value",
    name: "Average order value",
    hint: "A ratio of two measures.",
    formula: ["Revenue", "÷", "Orders"],
    where: [],
  },
  {
    id: "discounted-order-share",
    name: "Share of orders with a discount",
    hint: "The same measure twice, one with its own filter.",
    formula: [
      { measure: "Orders", filters: ["Discount is not empty"] },
      "÷",
      "Orders",
    ],
    where: [],
  },
  {
    id: "trial-conversion-rate",
    name: "Trial conversion rate",
    hint: "A rate: accounts that converted out of all new accounts.",
    formula: [
      { measure: "New accounts", filters: ["Trial converted = true"] },
      "÷",
      "New accounts",
    ],
    where: [],
  },
  {
    id: "accounts-created",
    name: "Accounts created",
    hint: "Accounts counted by Created At. One half of Cancellations per new account.",
    formula: ["New accounts"],
    where: [],
    date: "Created At",
  },
  {
    id: "accounts-canceled",
    name: "Accounts canceled",
    hint: "The same measure, counted by Canceled At. The other half of Cancellations per new account.",
    formula: [
      { measure: "New accounts", filters: ["Active subscription = false"] },
    ],
    where: [],
    date: "Canceled At",
  },
  {
    id: "cancellations-per-new-account",
    name: "Cancellations per new account",
    hint: "Stress test: one measure by two dates. Accounts canceled in a month over accounts created that month, so it takes two metrics.",
    formula: [
      { metric: "accounts-canceled", filters: [] },
      "÷",
      { metric: "accounts-created", filters: [] },
    ],
    where: [],
  },
  {
    id: "gizmo-average-order-value",
    name: "Gizmo average order value",
    hint: "The same filter on each measure.",
    formula: [
      { measure: "Revenue", filters: ["Product category = Gizmo"] },
      "÷",
      { measure: "Orders", filters: ["Product category = Gizmo"] },
    ],
    where: [],
  },
  {
    id: "revenue-per-new-customer",
    name: "Revenue per new customer",
    hint: "Measures from two tables, Orders and People: which date column does each one use?",
    formula: ["Revenue", "÷", "New customers"],
    where: [],
    date: "Created At",
  },
  {
    id: "large-order-revenue-per-new-customer",
    name: "Large-order revenue per new customer",
    hint: "Two tables, one side filtered: Quantity is only on Orders, so the filter sits on Revenue's own pill.",
    formula: [
      { measure: "Revenue", filters: ["Quantity ≥ 5"] },
      "÷",
      "New customers",
    ],
    where: [],
    date: "Created At",
  },
  {
    id: "google-revenue-per-new-customer",
    name: "Google revenue per new customer",
    hint: "A metric over two tables used as one pill, filtered by a dimension both tables share.",
    formula: [
      { metric: "revenue-per-new-customer", filters: ["Source = Google"] },
    ],
    where: [],
  },
  {
    id: "reviews-per-order",
    name: "Reviews per order",
    hint: "Stress test: look-alike columns. Orders reaches three Created Ats, Reviews two, and Rating is either the review's or the product's.",
    formula: ["Reviews", "÷", "Orders"],
    where: [],
  },
  {
    id: "net-revenue-per-google-customer",
    name: "Net revenue per Google customer",
    hint: "Stress test: one filter for the whole metric. Every pill needs its own From Google segment, from two tables.",
    formula: [
      "(",
      { measure: "Revenue", filters: ["Source = Google"] },
      "−",
      { measure: "Discounts", filters: ["Source = Google"] },
      "−",
      { measure: "Tax", filters: ["Source = Google"] },
      ")",
      "÷",
      { measure: "New customers", filters: ["Source = Google"] },
    ],
    where: [],
    date: "Created At",
  },
  {
    id: "payments-per-new-account",
    name: "Business payments per new account",
    hint: "A filter on the whole metric: Plan is a different column on each table, mapped in the Dimensions tab.",
    formula: ["Payments", "÷", "New accounts"],
    where: ["Plan = Business"],
  },
];

/** The examples offered as pills: metrics that are math over measures. */
export const COMPOSITE_IDS = [
  "accounts-created",
  "accounts-canceled",
  "average-order-value",
  "revenue-per-new-customer",
  "payments-per-new-account",
];

export const COMPOSITE_PREFIX = "composite:";

/** Every measure the example reads, also through the metrics it uses. */
export const measuresOf = (example: MetricExample): string[] => [
  ...new Set(
    example.formula.flatMap((part): string[] => {
      if (typeof part === "string") {
        return part in MEASURE_TABLES ? [part] : [];
      }
      if ("measure" in part) {
        return [part.measure];
      }
      const inner = EXAMPLES.find(({ id }) => id === part.metric);
      return inner ? measuresOf(inner) : [];
    }),
  ),
];

const OPS: Record<string, Op> = { "+": "+", "−": "−", "×": "×", "÷": "÷" };

/** The example as a draft, with the measures' ids on this instance. */
export function exampleDraft(
  example: MetricExample,
  idOf: (measureName: string) => string,
): MetricDraft {
  const formula = example.formula.map((part): FormulaToken => {
    if (typeof part === "object") {
      return {
        key: newKey(),
        kind: "term",
        measureId:
          "measure" in part
            ? idOf(part.measure)
            : `${COMPOSITE_PREFIX}${part.metric}`,
        filters: part.filters,
      };
    }
    if (part === "(" || part === ")") {
      return { key: newKey(), kind: "paren", side: part };
    }
    if (part in OPS) {
      return { key: newKey(), kind: "op", op: OPS[part] };
    }
    return { key: newKey(), kind: "term", measureId: idOf(part), filters: [] };
  });
  return {
    name: example.name,
    formula,
    where: example.where.map((filter) => ({ key: newKey(), filter })),
    mapping: EMPTY_MAPPING,
    date: example.date,
  };
}

/**
 * Plain metric cards the Library metrics below divide: one table, one count,
 * and the date column that gives the metric its meaning (canceled vs created).
 */
export type BaseMetricSpec = {
  name: string;
  table: string;
  /** Counts distinct values of this column; rows otherwise. */
  distinct?: string;
  /** Only rows where this column is not empty. */
  notEmpty?: string;
  time: string;
};

export const BASE_METRICS: BaseMetricSpec[] = [
  {
    name: "Canceled accounts",
    table: "Accounts",
    notEmpty: "Canceled At",
    time: "Canceled At",
  },
  { name: "Created accounts", table: "Accounts", time: "Created At" },
  { name: "Feedback received", table: "Feedback", time: "Date Received" },
  {
    name: "Active accounts",
    table: "Analytic Events",
    distinct: "Account ID",
    time: "Timestamp",
  },
];

/**
 * Metrics made of other metrics, seeded in the Library and not offered in the
 * floating bar's Examples: the stress tests for "two metrics, divided".
 */
export const LIBRARY_METRICS: MetricExample[] = [
  {
    id: "library-cancellations-per-new-account",
    name: "Cancellations per created account (two metrics, two dates)",
    hint: "Two metrics on one table, each with its own date: Canceled At over Created At.",
    formula: ["Canceled accounts", "÷", "Created accounts"],
    where: [],
  },
  {
    id: "library-net-new-accounts",
    name: "Net new accounts (same metrics reused)",
    hint: "The same two metrics reused, subtracted.",
    formula: ["Created accounts", "−", "Canceled accounts"],
    where: [],
  },
  {
    id: "library-feedback-per-active-account",
    name: "Feedback per active account (two tables, distinct count)",
    hint: "Two tables, two dates, and a distinct count below the line.",
    formula: ["Feedback received", "÷", "Active accounts"],
    where: [],
  },
];

/** The scripted formula behind a saved metric, by its name. */
export const exampleOfCard = (name: string) =>
  [...EXAMPLES, ...LIBRARY_METRICS].find((example) => example.name === name);
