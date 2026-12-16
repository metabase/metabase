import * as Lib from "metabase-lib";
import type { SegmentId } from "metabase-types/api";

const STAGE_INDEX = -1;

/**
 * The query filtered by its table's segment. `null` when the table's metadata
 * doesn't have the segment.
 */
export const addSegmentFilter = (
  query: Lib.Query,
  segmentId: SegmentId,
): Lib.Query | null => {
  const segment = Lib.segmentMetadata(query, segmentId);
  return segment !== null ? Lib.filter(query, STAGE_INDEX, segment) : null;
};
