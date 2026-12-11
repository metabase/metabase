import { getColumnRoleValue } from "metabase/product-analytics-core";
import * as Lib from "metabase-lib";
import type { EventTableSettingKey, Table } from "metabase-types/api";

import { getTableQuery } from "./base-query";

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

/** The column `query` returns with this unique key. */
export const findColumnByUniqueKey = (
  query: Lib.Query,
  key: Lib.ColumnUniqueKey,
): Lib.ColumnMetadata | undefined =>
  Lib.returnedColumns(query, STAGE_INDEX).find(
    (column) => Lib.columnUniqueKey(column) === key,
  );

/**
 * The name of the column `query` returns with this unique key, or `null` when
 * it returns none.
 */
export const getColumnName = (
  query: Lib.Query,
  key: Lib.ColumnUniqueKey,
): string | null => {
  const column = findColumnByUniqueKey(query, key);
  return column !== undefined
    ? Lib.displayInfo(query, STAGE_INDEX, column).name
    : null;
};

/**
 * The column `query` returns for the role the table's settings give it, or
 * `undefined` when the table has no column for it.
 */
export const findTableRoleColumn = (
  query: Lib.Query,
  table: Table,
  roleKey: EventTableSettingKey,
): Lib.ColumnMetadata | undefined => {
  const columnName = getColumnRoleValue(table, roleKey);
  return columnName !== null
    ? findReturnedColumn(query, columnName)
    : undefined;
};

type TableRoleColumnKeyOptions = {
  table: Table;
  metadataProvider: Lib.MetadataProvider;
  roleKey: EventTableSettingKey;
};

/**
 * The unique key of the column the table's settings give a role. Throws when
 * the table has no column for it.
 */
export const getTableRoleColumnKey = ({
  table,
  metadataProvider,
  roleKey,
}: TableRoleColumnKeyOptions): Lib.ColumnUniqueKey => {
  const column = findTableRoleColumn(
    getTableQuery(metadataProvider, table.id),
    table,
    roleKey,
  );
  if (column === undefined) {
    throw new Error(`No column for ${roleKey} in table ${table.id}`);
  }
  return Lib.columnUniqueKey(column);
};
