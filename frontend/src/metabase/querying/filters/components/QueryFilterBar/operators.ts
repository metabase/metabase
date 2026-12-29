import { match } from "ts-pattern";
import { t } from "ttag";

import type { FilterOperator, ValueKind } from "metabase/filter-bar";
import { parseNumber } from "metabase/utils/number";
import { isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import * as DefaultPicker from "../FilterPicker/DefaultFilterPicker/utils";
import * as NumberPicker from "../FilterPicker/NumberFilterPicker/utils";
import * as StringPicker from "../FilterPicker/StringFilterPicker/utils";

import { getBooleanOperatorGroups } from "./booleans";
import { getDateOperatorGroups } from "./dates";

type OperatorOption = { operator: Lib.ExpressionOperator };
type DisplayVariant = "default" | "number";
type ColumnOperator = OperatorOption & {
  displayName: string;
  symbol?: string;
  valueKind: ValueKind;
};

const PARTIAL_OPERATORS = [
  "contains",
  "does-not-contain",
  "starts-with",
  "ends-with",
];

const GROUPS: readonly string[][] = [
  ["between"],
  ["=", "!="],
  PARTIAL_OPERATORS,
  [">", ">=", "<", "<="],
  ["is-empty", "not-empty"],
  ["is-null", "not-null"],
];

const NUMBER_SYMBOLS = new Map([
  ["=", "="],
  ["!=", "≠"],
  [">", ">"],
  [">=", "≥"],
  ["<", "<"],
  ["<=", "≤"],
]);

const getValueKind = (operator: string) =>
  match<string, ValueKind>(operator)
    .with("between", () => "range")
    .with("=", "!=", () => "multi")
    .with("is-empty", "not-empty", "is-null", "not-null", () => "none")
    .otherwise(() => "single");

// Own lower case labels: Lib.describeFilterOperator labels are still needed for legacy filters in embedding and dashboards
const getDisplayName = (operator: string, variant: DisplayVariant) =>
  match(operator)
    .with("=", () => (variant === "number" ? t`equal to` : t`is`))
    .with("!=", () => (variant === "number" ? t`not equal to` : t`is not`))
    .with("contains", () => t`contains`)
    .with("does-not-contain", () => t`does not contain`)
    .with("starts-with", () => t`starts with`)
    .with("ends-with", () => t`ends with`)
    .with(">", () => t`greater than`)
    .with(">=", () => t`greater than or equal to`)
    .with("<", () => t`less than`)
    .with("<=", () => t`less than or equal to`)
    .with("between", () => t`between`)
    .with("is-empty", "is-null", () => t`empty`)
    .with("not-empty", "not-null", () => t`not empty`)
    .otherwise(() => operator);

const toColumnOperator = (
  { operator }: OperatorOption,
  variant: DisplayVariant = "default",
): ColumnOperator => ({
  operator,
  displayName: getDisplayName(operator, variant),
  valueKind: getValueKind(operator),
});

const toNumberOperator = (
  option: OperatorOption,
  variant: DisplayVariant,
): ColumnOperator => ({
  ...toColumnOperator(option, variant),
  symbol: NUMBER_SYMBOLS.get(option.operator),
});

const getNumberVariant = (column: Lib.ColumnMetadata): DisplayVariant =>
  Lib.isPrimaryKey(column) || Lib.isForeignKey(column) ? "default" : "number";

const getColumnOperators = (column: Lib.ColumnMetadata): ColumnOperator[] => {
  if (
    Lib.isBoolean(column) ||
    Lib.isTemporal(column) ||
    (Lib.isNumeric(column) && Lib.isCoordinate(column))
  ) {
    return [];
  }
  if (Lib.isNumeric(column)) {
    const variant = getNumberVariant(column);
    return NumberPicker.getAvailableOptions(column).map((option) =>
      toNumberOperator(option, variant),
    );
  }
  const options = Lib.isStringOrStringLike(column)
    ? StringPicker.getAvailableOptions(column)
    : DefaultPicker.getAvailableOptions();
  return options.map((option) => toColumnOperator(option));
};

export const getOperators = (
  column: Lib.ColumnMetadata,
): FilterOperator[][] => {
  if (Lib.isDateOrDateTime(column)) {
    return getDateOperatorGroups();
  }
  if (Lib.isBoolean(column)) {
    return getBooleanOperatorGroups();
  }
  const operators = getColumnOperators(column);
  return GROUPS.map((group) =>
    operators.filter(({ operator }) => group.includes(operator)),
  ).filter((group) => group.length > 0);
};

export const findOperator = (column: Lib.ColumnMetadata, key: string) =>
  getColumnOperators(column).find(({ operator }) => operator === key);

const BIG_INTEGER_TYPE = "type/BigInteger";

const toBigIntegerClause = (value: bigint): Lib.ExpressionParts => ({
  operator: "value",
  options: {
    "base-type": BIG_INTEGER_TYPE,
    "effective-type": BIG_INTEGER_TYPE,
  },
  args: [String(value)],
});

const parseValue = (column: Lib.ColumnMetadata, value: string) => {
  const parsedValue = Lib.isNumeric(column) ? parseNumber(value) : value;
  return typeof parsedValue === "bigint"
    ? toBigIntegerClause(parsedValue)
    : parsedValue;
};

export const readValue = (arg: Lib.ExpressionArg | Lib.ExpressionParts) => {
  if (typeof arg !== "object") {
    return String(arg);
  }
  const isBigInteger =
    Lib.isExpressionParts(arg) &&
    arg.operator === "value" &&
    arg.options["base-type"] === BIG_INTEGER_TYPE;
  return isBigInteger ? String(arg.args[0]) : null;
};

type FilterValue = NonNullable<ReturnType<typeof parseValue>>;

// "between 10 and 5" means the same range as "between 5 and 10"
const orderRange = (key: string, args: FilterValue[]) => {
  const [start, end] = args;
  const isReversed =
    key === "between" &&
    typeof start !== "string" &&
    typeof end !== "string" &&
    start > end;
  return isReversed ? [end, start] : args;
};

export const isCaseSensitive = (
  operator: string,
  options: Lib.ExpressionOptions,
) =>
  PARTIAL_OPERATORS.includes(operator) && options["case-sensitive"] !== false;

// a range with one empty end is one-sided ("between 10 and" is ">= 10"), as in the number filter picker
const toOneSidedRange = (key: string, values: readonly string[]) => {
  const [start = "", end = ""] = values;
  if (key !== "between") {
    return { key, values };
  }
  if (start !== "" && end === "") {
    return { key: ">=", values: [start] };
  }
  if (start === "" && end !== "") {
    return { key: "<=", values: [end] };
  }
  return { key, values };
};

export const buildFilterClause = (
  column: Lib.ColumnMetadata,
  operatorKey: string,
  operatorValues: readonly string[],
) => {
  const { key, values } = toOneSidedRange(operatorKey, operatorValues);
  const columnOperator = findOperator(column, key);
  const parsedArgs = values.map((value) => parseValue(column, value));
  if (!columnOperator || !parsedArgs.every(isNotNull)) {
    return null;
  }
  const args = orderRange(key, parsedArgs);
  const options = PARTIAL_OPERATORS.includes(key)
    ? { "case-sensitive": false }
    : {};
  return Lib.expressionClause(
    columnOperator.operator,
    [column, ...args],
    options,
  );
};
