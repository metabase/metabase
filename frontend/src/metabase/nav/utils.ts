import { isRootCollection } from "metabase/common/collections/utils";
import type {
  Collection,
  CollectionEssentials,
  CollectionId,
} from "metabase-types/api";

import type { BreadcrumbCrumb } from "./types";

export function isCollectionPath(pathname: string): boolean {
  return (
    pathname.startsWith("/collection") &&
    // `/${resource}/entity/${entity_id}` paths should only do a redirect, without triggering any other logic
    !pathname.startsWith("/collection/entity/")
  );
}

export function isQuestionPath(pathname: string): boolean {
  return (
    pathname.startsWith("/question") &&
    // `/${resource}/entity/${entity_id}` paths should only do a redirect, without triggering any other logic
    !pathname.startsWith("/question/entity/")
  );
}

export function isModelPath(pathname: string): boolean {
  return pathname.startsWith("/model");
}

export function isMetricPath(pathname: string): boolean {
  return pathname.startsWith("/metric");
}

export function isDashboardPath(pathname: string): boolean {
  return (
    pathname.startsWith("/dashboard") &&
    // `/${resource}/entity/${entity_id}` paths should only do a redirect, without triggering any other logic
    !pathname.startsWith("/dashboard/entity/")
  );
}

export function isLongSidebarItemName(itemName: string) {
  return itemName.length >= 35;
}

type GetCollectionListOpts = {
  collection: Collection;
  baseCollectionId?: CollectionId | null;
};

export function getCollectionList({
  collection,
  baseCollectionId = null,
}: GetCollectionListOpts) {
  // baseCollectionId can be either a numeric or entity id
  if (
    baseCollectionId &&
    (collection.id === baseCollectionId ||
      collection.entity_id === baseCollectionId)
  ) {
    return [];
  }

  const ancestors = collection.effective_ancestors || [];
  const hasRoot = ancestors[0] && isRootCollection(ancestors[0]);
  const [_root, ...crumbsWithoutRoot] = ancestors;

  const baseIndex = baseCollectionId
    ? ancestors.findIndex((part) => part.id === baseCollectionId)
    : -1;

  if (baseIndex >= 0) {
    return ancestors.slice(baseIndex);
  } else {
    return hasRoot ? crumbsWithoutRoot : ancestors;
  }
}

type CollectionToCrumbsOpts = GetCollectionListOpts & {
  onClick?: (collection: CollectionEssentials) => void;
};

export function collectionToCrumbs({
  collection,
  baseCollectionId = null,
  onClick,
}: CollectionToCrumbsOpts): BreadcrumbCrumb[] {
  return [
    ...getCollectionList({ collection, baseCollectionId }),
    collection,
  ].map((part) => ({
    kind: "collection" as const,
    collection: part,
    onClick: onClick ? () => onClick(part) : undefined,
  }));
}
