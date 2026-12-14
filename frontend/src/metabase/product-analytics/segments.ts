import * as Lib from "metabase-lib";
import type { DatasetQuery, SegmentId } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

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

/**
 * A segment's definition, read with the metadata provider. `null` when Lib
 * can't read it, or when it doesn't have exactly one stage.
 */
export const readSegmentDefinition = (
  metadataProvider: Lib.MetadataProvider,
  value: unknown,
): Lib.Query | null => {
  if (!isObject(value)) {
    return null;
  }
  try {
    // Lib checks the query as it reads it, and throws when it can't.
    const query = Lib.fromJsQuery(metadataProvider, value as DatasetQuery);
    return Lib.stageCount(query) === 1 ? query : null;
  } catch {
    return null;
  }
};
