import type { Row } from "@tanstack/react-table";
import { type ReactNode, useEffect } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { SectionLayout } from "metabase/data-studio/app/components/SectionLayout";
import {
  type LibrarySection,
  useLibraryBulkSelection,
} from "metabase/data-studio/common/hooks/use-library-bulk-selection";
import type {
  LibrarySectionType,
  TreeItem,
} from "metabase/data-studio/common/types";
import { getTreeRowHref } from "metabase/data-studio/common/utils";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import {
  Card,
  Flex,
  Icon,
  Stack,
  TextInput,
  TreeTable,
  TreeTableSkeleton,
} from "metabase/ui";
import type { CollectionId } from "metabase-types/api";

import { LibraryBulkActions } from "./LibraryBulkActions";
import { LibraryPageMenu, type LibraryPageMenuProps } from "./LibraryPageMenu";
import { useLibraryTreeTableInstance } from "./hooks";

const NO_EXPANDED_IDS: readonly string[] = [];

type LibraryTreePageProps = {
  title: string;
  tree: TreeItem[];
  isLoading: boolean;
  isSearchActive: boolean;
  searchQuery: string;
  emptyMessage: string;
  defaultExpandedIds?: readonly string[];
  defaultMoveCollectionIds?: Partial<Record<LibrarySection, CollectionId>>;
  createMenu?: ReactNode;
  pageMenu?: LibraryPageMenuProps;
  emptyState?: ReactNode;
  /** Replaces the table, but not the toolbar, when the list holds nothing at all. */
  listEmptyState?: ReactNode;
  children?: ReactNode;
  renderRowMenu: (item: TreeItem) => ReactNode;
  isChildrenLoading?: (row: Row<TreeItem>) => boolean;
  onRowsChange?: (rows: Row<TreeItem>[]) => void;
  onSearchQueryChange: (searchQuery: string) => void;
  emptyStateActions?: Partial<Record<LibrarySectionType, () => void>>;
  getTrashMessage?: (
    section: LibrarySection,
    count: number,
  ) => string | undefined;
};

export function LibraryTreePage({
  title,
  tree,
  isLoading,
  isSearchActive,
  searchQuery,
  emptyMessage: defaultEmptyMessage,
  defaultExpandedIds = NO_EXPANDED_IDS,
  defaultMoveCollectionIds,
  createMenu,
  pageMenu,
  emptyState,
  listEmptyState,
  children,
  renderRowMenu,
  isChildrenLoading,
  onRowsChange,
  onSearchQueryChange,
  emptyStateActions,
  getTrashMessage,
}: LibraryTreePageProps) {
  const navigate = useNavigate();
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const { treeTableInstance, allRows, emptyMessage } =
    useLibraryTreeTableInstance({
      tree,
      isLoading,
      isSearchActive,
      searchQuery,
      emptyMessage: defaultEmptyMessage,
      defaultExpandedIds,
      renderRowMenu,
      emptyStateActions,
    });

  const {
    selectedItems,
    selectionSection,
    isAllTables,
    getSelectionState,
    getRowCovered,
    onCheckboxClick,
    onSelectAllClick,
    clear: clearSelection,
  } = useLibraryBulkSelection(allRows);

  const trimmedSearch = searchQuery.trim();
  useEffect(() => {
    clearSelection();
  }, [trimmedSearch, clearSelection]);

  useEffect(() => {
    onRowsChange?.(treeTableInstance.rows);
  }, [treeTableInstance.rows, onRowsChange]);

  return (
    <>
      <SectionLayout>
        <PaneHeader
          breadcrumbs={<DataStudioBreadcrumbs>{title}</DataStudioBreadcrumbs>}
          px="3.5rem"
          py={0}
        />
        <Stack
          bg="background_page-secondary"
          data-testid="library-page"
          pb="2rem"
          px="3.5rem"
          style={{ overflow: "hidden" }}
        >
          {emptyState ?? (
            <>
              <Flex gap="lg">
                <TextInput
                  placeholder={t`Search...`}
                  leftSection={<Icon name="search" />}
                  bdrs="sm"
                  flex="1"
                  value={searchQuery}
                  onChange={(e) => onSearchQueryChange(e.target.value)}
                />
                {!isRemoteSyncReadOnly && createMenu}
                {pageMenu && <LibraryPageMenu {...pageMenu} />}
              </Flex>
              <Card withBorder p={0}>
                {isLoading ? (
                  <TreeTableSkeleton columnWidths={[0.6, 0.2, 0.05]} />
                ) : listEmptyState ? (
                  listEmptyState
                ) : (
                  <TreeTable
                    instance={treeTableInstance}
                    showCheckboxes={!isRemoteSyncReadOnly}
                    getSelectionState={getSelectionState}
                    isRowDisabled={getRowCovered}
                    onCheckboxClick={onCheckboxClick}
                    onHeaderCheckboxClick={onSelectAllClick}
                    headerCheckboxAriaLabel={t`Select all`}
                    emptyState={<ListEmptyState label={emptyMessage} />}
                    onRowClick={(row, event) => {
                      if (row.original.model === "empty-state") {
                        return;
                      }
                      if (row.getCanExpand()) {
                        row.toggleExpanded();
                        return;
                      }

                      const isInteractiveClick =
                        event.target instanceof Element &&
                        event.target.closest("a, button, input") != null;
                      const isModifiedClick =
                        event.metaKey ||
                        event.ctrlKey ||
                        event.altKey ||
                        event.shiftKey;
                      const href = getTreeRowHref(row);
                      if (
                        href != null &&
                        !isInteractiveClick &&
                        !isModifiedClick
                      ) {
                        navigate(href);
                      }
                    }}
                    isChildrenLoading={isChildrenLoading}
                  />
                )}
              </Card>
            </>
          )}
        </Stack>
      </SectionLayout>
      {children}
      {!isRemoteSyncReadOnly && (
        <LibraryBulkActions
          selectedItems={selectedItems}
          selectionSection={selectionSection}
          isAllTables={isAllTables}
          defaultCollectionId={
            selectionSection != null
              ? defaultMoveCollectionIds?.[selectionSection]
              : undefined
          }
          getTrashMessage={getTrashMessage}
          onClear={clearSelection}
        />
      )}
    </>
  );
}
