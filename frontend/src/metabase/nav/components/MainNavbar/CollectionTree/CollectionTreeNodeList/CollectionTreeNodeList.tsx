import { useCallback, useEffect, useState } from "react";

import { collectionApi, useListCollectionItemsQuery } from "metabase/api";
import { useScrollOnMount } from "metabase/common/hooks/use-scroll-on-mount";
import { SidebarCollectionLink } from "metabase/nav/components/SidebarItems";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";
import type { NavbarCollection } from "metabase/nav/types";
import { Box } from "metabase/ui";

import { getChildCollectionsRequest } from "../../utils";
import type { CollectionTreeSelection } from "../types";
import {
  hasChildCollections,
  isCollectionOnSelectedPath,
  isVisibleCollection,
} from "../utils";

type CollectionTreeNodeListProps = {
  collections: NavbarCollection[];
  depth: number;
  selection: CollectionTreeSelection;
  role?: string;
  "aria-label"?: string;
};

export function CollectionTreeNodeList({
  collections,
  depth,
  selection,
  role,
  "aria-label": ariaLabel,
}: CollectionTreeNodeListProps) {
  const prefetchChildCollections = collectionApi.usePrefetch(
    "listCollectionItems",
  );

  useEffect(() => {
    collections
      .filter(hasChildCollections)
      .forEach((collection) =>
        prefetchChildCollections(getChildCollectionsRequest(collection)),
      );
  }, [collections, prefetchChildCollections]);

  return (
    <Box component="ul" role={role} aria-label={ariaLabel}>
      {collections.map((collection) => (
        <CollectionTreeNode
          key={collection.id}
          collection={collection}
          depth={depth}
          selection={selection}
        />
      ))}
    </Box>
  );
}

type CollectionTreeNodeProps = {
  collection: NavbarCollection;
  depth: number;
  selection: CollectionTreeSelection;
};

function CollectionTreeNode({
  collection,
  depth,
  selection,
}: CollectionTreeNodeProps) {
  const handleSelect = useCloseNavbarOnSmallScreen();
  const selectedRef = useScrollOnMount<HTMLLIElement>();
  const isSelected = collection.id === selection.selectedId;
  const isOnSelectedPath = isCollectionOnSelectedPath(collection, selection);
  const [isExpanded, setIsExpanded] = useState(isOnSelectedPath);
  const hasChildren =
    collection.children != null
      ? collection.children.length > 0
      : hasChildCollections(collection);

  useEffect(() => {
    if (isOnSelectedPath) {
      setIsExpanded(true);
    }
  }, [isOnSelectedPath, selection.selectedId]);

  const handleToggleExpand = useCallback(() => {
    setIsExpanded((isExpanded) => !isExpanded);
  }, []);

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
          />
        ) : (
          <CollectionTreeChildList
            parent={collection}
            depth={depth + 1}
            selection={selection}
          />
        ))}
    </>
  );
}

type CollectionTreeChildListProps = {
  parent: NavbarCollection;
  depth: number;
  selection: CollectionTreeSelection;
};

function CollectionTreeChildList({
  parent,
  depth,
  selection,
}: CollectionTreeChildListProps) {
  const { data } = useListCollectionItemsQuery(
    getChildCollectionsRequest(parent),
  );

  if (!data) {
    return null;
  }

  return (
    <CollectionTreeNodeList
      collections={data.data.filter(isVisibleCollection)}
      depth={depth}
      selection={selection}
    />
  );
}
