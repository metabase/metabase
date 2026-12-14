import type { SkipToken } from "@reduxjs/toolkit/query";

import { skipToken } from "metabase/api";
import {
  coerceCollectionId,
  isLibraryRootOrSubCollection,
  isRootCollection,
} from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";
import {
  isCollectionPath,
  isDashboardPath,
  isMetricPath,
  isModelPath,
  isQuestionPath,
} from "metabase/nav/utils";
import { PLUGIN_LIBRARY } from "metabase/plugins";
import * as Urls from "metabase/urls";
import type {
  Collection,
  CollectionItem,
  CollectionItemModel,
  ListCollectionItemsRequest,
} from "metabase-types/api";

import type { DataLinks, NavbarSelection, SelectedEntity } from "./types";

type NavbarParams = {
  slug?: string;
  cardId?: string;
};

type SelectedEntityIds = {
  cardId: number | undefined;
  collectionId: number | undefined;
};

type GetNavbarSelectionOpts = {
  pathname: string;
  params: NavbarParams;
  card: SelectedEntity | undefined;
  dashboard: SelectedEntity | undefined;
  isCollectionArchived: boolean;
};

function isCardPath(pathname: string): boolean {
  return (
    isQuestionPath(pathname) || isModelPath(pathname) || isMetricPath(pathname)
  );
}

export function getSelectedEntityIds(
  pathname: string,
  { slug, cardId }: NavbarParams,
): SelectedEntityIds {
  return {
    cardId: isCardPath(pathname)
      ? Urls.extractEntityId(isMetricPath(pathname) ? cardId : slug)
      : undefined,
    collectionId: isCollectionPath(pathname)
      ? Urls.extractEntityId(slug)
      : undefined,
  };
}

export function getNavbarSelection({
  pathname,
  params,
  card,
  dashboard,
  isCollectionArchived,
}: GetNavbarSelectionOpts): NavbarSelection {
  const isInTrash =
    pathname.startsWith("/trash") ||
    isCollectionArchived ||
    card?.isArchived === true ||
    dashboard?.isArchived === true;

  if (isInTrash) {
    return { collection: { id: "trash", type: "collection" } };
  }
  if (isCollectionPath(pathname)) {
    return {
      collection: {
        id: pathname.startsWith("/collection/users")
          ? "users"
          : Urls.extractCollectionId(params.slug),
        type: "collection",
      },
    };
  }
  if (isDashboardPath(pathname) && dashboard) {
    return {
      dashboard: { id: dashboard.id, type: "dashboard" },
      collection: {
        id: coerceCollectionId(dashboard.collectionId),
        type: "collection",
      },
    };
  }
  if (isCardPath(pathname) && card) {
    return {
      card: { id: card.id, type: "card" },
      collection: {
        id: coerceCollectionId(card.collectionId),
        type: "collection",
      },
    };
  }
  return { nonEntity: { url: pathname, type: "non-entity" } };
}

export function hasContentModel(models: CollectionItemModel[] = []): boolean {
  return models.some((model) => model !== "collection");
}

export function getChildCollectionsRequest(
  parent: NavbarCollection,
): ListCollectionItemsRequest {
  return isLibraryRootOrSubCollection(parent)
    ? { id: parent.id, models: ["collection"], "include-library": true }
    : { id: parent.id, models: ["collection"] };
}

export function getAncestorChildCollectionsRequests(
  collection: Collection | undefined,
): ListCollectionItemsRequest[] {
  return (collection?.effective_ancestors ?? [])
    .filter((ancestor) => !isRootCollection(ancestor))
    .map((ancestor) => getChildCollectionsRequest(ancestor));
}

export function getLibraryCollection(
  rootCollections: CollectionItem[],
): CollectionItem | undefined {
  return rootCollections.find(
    (collection) => PLUGIN_LIBRARY.isEnabled && collection.type === "library",
  );
}

export function getLibraryChildCollectionsRequest(
  libraryCollection: CollectionItem | undefined,
): ListCollectionItemsRequest | SkipToken {
  return libraryCollection != null && hasContentModel(libraryCollection.below)
    ? getChildCollectionsRequest(libraryCollection)
    : skipToken;
}

type GetDataLinksOpts = {
  hasDataAccess: boolean;
  canAddData: boolean;
  isEmbeddingIframe: boolean;
  hasTableEntityType: boolean;
  hasModelEntityType: boolean;
};

export function getDataLinks({
  hasDataAccess,
  canAddData,
  isEmbeddingIframe,
  hasTableEntityType,
  hasModelEntityType,
}: GetDataLinksOpts): DataLinks {
  return {
    hasDatabasesLink:
      hasDataAccess && (!isEmbeddingIframe || hasTableEntityType),
    hasModelsLink: !isEmbeddingIframe || hasModelEntityType,
    hasMetricsLink: !isEmbeddingIframe,
    hasAddDataButton: canAddData && !isEmbeddingIframe,
  };
}
