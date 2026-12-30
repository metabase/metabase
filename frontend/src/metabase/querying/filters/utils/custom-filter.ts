import * as Lib from "metabase-lib";

/** A filter that only the expression editor can show, not the column filter pickers. */
export function isCustomExpressionFilter(
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): boolean {
  return (
    !Lib.isStandardFilter(query, stageIndex, filter) &&
    !Lib.isSegmentFilter(query, stageIndex, filter)
  );
}
