import { PLUGIN_LIBRARY } from "metabase/plugins";
import * as Urls from "metabase/urls";
import type { DataTestId, DataTestSubjectTable } from "metabase-types/api";

import {
  TABLE_ITEMS,
  type TableItemId,
  type TableItemKind,
} from "../../table-items";

export function getTableItemTestUrlOutsideSubject(
  kind: TableItemKind,
  table: DataTestSubjectTable | null,
  itemId: TableItemId,
  testId: DataTestId,
): string | undefined {
  if (table === null) {
    return undefined;
  }
  const { getPublishedItemUrl, getDataModelItemUrl } = TABLE_ITEMS[kind];
  const itemUrl = PLUGIN_LIBRARY.isEnabled
    ? getPublishedItemUrl(table.id, { id: itemId })
    : getDataModelItemUrl(
        {
          databaseId: table.db_id,
          schemaName: table.schema ?? "",
          tableId: table.id,
        },
        { id: itemId },
      );
  return Urls.dataTest(itemUrl, testId);
}

export function useTableItemName(kind: TableItemKind, itemId: TableItemId) {
  return TABLE_ITEMS[kind].useGetItemQuery(itemId).data?.name;
}
