import { t } from "ttag";

import { isRootCollection } from "metabase/common/collections/utils";
import type {
  Collection,
  CollectionEssentials,
  CollectionId,
  Database,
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

export function getCanUploadToDatabase(
  databases: Database[] | undefined,
): boolean {
  return databases?.some((database) => database.can_upload) ?? false;
}

/**
 * Shared by the CSV and Sheets panels: the instance is entitled to storage (the
 * `attached_dwh` token is present) but the DWH database has not shown up yet —
 * either it is still provisioning, or the token runs ahead of the data. A reload
 * re-fetches the databases list, so pointing at a refresh is the honest hint.
 */
export function getStorageNotProvisionedSubtitle() {
  return t`You don't have storage provisioned yet. Refresh this page after 1-2 minutes.`;
}
