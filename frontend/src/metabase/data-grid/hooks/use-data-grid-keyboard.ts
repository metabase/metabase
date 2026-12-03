import {
  type FocusEvent,
  type KeyboardEvent,
  useLayoutEffect,
  useRef,
  useState,
} from "react";

import type {
  CellId,
  DataGridColumnType,
  DataGridInstance,
  DataGridRowType,
} from "../types";

const ARROW_OFFSETS = {
  ArrowDown: [1, 0],
  ArrowUp: [-1, 0],
  ArrowRight: [0, 1],
  ArrowLeft: [0, -1],
} as const;

type CellAddress = Pick<CellId, "rowId" | "columnId">;

type UseDataGridKeyboardOptions<TData> = Pick<
  DataGridInstance<TData>,
  "table" | "gridRef" | "scrollTo" | "selection" | "onBodyCellClick"
> & {
  visibleRows: DataGridRowType<TData>[];
  visibleColumns: DataGridColumnType<TData>[];
};

function readCellAddress(target: EventTarget) {
  if (!(target instanceof HTMLElement)) {
    return null;
  }
  const { gridRowId: rowId, columnId, gridCellId: cellId } = target.dataset;
  return rowId != null && columnId != null && cellId != null
    ? { rowId, columnId, cellId }
    : null;
}

function findCell(grid: HTMLElement | null, cellId: string) {
  return Array.from(
    grid?.querySelectorAll<HTMLElement>("[data-grid-cell-id]") ?? [],
  ).find((cell) => cell.dataset.gridCellId === cellId);
}

export function useDataGridKeyboard<TData>({
  table,
  gridRef,
  scrollTo,
  selection,
  onBodyCellClick,
  visibleRows,
  visibleColumns,
}: UseDataGridKeyboardOptions<TData>) {
  const [active, setActive] = useState<CellAddress>();
  const pendingFocus = useRef<{ cellId: string; origin: HTMLElement } | null>(
    null,
  );
  const firstRow = visibleRows[0];
  const firstColumn = visibleColumns[0];
  const activeCell =
    active &&
    visibleRows.some((row) => row.origin.id === active.rowId) &&
    visibleColumns.some((column) => column.origin.id === active.columnId)
      ? active
      : firstRow && firstColumn
        ? { rowId: firstRow.origin.id, columnId: firstColumn.origin.id }
        : undefined;

  useLayoutEffect(() => {
    const pending = pendingFocus.current;
    if (!pending) {
      return;
    }
    const focused = document.activeElement;
    if (
      focused !== pending.origin &&
      (pending.origin.isConnected || focused !== document.body)
    ) {
      pendingFocus.current = null;
      return;
    }
    const cell = findCell(gridRef.current, pending.cellId);
    if (cell) {
      pendingFocus.current = null;
      cell.focus({ preventScroll: true });
    }
  });

  const onFocus = (event: FocusEvent<HTMLDivElement>) => {
    const address = readCellAddress(event.target);
    if (address) {
      setActive(address);
    }
  };

  const onKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const address = readCellAddress(event.target);
    if (
      !address ||
      !(event.target instanceof HTMLElement) ||
      event.defaultPrevented ||
      event.nativeEvent.isComposing
    ) {
      return;
    }
    const target = event.target;
    if (
      event.key === "Enter" &&
      onBodyCellClick &&
      !event.ctrlKey &&
      !event.metaKey &&
      !event.altKey &&
      !event.shiftKey
    ) {
      event.preventDefault();
      if (!event.repeat) {
        target.click();
      }
      return;
    }

    const { key } = event;
    if (
      key !== "ArrowDown" &&
      key !== "ArrowUp" &&
      key !== "ArrowLeft" &&
      key !== "ArrowRight" &&
      key !== " "
    ) {
      return;
    }
    const rows = [...table.getTopRows(), ...table.getCenterRows()];
    const pinnedColumns = table.getLeftVisibleLeafColumns();
    const columns = [...pinnedColumns, ...table.getCenterVisibleLeafColumns()];
    const rowIndex = rows.findIndex(({ id }) => id === address.rowId);
    const columnIndex = columns.findIndex(({ id }) => id === address.columnId);
    if (rowIndex < 0 || columnIndex < 0) {
      return;
    }
    const [rowOffset, columnOffset] = key === " " ? [0, 0] : ARROW_OFFSETS[key];
    const direction =
      getComputedStyle(event.currentTarget).direction === "rtl" ? -1 : 1;
    const nextRowIndex = rowIndex + rowOffset;
    const nextColumnIndex = columnIndex + direction * columnOffset;
    const nextColumn = columns[nextColumnIndex];
    const cell = rows[nextRowIndex]
      ?.getVisibleCells()
      .find(({ column }) => column.id === nextColumn?.id);
    if (
      key === " " &&
      (!selection.isEnabled || !nextColumn?.columnDef.meta?.enableSelection)
    ) {
      return;
    }
    event.preventDefault();
    event.stopPropagation();
    if (!cell) {
      return;
    }
    if (cell.column.columnDef.meta?.enableSelection) {
      selection.selectFromKeyboard(
        { rowId: cell.row.id, columnId: cell.column.id, cellId: cell.id },
        address,
        event.shiftKey,
      );
    }
    const next = findCell(gridRef.current, cell.id);
    if (next) {
      pendingFocus.current = null;
      next.focus();
    } else {
      pendingFocus.current = { cellId: cell.id, origin: target };
      scrollTo({
        ...(rowOffset !== 0 &&
          nextRowIndex >= table.getTopRows().length && {
            row: { index: nextRowIndex },
          }),
        ...(columnOffset !== 0 &&
          nextColumnIndex >= pinnedColumns.length && {
            column: { index: nextColumnIndex },
          }),
      });
    }
  };

  return { activeCell, onFocus, onKeyDown };
}
