import { getObjectKeys } from "metabase/utils/objects";
import * as Lib from "metabase-lib";
import type { AnalysisDisplayInfo } from "metabase-lib/analysis";
import type { EventTableSettings, Table } from "metabase-types/api";

import { findColumnByUniqueKey, findTableRoleColumn } from "./columns";

const STAGE_INDEX = -1;

type KeyOfAny<Union> = Union extends unknown ? keyof Union : never;

type ValueOfAny<Union, Key extends PropertyKey> =
  Union extends Record<Key, infer Value> ? Value : never;

/**
 * The roles whose columns some kind of analysis keeps, by the table's key for
 * them.
 */
type RoleKey = Extract<KeyOfAny<AnalysisDisplayInfo>, keyof EventTableSettings>;

/** An analysis's role columns, without the roles its kind doesn't have. */
type RoleColumns = Partial<{
  [Key in RoleKey]: ValueOfAny<AnalysisDisplayInfo, Key>;
}>;

// Every key both have, listed so they can be compared one by one. Each is shown
// as a change of column, so one whose value isn't a column fails to compile
// below until it has its own description.
const ROLE_KEYS = {
  "columns.person": true,
  "columns.timestamp": true,
  "columns.session": true,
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
 * them. A role that the table or the analysis has no column for isn't a
 * change.
 */
export const getRoleColumnChanges = ({
  query,
  table,
  analysisColumns,
}: RoleColumnChangesOptions): RoleColumnChange[] =>
  getObjectKeys(ROLE_KEYS).flatMap((key) => {
    const tableColumn = findTableRoleColumn(query, table, key);
    const analysisColumnKey = analysisColumns[key];
    if (
      tableColumn === undefined ||
      // Only Session can be null. The analysis worked without it when it was
      // saved, so a column the table has gained since isn't worth a warning.
      analysisColumnKey == null ||
      Lib.columnUniqueKey(tableColumn) === analysisColumnKey
    ) {
      return [];
    }
    const analysisColumn = findColumnByUniqueKey(query, analysisColumnKey);
    return [
      {
        key,
        analysisColumnKey,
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
export const getTableRoleColumns = (changes: RoleColumnChange[]): RoleColumns =>
  Object.fromEntries(
    changes.map((change) => [change.key, change.tableColumnKey]),
  );

/** The analysis's column for each changed role. */
export const getAnalysisRoleColumns = (
  changes: RoleColumnChange[],
): RoleColumns =>
  Object.fromEntries(
    changes.map((change) => [change.key, change.analysisColumnKey]),
  );
