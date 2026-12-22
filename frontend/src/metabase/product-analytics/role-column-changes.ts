import { getObjectKeys } from "metabase/utils/objects";
import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import type {
  EventTableSettings,
  OpaqueDatasetQuery,
  Table,
} from "metabase-types/api";

import { findColumnByUniqueKey, findTableRoleColumn } from "./columns";

const STAGE_INDEX = -1;

type KeyOfAny<Union> = Union extends unknown ? keyof Union : never;

type ValueOfAny<Union, Key extends PropertyKey> =
  Union extends Record<Key, infer Value> ? Value : never;

/**
 * The roles whose columns some kind of analysis keeps, by the table's key for
 * them.
 */
type RoleKey = Extract<
  KeyOfAny<LibAnalysis.AnalysisDisplayInfo>,
  keyof EventTableSettings
>;

/** An analysis's role columns, without the roles its kind doesn't have. */
type RoleColumns = Partial<{
  [Key in RoleKey]: ValueOfAny<LibAnalysis.AnalysisDisplayInfo, Key>;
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
  /** `null` when the analysis has no column for the role. */
  analysisColumnKey: Lib.ColumnUniqueKey | null;
  /** `null` when it has none, or when the query no longer has it. */
  analysisColumnName: string | null;
  tableColumnKey: Lib.ColumnUniqueKey;
  tableColumnName: string;
};

const getColumnDisplayName = (query: Lib.Query, column: Lib.ColumnMetadata) =>
  Lib.displayInfo(query, STAGE_INDEX, column).displayName;

type RoleColumnChangesOptions = {
  analysis: LibAnalysis.Analysis;
  /** The analysis's event query. */
  eventQuery: Lib.Query;
  table: Table;
};

/** Every role the table has a column for that isn't the analysis's. */
const getAllRoleColumnChanges = ({
  analysis,
  eventQuery,
  table,
}: RoleColumnChangesOptions): RoleColumnChange[] => {
  const analysisColumns: RoleColumns = LibAnalysis.displayInfo(analysis);
  return getObjectKeys(ROLE_KEYS).flatMap((key) => {
    const analysisColumnKey = analysisColumns[key];
    const tableColumn = findTableRoleColumn(eventQuery, table, key);
    // The analysis's is undefined for a role that its kind doesn't have.
    if (analysisColumnKey === undefined || tableColumn === undefined) {
      return [];
    }
    const tableColumnKey = Lib.columnUniqueKey(tableColumn);
    if (analysisColumnKey === tableColumnKey) {
      return [];
    }
    const analysisColumn =
      analysisColumnKey !== null
        ? findColumnByUniqueKey(eventQuery, analysisColumnKey)
        : undefined;
    return {
      key,
      analysisColumnKey,
      analysisColumnName:
        analysisColumn !== undefined
          ? getColumnDisplayName(eventQuery, analysisColumn)
          : null,
      tableColumnKey,
      tableColumnName: getColumnDisplayName(eventQuery, tableColumn),
    };
  });
};

/** The analysis's query after `changes`, or `null` when it can't be built. */
const getChangedQuery = (
  analysis: LibAnalysis.Analysis,
  changes: RoleColumnChange[],
): OpaqueDatasetQuery | null => {
  try {
    return Lib.toJsQuery(
      LibAnalysis.buildQuery(
        LibAnalysis.updateAnalysis(analysis, {
          ...getTableRoleColumns(changes),
          drill: null,
        }),
      ),
    );
  } catch {
    return null;
  }
};

/**
 * The roles whose column in the analysis differs from the table's column for
 * them, and whose change to the table's would change the analysis's query, or
 * might, when it can't be built. A role that the table has no column for isn't
 * a change: there's no column to update the analysis to.
 */
export const getRoleColumnChanges = (
  options: RoleColumnChangesOptions,
): RoleColumnChange[] => {
  const changes = getAllRoleColumnChanges(options);
  if (changes.length === 0) {
    return changes;
  }
  // Leaves out one change at a time, rather than making one at a time, because
  // a query can't be built while another of its columns is deleted.
  const query = getChangedQuery(options.analysis, changes);
  return changes.filter((change) => {
    const queryWithoutChange = getChangedQuery(
      options.analysis,
      changes.filter((otherChange) => otherChange !== change),
    );
    return (
      query === null ||
      queryWithoutChange === null ||
      !Lib.areQueriesEqual(query, queryWithoutChange)
    );
  });
};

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
