import { useCallback, useMemo } from "react";

import { useLocation, useNavigate } from "metabase/router";

type DetailSidebarRoutingOptions<TItem, TId> = {
  items: TItem[] | undefined;
  getItemId: (item: TItem) => TId;
  selectedId: TId | undefined;
  listPath: string;
  getDetailPath: (id: TId) => string;
  /** The query string to carry over; defaults to the location's, which lags a debounced URL state. */
  search?: string;
};

export function useDetailSidebarRouting<TItem, TId>({
  items,
  getItemId,
  selectedId,
  listPath,
  getDetailPath,
  search,
}: DetailSidebarRoutingOptions<TItem, TId>) {
  const location = useLocation();
  const navigate = useNavigate();

  const navigateToItem = useCallback(
    (id: TId | undefined) => {
      navigate({
        pathname: id === undefined ? listPath : getDetailPath(id),
        search: search ?? location.search,
      });
    },
    [navigate, search, location.search, listPath, getDetailPath],
  );

  const closeSidebar = useCallback(
    () => navigateToItem(undefined),
    [navigateToItem],
  );

  const { prevId, nextId, selectedItem } = useMemo(() => {
    const index =
      selectedId === undefined || items === undefined
        ? -1
        : items.findIndex((item) => getItemId(item) === selectedId);
    if (items === undefined || index === -1) {
      return {
        prevId: undefined,
        nextId: undefined,
        selectedItem: undefined,
      };
    }
    return {
      prevId: index > 0 ? getItemId(items[index - 1]) : undefined,
      nextId:
        index < items.length - 1 ? getItemId(items[index + 1]) : undefined,
      selectedItem: items[index],
    };
  }, [items, getItemId, selectedId]);

  return { navigateToItem, closeSidebar, prevId, nextId, selectedItem };
}
