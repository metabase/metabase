import { c, t } from "ttag";

import type { CollectionTreeItem } from "metabase/common/collections/utils";
import {
  buildCollectionTree,
  coerceCollectionId,
  currentUserPersonalCollections,
  getCollectionIcon,
  isExamplesCollection,
  isLibraryCollection,
  nonPersonalOrArchivedCollection,
} from "metabase/common/collections/utils";
import {
  isCollectionPath,
  isDashboardPath,
  isMetricPath,
  isModelPath,
  isQuestionPath,
} from "metabase/nav/utils";
import type { StoreDashboard } from "metabase/redux/store";
import * as Urls from "metabase/urls";
import type Question from "metabase-lib/v1/Question";
import type { Collection, CollectionType, User } from "metabase-types/api";

import { DEFAULT_NAVBAR_TAB_ID } from "./constants";
import type {
  DataLinks,
  NavbarTab,
  NavbarTabId,
  NavbarTabVisibility,
  SelectedItems,
} from "./types";

type NavbarParams = {
  slug?: string;
  cardId?: string;
};

type GetSelectedItemsOpts = {
  pathname: string;
  params: NavbarParams;
  question?: Question;
  dashboard?: StoreDashboard;
  collection?: Collection;
};

function isTrashPath(pathname: string): boolean {
  return pathname.startsWith("/trash");
}

function isUsersCollectionPath(pathname: string): boolean {
  return pathname.startsWith("/collection/users");
}

function isInTrash({
  pathname,
  collection,
  question,
  dashboard,
}: GetSelectedItemsOpts): boolean {
  return (
    isTrashPath(pathname) ||
    collection?.archived ||
    question?.isArchived() ||
    dashboard?.archived ||
    false
  );
}

function isCardPath(pathname: string): boolean {
  return (
    isQuestionPath(pathname) || isModelPath(pathname) || isMetricPath(pathname)
  );
}

export function getSelectedCardId(
  pathname: string,
  params: NavbarParams,
): number | undefined {
  if (!isCardPath(pathname)) {
    return undefined;
  }
  return Urls.extractEntityId(
    isMetricPath(pathname) ? params.cardId : params.slug,
  );
}

export function getSelectedCollectionId(
  pathname: string,
  params: NavbarParams,
): number | undefined {
  return isCollectionPath(pathname)
    ? Urls.extractEntityId(params.slug)
    : undefined;
}

export function getSelectedItems(opts: GetSelectedItemsOpts): SelectedItems {
  const { pathname, params, question, dashboard } = opts;

  if (isInTrash(opts)) {
    return { collection: { id: "trash", type: "collection" } };
  }
  if (isCollectionPath(pathname)) {
    return {
      collection: {
        id: isUsersCollectionPath(pathname)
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
        id: coerceCollectionId(dashboard.collection_id),
        type: "collection",
      },
    };
  }
  if (isCardPath(pathname) && question) {
    return {
      card: { id: question.id(), type: "card" },
      collection: {
        id: coerceCollectionId(question.collectionId()),
        type: "collection",
      },
    };
  }
  return { nonEntity: { url: pathname, type: "non-entity" } };
}

type GetNavbarCollectionTreeOpts = {
  collections: Collection[];
  rootCollection: Collection | undefined;
  currentUser: User;
  isTenantUser: boolean;
};

export function getNavbarCollectionTree({
  collections,
  rootCollection,
  currentUser,
  isTenantUser,
}: GetNavbarCollectionTreeOpts): CollectionTreeItem[] {
  const tree = buildCollectionTree(
    [
      ...currentUserPersonalCollections(collections, currentUser.id),
      ...collections.filter(nonPersonalOrArchivedCollection),
    ],
    { isTenantUser },
  );

  if (!rootCollection) {
    return tree;
  }

  const rootTreeItem: CollectionTreeItem = {
    ...rootCollection,
    icon: getCollectionIcon(rootCollection, { isTenantUser }),
    children: [],
  };
  return [rootTreeItem, ...tree];
}

export function getExamplesCollection(
  tree: CollectionTreeItem[],
): CollectionTreeItem | undefined {
  return tree.find(isExamplesCollection);
}

export function getRegularCollections(
  tree: CollectionTreeItem[],
): CollectionTreeItem[] {
  return tree.filter(
    (collection) =>
      !isExamplesCollection(collection) && !isLibraryCollection(collection),
  );
}

export function getTrashTreeItem(
  trashCollection: Collection,
  isTenantUser: boolean,
): CollectionTreeItem {
  return {
    ...trashCollection,
    id: "trash",
    icon: getCollectionIcon(trashCollection, { isTenantUser }),
    children: [],
  };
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

export function hasAnyDataLink({
  hasDatabasesLink,
  hasModelsLink,
  hasMetricsLink,
}: DataLinks): boolean {
  return hasDatabasesLink || hasModelsLink || hasMetricsLink;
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

export function getSelectedNavbarTabId(
  tabs: NavbarTab[],
  storedTabId: string | null | undefined,
): NavbarTabId {
  return (
    tabs.find((tab) => tab.id === storedTabId)?.id ?? DEFAULT_NAVBAR_TAB_ID
  );
}

export function isCollectionsTab(tabId: NavbarTabId): boolean {
  return tabId === "collections" || tabId === "external-collections";
}

export function getNavbarTabElementId(tabId: NavbarTabId): string {
  return `main-navbar-tab-${tabId}`;
}
