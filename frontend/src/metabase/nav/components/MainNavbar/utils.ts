import { c, t } from "ttag";

import {
  coerceCollectionId,
  isLibraryCollection,
  isSyncedCollection,
} from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";
import {
  isCollectionPath,
  isDashboardPath,
  isMetricPath,
  isModelPath,
  isQuestionPath,
} from "metabase/nav/utils";
import * as Urls from "metabase/urls";
import type {
  CollectionId,
  ListCollectionItemsRequest,
} from "metabase-types/api";

import type {
  NavbarTab,
  NavbarTabId,
  NavbarTabVisibility,
  SelectedEntity,
  SelectedItems,
} from "./types";

type NavbarParams = {
  slug?: string;
  cardId?: string;
};

type SelectedEntityIds = {
  cardId: number | undefined;
  collectionId: number | undefined;
};

type GetSelectedItemsOpts = {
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

export function getSelectedItems({
  pathname,
  params,
  card,
  dashboard,
  isCollectionArchived,
}: GetSelectedItemsOpts): SelectedItems {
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

export function isOfficialTabCollection(collection: NavbarCollection): boolean {
  return isSyncedCollection(collection) && !isLibraryCollection(collection);
}

export function getChildCollectionsRequest(
  parentId: CollectionId,
): ListCollectionItemsRequest {
  return { id: parentId, models: ["collection"], "include-library": true };
}

export function getNavbarTabs({
  hasGettingStarted,
  hasOfficialCollections,
  hasExternalCollections,
  hasDataApps,
  hasData,
  hasBookmarks,
}: NavbarTabVisibility): NavbarTab[] {
  const tabs: (NavbarTab | false)[] = [
    hasGettingStarted && {
      id: "getting-started",
      label: t`Getting Started`,
      icon: "learn",
    },
    hasOfficialCollections && {
      id: "official-collections",
      label: t`Official collections`,
      icon: "synced_collection",
    },
    {
      id: "collections",
      label: hasExternalCollections ? t`Internal collections` : t`Collections`,
      icon: "folder",
    },
    hasExternalCollections && {
      id: "external-collections",
      label: t`External collections`,
      icon: "globe",
    },
    hasDataApps && {
      id: "data-apps",
      label: t`Data apps`,
      icon: "app",
    },
    hasData && {
      id: "data",
      label: c("A noun, shown in the sidebar as a navigation link").t`Data`,
      icon: "grid_2x2",
    },
    hasBookmarks && {
      id: "bookmarks",
      label: t`Bookmarks`,
      icon: "bookmark",
    },
  ];

  return tabs.filter((tab) => tab !== false);
}

export function getNavbarTabElementId(tabId: NavbarTabId): string {
  return `main-navbar-tab-${tabId}`;
}
