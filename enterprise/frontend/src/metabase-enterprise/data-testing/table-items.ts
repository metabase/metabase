import { t } from "ttag";

import { useGetMeasureQuery, useGetSegmentQuery } from "metabase/api";
import * as Urls from "metabase/urls";
import type { DatabaseId, SchemaName, TableId } from "metabase-types/api";

export type TableItemKind = "segment" | "measure";

export type DataModelTableParams = {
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
  readonly getPublishedItemUrl: (tableId: TableId, itemId: number) => string;
  readonly getDataModelItemUrl: (
    params: DataModelTableParams,
    itemId: number,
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
    getDataModelItemUrl: (params, segmentId) =>
      Urls.dataStudioDataModelSegment({ ...params, segmentId }),
  },
  measure: {
    itemIdParam: "measureId",
    useGetItemQuery: useGetMeasureQuery,
    getNewItemLabel: () => t`New measure`,
    dataModelTab: "measures",
    getPublishedListUrl: Urls.dataStudioTableMeasures,
    getPublishedItemUrl: Urls.dataStudioPublishedTableMeasure,
    getDataModelItemUrl: (params, measureId) =>
      Urls.dataStudioDataModelMeasure({ ...params, measureId }),
  },
};
