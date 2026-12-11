import { skipToken, useGetTableQuery } from "metabase/api";

import { TABLE_ITEMS, type TableItemKind } from "../../table-items";
import type { DataTestCanEditResult, DataTestSubjectId } from "../../types";
import { useDatabaseCanEditTests } from "../use-database-can-edit-tests";

export function useTableItemCanEditTests(
  kind: TableItemKind,
  itemId: DataTestSubjectId | typeof skipToken,
): DataTestCanEditResult {
  const {
    data: item,
    isLoading: isLoadingItem,
    error: itemError,
  } = TABLE_ITEMS[kind].useGetItemQuery(itemId);
  const {
    data: table,
    isLoading: isLoadingTable,
    error: tableError,
  } = useGetTableQuery(item !== undefined ? { id: item.table_id } : skipToken);

  return useDatabaseCanEditTests({
    databaseId: table?.db_id,
    canWriteSubject: item !== undefined && !item.archived,
    isLoading: isLoadingItem || isLoadingTable,
    error: itemError ?? tableError,
  });
}
