import { type ReactNode, useEffect, useRef } from "react";
import * as Yup from "yup";

import {
  LoadingSkeleton,
  SkeletonSwap,
  useSkeletonMemory,
} from "metabase/common/components/Skeletons";
import { useMaybeLocation } from "metabase/router";
import { Flex, TreeTableSkeleton } from "metabase/ui";
import type { SkeletonMemoryStore } from "metabase/utils/skeleton-memory";

/** A skeleton never needs more rows than fit on a screen. */
const MAX_REMEMBERED_ROWS = 20;

const rememberedTableSchema = Yup.object({
  rows: Yup.number().required(),
  /** The height of the table's empty state, when it had no rows. */
  emptyHeight: Yup.number().optional(),
});

type RememberedTable = Yup.InferType<typeof rememberedTableSchema>;

const TREE_TABLE_MEMORY: SkeletonMemoryStore<RememberedTable> = {
  name: "tree-tables",
  maxEntries: 100,
  schema: rememberedTableSchema,
};

type TreeTableSkeletonSwapProps = {
  loading: boolean;
  /** How many rows the loaded table has. */
  rowCount: number;
  /** Tells this table from any other on the same page. */
  memoryKey?: string;
  showCheckboxes?: boolean;
  columnWidths?: number[];
  /** The loaded table, and anything shown with it. */
  children: ReactNode;
};

/**
 * Shows a `TreeTableSkeleton` while a table loads, then crossfades into the
 * table once it has drawn. The skeleton has as many rows as the table had the
 * last time this user saw it on this page, or holds the room of its empty
 * state, so the page doesn't change size when the table arrives.
 */
export function TreeTableSkeletonSwap({
  loading,
  rowCount,
  memoryKey = "",
  showCheckboxes,
  columnWidths,
  children,
}: TreeTableSkeletonSwapProps) {
  const location = useMaybeLocation();
  const { remembered, remember } = useSkeletonMemory(
    TREE_TABLE_MEMORY,
    location ? `${location.pathname}#${memoryKey}` : null,
  );
  const contentRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (loading) {
      return;
    }
    remember({
      rows: Math.min(rowCount, MAX_REMEMBERED_ROWS),
      emptyHeight:
        rowCount === 0 ? contentRef.current?.offsetHeight : undefined,
    });
  }, [loading, rowCount, remember]);

  const emptyHeight = remembered?.emptyHeight;
  const skeleton = (
    <LoadingSkeleton
      gap={0}
      mih={0}
      h={emptyHeight}
      flex={emptyHeight == null ? "1 1 auto" : "0 0 auto"}
    >
      {emptyHeight == null && (
        <TreeTableSkeleton
          rowsCount={remembered?.rows}
          showCheckboxes={showCheckboxes}
          columnWidths={columnWidths}
        />
      )}
    </LoadingSkeleton>
  );

  return (
    <SkeletonSwap loading={loading} skeleton={skeleton}>
      <Flex ref={contentRef} direction="column" flex="1 1 auto" mih={0} miw={0}>
        {children}
      </Flex>
    </SkeletonSwap>
  );
}
