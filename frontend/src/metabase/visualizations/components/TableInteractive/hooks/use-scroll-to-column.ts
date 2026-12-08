import type { Table } from "@tanstack/react-table";
import { useEffect, useRef } from "react";

import type {
  DataGridColumnType,
  ScrollToDestinations,
} from "metabase/data-grid/types";
import { useDispatch } from "metabase/redux";
import { setUIControls } from "metabase/redux/query-builder";

type UseScrollToColumnOpts<TData> = {
  table: Table<TData>;
  getCenterColumns: () => DataGridColumnType<TData>[];
  scrollTo: (destinations: ScrollToDestinations) => void;
  scrollToColumn: number | undefined;
  scrollToLastColumn: boolean | undefined;
};

export function useScrollToColumn<TData>({
  table,
  getCenterColumns,
  scrollTo,
  scrollToColumn,
  scrollToLastColumn,
}: UseScrollToColumnOpts<TData>) {
  const dispatch = useDispatch();
  const scrolledColumnRef = useRef<number | null>(null);

  useEffect(() => {
    const hasColumns = getCenterColumns().length > 0;
    if (hasColumns && scrollToLastColumn) {
      const lastIndex = table.getAllColumns().length - 1;
      scrollTo({ column: { index: lastIndex, options: { align: "end" } } });
      dispatch(setUIControls({ scrollToLastColumn: false }));
    } else if (
      scrollToColumn != null &&
      scrolledColumnRef.current !== scrollToColumn
    ) {
      scrollTo({ column: { index: scrollToColumn } });
      scrolledColumnRef.current = scrollToColumn;
    }
  }, [
    scrollToColumn,
    scrollToLastColumn,
    dispatch,
    table,
    getCenterColumns,
    scrollTo,
  ]);
}
