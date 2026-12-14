import { getObjectKeys } from "metabase/utils/objects";
import * as Lib from "metabase-lib";
import type { AnalysisDisplayInfo } from "metabase-lib/analysis";
import type { EventTableSettings, Table } from "metabase-types/api";

import { findColumnByUniqueKey, findTableRoleColumn } from "./columns";

const STAGE_INDEX = -1;

/** The analysis settings that keep a table setting, under the same key. */
type KeptTableSettingKey = Extract<
  keyof AnalysisDisplayInfo,
  keyof EventTableSettings
>;

export type KeptTableSettings = Pick<AnalysisDisplayInfo, KeptTableSettingKey>;

// Every kept table setting, listed so they can be compared one by one. Each
// is shown as a change of column, so one whose value isn't a column fails to
// compile below until it has its own description.
const KEPT_TABLE_SETTING_KEYS = {
  "columns.person": true,
  "columns.timestamp": true,
} as const satisfies Record<KeptTableSettingKey, true>;

/** A role whose column in the analysis isn't the table's column for it. */
export type RoleColumnChange = {
  key: KeptTableSettingKey;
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
  settings: KeptTableSettings;
};

/**
 * The roles whose column in the analysis differs from the table's column for
 * them. A role the table has no column for isn't a change.
 */
export const getRoleColumnChanges = ({
  query,
  table,
  settings,
}: RoleColumnChangesOptions): RoleColumnChange[] =>
  getObjectKeys(KEPT_TABLE_SETTING_KEYS).flatMap((key) => {
    const tableColumn = findTableRoleColumn(query, table, key);
    if (
      tableColumn === undefined ||
      Lib.columnUniqueKey(tableColumn) === settings[key]
    ) {
      return [];
    }
    const analysisColumn = findColumnByUniqueKey(query, settings[key]);
    return [
      {
        key,
        analysisColumnKey: settings[key],
        analysisColumnName:
          analysisColumn !== undefined
            ? getColumnDisplayName(query, analysisColumn)
            : null,
        tableColumnName: getColumnDisplayName(query, tableColumn),
        tableColumnKey: Lib.columnUniqueKey(tableColumn),
      },
    ];
  });

/** The settings that give each changed role the table's column. */
export const getTableRoleColumnSettings = (
  changes: RoleColumnChange[],
): Partial<KeptTableSettings> =>
  Object.fromEntries(
    changes.map((change) => [change.key, change.tableColumnKey]),
  );

/** The settings that give each changed role the analysis's column. */
export const getAnalysisRoleColumnSettings = (
  changes: RoleColumnChange[],
): Partial<KeptTableSettings> =>
  Object.fromEntries(
    changes.map((change) => [change.key, change.analysisColumnKey]),
  );
