import { c } from "ttag";

import * as Lib from "metabase-lib";
import type { AnalysisEvent } from "metabase-lib/analysis";
import type { SegmentId } from "metabase-types/api";

const STAGE_INDEX = -1;

/** The event table's query, filtered by the event's conditions. */
export const addEventConditions = (
  eventQuery: Lib.Query,
  { conditions }: Pick<AnalysisEvent, "conditions">,
): Lib.Query =>
  conditions.reduce(
    (query, condition) => Lib.filter(query, STAGE_INDEX, condition),
    eventQuery,
  );

/**
 * Whether two events have the same name and conditions. An analysis gives a new
 * object for its event whenever the table's metadata changes.
 */
export const areEventsEqual = (
  eventQuery: Lib.Query,
  event1: AnalysisEvent | null,
  event2: AnalysisEvent | null,
): boolean =>
  event1 === null || event2 === null
    ? event1 === event2
    : event1.name === event2.name &&
      Lib.areQueriesEqual(
        Lib.toJsQuery(addEventConditions(eventQuery, event1)),
        Lib.toJsQuery(addEventConditions(eventQuery, event2)),
      );

/** The event whose conditions are the query's filters. */
export const getQueryEventDefinition = (
  query: Lib.Query,
  name: string | null,
): AnalysisEvent => ({
  name,
  conditions: Lib.filters(query, STAGE_INDEX),
});

/**
 * The event with the table's segment as one more condition, or, without an
 * event, an event of just the segment. Its name is kept. `null` when the
 * table's metadata doesn't have the segment.
 */
export const addSegmentToEvent = (
  eventQuery: Lib.Query,
  event: AnalysisEvent | null,
  segmentId: SegmentId,
): AnalysisEvent | null => {
  const segment = Lib.segmentMetadata(eventQuery, segmentId);
  if (segment === null) {
    return null;
  }
  const query = addEventConditions(eventQuery, {
    conditions: event?.conditions ?? [],
  });
  return getQueryEventDefinition(
    Lib.filter(query, STAGE_INDEX, segment),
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
