import { match } from "ts-pattern";

import type { FilterOperator, ValueKind } from "metabase/filter-bar";
import { parseNumber } from "metabase/utils/number";
import { isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import * as CoordinatePicker from "../FilterPicker/CoordinateFilterPicker/utils";
import * as DefaultPicker from "../FilterPicker/DefaultFilterPicker/utils";
import * as NumberPicker from "../FilterPicker/NumberFilterPicker/utils";
import * as StringPicker from "../FilterPicker/StringFilterPicker/utils";

import { buildDateFilterClause, getDateOperatorGroups } from "./dates";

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

const BOOLEAN_VALUES = new Map([
  ["true", true],
  ["false", false],
]);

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

const toColumnOperator = ({
  operator,
  displayName,
}: OperatorOption): ColumnOperator => ({
  operator,
  displayName,
  valueKind: getValueKind(operator),
});

const toNumberOperator = (option: OperatorOption): ColumnOperator => ({
  ...toColumnOperator(option),
  symbol: NUMBER_SYMBOLS.get(option.operator),
});

const getColumnOperators = (column: Lib.ColumnMetadata): ColumnOperator[] => {
  if (Lib.isBoolean(column)) {
    return [
      {
        operator: "=",
        displayName: Lib.describeFilterOperator("="),
        valueKind: "single",
      },
      ...DefaultPicker.getAvailableOptions().map(toColumnOperator),
    ];
  }
  if (Lib.isTemporal(column)) {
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
  const operators = getColumnOperators(column);
  return GROUPS.map((group) =>
    operators.filter(({ operator }) => group.includes(operator)),
  ).filter((group) => group.length > 0);
};

export const findOperator = (column: Lib.ColumnMetadata, key: string) =>
  getColumnOperators(column).find(({ operator }) => operator === key);

const parseValue = (column: Lib.ColumnMetadata, value: string) => {
  if (Lib.isBoolean(column)) {
    return BOOLEAN_VALUES.get(value.toLowerCase()) ?? null;
  }
  return Lib.isNumeric(column) ? parseNumber(value) : value;
};

export const buildFilterClause = (
  column: Lib.ColumnMetadata,
  key: string,
  values: readonly string[],
) => {
  if (Lib.isDateOrDateTime(column)) {
    return buildDateFilterClause(column, key);
  }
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
