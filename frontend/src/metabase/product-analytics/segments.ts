import { match } from "ts-pattern";

import * as Lib from "metabase-lib";
import type { SegmentId } from "metabase-types/api";

import { addEventNameFilter } from "./event-names";

const STAGE_INDEX = -1;

/** What the segments panel offers to filter by: a saved segment, or an event name. */
export type SegmentItem =
  | { type: "segment"; segmentId: SegmentId }
  | { type: "event-name"; column: Lib.ColumnMetadata; value: string };

/** An id that no other item of the same event table has. */
export const getSegmentItemId = (item: SegmentItem): string =>
  match(item)
    .with({ type: "segment" }, ({ segmentId }) => `segment-${segmentId}`)
    .with({ type: "event-name" }, ({ value }) => `event-name-${value}`)
    .exhaustive();

/**
 * The query filtered by the item too. `null` for a segment that the metadata of
 * the query's table doesn't have.
 */
export const addSegmentItemFilter = (
  query: Lib.Query,
  item: SegmentItem,
): Lib.Query | null =>
  match(item)
    .with({ type: "segment" }, ({ segmentId }) => {
      const segment = Lib.segmentMetadata(query, segmentId);
      return segment !== null ? Lib.filter(query, STAGE_INDEX, segment) : null;
    })
    .with({ type: "event-name" }, ({ column, value }) =>
      addEventNameFilter(query, column, value),
    )
    .exhaustive();
