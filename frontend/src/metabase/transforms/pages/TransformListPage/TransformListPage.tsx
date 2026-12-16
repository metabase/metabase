import type { Row } from "@tanstack/react-table";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useLatest } from "react-use";
import { msgid, ngettext, t } from "ttag";

import {
  skipToken,
  useGetCollectionQuery,
  useListCollectionsTreeQuery,
  useListTransformsQuery,
} from "metabase/api";
import { CollectionRowModal } from "metabase/common/collections/components/CollectionRowModal";
import { DateTime } from "metabase/common/components/DateTime";
import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { UpsellGem } from "metabase/common/components/upsells/components/UpsellGem";
import { EmptyCell } from "metabase/common/data-studio/components/EmptyCell";
import { OwnerSummaryCell } from "metabase/common/data-studio/components/OwnerSummaryCell";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { getLatestDate } from "metabase/common/data-studio/utils/get-latest-date";
import {
  type OwnerIdentity,
  countOwners,
  getNoOwnerLabel,
} from "metabase/common/data-studio/utils/owners";
import { useHasTokenFeature } from "metabase/common/hooks";
import CS from "metabase/css/core/index.css";
import { PLUGIN_REPLACEMENT, PLUGIN_TRANSFORMS_PYTHON } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Outlet, useLocation } from "metabase/router";
import {
  getIsRemoteSyncEnabled,
  getIsRemoteSyncMarkOfficial,
  useSetting,
} from "metabase/settings";
import { LockedTransformsBanner } from "metabase/transforms/components/LockedTransformsBanner/LockedTransformsBanner";
import { TransformsHeader } from "metabase/transforms/components/TransformsHeader";
import { useTransformPermissions } from "metabase/transforms/hooks/use-transform-permissions";
import { getShouldShowPythonTransformsUpsell } from "metabase/transforms/selectors";
import {
  Box,
  Card,
  Code,
  Ellipsified,
  EntityNameCell,
  Flex,
  Group,
  Icon,
  type RenderRowLink,
  Stack,
  TextInput,
  TreeTable,
  type TreeTableColumnDef,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import * as Urls from "metabase/urls";
import { getUserName } from "metabase/utils/user";

import { CollectionRowMenu } from "./CollectionRowMenu";
import { CreateTransformMenu } from "./CreateTransformMenu";
import { DeleteTransformsFolderModal } from "./DeleteTransformsFolderModal";
import S from "./TransformListPage.module.css";
import {
  type TransformsFolderModalState,
  type TreeNode,
  getCollectionNodeId,
  isCollectionNode,
} from "./types";
import {
  buildTreeData,
  getDefaultExpandedIds,
  getFolderTransforms,
  useGetTransformWarnings,
} from "./utils";

const getNodeId = (node: TreeNode) => node.id;
const getSubRows = (node: TreeNode) => node.children;
const isFilterable = (node: TreeNode) => node.nodeType === "transform";

const isRowDisabled = (row: Row<TreeNode>) => {
  return row.original.can_read === false;
};

const getRowHref = (row: Row<TreeNode>) => {
  if (isRowDisabled(row)) {
    return null;
  }
  if (row.original.nodeType === "transform" && row.original.transformId) {
    return Urls.transform(row.original.transformId);
  }
  if (row.original.nodeType === "library" && row.original.url) {
    return row.original.url;
  }
  return null;
};

const renderRowLink: RenderRowLink<TreeNode> = (row, props) => {
  const href = getRowHref(row);
  return href ? <Link to={href} {...props} /> : props.children;
};

const NODE_ICON_COLORS: Record<TreeNode["nodeType"], ColorName> = {
  folder: "text-secondary",
  transform: "core-brand",
  library: "text-primary",
};

const getNodeIconColor = (node: TreeNode) => NODE_ICON_COLORS[node.nodeType];

function getOwnerLabel(node: TreeNode): string | null {
  const owner = node.owner;
  if (owner?.first_name || owner?.last_name) {
    return getUserName(owner) ?? null;
  }
  return node.owner_email ?? owner?.email ?? null;
}

function getOwner(node: TreeNode): OwnerIdentity | null {
  const name = getOwnerLabel(node);
  if (name == null) {
    return null;
  }
  // Two users can share a name, so tell owners apart by who they are
  const key = node.owner ? `user:${node.owner.id}` : `email:${name}`;
  return { key, name };
}

/** The transforms below a folder row, only those that match the search when there is one. */
function getTransformNodes(row: Row<TreeNode>): TreeNode[] {
  return row
    .getLeafRows()
    .map((leafRow) => leafRow.original)
    .filter((node) => node.nodeType === "transform");
}

function FolderOwnerCell({ row }: { row: Row<TreeNode> }) {
  const transforms = getTransformNodes(row);
  if (transforms.length === 0) {
    return <EmptyCell />;
  }
  return <OwnerSummaryCell {...countOwners(transforms, getOwner)} />;
}

function FolderUpdatedAtCell({ row }: { row: Row<TreeNode> }) {
  const latestDate = getLatestDate(
    getTransformNodes(row).map((node) => node.updated_at),
  );
  return latestDate ? (
    <Ellipsified>
      <DateTime value={latestDate} />
    </Ellipsified>
  ) : (
    <EmptyCell />
  );
}

function FolderOutputTableCell({ row }: { row: Row<TreeNode> }) {
  const count = getTransformNodes(row).filter(
    (node) => node.target?.name,
  ).length;
  return count > 0 ? (
    <Box>{ngettext(msgid`${count} table`, `${count} tables`, count)}</Box>
  ) : (
    <EmptyCell />
  );
}

const globalFilterFn = (
  row: { original: TreeNode },
  _columnId: string,
  filterValue: string,
) => {
  if (row.original.nodeType !== "transform") {
    return false;
  }
  const query = String(filterValue).toLowerCase();
  return (
    row.original.name.toLowerCase().includes(query) ||
    (row.original.target?.name.toLowerCase().includes(query) ?? false)
  );
};

export const TransformListPage = () => {
  const location = useLocation();
  const { transformsDatabases = [], isLoadingDatabases } =
    useTransformPermissions();
  const targetCollectionId =
    Urls.extractEntityId(
      new URLSearchParams(location.search).get("collectionId") ?? undefined,
    ) ?? null;
  const hasScrolledRef = useRef(false);
  const [searchQuery, setSearchQuery] = useState("");
  const [collectionModal, setCollectionModal] =
    useState<TransformsFolderModalState>();
  // A delete that ends after the user cancelled and opened another modal must not close that one.
  const currentModalRef = useLatest(collectionModal);
  const closeModal = (modal: TransformsFolderModalState) => {
    if (currentModalRef.current === modal) {
      setCollectionModal(undefined);
    }
  };
  const hasPythonTransformsFeature = useHasTokenFeature("transforms-python");
  const isMeterLocked = useSetting("transforms-meter-locked");

  const { data: targetCollection } = useGetCollectionQuery(
    targetCollectionId
      ? { id: targetCollectionId, namespace: "transforms" }
      : skipToken,
  );

  const {
    data: collections,
    error: collectionsError,
    isLoading: isLoadingCollections,
  } = useListCollectionsTreeQuery({
    namespace: "transforms",
    "exclude-archived": true,
  });

  const {
    data: transforms,
    error: transformsError,
    isLoading: isLoadingTransforms,
  } = useListTransformsQuery({});

  const isLoading =
    isLoadingCollections || isLoadingTransforms || isLoadingDatabases;
  const error = collectionsError ?? transformsError;
  const shouldShowPythonTransformsUpsell = useSelector(
    getShouldShowPythonTransformsUpsell,
  );

  const warningsByTransformId = useGetTransformWarnings(transforms);
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const isRemoteSyncMarkOfficial = useSelector(getIsRemoteSyncMarkOfficial);

  const treeData = useMemo(() => {
    const data = buildTreeData(collections, transforms, {
      isRemoteSyncEnabled,
      isRemoteSyncMarkOfficial,
    });

    // It will trigger the upsell modal if the feature isn't enabled.
    const shouldShowPythonLibraryRow =
      hasPythonTransformsFeature || shouldShowPythonTransformsUpsell;

    if (shouldShowPythonLibraryRow) {
      data.push({
        id: "library",
        name: t`Python library`,
        nodeType: "library",
        icon: "snippet",
        url: Urls.transformPythonLibrary({
          path: PLUGIN_TRANSFORMS_PYTHON.sharedLibImportPath,
        }),
        can_read: transformsDatabases.length > 0,
      });
    }
    return data;
  }, [
    collections,
    hasPythonTransformsFeature,
    isRemoteSyncEnabled,
    isRemoteSyncMarkOfficial,
    shouldShowPythonTransformsUpsell,
    transforms,
    transformsDatabases.length,
  ]);

  const defaultExpanded = useMemo(
    () => getDefaultExpandedIds(targetCollectionId, targetCollection),
    [targetCollectionId, targetCollection],
  );

  const columnDefs = useMemo<TreeTableColumnDef<TreeNode>[]>(() => {
    return [
      {
        id: "name",
        accessorKey: "name",
        header: t`Name`,
        minWidth: 280,
        maxAutoWidth: 800,
        enableSorting: true,
        cell: ({ row }) =>
          getNameCell({
            row,
            hasPythonTransformsFeature,
            warningsByTransformId,
          }),
      },
      {
        id: "output_table",
        accessorFn: (node) => node.target?.name ?? "",
        header: t`Output table`,
        minWidth: 200,
        maxAutoWidth: 800,
        enableSorting: true,
        cell: ({ row }) => {
          if (row.original.nodeType === "folder") {
            return <FolderOutputTableCell row={row} />;
          }
          return row.original.target?.name ? (
            <Code bg="background_page-tertiary" display="block" maw="100%">
              <Ellipsified ff="inherit" fz="inherit" lh="inherit">
                {row.original.target.name}
              </Ellipsified>
            </Code>
          ) : (
            <EmptyCell />
          );
        },
      },
      {
        id: "owner",
        // Sorts by the label the cell shows
        accessorFn: (node) => getOwnerLabel(node) ?? "",
        header: t`Owner`,
        minWidth: 160,
        enableSorting: true,
        cell: ({ row }) => {
          if (row.original.nodeType === "folder") {
            return <FolderOwnerCell row={row} />;
          }
          if (row.original.nodeType === "library") {
            return <EmptyCell />;
          }
          const ownerLabel = getOwnerLabel(row.original);
          return ownerLabel ? (
            <Ellipsified>{ownerLabel}</Ellipsified>
          ) : (
            <EmptyCell>{getNoOwnerLabel()}</EmptyCell>
          );
        },
      },
      {
        id: "updated_at",
        accessorKey: "updated_at",
        header: t`Last Modified`,
        // Sized to the measured dates. A cap narrower than a long date
        // ("September 28, 2026, 12:45 PM") clipped it in a wide list.
        width: "auto",
        enableSorting: true,
        sortingFn: "datetime",
        sortDescFirst: true,
        cell: ({ row }) => {
          if (row.original.nodeType === "folder") {
            return <FolderUpdatedAtCell row={row} />;
          }
          // Measurement samples some rows, so a longer date further down
          // truncates rather than overflowing into the next column
          return row.original.updated_at ? (
            <Ellipsified>
              <DateTime value={row.original.updated_at} />
            </Ellipsified>
          ) : (
            <EmptyCell />
          );
        },
      },
      {
        id: "actions",
        header: "",
        width: 48,
        enableSorting: false,
        cell: ({ row }) =>
          isCollectionNode(row.original) ? (
            <CollectionRowMenu
              folder={row.original}
              transforms={getFolderTransforms(row.original, transforms ?? [])}
              onOpenModal={setCollectionModal}
            />
          ) : null,
      },
    ];
  }, [hasPythonTransformsFeature, warningsByTransformId, transforms]);

  const treeTableInstance = useTreeTableInstance({
    data: treeData,
    columns: columnDefs,
    getNodeId,
    getSubRows,
    defaultExpanded,
    expanded: searchQuery ? true : undefined,
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    globalFilterFn,
    isFilterable,
  });

  const handleRowClick = useCallback((row: Row<TreeNode>) => {
    // Navigation for leaf nodes (transforms, library) is handled by the link
    if (row.getCanExpand()) {
      row.toggleExpanded();
    }
  }, []);

  useEffect(() => {
    if (targetCollectionId && !hasScrolledRef.current && !isLoading) {
      const nodeId = getCollectionNodeId(targetCollectionId);
      treeTableInstance.scrollToNode(nodeId);
      hasScrolledRef.current = true;
    }
  }, [targetCollectionId, isLoading, treeTableInstance]);

  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  const hasNoData = treeData.length === 0;
  const hasNoResults = !hasNoData && treeTableInstance.rows.length === 0;

  const emptyMessage = hasNoData
    ? t`No transforms yet`
    : hasNoResults && searchQuery
      ? t`No transforms found`
      : null;

  return (
    <PageContainer data-testid="transforms-list" gap={0}>
      <TransformsHeader />
      <Stack className={CS.overflowHidden}>
        {isMeterLocked && <LockedTransformsBanner />}
        <Flex gap="lg">
          <TextInput
            placeholder={t`Search...`}
            leftSection={<Icon name="search" />}
            bdrs="sm"
            flex="1"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
          />
          {transformsDatabases.length > 0 && (
            <>
              <CreateTransformMenu />
              <PLUGIN_REPLACEMENT.TransformToolsMenu />
            </>
          )}
        </Flex>

        <Card withBorder p={0}>
          {isLoading ? (
            <TreeTableSkeleton columnWidths={[0.35, 0.2, 0.15, 0.15, 0.05]} />
          ) : (
            <TreeTable
              instance={treeTableInstance}
              emptyState={
                emptyMessage ? <ListEmptyState label={emptyMessage} /> : null
              }
              onRowClick={handleRowClick}
              isRowDisabled={isRowDisabled}
              renderRowLink={renderRowLink}
              classNames={{ rowDisabled: S.rowDisabled }}
            />
          )}
        </Card>
      </Stack>
      {collectionModal?.type === "delete" ? (
        <DeleteTransformsFolderModal
          folder={collectionModal.folder}
          onClose={() => closeModal(collectionModal)}
        />
      ) : (
        <CollectionRowModal
          modal={collectionModal}
          onClose={() => setCollectionModal(undefined)}
        />
      )}
      <Outlet />
    </PageContainer>
  );
};

function getNameCell({
  row,
  hasPythonTransformsFeature,
  warningsByTransformId,
}: {
  row: Row<TreeNode>;
  hasPythonTransformsFeature: boolean;
  warningsByTransformId: Map<number, string>;
}) {
  const getTooltipProps = (message: string | undefined) => {
    if (!message) {
      return undefined;
    }

    return {
      alwaysShowTooltip: true,
      tooltipProps: {
        openDelay: 300,
        label: message,
      },
    };
  };

  const getWarningMessage = () => {
    if (isRowDisabled(row)) {
      return t`Sorry, you don’t have permission to see that.`;
    }

    if (row.original.transformId) {
      return warningsByTransformId.get(row.original.transformId);
    }
    return undefined;
  };

  const isLibraryWithoutFeature =
    row.original.nodeType === "library" && !hasPythonTransformsFeature;

  const hasWarning = !!getWarningMessage();
  const iconColor = hasWarning
    ? "feedback-warning"
    : getNodeIconColor(row.original);

  return (
    <Group gap="sm" wrap="nowrap" miw={0}>
      <EntityNameCell
        data-testid="tree-node-name"
        icon={hasWarning ? "warning" : row.original.icon}
        iconColor={iconColor}
        name={row.original.name}
        ellipsifiedProps={{ ...getTooltipProps(getWarningMessage()) }}
      />
      {isLibraryWithoutFeature && <UpsellGem.New size={14} />}
    </Group>
  );
}
