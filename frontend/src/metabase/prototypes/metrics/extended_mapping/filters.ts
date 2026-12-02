import type {
  BooleanFilterOperator,
  NumberFilterOperator,
  StringFilterOperator,
} from "metabase-lib/common";
import * as LibMetric from "metabase-lib/metric";

import type { ColumnSpec, Kind } from "../explorer_v3/catalog";

import { ALL_COLUMNS } from "./catalog";

// Copied from explorer_v3/examples.ts, which only reads Iteration 2's catalog.

type FilterKind = Exclude<Kind, "date">;

type FilterField = { label: string; kind: FilterKind; values?: string[] };

type FilterColumn = ColumnSpec & { kind: FilterKind };

const FILTER_COLUMNS: FilterColumn[] = ALL_COLUMNS.flatMap((column) =>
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
