import { useMemo } from "react";

import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import { getSchemaName } from "metabase-lib/v1/metadata/utils/schema";
import type { DataTestId } from "metabase-types/api";

import {
  TABLE_ITEMS,
  type TableItemKind,
  type TableItemUrlOpts,
} from "../../table-items";

type TableItemTestRouteParams = {
  databaseId?: string;
  schemaId?: string;
  tableId: string;
};

export type TableItemTestUrls = {
  readonly location: "published-table" | "data-model";
  readonly itemListUrl: string;
  readonly getItemUrl: (item: TableItemUrlOpts) => string;
  readonly getTestListUrl: (item: TableItemUrlOpts) => string;
  readonly getTestUrl: (item: TableItemUrlOpts, testId: DataTestId) => string;
  readonly getTestRunsUrl: (
    item: TableItemUrlOpts,
    testId: DataTestId,
    params?: Urls.DataTestRunListParams,
  ) => string;
};

function getTestUrls(
  getItemUrl: (item: TableItemUrlOpts) => string,
): Pick<
  TableItemTestUrls,
  "getItemUrl" | "getTestListUrl" | "getTestUrl" | "getTestRunsUrl"
> {
  return {
    getItemUrl,
    getTestListUrl: (item) => Urls.dataTestList(getItemUrl(item)),
    getTestUrl: (item, testId) => Urls.dataTest(getItemUrl(item), testId),
    getTestRunsUrl: (item, testId, params) =>
      Urls.dataTestRuns(Urls.dataTest(getItemUrl(item), testId), params),
  };
}

function getTableItemTestUrls(
  kind: TableItemKind,
  {
    databaseId: databaseIdParam,
    schemaId,
    tableId: tableIdParam,
  }: Partial<TableItemTestRouteParams>,
): TableItemTestUrls | null {
  const config = TABLE_ITEMS[kind];
  const tableId = Urls.extractEntityId(tableIdParam);
  if (tableId === undefined) {
    return null;
  }

  if (databaseIdParam === undefined) {
    return {
      location: "published-table",
      itemListUrl: config.getPublishedListUrl(tableId),
      ...getTestUrls((item) => config.getPublishedItemUrl(tableId, item)),
    };
  }

  const databaseId = Urls.extractEntityId(databaseIdParam);
  if (databaseId === undefined) {
    return null;
  }
  const tableParams = {
    databaseId,
    schemaName: getSchemaName(schemaId),
    tableId,
  };

  return {
    location: "data-model",
    itemListUrl: Urls.dataStudioData({
      ...tableParams,
      tab: config.dataModelTab,
    }),
    ...getTestUrls((item) => config.getDataModelItemUrl(tableParams, item)),
  };
}

export function useTableItemTestUrls(
  kind: TableItemKind,
): TableItemTestUrls | null {
  const { databaseId, schemaId, tableId } =
    useParams<TableItemTestRouteParams>();

  return useMemo(
    () => getTableItemTestUrls(kind, { databaseId, schemaId, tableId }),
    [kind, databaseId, schemaId, tableId],
  );
}
