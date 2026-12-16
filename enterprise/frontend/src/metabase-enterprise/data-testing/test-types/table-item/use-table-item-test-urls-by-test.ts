import { useMemo } from "react";

import { useTableItemTestUrls } from "../../hooks/use-table-item-test-urls";
import type { TableItemKind } from "../../table-items";
import type { DataTest, DataTestUrls } from "../../types";

const UNROUTED_TEST_URLS = {
  getTestUrl: () => "",
  getTestRunsUrl: () => "",
};

export function useTableItemTestUrlsByTest<T extends DataTest>(
  kind: TableItemKind,
  getItemId: (test: T) => number,
): DataTestUrls<T> {
  const urls = useTableItemTestUrls(kind);

  return useMemo((): DataTestUrls<T> => {
    if (urls === null) {
      return UNROUTED_TEST_URLS;
    }
    return {
      getTestUrl: (test) => urls.getTestUrl(getItemId(test), test.id),
      getTestRunsUrl: (test, params) =>
        urls.getTestRunsUrl(getItemId(test), test.id, params),
    };
  }, [urls, getItemId]);
}
