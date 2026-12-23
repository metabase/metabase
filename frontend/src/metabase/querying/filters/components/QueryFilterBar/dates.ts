import { match } from "ts-pattern";
import { c, t } from "ttag";

import type { FilterOperator } from "metabase/filter-bar";
import {
  getShortcutOptionGroups,
  getTypeOptions,
} from "metabase/querying/common/components/DatePicker/DateShortcutPicker/utils";
import {
  DATE_PICKER_DIRECTIONS,
  DATE_PICKER_OPERATORS,
  DATE_PICKER_SHORTCUTS,
} from "metabase/querying/common/constants";
import type {
  DatePickerShortcut,
  DatePickerValue,
  DatePickerValueType,
  RelativeDatePickerValue,
  ShortcutOption,
  SpecificDatePickerOperator,
} from "metabase/querying/common/types";
import {
  getDateFilterClause,
  getDatePickerValue,
  isDatePickerValue,
} from "metabase/querying/filters/utils/dates";
import * as Lib from "metabase-lib";

const PICKER_TYPES: readonly DatePickerValueType[] = [
  "specific",
  "relative",
  "exclude",
];

/** The picker of a date operator, whose key is the picker type */
export const getDatePickerType = (key: string) =>
  PICKER_TYPES.find((type) => type === key);

const getShortcutGroups = () =>
  getShortcutOptionGroups(
    [...DATE_PICKER_SHORTCUTS],
    [...DATE_PICKER_DIRECTIONS],
  );

const findShortcut = (predicate: (option: ShortcutOption) => boolean) =>
  getShortcutGroups().flat().find(predicate);

const getShortcutDisplayName = (shortcut: DatePickerShortcut) => {
  switch (shortcut) {
    case "today":
      return t`is today`;
    case "yesterday":
      return t`is yesterday`;
    case "previous-week":
      return t`in previous week`;
    case "previous-7-days":
      return t`in previous 7 days`;
    case "previous-30-days":
      return t`in previous 30 days`;
    case "previous-month":
      return t`in previous month`;
    case "previous-3-months":
      return t`in previous 3 months`;
    case "previous-12-months":
      return t`in previous 12 months`;
  }
};

const getTypeDisplayName = (type: DatePickerValueType) => {
  switch (type) {
    case "specific":
      return c(
        "Date filter operator between a column name and a date. Example: Created At is Jan 20",
      ).t`is`;
    case "relative":
      return c(
        "Date filter operator between a column name and a relative date range. Example: Created At in previous 45 days",
      ).t`in`;
    case "exclude":
      return c(
        "Date filter operator between a column name and excluded dates. Example: Created At excludes Mondays",
      ).t`excludes`;
  }
};

export const getDateOperatorGroups = (): FilterOperator[][] => [
  ...getShortcutGroups().map((options) =>
    options.map(
      ({ shortcut, label }): FilterOperator => ({
        operator: shortcut,
        displayName: getShortcutDisplayName(shortcut),
        menuLabel: label,
        valueKind: "none",
        displayAsValue: true,
      }),
    ),
  ),
  getTypeOptions(DATE_PICKER_OPERATORS).map(({ type, label }) => ({
    operator: type,
    displayName: getTypeDisplayName(type),
    menuLabel: label,
    valueKind: "picker",
  })),
];

const getSpecificDisplayName = (operator: SpecificDatePickerOperator) => {
  switch (operator) {
    case "<":
      return t`before`;
    case ">":
      return t`after`;
    case "=":
      return t`on`;
    case "between":
      return t`between`;
  }
};

/** A specific date pill shows its value's operator, e.g. "before", rather than "is" */
const toSpecificOperator = (
  operator: SpecificDatePickerOperator,
): FilterOperator => ({
  operator: "specific",
  displayName: getSpecificDisplayName(operator),
  valueKind: "picker",
});

// These are not listed on the operator stage (mirroring standard date picker), but pills can show them
const getUnlistedOperators = (): FilterOperator[] => [
  { operator: "is-null", displayName: t`empty`, valueKind: "none" },
  { operator: "not-null", displayName: t`not empty`, valueKind: "none" },
];

const findDateOperator = (key: string) =>
  [...getDateOperatorGroups().flat(), ...getUnlistedOperators()].find(
    ({ operator }) => operator === key,
  );

const isShortcutValue = (
  value: RelativeDatePickerValue,
  shortcut: RelativeDatePickerValue,
) =>
  value.unit === shortcut.unit &&
  value.value === shortcut.value &&
  value.offsetUnit == null &&
  value.offsetValue == null &&
  !value.options?.includeCurrent;

const isEmptyOperator = (key: string): key is "is-null" | "not-null" =>
  key === "is-null" || key === "not-null";

const getDateParts = (
  value: DatePickerValue,
): { operator: FilterOperator | undefined; values: DatePickerValue[] } =>
  match(value)
    .with({ type: "specific" }, (value) => ({
      operator: toSpecificOperator(value.operator),
      values: [value],
    }))
    .with({ type: "relative" }, (value) => {
      const shortcut = findShortcut((option) =>
        isShortcutValue(value, option.value),
      );
      return shortcut
        ? { operator: findDateOperator(shortcut.shortcut), values: [] }
        : { operator: findDateOperator("relative"), values: [value] };
    })
    .with({ type: "exclude" }, (value) =>
      isEmptyOperator(value.operator)
        ? { operator: findDateOperator(value.operator), values: [] }
        : { operator: findDateOperator("exclude"), values: [value] },
    )
    .exhaustive();

const PERIOD_UNITS = ["hour", "week", "month", "quarter", "year"];

const isByPeriod = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
) => {
  const [column] = Lib.expressionParts(query, stageIndex, filter).args;
  const temporalUnit = Lib.isColumnMetadata(column)
    ? Lib.temporalBucket(column)
    : null;
  return (
    !!temporalUnit &&
    PERIOD_UNITS.includes(
      Lib.displayInfo(query, stageIndex, temporalUnit).shortName,
    )
  );
};

const getPeriodArgs = (
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ExpressionArg | Lib.ExpressionParts,
  date: Lib.ExpressionArg | Lib.ExpressionParts,
) =>
  Lib.expressionParts(
    query,
    stageIndex,
    Lib.expressionClause("=", [column, date]),
  ).args;

const expandPeriods = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
) => {
  const [column, from, to] = Lib.expressionParts(
    query,
    stageIndex,
    filter,
  ).args;
  const [, start] = getPeriodArgs(query, stageIndex, column, from);
  const [, , end] = getPeriodArgs(query, stageIndex, column, to);
  return Lib.expressionClause("between", [column, start, end]);
};

const readDateValue = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
) => {
  const parts = Lib.specificDateFilterParts(query, stageIndex, filter);
  const isPeriod = !!parts && isByPeriod(query, stageIndex, filter);
  if (isPeriod && parts.operator !== "=" && parts.operator !== "between") {
    return undefined;
  }
  const expandedFilter = isPeriod
    ? expandPeriods(query, stageIndex, filter)
    : filter;
  return getDatePickerValue(query, stageIndex, expandedFilter);
};

/** Pill-displayable parts for a date filter */
export const readDateParts = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
) => {
  const value = readDateValue(query, stageIndex, filter);
  const column = Lib.filterParts(query, stageIndex, filter)?.column;
  if (!value || !column) {
    return undefined;
  }
  const { operator, values } = getDateParts(value);
  return operator ? { column, operator, values } : undefined;
};

/** null when the values don't fit the operator */
export const buildDateFilterClause = (
  column: Lib.ColumnMetadata,
  key: string,
  values: readonly unknown[],
) => {
  if (isEmptyOperator(key)) {
    return getDateFilterClause(column, {
      type: "exclude",
      operator: key,
      values: [],
    });
  }
  const shortcut = findShortcut((option) => option.shortcut === key);
  if (shortcut) {
    return getDateFilterClause(column, shortcut.value);
  }
  const [value] = values;
  const fitsOperator =
    isDatePickerValue(value) && getDatePickerType(key) === value.type;
  return fitsOperator ? getDateFilterClause(column, value) : null;
};
