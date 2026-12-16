import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import type { ProductAnalyticsKind, TableId } from "metabase-types/api";

/**
 * A new analysis of an event table, with every default. Throws when the table
 * isn't in the metadata provider.
 */
export const createNewAnalysis = (
  kind: ProductAnalyticsKind,
  tableId: TableId,
  metadataProvider: Lib.MetadataProvider,
): LibAnalysis.Analysis => {
  const tableMetadata = Lib.tableMetadata(metadataProvider, tableId);
  if (tableMetadata === null) {
    throw new Error(`No metadata for table ${tableId}`);
  }
  return LibAnalysis.fromTableMetadata(metadataProvider, tableMetadata, kind);
};
