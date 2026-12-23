import type { Row, SortingState, Updater } from "@tanstack/react-table";
import { useCallback, useEffect, useMemo } from "react";

import { TreeTableSkeletonSwap } from "metabase/common/components/TreeTableSkeletonSwap";
import { useScrollToTop } from "metabase/common/hooks";
import { MonitorTableCard } from "metabase/monitor/components/MonitorTableCard";
import { LoadingOverlay, TreeTable, useTreeTableInstance } from "metabase/ui";
import {
  getNextOptionalSorting,
  getSortingState,
} from "metabase/utils/sorting";
import type { DependencySortOptions } from "metabase-enterprise/dependencies/types";
import { getNodeId } from "metabase-enterprise/dependencies/utils";
import {
  DEPENDENCY_SORT_COLUMNS,
  type DependencyNode,
} from "metabase-types/api";

import { DiagnosticsEmptyState } from "../DiagnosticsEmptyState";
import type { DependencyDiagnosticsMode } from "../types";

import { getColumnWidths, getColumns, getNotFoundMessage } from "./utils";

type DiagnosticsTableProps = {
  nodes: DependencyNode[];
  selectedNode: DependencyNode | undefined;
  mode: DependencyDiagnosticsMode;
  page: number;
  sortOptions: DependencySortOptions | undefined;
  isFetching?: boolean;
  isLoading?: boolean;
  onSelect: (node: DependencyNode) => void;
  onSortOptionsChange: (sortOptions: DependencySortOptions | undefined) => void;
};

export const DiagnosticsTable = function DiagnosticsTable({
  nodes,
  selectedNode,
  mode,
  page,
  sortOptions,
  isFetching = false,
  isLoading = false,
  onSelect,
  onSortOptionsChange,
}: DiagnosticsTableProps) {
  const columns = useMemo(() => getColumns(mode), [mode]);
  const sortingState = useMemo(
    () => getSortingState(sortOptions),
    [sortOptions],
  );

  const handleRowActivate = useCallback(
    (row: Row<DependencyNode>) => onSelect(row.original),
    [onSelect],
  );

  const handleSortingChange = useCallback(
    (updater: Updater<SortingState>) => {
      const newSortingState =
        typeof updater === "function" ? updater(sortingState) : updater;
      onSortOptionsChange(
        getNextOptionalSorting(newSortingState, DEPENDENCY_SORT_COLUMNS),
      );
    },
    [sortingState, onSortOptionsChange],
  );

  const treeTableInstance = useTreeTableInstance<DependencyNode>({
    data: nodes,
    columns,
    sorting: sortingState,
    manualSorting: true,
    getNodeId: (node) => getNodeId(node.id, node.type),
    onRowActivate: handleRowActivate,
    onSortingChange: handleSortingChange,
  });

  const selectedRowId =
    selectedNode !== undefined
      ? getNodeId(selectedNode.id, selectedNode.type)
      : null;
  const { setActiveRowId } = treeTableInstance;
  useEffect(() => {
    setActiveRowId(selectedRowId);
  }, [selectedRowId, setActiveRowId]);

  useScrollToTop({
    ref: treeTableInstance.containerRef,
    keys: [page, sortOptions],
    skip: isFetching,
  });

  return (
    <MonitorTableCard aria-busy={isFetching} data-testid="dependency-list">
      <TreeTableSkeletonSwap
        loading={isLoading}
        rowCount={treeTableInstance.rows.length}
        columnWidths={getColumnWidths(mode)}
      >
        <LoadingOverlay visible={isFetching} data-testid="loading-overlay" />
        <TreeTable
          instance={treeTableInstance}
          emptyState={
            <DiagnosticsEmptyState label={getNotFoundMessage(mode)} />
          }
          onRowClick={handleRowActivate}
        />
      </TreeTableSkeletonSwap>
    </MonitorTableCard>
  );
};
