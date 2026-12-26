import { useElementSize } from "@mantine/hooks";
import type { JSX } from "react";

import { Skeleton } from "metabase/ui";

import S from "./TableSkeleton.module.css";

const COLUMN_WIDTHS = [110, 150, 96, 176, 132];
const ROW_HEIGHT = 27;

const HEADER_PILL_PADDING = 65;
const CELL_PADDING = 35;

/**
 * As many columns as reach across the given width, cycling through the
 * typical widths; the last one may overflow, and is clipped.
 */
function getColumnWidths(width: number) {
  const widths: number[] = [];
  for (let total = 0; total < width; ) {
    const columnWidth = COLUMN_WIDTHS[widths.length % COLUMN_WIDTHS.length];
    widths.push(columnWidth);
    total += columnWidth;
  }
  return widths;
}

// A dashboard can show dozens of these at once, so it only draws the cells
// that fit
const TableSkeleton = (): JSX.Element => {
  const { ref, width, height } = useElementSize();
  const columnWidths = getColumnWidths(width);
  const rowCount = Math.ceil(height / ROW_HEIGHT);

  return (
    <div ref={ref} className={S.root}>
      {rowCount > 0 && (
        <TableSkeletonRow
          isHeader
          columnWidths={columnWidths}
          cellPadding={HEADER_PILL_PADDING}
          cellHeight={11}
        />
      )}
      {Array.from({ length: rowCount - 1 }, (_, index) => (
        <TableSkeletonRow
          key={index}
          columnWidths={columnWidths}
          cellPadding={CELL_PADDING}
          cellHeight={10}
        />
      ))}
    </div>
  );
};

type TableSkeletonRowProps = {
  isHeader?: boolean;
  columnWidths: number[];
  cellPadding: number;
  cellHeight: number;
};

const TableSkeletonRow = ({
  isHeader = false,
  columnWidths,
  cellPadding,
  cellHeight,
}: TableSkeletonRowProps) => (
  <div className={S.row}>
    {columnWidths.map((width, index) => (
      <div key={index} className={S.cell} style={{ width }}>
        <Skeleton
          w={width - cellPadding}
          h={cellHeight}
          radius={isHeader ? "xl" : 0}
          animate
        />
      </div>
    ))}
  </div>
);

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default TableSkeleton;
