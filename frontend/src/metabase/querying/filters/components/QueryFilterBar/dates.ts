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
} from "metabase/querying/common/types";
import {
  getDateFilterClause,
  getDatePickerValue,
} from "metabase/querying/filters/utils/dates";
import type * as Lib from "metabase-lib";

const DATE_PICKER_TYPES: readonly string[] = [
  "specific",
  "relative",
  "exclude",
];

/** Whether a date operator key is one of the listed "…" options that open a date picker */
export const isDatePickerType = (key: string): key is DatePickerValueType =>
  DATE_PICKER_TYPES.includes(key);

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

// These are not listed on the operator stage (mirroring standard date picker), but pills can show them
const getUnlistedOperators = (): FilterOperator[] => [
  { operator: "before", displayName: t`before`, valueKind: "single" },
  { operator: "after", displayName: t`after`, valueKind: "single" },
  { operator: "on", displayName: t`on`, valueKind: "single" },
  { operator: "between", displayName: t`between`, valueKind: "range" },
  { operator: "is-null", displayName: t`is empty`, valueKind: "none" },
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

const isEmptyOperator = (key: string) =>
  key === "is-null" || key === "not-null";

const getOperatorKey = (value: DatePickerValue | undefined) => {
  if (value?.type === "relative") {
    return findShortcut((option) => isShortcutValue(value, option.value))
      ?.shortcut;
  }
  if (value?.type === "exclude" && isEmptyOperator(value.operator)) {
    return value.operator;
  }
  return undefined;
};

/** The (pill-displayable) operator for a date filter */
export const readDateOperator = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
) => {
  const key = getOperatorKey(getDatePickerValue(query, stageIndex, filter));
  return key ? findDateOperator(key) : undefined;
};

/** The filter for a date operator that takes no value */
export const buildDateFilterClause = (
  column: Lib.ColumnMetadata,
  key: string,
) => {
  if (isEmptyOperator(key)) {
    return getDateFilterClause(column, {
      type: "exclude",
      operator: key,
      values: [],
    });
  }
  const shortcut = findShortcut((option) => option.shortcut === key);
  return shortcut ? getDateFilterClause(column, shortcut.value) : null;
};
