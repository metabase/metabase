import { c, t } from "ttag";

import type { CollectionTreeItem } from "metabase/common/collections/utils";
import {
  buildCollectionTree,
  coerceCollectionId,
  getCollectionIcon,
  isLibraryCollection,
} from "metabase/common/collections/utils";
import {
  isCollectionPath,
  isDashboardPath,
  isMetricPath,
  isModelPath,
  isQuestionPath,
} from "metabase/nav/utils";
import * as Urls from "metabase/urls";
import type { Collection, CollectionType } from "metabase-types/api";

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

function getLibrarySectionTree(
  libraryCollection: Collection,
  tree: CollectionTreeItem[],
  sectionType: CollectionType,
  sectionName: string,
): CollectionTreeItem | null {
  const rootCollection = libraryCollection.children?.find(
    (collection) =>
      collection.type === sectionType && collection.is_library_root,
  );

  if (rootCollection) {
    const [sectionTree] = buildCollectionTree([rootCollection]);
    return sectionTree ?? null;
  }

  const promotedChildren = tree.filter(
    (collection) =>
      collection.type === sectionType && !collection.is_library_root,
  );
  const libraryChildren = (libraryCollection.children ?? []).filter(
    (collection) =>
      collection.type === sectionType && !collection.is_library_root,
  );
  const orphans = [...libraryChildren, ...promotedChildren];
  if (orphans.length === 0) {
    return null;
  }

  return {
    id: `synthetic-${sectionType}`,
    name: sectionName,
    description: null,
    icon: getCollectionIcon({ type: sectionType, is_library_root: true }),
    children: buildCollectionTree(orphans),
    nonNavigable: true,
    type: sectionType,
    is_library_root: true,
    namespace: null,
    location: null,
    can_write: false,
    can_restore: false,
    can_delete: false,
  };
}

export function getLibraryTree(
  tree: CollectionTreeItem[],
): CollectionTreeItem[] {
  const libraryCollection = tree.find(isLibraryCollection);
  if (!libraryCollection) {
    return [];
  }

  return [
    getLibrarySectionTree(libraryCollection, tree, "library-data", t`Data`),
    getLibrarySectionTree(
      libraryCollection,
      tree,
      "library-metrics",
      t`Metrics`,
    ),
    getLibrarySectionTree(
      libraryCollection,
      tree,
      "library-dashboards",
      t`Dashboards`,
    ),
  ].filter((sectionTree) => sectionTree != null);
}

export function getNavbarTabs({
  hasGettingStarted,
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
