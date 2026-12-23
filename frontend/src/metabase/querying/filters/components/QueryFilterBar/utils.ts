import * as Lib from "metabase-lib";

export const isSameQuery = (
  left: Lib.Query | null,
  right: Lib.Query | null,
) => {
  if (!left || !right) {
    return false;
  }
  return (
    left === right ||
    Lib.areQueriesEqual(
      Lib.toJsQuery(Lib.dropEmptyStages(left)),
      Lib.toJsQuery(Lib.dropEmptyStages(right)),
    )
  );
};
