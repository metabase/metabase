import { useMemo } from "react";

import * as Urls from "metabase/urls";

import {
  TABLE_ITEMS,
  type TableItemId,
  type TableItemKind,
} from "../../table-items";
import type { DataTest, DataTestQueryResult } from "../../types";

export function useTableItemTestUrlOutsideSubject<T extends DataTest>(
  kind: TableItemKind,
  getItemId: (test: T) => TableItemId,
): DataTestQueryResult<(test: T) => string | undefined> {
  const { useListItemsQuery, getPublishedItemUrl } = TABLE_ITEMS[kind];
  const { data: items, isLoading, error } = useListItemsQuery();

  const getTestUrl = useMemo(() => {
    if (items === undefined) {
      return undefined;
    }
    const itemsById = new Map<TableItemId, (typeof items)[number]>(
      items.map((item) => [item.id, item]),
    );
    return (test: T) => {
      const item = itemsById.get(getItemId(test));
      return item === undefined
        ? undefined
        : Urls.dataTest(getPublishedItemUrl(item.table_id, item.id), test.id);
    };
  }, [items, getItemId, getPublishedItemUrl]);

  return { data: getTestUrl, isLoading, error };
}

export function useTableItemName(kind: TableItemKind, itemId: TableItemId) {
  return TABLE_ITEMS[kind].useGetItemQuery(itemId).data?.name;
}
