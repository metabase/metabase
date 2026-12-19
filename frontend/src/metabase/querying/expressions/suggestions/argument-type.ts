import { isEmpty } from "metabase/utils/validate";
import * as Lib from "metabase-lib";

import { getClauseDefinition } from "../clause";
import { enclosingFunction } from "../position";

export type ColumnFilter = (column: Lib.ColumnMetadata) => boolean;

const NO_COLUMN: ColumnFilter = () => false;

/**
 * The argument at `index`. Arguments from the "…" one on repeat the argument before it, which
 * some functions describe more loosely than "…", like `concat`.
 */
export function getArgumentDefinition(
  clause: Lib.MBQLClauseFunctionConfig,
  index: number,
): Lib.ClauseArgDefinition | undefined {
  const repeatIndex = clause.args.findIndex((arg) => arg.name === "…");
  if (repeatIndex < 0) {
    return (
      clause.args[index] ?? (clause.multiple ? clause.args.at(-1) : undefined)
    );
  }
  if (index < repeatIndex) {
    return clause.args[index];
  }
  return clause.args[repeatIndex - 1];
}

/**
 * Tests the columns that fit the function argument at `pos`, from its type in the function's
 * definition. Null when any column fits, outside a function or for an argument of any type.
 * Conditions aren't restricted, because they usually start with a column of another type, as in
 * `case([Total] > 100, …)`.
 */
export function getArgumentColumnFilter(
  source: string,
  pos: number,
): ColumnFilter | null {
  const fn = enclosingFunction(source, pos);
  if (isEmpty(fn) || isEmpty(fn.arg)) {
    return null;
  }
  const clause = getClauseDefinition(fn.name);
  if (isEmpty(clause)) {
    return null;
  }
  const arg = getArgumentDefinition(clause, fn.arg.index);
  if (arg?.literal) {
    return NO_COLUMN;
  }
  switch (arg?.type) {
    case "string":
      return Lib.isStringOrStringLike;
    case "number":
      return Lib.isNumeric;
    case "datetime":
      return Lib.isTemporal;
    default:
      return null;
  }
}

const TYPED_COLUMN_PLACEHOLDER = /^\[(Text|Number|Date)(?: \d+)?\]$/;

/**
 * Tests the columns that fit a column placeholder of a snippet, from the type that its name
 * starts with, as in `[Number 2]`. Null for a placeholder of any column, like `[Column]`.
 */
export function getPlaceholderColumnFilter(
  placeholder: string,
): ColumnFilter | null {
  const type = TYPED_COLUMN_PLACEHOLDER.exec(placeholder)?.[1];
  switch (type) {
    case "Text":
      return Lib.isStringOrStringLike;
    case "Number":
      return Lib.isNumeric;
    case "Date":
      return Lib.isTemporal;
    default:
      return null;
  }
}
