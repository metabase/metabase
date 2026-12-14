import type { BarItem } from "../../explorer_v3/TokenBar";
import {
  FUNCTIONS,
  TABLE_ITEMS,
  columnIcon,
  columnsFor,
  defaultMeasureName,
  expressionIdOf,
  findFunction,
} from "../inlineCreate";

/** A measure being made in a popover: its table, function and column. */
export type MeasureDefinition = {
  table?: string;
  /** The function's short name, like `sum`. */
  fn?: string;
  column?: string;
};

/** The definition's id for `useInlineMeasures().create`, or null until it's complete. */
export function toExpressionId(definition: MeasureDefinition): string | null {
  const { table, fn, column } = definition;
  const func = fn ? findFunction(fn) : undefined;
  if (!table || !func) {
    return null;
  }
  if (!func.needsColumn) {
    return expressionIdOf(func.short);
  }
  return column && columnsFor(func.short, table).includes(column)
    ? expressionIdOf(func.short, column)
    : null;
}

/** The name the measure gets unless the author types one, like "Sum of …" while the column is missing. */
export function suggestedName(definition: MeasureDefinition): string {
  const expressionId = toExpressionId(definition);
  if (expressionId) {
    return defaultMeasureName(expressionId);
  }
  const func = definition.fn ? findFunction(definition.fn) : undefined;
  return func?.needsColumn ? func.displayName("…") : "";
}

/** The definition on another table: a column that table lacks is dropped. */
export function withTable(
  definition: MeasureDefinition,
  table: string,
): MeasureDefinition {
  const keepsColumn =
    definition.fn != null &&
    definition.column != null &&
    columnsFor(definition.fn, table).includes(definition.column);
  return {
    table,
    fn: definition.fn,
    column: keepsColumn ? definition.column : undefined,
  };
}

/** The definition with another function: a column it can't take is dropped. */
export function withFunction(
  definition: MeasureDefinition,
  fn: string,
): MeasureDefinition {
  const keepsColumn =
    definition.table != null &&
    definition.column != null &&
    columnsFor(fn, definition.table).includes(definition.column);
  return {
    table: definition.table,
    fn,
    column: keepsColumn ? definition.column : undefined,
  };
}

/** Whether the definition's function aggregates a column (Count doesn't). */
export const needsColumn = (definition: MeasureDefinition) =>
  definition.fn != null && (findFunction(definition.fn)?.needsColumn ?? false);

/** The functions as list options; an option's id is the function's short name. */
export const FUNCTION_ITEMS: BarItem[] = FUNCTIONS.map((fn) => ({
  id: fn.short,
  label: fn.label,
  icon: "sum",
}));

/** The table's columns the function can aggregate, as list options. */
export const columnItems = (fn: string, table: string): BarItem[] =>
  columnsFor(fn, table).map((column) => ({
    id: column,
    label: column,
    icon: columnIcon(column, table),
  }));

const FIELD_PATTERN = /^\s*([a-z]*)\s*(\()?\s*\[?([^\]\)]*)\]?\s*\)?\s*$/i;

const findTable = (name: string) =>
  TABLE_ITEMS.find((item) => item.id.toLowerCase() === name.toLowerCase())?.id;

/**
 * Reads one-field text like `Sum([Orders.Total])` or `Count(Orders)`. Returns
 * only what it could read, and never a column its table doesn't have.
 */
export function parseFieldText(text: string): MeasureDefinition {
  const match = text.match(FIELD_PATTERN);
  const func = FUNCTIONS.find(
    (candidate) => candidate.label.toLowerCase() === match?.[1].toLowerCase(),
  );
  if (!match || !func || match[2] == null) {
    return {};
  }
  const inside = match[3].trim();
  if (!func.needsColumn) {
    const table = findTable(inside);
    return table ? { table, fn: func.short } : { fn: func.short };
  }
  const [tableName = "", column = ""] = inside.split(".");
  const table = findTable(tableName);
  return table && columnsFor(func.short, table).includes(column)
    ? { table, fn: func.short, column }
    : { fn: func.short };
}

/** The one-field text of a definition, like `Sum([Orders.Total])`, or `Sum([` while incomplete. */
export function fieldText({ table, fn, column }: MeasureDefinition): string {
  const func = fn ? findFunction(fn) : undefined;
  if (!func) {
    return "";
  }
  if (!func.needsColumn) {
    return table ? `${func.label}(${table})` : `${func.label}(`;
  }
  return table && column
    ? `${func.label}([${table}.${column}])`
    : `${func.label}([`;
}

/**
 * Suggestions for one-field text: functions, then the columns of every table
 * the function takes (Count: the tables). An option's id is the text it sets.
 */
export function fieldItems(text: string): BarItem[] {
  const match = text.match(FIELD_PATTERN);
  if (!match) {
    return [];
  }
  const word = match[1].toLowerCase();
  if (match[2] == null) {
    return FUNCTIONS.filter((fn) =>
      fn.label.toLowerCase().startsWith(word),
    ).map((fn) => ({
      id: fieldText({ fn: fn.short }),
      label: fn.label,
      icon: "sum",
      hint: fn.needsColumn ? `${fn.label}([…])` : `${fn.label}(Table)`,
    }));
  }
  const func = FUNCTIONS.find((fn) => fn.label.toLowerCase() === word);
  if (!func || toExpressionId(parseFieldText(text)) != null) {
    return [];
  }
  const typed = match[3].trim().toLowerCase();
  if (!func.needsColumn) {
    return TABLE_ITEMS.filter((item) =>
      item.id.toLowerCase().includes(typed),
    ).map((item) => ({
      ...item,
      id: fieldText({ table: item.id, fn: func.short }),
    }));
  }
  return TABLE_ITEMS.flatMap(({ id: table }) =>
    columnsFor(func.short, table)
      .filter((column) => `${table}.${column}`.toLowerCase().includes(typed))
      .map(
        (column): BarItem => ({
          id: fieldText({ table, fn: func.short, column }),
          label: `${table}.${column}`,
          icon: columnIcon(column, table),
          section: table,
          sectionIcon: "table",
        }),
      ),
  );
}

/** What each popover style's body gets from the shared popover. */
export type MeasureBodyProps = {
  definition: MeasureDefinition;
  onDefinitionChange: (next: MeasureDefinition) => void;
  name: string;
  isNameEdited: boolean;
  /** `null` goes back to the suggested name. */
  onNameChange: (name: string | null) => void;
  canAdd: boolean;
  isSaving: boolean;
  error: string | null;
  /** Saves `next` when given, for a pick that completes the definition; else the current one. */
  onAdd: (next?: MeasureDefinition) => void;
};
