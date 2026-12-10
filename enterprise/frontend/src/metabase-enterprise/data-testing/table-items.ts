import { t } from "ttag";

import {
  useGetMeasureQuery,
  useGetSegmentQuery,
  useListMeasuresQuery,
  useListSegmentsQuery,
} from "metabase/api";
import * as Urls from "metabase/urls";
import type {
  DataTestId,
  DataTestSubjectTable,
  DatabaseId,
  MeasureId,
  SchemaName,
  SegmentId,
  TableId,
} from "metabase-types/api";

export type TableItemKind = "segment" | "measure";

export type TableItemId = SegmentId | MeasureId;

type DataModelTableParams = {
  readonly databaseId: DatabaseId;
  readonly schemaName: SchemaName;
  readonly tableId: TableId;
};

type TableItemConfig = {
  readonly itemIdParam: "segmentId" | "measureId";
  readonly useGetItemQuery:
    | typeof useGetSegmentQuery
    | typeof useGetMeasureQuery;
  readonly useListItemsQuery:
    | typeof useListSegmentsQuery
    | typeof useListMeasuresQuery;
  readonly getNewItemLabel: () => string;
  readonly dataModelTab: "segments" | "measures";
  readonly getPublishedListUrl: (tableId: TableId) => string;
  readonly getPublishedItemUrl: (
    tableId: TableId,
    itemId: TableItemId,
  ) => string;
  readonly getDataModelItemUrl: (
    params: DataModelTableParams,
    itemId: TableItemId,
  ) => string;
};

export const TABLE_ITEMS: Record<TableItemKind, TableItemConfig> = {
  segment: {
    itemIdParam: "segmentId",
    useGetItemQuery: useGetSegmentQuery,
    useListItemsQuery: useListSegmentsQuery,
    getNewItemLabel: () => t`New segment`,
    dataModelTab: "segments",
    getPublishedListUrl: Urls.dataStudioTableSegments,
    getPublishedItemUrl: Urls.dataStudioPublishedTableSegment,
    getDataModelItemUrl: (params, segmentId) =>
      Urls.dataStudioDataModelSegment({ ...params, segmentId }),
  },
  measure: {
    itemIdParam: "measureId",
    useGetItemQuery: useGetMeasureQuery,
    useListItemsQuery: useListMeasuresQuery,
    getNewItemLabel: () => t`New measure`,
    dataModelTab: "measures",
    getPublishedListUrl: Urls.dataStudioTableMeasures,
    getPublishedItemUrl: Urls.dataStudioPublishedTableMeasure,
    getDataModelItemUrl: (params, measureId) =>
      Urls.dataStudioDataModelMeasure({ ...params, measureId }),
  },
};

type TableItemTestUrlOpts = {
  kind: TableItemKind;
  table: DataTestSubjectTable | null;
  itemId: TableItemId;
  testId: DataTestId;
};

export function getTableItemTestUrlOutsideSubject({
  kind,
  table,
  itemId,
  testId,
}: TableItemTestUrlOpts): string | undefined {
  if (table === null) {
    return undefined;
  }
  const { getPublishedItemUrl, getDataModelItemUrl } = TABLE_ITEMS[kind];
  const itemUrl = PLUGIN_LIBRARY.isEnabled
    ? getPublishedItemUrl(table.id, itemId)
    : getDataModelItemUrl(
        {
          databaseId: table.db_id,
          schemaName: table.schema ?? "",
          tableId: table.id,
        },
        itemId,
      );
  return Urls.dataTest(itemUrl, testId);
}
