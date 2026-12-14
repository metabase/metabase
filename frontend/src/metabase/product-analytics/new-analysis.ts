import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import type { ProductAnalyticsKind, Table } from "metabase-types/api";

/**
 * A new analysis of an event table, with every setting's default. Throws when
 * the table isn't in the metadata provider.
 */
export const createNewAnalysis = (
  kind: ProductAnalyticsKind,
  table: Table,
  metadataProvider: Lib.MetadataProvider,
): LibAnalysis.Analysis => {
  const tableMetadata = Lib.tableMetadata(metadataProvider, table.id);
  if (tableMetadata === null) {
    throw new Error(`No metadata for table ${table.id}`);
  }
  return LibAnalysis.fromTableMetadata(
    metadataProvider,
    tableMetadata,
    kind,
    table.event_settings ?? {},
  );
};
