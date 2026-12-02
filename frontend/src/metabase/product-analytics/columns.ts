import * as Lib from "metabase-lib";

const STAGE_INDEX = -1;

/**
 * The column `query` returns with this name, like a role column's stored name
 * or a result column's `name`.
 */
export const findReturnedColumn = (
  query: Lib.Query,
  name: string,
): Lib.ColumnMetadata | undefined =>
  Lib.returnedColumns(query, STAGE_INDEX).find(
    (column) => Lib.displayInfo(query, STAGE_INDEX, column).name === name,
  );
