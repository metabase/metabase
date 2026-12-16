import { match } from "ts-pattern";
import { t } from "ttag";

import type { FilterOperator, ValueKind } from "metabase/filter-bar";
import { parseNumber } from "metabase/utils/number";
import { isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import * as CoordinatePicker from "../FilterPicker/CoordinateFilterPicker/utils";
import * as DefaultPicker from "../FilterPicker/DefaultFilterPicker/utils";
import * as NumberPicker from "../FilterPicker/NumberFilterPicker/utils";
import * as StringPicker from "../FilterPicker/StringFilterPicker/utils";

import { getBooleanOperatorGroups } from "./booleans";
import { getDateOperatorGroups } from "./dates";

type OperatorOption = { operator: Lib.ExpressionOperator; displayName: string };
type ColumnOperator = OperatorOption & {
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

const getDisplayName = ({ operator, displayName }: OperatorOption) =>
  match(operator)
    .with("is-empty", "is-null", () => t`empty`)
    .with("not-empty", "not-null", () => t`not empty`)
    .otherwise(() => displayName.toLocaleLowerCase());

const toColumnOperator = (option: OperatorOption): ColumnOperator => ({
  operator: option.operator,
  displayName: getDisplayName(option),
  valueKind: getValueKind(option.operator),
});

const toNumberOperator = (option: OperatorOption): ColumnOperator => ({
  ...toColumnOperator(option),
  symbol: NUMBER_SYMBOLS.get(option.operator),
});

const getColumnOperators = (column: Lib.ColumnMetadata): ColumnOperator[] => {
  if (Lib.isBoolean(column) || Lib.isTemporal(column)) {
    return [];
  }
  if (Lib.isCoordinate(column)) {
    return CoordinatePicker.getAvailableOptions().flatMap(
      ({ operator, displayName }) =>
        operator === "inside"
          ? []
          : [toNumberOperator({ operator, displayName })],
    );
  }
  if (Lib.isNumeric(column)) {
    return NumberPicker.getAvailableOptions(column).map(toNumberOperator);
  }
  return Lib.isStringOrStringLike(column)
    ? StringPicker.getAvailableOptions(column).map(toColumnOperator)
    : DefaultPicker.getAvailableOptions().map(toColumnOperator);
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

const parseValue = (column: Lib.ColumnMetadata, value: string) =>
  Lib.isNumeric(column) ? parseNumber(value) : value;

export const buildFilterClause = (
  column: Lib.ColumnMetadata,
  key: string,
  values: readonly string[],
) => {
  const columnOperator = findOperator(column, key);
  const args = values.map((value) => parseValue(column, value));
  if (!columnOperator || !args.every(isNotNull)) {
    return null;
  }
  const options = PARTIAL_OPERATORS.includes(key)
    ? { "case-sensitive": false }
    : {};
  return Lib.expressionClause(
    columnOperator.operator,
    [column, ...args],
    options,
  );
};
