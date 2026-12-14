import * as Lib from "metabase-lib";

const STAGE_INDEX = -1;

export type Breakout = {
  /** The query broken out by the analysis's breakout. */
  query: Lib.Query;
  clause: Lib.BreakoutClause;
};

/**
 * An analysis's breakout, in place of any breakouts `query` has. `null` when
 * its column isn't one `query` can break out by.
 */
export const getBreakout = (
  query: Lib.Query,
  breakoutClause: Lib.BreakoutClause,
): Breakout | null => {
  const column = Lib.breakoutColumn(query, STAGE_INDEX, breakoutClause);
  if (column === null) {
    return null;
  }
  const queryWithBreakout = Lib.replaceBreakouts(query, STAGE_INDEX, column);
  const [clause] = Lib.breakouts(queryWithBreakout, STAGE_INDEX);
  return clause !== undefined ? { query: queryWithBreakout, clause } : null;
};

/** A breakout's name, with its table and bucket, like "Person → Plan". */
export const getBreakoutName = ({ query, clause }: Breakout): string =>
  Lib.displayInfo(query, STAGE_INDEX, clause).longDisplayName;
