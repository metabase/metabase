import {
  TABLE_REQUIRED_FILTER_DEFAULT_OPERATORS,
  type TableRequiredFilterDefaultArg,
  type TableRequiredFilterDefaultOperator,
} from "../api/table";

const TABLE_REQUIRED_FILTER_DEFAULT_OPERATOR_SET: ReadonlySet<string> = new Set(
  TABLE_REQUIRED_FILTER_DEFAULT_OPERATORS,
);

export function isTableRequiredFilterDefaultOperator(
  value: unknown,
): value is TableRequiredFilterDefaultOperator {
  return (
    typeof value === "string" &&
    TABLE_REQUIRED_FILTER_DEFAULT_OPERATOR_SET.has(value)
  );
}

export function isTableRequiredFilterDefaultArg(
  value: unknown,
): value is TableRequiredFilterDefaultArg {
  if (typeof value === "number") {
    return Number.isFinite(value);
  }
  return typeof value === "string" || typeof value === "boolean";
}
