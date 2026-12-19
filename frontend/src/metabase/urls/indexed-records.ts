import type { IndexedRecordId, TableId } from "metabase-types/api";

export const indexedRecord = (tableId: TableId, recordId: IndexedRecordId) =>
  `/table/${tableId}/detail/${recordId}`;
