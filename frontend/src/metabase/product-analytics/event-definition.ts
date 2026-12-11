import { c } from "ttag";

import * as Lib from "metabase-lib";
import type { ProductAnalysisEvent, SegmentId } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

const STAGE_INDEX = -1;

/**
 * An event: rows of the event table that match all of its conditions. When
 * name is `null`, it's auto-generated from the conditions.
 */
export type EventDefinition = {
  name: string | null;
  conditions: Lib.FilterClause[];
};

const isName = (value: unknown): value is string | null =>
  value === null || (typeof value === "string" && value.trim() !== "");

export const readEventDefinition = (value: unknown): EventDefinition | null => {
  if (
    !isObject(value) ||
    !isName(value.name) ||
    !Array.isArray(value.conditions) ||
    value.conditions.length === 0
  ) {
    return null;
  }
  const conditions = value.conditions.map((condition: unknown) =>
    Lib.fromJsFilterClause(condition),
  );
  return conditions.every((condition) => condition !== null)
    ? { name: value.name, conditions }
    : null;
};

export const isJsEventDefinition = (
  value: unknown,
): value is ProductAnalysisEvent => readEventDefinition(value) !== null;

export const toJsEventDefinition = ({
  name,
  conditions,
}: EventDefinition): ProductAnalysisEvent => ({
  name,
  conditions: conditions.map(Lib.toJsFilterClause),
});

/** The table's query, filtered by the event's conditions. */
export const getEventQuery = (
  tableQuery: Lib.Query,
  { conditions }: Pick<EventDefinition, "conditions">,
): Lib.Query =>
  conditions.reduce(
    (query, condition) => Lib.filter(query, STAGE_INDEX, condition),
    tableQuery,
  );

/** The event whose conditions are the query's filters. */
export const getQueryEventDefinition = (
  query: Lib.Query,
  name: string | null,
): EventDefinition => ({
  name,
  conditions: Lib.filters(query, STAGE_INDEX),
});

/**
 * The event with the table's segment as one more condition, or, without an
 * event, an event of just the segment. Its name is kept. `null` when the
 * table's metadata doesn't have the segment.
 */
export const addSegmentToEvent = (
  tableQuery: Lib.Query,
  event: EventDefinition | null,
  segmentId: SegmentId,
): EventDefinition | null => {
  const segment = Lib.segmentMetadata(tableQuery, segmentId);
  if (segment === null) {
    return null;
  }
  const eventQuery = getEventQuery(tableQuery, {
    conditions: event?.conditions ?? [],
  });
  return getQueryEventDefinition(
    Lib.filter(eventQuery, STAGE_INDEX, segment),
    event?.name ?? null,
  );
};

/** The query's filters' names joined with "and", or "" without filters. */
export const getConditionsName = (query: Lib.Query): string => {
  const [first, ...rest] = Lib.filters(query, STAGE_INDEX).map(
    (filter) => Lib.displayInfo(query, STAGE_INDEX, filter).displayName,
  );
  return rest.reduce(
    (names, name) =>
      c("{0} is a list of conditions, {1} is one more condition")
        .t`${names} and ${name}`,
    first ?? "",
  );
};
