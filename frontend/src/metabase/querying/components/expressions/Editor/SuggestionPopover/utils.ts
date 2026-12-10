import {
  type ExpressionSuggestion,
  type enclosingFunction,
  getArgumentDefinition,
  getClauseDefinition,
} from "metabase/querying/expressions";
import * as Lib from "metabase-lib";

/**
 * The description of the function argument at the cursor, as plain text. Arguments from the "…"
 * one on take its description, which is about any more argument.
 */
export function getArgumentDescription(
  fn: ReturnType<typeof enclosingFunction>,
) {
  if (fn?.arg == null) {
    return undefined;
  }
  const clause = getClauseDefinition(fn.name);
  const repeatIndex = clause.args.findIndex((arg) => arg.name === "…");
  const isRepeated = repeatIndex >= 0 && fn.arg.index >= repeatIndex;
  const arg = isRepeated
    ? clause.args[repeatIndex]
    : getArgumentDefinition(clause, fn.arg.index);
  return arg?.description?.replace(/[`$]/g, "");
}

const SEPARATOR = " → ";

/**
 * The name of a column without the name of its join or table, which shows on the right, as in
 * "Name   User". The matched ranges move to the name.
 */
export function getColumnParts(
  query: Lib.Query,
  stageIndex: number,
  option: ExpressionSuggestion,
  column: Lib.ColumnMetadata,
) {
  const label = option.displayLabel ?? option.label;
  const { displayName, table } = Lib.displayInfo(query, stageIndex, column);
  // A custom column's own name can contain the separator, as in "upper(Product → Title)".
  const hasSource = label.endsWith(`${SEPARATOR}${displayName}`);
  const name = hasSource ? displayName : label;
  const source = hasSource
    ? label.slice(0, label.length - name.length - SEPARATOR.length)
    : table?.displayName;
  const offset = label.length - name.length;
  const matches = option.matches?.flatMap(([from, to]): [number, number][] =>
    to < offset ? [] : [[Math.max(0, from - offset), to - offset]],
  );
  return { name, source, matches };
}
