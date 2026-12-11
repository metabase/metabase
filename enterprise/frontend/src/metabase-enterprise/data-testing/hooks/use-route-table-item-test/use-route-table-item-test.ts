import { skipToken } from "metabase/api";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";

import { TABLE_ITEMS, type TableItemKind } from "../../table-items";
import { useRouteDataTest } from "../use-route-data-test";
import { useTableItemTestUrls } from "../use-table-item-test-urls";

type TableItemTestRouteParams = {
  tableId: string;
  segmentId: string;
  measureId: string;
};

export function useRouteTableItemTest(kind: TableItemKind) {
  const config = TABLE_ITEMS[kind];
  const params = useParams<TableItemTestRouteParams>();
  const tableId = Urls.extractEntityId(params.tableId);
  const itemId = Urls.extractEntityId(params[config.itemIdParam]);
  const urls = useTableItemTestUrls(kind);
  const {
    currentData: item,
    isFetching: isFetchingItem,
    error: itemError,
  } = config.useGetItemQuery(itemId ?? skipToken);
  const isLoadingItem = isFetchingItem && item === undefined;
  const {
    table,
    isLoading: isLoadingTable,
    error: tableError,
  } = useLoadTableWithMetadata(item?.table_id);
  const isItemOfAnotherTable = item !== undefined && item.table_id !== tableId;
  const hasNoPage = urls === null || isItemOfAnotherTable;
  const {
    test,
    isLoading: isLoadingTest,
    error: testError,
  } = useRouteDataTest(kind, hasNoPage ? undefined : itemId);

  return {
    item,
    table,
    test,
    urls,
    isLoading: isLoadingItem || isLoadingTable || isLoadingTest,
    error: itemError ?? tableError ?? testError,
  };
}
