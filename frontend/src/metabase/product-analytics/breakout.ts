import * as Lib from "metabase-lib";

const STAGE_INDEX = -1;

/** A breakout's name, with its table and bucket, like "Person → Plan". */
export const getBreakoutName = (
  breakoutQuery: Lib.Query,
  breakout: Lib.BreakoutClause,
): string =>
  Lib.displayInfo(breakoutQuery, STAGE_INDEX, breakout).longDisplayName;
