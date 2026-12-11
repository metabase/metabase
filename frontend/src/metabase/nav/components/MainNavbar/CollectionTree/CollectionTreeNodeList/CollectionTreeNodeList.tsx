import { useCallback } from "react";

import { useListCollectionItemsQuery } from "metabase/api";
import { useScrollOnMount } from "metabase/common/hooks/use-scroll-on-mount";
import { SidebarCollectionLink } from "metabase/nav/components/SidebarItems";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";
import type { NavbarCollection } from "metabase/nav/types";
import { Box, Flex, Skeleton } from "metabase/ui";

import { getChildCollectionsRequest } from "../../utils";
import { CollectionTreeError } from "../CollectionTreeError";
import type {
  CollectionTreeExpansion,
  CollectionTreeSelection,
} from "../types";
import { hasChildCollections, isVisibleCollection } from "../utils";

type CollectionTreeNodeListProps = {
  collections: NavbarCollection[];
  depth: number;
  selection: CollectionTreeSelection;
  expansion: CollectionTreeExpansion;
  role?: string;
  "aria-label"?: string;
};

export function CollectionTreeNodeList({
  collections,
  depth,
  selection,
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
          selection={selection}
          expansion={expansion}
        />
      ))}
    </Box>
  );
}

type CollectionTreeNodeProps = {
  collection: NavbarCollection;
  depth: number;
  selection: CollectionTreeSelection;
  expansion: CollectionTreeExpansion;
};

function CollectionTreeNode({
  collection,
  depth,
  selection,
  expansion,
}: CollectionTreeNodeProps) {
  const handleSelect = useCloseNavbarOnSmallScreen();
  const selectedRef = useScrollOnMount<HTMLLIElement>();
  const isSelected = collection.id === selection.selectedId;
  const isExpanded = expansion.expandedIds.has(collection.id);
  const hasChildren =
    collection.children != null
      ? collection.children.length > 0
      : hasChildCollections(collection);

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
      />
      {hasChildren &&
        isExpanded &&
        (collection.children != null ? (
          <CollectionTreeNodeList
            collections={collection.children}
            depth={depth + 1}
            selection={selection}
            expansion={expansion}
          />
        ) : (
          <CollectionTreeChildList
            parent={collection}
            depth={depth + 1}
            selection={selection}
            expansion={expansion}
          />
        ))}
    </>
  );
}

type CollectionTreeChildListProps = {
  parent: NavbarCollection;
  depth: number;
  selection: CollectionTreeSelection;
  expansion: CollectionTreeExpansion;
};

function CollectionTreeChildList({
  parent,
  depth,
  selection,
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
        selection={selection}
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
