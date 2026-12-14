import { useCallback } from "react";

import { useListCollectionItemsQuery } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { useScrollOnMount } from "metabase/common/hooks/use-scroll-on-mount";
import { Box, Flex, Icon, Skeleton, Tooltip } from "metabase/ui";

import { useCloseNavbarOnSmallScreen } from "../../../../hooks";
import type { NavbarCollection } from "../../types";
import { getChildCollectionsRequest } from "../../utils";
import { useChildCollectionsPrefetch } from "../hooks";
import type {
  CollectionTreeExpansion,
  CollectionTreeSelection,
} from "../types";
import { hasChildCollections, isVisibleCollection } from "../utils";

import { SidebarCollectionLink } from "./SidebarCollectionLink";

type CollectionTreeNodeListProps = {
  collections: NavbarCollection[];
  depth: number;
  treeSelection: CollectionTreeSelection;
  expansion: CollectionTreeExpansion;
  role?: string;
  "aria-label"?: string;
};

export function CollectionTreeNodeList({
  collections,
  depth,
  treeSelection,
  expansion,
  role,
  "aria-label": ariaLabel,
}: CollectionTreeNodeListProps) {
  return (
    <Box component="ul" role={role} aria-label={ariaLabel}>
      {collections.map((collection) => (
        <CollectionTreeNode
          key={collection.id}
          collection={collection}
          depth={depth}
          treeSelection={treeSelection}
          expansion={expansion}
        />
      ))}
    </Box>
  );
}

type CollectionTreeNodeProps = {
  collection: NavbarCollection;
  depth: number;
  treeSelection: CollectionTreeSelection;
  expansion: CollectionTreeExpansion;
};

function CollectionTreeNode({
  collection,
  depth,
  treeSelection,
  expansion,
}: CollectionTreeNodeProps) {
  const handleSelect = useCloseNavbarOnSmallScreen();
  const selectedRef = useScrollOnMount<HTMLLIElement>();
  const isSelected = collection.id === treeSelection.selectedId;
  const isExpanded = expansion.expandedIds.has(collection.id);
  const hasChildren =
    collection.children != null
      ? collection.children.length > 0
      : hasChildCollections(collection);
  const { handlePointerEnter, handlePointerLeave } =
    useChildCollectionsPrefetch({
      collection,
      isEnabled: hasChildren && !isExpanded && collection.children == null,
    });

  const { onToggleExpand } = expansion;
  const handleToggleExpand = useCallback(() => {
    onToggleExpand(collection.id);
  }, [collection.id, onToggleExpand]);

  return (
    <>
      <SidebarCollectionLink
        ref={isSelected ? selectedRef : null}
        collection={collection}
        depth={depth}
        isSelected={isSelected}
        isExpanded={hasChildren && isExpanded}
        hasChildren={hasChildren}
        onSelect={handleSelect}
        onToggleExpand={handleToggleExpand}
        onPointerEnter={handlePointerEnter}
        onPointerLeave={handlePointerLeave}
      />
      {hasChildren &&
        isExpanded &&
        (collection.children != null ? (
          <CollectionTreeNodeList
            collections={collection.children}
            depth={depth + 1}
            treeSelection={treeSelection}
            expansion={expansion}
          />
        ) : (
          <CollectionTreeChildList
            parent={collection}
            depth={depth + 1}
            treeSelection={treeSelection}
            expansion={expansion}
          />
        ))}
    </>
  );
}

type CollectionTreeChildListProps = {
  parent: NavbarCollection;
  depth: number;
  treeSelection: CollectionTreeSelection;
  expansion: CollectionTreeExpansion;
};

function CollectionTreeChildList({
  parent,
  depth,
  treeSelection,
  expansion,
}: CollectionTreeChildListProps) {
  const { data, isLoading, error } = useListCollectionItemsQuery(
    getChildCollectionsRequest(parent),
  );

  if (isLoading) {
    return <CollectionTreeChildListSkeleton depth={depth} />;
  }

  if (data) {
    return (
      <CollectionTreeNodeList
        collections={data.data.filter(isVisibleCollection)}
        depth={depth}
        treeSelection={treeSelection}
        expansion={expansion}
      />
    );
  }

  if (error) {
    return <CollectionTreeError depth={depth} error={error} />;
  }

  return null;
}

type CollectionTreeChildListSkeletonProps = {
  depth: number;
};

function CollectionTreeChildListSkeleton({
  depth,
}: CollectionTreeChildListSkeletonProps) {
  return (
    <Box component="ul" aria-busy>
      <Flex
        component="li"
        align="center"
        gap="sm"
        py="sm"
        pl={`${depth + 1}rem`}
        pr="sm"
      >
        <Skeleton radius="100%" w="1rem" h="1rem" />
        <Skeleton h="1rem" natural />
      </Flex>
    </Box>
  );
}

type CollectionTreeErrorProps = {
  depth: number;
  error: unknown;
};

function CollectionTreeError({ depth, error }: CollectionTreeErrorProps) {
  return (
    <Box component="ul">
      <Flex
        component="li"
        align="center"
        py="sm"
        pl={`${depth + 1}rem`}
        pr="sm"
      >
        <Tooltip label={getErrorMessage(error)}>
          <Icon name="warning" c="text-secondary" />
        </Tooltip>
      </Flex>
    </Box>
  );
}
