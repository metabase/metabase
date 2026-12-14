import type { BarItem } from "../../explorer_v3/TokenBar";
import {
  FUNCTIONS,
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
