import { getObjectKeys } from "metabase/utils/objects";
import * as Lib from "metabase-lib";
import type { AnalysisDisplayInfo } from "metabase-lib/analysis";
import type { EventTableSettings, Table } from "metabase-types/api";

import { findColumnByUniqueKey, findTableRoleColumn } from "./columns";

const STAGE_INDEX = -1;

/** The roles whose columns an analysis keeps, by the table's key for them. */
type RoleKey = Extract<keyof AnalysisDisplayInfo, keyof EventTableSettings>;

type RoleColumns = Pick<AnalysisDisplayInfo, RoleKey>;

// Every key both have, listed so they can be compared one by one. Each is shown
// as a change of column, so one whose value isn't a column fails to compile
// below until it has its own description.
const ROLE_KEYS = {
  "columns.person": true,
  "columns.timestamp": true,
} as const satisfies Record<RoleKey, true>;

/** A role whose column in the analysis isn't the table's column for it. */
export type RoleColumnChange = {
  key: RoleKey;
  analysisColumnKey: Lib.ColumnUniqueKey;
  /** `null` when the query no longer has the analysis's column. */
  analysisColumnName: string | null;
  tableColumnName: string;
  tableColumnKey: Lib.ColumnUniqueKey;
};

const getColumnDisplayName = (query: Lib.Query, column: Lib.ColumnMetadata) =>
  Lib.displayInfo(query, STAGE_INDEX, column).displayName;

type RoleColumnChangesOptions = {
  /** The analysis's event query. */
  query: Lib.Query;
  table: Table;
  analysisColumns: RoleColumns;
};

/**
 * The roles whose column in the analysis differs from the table's column for
 * them. A role the table has no column for isn't a change.
 */
export const getRoleColumnChanges = ({
  query,
  table,
  analysisColumns,
}: RoleColumnChangesOptions): RoleColumnChange[] =>
  getObjectKeys(ROLE_KEYS).flatMap((key) => {
    const tableColumn = findTableRoleColumn(query, table, key);
    if (
      tableColumn === undefined ||
      Lib.columnUniqueKey(tableColumn) === analysisColumns[key]
    ) {
      return [];
    }
    const analysisColumn = findColumnByUniqueKey(query, analysisColumns[key]);
    return [
      {
        key,
        analysisColumnKey: analysisColumns[key],
        analysisColumnName:
          analysisColumn !== undefined
            ? getColumnDisplayName(query, analysisColumn)
            : null,
        tableColumnName: getColumnDisplayName(query, tableColumn),
        tableColumnKey: Lib.columnUniqueKey(tableColumn),
      },
    ];
  });

/** The table's column for each changed role. */
export const getTableRoleColumns = (
  changes: RoleColumnChange[],
): Partial<RoleColumns> =>
  Object.fromEntries(
    changes.map((change) => [change.key, change.tableColumnKey]),
  );

/** The analysis's column for each changed role. */
export const getAnalysisRoleColumns = (
  changes: RoleColumnChange[],
): Partial<RoleColumns> =>
  Object.fromEntries(
    changes.map((change) => [change.key, change.analysisColumnKey]),
  );
