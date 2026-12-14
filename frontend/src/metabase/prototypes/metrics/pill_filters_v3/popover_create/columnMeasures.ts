import type { Measure } from "metabase-types/api";

import type { BarItem } from "../../explorer_v3/TokenBar";
import { COLUMNS, MEASURE_TABLES } from "../../explorer_v3/catalog";
import {
  FUNCTIONS,
  columnIcon,
  columnsFor,
  defaultMeasureName,
  expressionIdOf,
  findFunction,
} from "../inlineCreate";

/**
 * Bar below: a table's columns as options, each one a measure on the spot,
 * like Excel mode's Summarize by: Sum for a number, Distinct for anything
 * else, switched later on the pill.
 */
export const COLUMN_MEASURE_PREFIX = "column-measure:";
const SEP = "::";

/** What a measure made from a column is, so its pill can switch the function. */
export type ColumnMeasure = {
  table: string;
  fn: string;
  column: string;
  /** Renamed by hand: a new function keeps the name. */
  isRenamed: boolean;
};

const COUNT = "count";

const defaultFunction = (table: string, column: string) =>
  columnIcon(column, table) === "int" ? "sum" : "distinct";

const columnMeasureId = (table: string, fn: string, column = "") =>
  `${COLUMN_MEASURE_PREFIX}${table}${SEP}${expressionIdOf(fn, column)}`;

export const parseColumnMeasureId = (
  id: string,
): Omit<ColumnMeasure, "isRenamed"> => {
  const [table, expressionId] = id
    .slice(COLUMN_MEASURE_PREFIX.length)
    .split(SEP);
  const [, fn = "", column = ""] = expressionId.split(":");
  return { table, fn, column };
};

export const expressionIdOfMeasure = ({ fn, column }: ColumnMeasure) =>
  expressionIdOf(fn, column);

/** The name a column measure gets by default, like Sum of Total. */
export const columnMeasureName = (fn: string, column: string) =>
  defaultMeasureName(expressionIdOf(fn, column));

/** The functions a pill can switch to: the ones that take its column. */
export const functionsFor = ({ table, column }: ColumnMeasure) =>
  FUNCTIONS.filter(
    (fn) => fn.needsColumn && columnsFor(fn.short, table).includes(column),
  );

export const functionLabel = (fn: string) => findFunction(fn)?.label ?? fn;

/** A measure that already is this definition on the table, by its description. */
const findExisting = (
  measures: Measure[],
  table: string,
  fn: string,
  column: string,
) =>
  measures.find(
    (measure) =>
      !measure.archived &&
      MEASURE_TABLES[measure.name] === table &&
      measure.definition_description === columnMeasureName(fn, column),
  );

/** One table's Count and columns as options. */
export function tableItems(table: string, measures: Measure[]): BarItem[] {
  const item = (fn: string, column: string, label: string): BarItem => {
    const existing = findExisting(measures, table, fn, column);
    return {
      id: existing
        ? `measure:${existing.id}`
        : columnMeasureId(table, fn, column),
      label,
      icon: column ? columnIcon(column, table) : "sum",
      // Picking it adds that measure, not a copy of it.
      description: existing ? `is ${existing.name}` : undefined,
      hint: column ? functionLabel(fn) : undefined,
      section: table,
      sectionIcon: "table",
    };
  };
  const columns = COLUMNS.filter(
    (column) =>
      column.table === table && column.via == null && column.kind !== "date",
  ).map((column) =>
    item(defaultFunction(table, column.column), column.column, column.column),
  );
  return [item(COUNT, "", "Count"), ...columns];
}
