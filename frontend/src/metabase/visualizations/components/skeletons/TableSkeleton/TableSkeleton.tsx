import type { JSX } from "react";

import { Skeleton } from "metabase/ui";

import S from "./TableSkeleton.module.css";

const COLUMN_WIDTHS = [110, 150, 96, 176, 132];
// Repeated so the columns reach across even the widest cards, which clip them
const COLUMNS = [...COLUMN_WIDTHS, ...COLUMN_WIDTHS, ...COLUMN_WIDTHS];
// Enough to fill the tallest cards, which clip the rest
const ROW_COUNT = 40;

const HEADER_PILL_PADDING = 65;
const CELL_PADDING = 35;

const TableSkeleton = (): JSX.Element => (
  <div className={S.root}>
    <TableSkeletonRow
      isHeader
      cellPadding={HEADER_PILL_PADDING}
      cellHeight={11}
    />
    {Array.from({ length: ROW_COUNT }, (_, index) => (
      <TableSkeletonRow
        key={index}
        cellPadding={CELL_PADDING}
        cellHeight={10}
      />
    ))}
  </div>
);

type TableSkeletonRowProps = {
  isHeader?: boolean;
  cellPadding: number;
  cellHeight: number;
};

const TableSkeletonRow = ({
  isHeader = false,
  cellPadding,
  cellHeight,
}: TableSkeletonRowProps) => (
  <div className={S.row}>
    {COLUMNS.map((width, index) => (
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
