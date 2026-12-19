import { t } from "ttag";

import { useGetMeasureQuery, useGetSegmentQuery } from "metabase/api";
import { PLUGIN_LIBRARY } from "metabase/plugins";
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

export type TableItemUrlOpts = {
  id: TableItemId;
  name?: string;
};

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
  readonly getNewItemLabel: () => string;
  readonly dataModelTab: "segments" | "measures";
  readonly getPublishedListUrl: (tableId: TableId) => string;
  readonly getPublishedItemUrl: (
    tableId: TableId,
    item: TableItemUrlOpts,
  ) => string;
  readonly getDataModelItemUrl: (
    params: DataModelTableParams,
    item: TableItemUrlOpts,
  ) => string;
};

export const TABLE_ITEMS: Record<TableItemKind, TableItemConfig> = {
  segment: {
    itemIdParam: "segmentId",
    useGetItemQuery: useGetSegmentQuery,
    getNewItemLabel: () => t`New segment`,
    dataModelTab: "segments",
    getPublishedListUrl: Urls.dataStudioTableSegments,
    getPublishedItemUrl: Urls.dataStudioPublishedTableSegment,
    getDataModelItemUrl: (params, { id, name }) =>
      Urls.dataStudioDataModelSegment({
        ...params,
        segmentId: id,
        segmentName: name,
      }),
  },
  measure: {
    itemIdParam: "measureId",
    useGetItemQuery: useGetMeasureQuery,
    getNewItemLabel: () => t`New measure`,
    dataModelTab: "measures",
    getPublishedListUrl: Urls.dataStudioTableMeasures,
    getPublishedItemUrl: Urls.dataStudioPublishedTableMeasure,
    getDataModelItemUrl: (params, { id, name }) =>
      Urls.dataStudioDataModelMeasure({
        ...params,
        measureId: id,
        measureName: name,
      }),
  },
};

type TableItemTestUrlOpts = {
  kind: TableItemKind;
  table: DataTestSubjectTable | null;
  item: TableItemUrlOpts;
  testId: DataTestId;
};

export function getTableItemTestUrlOutsideSubject({
  kind,
  table,
  item,
  testId,
}: TableItemTestUrlOpts): string | undefined {
  if (table === null) {
    return undefined;
  }
  const { getPublishedItemUrl, getDataModelItemUrl } = TABLE_ITEMS[kind];
  const itemUrl = PLUGIN_LIBRARY.isEnabled
    ? getPublishedItemUrl(table.id, item)
    : getDataModelItemUrl(
        {
          databaseId: table.db_id,
          schemaName: table.schema ?? "",
          tableId: table.id,
        },
        item,
      );
  return Urls.dataTest(itemUrl, testId);
}
