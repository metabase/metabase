import cx from "classnames";

import { Box, Flex, Skeleton, Stack } from "metabase/ui";

import {
  CHECKBOX_COLUMN_WIDTH,
  DEFAULT_ROW_HEIGHT,
  SPACIOUS_CHECKBOX_COLUMN_WIDTH,
} from "../constants";
import type { TreeTableRowVariant } from "../types";

import S from "./TreeTableSkeleton.module.css";

const DEFAULT_ROWS_COUNT = 8;

interface SkeletonDimensions {
  headerHeight: number;
  rowHeight: number;
  checkboxColumnWidth: number;
  cellPaddingX: "sm" | "md";
}

// PROTOTYPE: "spacious" matches the TreeTable's "subtle" header and "spacious" rows.
const DIMENSIONS: Record<TreeTableRowVariant, SkeletonDimensions> = {
  default: {
    headerHeight: 48,
    rowHeight: DEFAULT_ROW_HEIGHT,
    checkboxColumnWidth: CHECKBOX_COLUMN_WIDTH,
    cellPaddingX: "sm",
  },
  spacious: {
    headerHeight: 40,
    rowHeight: 52,
    checkboxColumnWidth: SPACIOUS_CHECKBOX_COLUMN_WIDTH,
    cellPaddingX: "md",
  },
};

interface TreeTableSkeletonProps {
  rowsCount?: number;
  showCheckboxes?: boolean;
  columnWidths?: number[];
  /** Match the `rowVariant` of the table this stands in for. */
  variant?: TreeTableRowVariant;
}

export function TreeTableSkeleton({
  rowsCount = DEFAULT_ROWS_COUNT,
  showCheckboxes = false,
  columnWidths = [0.4, 0.15, 0.1, 0.1],
  variant = "default",
}: TreeTableSkeletonProps) {
  const getColumnWidth = (index: number) => `${columnWidths[index] * 100}%`;
  const isSpacious = variant === "spacious";
  const { headerHeight, rowHeight, checkboxColumnWidth, cellPaddingX } =
    DIMENSIONS[variant];

  return (
    <Stack
      className={cx({ [S.spacious]: isSpacious })}
      gap={0}
      flex={1}
      mih={0}
      data-testid="tree-table-skeleton"
    >
      <Flex h={headerHeight} align="center" className={S.header}>
        {showCheckboxes && (
          <Box w={checkboxColumnWidth} className={S.checkboxColumn} />
        )}
        {columnWidths.map((_, i) => (
          <Flex
            key={i}
            className={S.cell}
            align="center"
            px={cellPaddingX}
            style={{ width: getColumnWidth(i) }}
          >
            <Skeleton h={12} natural />
          </Flex>
        ))}
      </Flex>
      {Array.from({ length: rowsCount }).map((_, i) => (
        <Flex key={i} h={rowHeight} align="center" className={S.row}>
          {showCheckboxes && (
            <Flex
              w={checkboxColumnWidth}
              justify={isSpacious ? "flex-start" : "center"}
              pl={isSpacious ? "md" : undefined}
              className={S.checkboxColumn}
            >
              <Skeleton h={16} w={16} />
            </Flex>
          )}
          {columnWidths.map((_, j) => (
            <Flex
              key={j}
              className={S.cell}
              align="center"
              px={cellPaddingX}
              style={{ width: getColumnWidth(j) }}
            >
              <Skeleton h={14} natural />
            </Flex>
          ))}
        </Flex>
      ))}
    </Stack>
  );
}
