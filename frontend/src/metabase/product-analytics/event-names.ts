import { c } from "ttag";
import _ from "underscore";

import * as Lib from "metabase-lib";
import type { FieldValue, Table } from "metabase-types/api";

import { findTableRoleColumn } from "./columns";

const STAGE_INDEX = -1;

export type EventName = {
  value: string;
  label: string;
};

/** The event names of an event table, and the column that has them. */
export type EventNames = {
  eventQuery: Lib.Query;
  column: Lib.ColumnMetadata;
  /** Empty while they load. */
  names: EventName[];
  isLoading: boolean;
  /** Whether the column may have names that `names` lacks. */
  shouldSearchOnServer: boolean;
};

/** The table's event name column. `undefined` without one, or when it isn't text. */
export const findEventNameColumn = (
  eventQuery: Lib.Query,
  table: Table,
): Lib.ColumnMetadata | undefined => {
  const column = findTableRoleColumn(eventQuery, table, "columns.event_name");
  return column !== undefined && Lib.isString(column) ? column : undefined;
};

const SEPARATORS = /[_.-]+/g;

/**
 * "subscription_cancelled" as "Subscription cancelled". A name with capitals,
 * like "Order Completed" or "signUp", stays as it is.
 */
export const formatEventName = (value: string): string => {
  const spaced = value.replace(SEPARATORS, " ").trim();
  return spaced === "" || value !== value.toLowerCase()
    ? value
    : spaced.charAt(0).toUpperCase() + spaced.slice(1);
};

/** Text to search event names by, the same for a name as it's stored and shown. */
export const toSearchText = (text: string): string =>
  text.toLowerCase().replace(SEPARATORS, " ").trim();

/**
 * The column's values as event names, labeled with the display values an admin
 * gave them, if any. A name without one is labeled with its value when another
 * name, here or in `otherNames`, would have the same label.
 */
export const getEventNames = (
  fieldValues: FieldValue[],
  otherNames: EventName[] = [],
): EventName[] => {
  const names = fieldValues.flatMap(([value, displayValue]) =>
    typeof value === "string" && value.trim() !== ""
      ? [{ value, displayValue, label: displayValue ?? formatEventName(value) }]
      : [],
  );
  const labelCounts = _.countBy(
    [...otherNames, ...names],
    ({ label }) => label,
  );
  return names.map(({ value, displayValue, label }) => ({
    value,
    label: displayValue === undefined && labelCounts[label] > 1 ? value : label,
  }));
};

const getEventNameLabel = ({ names }: EventNames, value: string): string =>
  names.find((name) => name.value === value)?.label ?? formatEventName(value);

const IS_OPERATORS: readonly Lib.ExpressionOperator[] = ["=", "in"];

/**
 * The event names a filter keeps, or `null` when it isn't an "is" filter on the
 * event name column.
 */
const getFilterEventNames = (
  query: Lib.Query,
  filter: Lib.FilterClause,
  eventNameColumn: Lib.ColumnMetadata,
): string[] | null => {
  // Not `Lib.stringFilterParts`, which reads a filter only when its column ref
  // says the column is text. A segment created through the API can lack that.
  const parts = Lib.expressionParts(query, STAGE_INDEX, filter);
  // Despite its type, this is the segment's metadata when the filter is a segment.
  if (!Lib.isExpressionParts(parts)) {
    return null;
  }
  const { operator, args } = parts;
  const [column, ...values] = args;
  const isEventNameFilter =
    IS_OPERATORS.includes(operator) &&
    Lib.isColumnMetadata(column) &&
    Lib.fieldSearchInfo(query, column).fieldId ===
      Lib.fieldSearchInfo(query, eventNameColumn).fieldId;
  return isEventNameFilter && values.every((value) => typeof value === "string")
    ? values
    : null;
};

/** The event names the query keeps, or `null` when that isn't all it filters by. */
export const getQueryEventNames = (
  query: Lib.Query,
  eventNameColumn: Lib.ColumnMetadata,
): string[] | null => {
  const filters = Lib.filters(query, STAGE_INDEX);
  return filters.length === 1
    ? getFilterEventNames(query, filters[0], eventNameColumn)
    : null;
};

/**
 * What to call the events with one of the names `query` keeps, like "Signup or
 * Purchase". `null` when the query filters by something else, or by more than
 * two names.
 */
export const describeQueryEventNames = (
  query: Lib.Query,
  eventNames: EventNames,
): string | null => {
  const values = getQueryEventNames(query, eventNames.column) ?? [];
  const labels = values.map((value) => getEventNameLabel(eventNames, value));
  switch (labels.length) {
    case 1:
      return labels[0];
    case 2:
      return c("{0} and {1} are names of events")
        .t`${labels[0]} or ${labels[1]}`;
    default:
      return null;
  }
};

/**
 * The query, also keeping the events with this name. An event has only one
 * name, so when the query already keeps some event names, this is one more.
 */
export const addEventNameFilter = (
  query: Lib.Query,
  eventNameColumn: Lib.ColumnMetadata,
  value: string,
): Lib.Query => {
  const getClause = (values: string[]) =>
    Lib.stringFilterClause({
      operator: "=",
      column: eventNameColumn,
      values,
      options: {},
    });

  for (const filter of Lib.filters(query, STAGE_INDEX)) {
    const values = getFilterEventNames(query, filter, eventNameColumn);
    if (values !== null) {
      return values.includes(value)
        ? query
        : Lib.replaceClause(
            query,
            STAGE_INDEX,
            filter,
            getClause([...values, value]),
          );
    }
  }
  return Lib.filter(query, STAGE_INDEX, getClause([value]));
};
