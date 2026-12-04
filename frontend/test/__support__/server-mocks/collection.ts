import fetchMock from "fetch-mock";

import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type {
  Collection,
  CollectionId,
  CollectionItem,
  CollectionNamespace,
  Dashboard,
  DashboardQuestionCandidate,
} from "metabase-types/api";
import { createMockCollection } from "metabase-types/api/mocks";

import { PERMISSION_ERROR } from "./constants";
import type { MockResponse } from "./types";

const mockTrashCollection = createMockCollection({
  id: 20000000,
  name: "Trash",
});

export interface CollectionEndpoints {
  collections: Collection[];
  rootCollection?: Collection;
  trashCollection?: Collection;
  currentUserId?: number;
  /** Collections only returned by `GET /api/collection/tree`, such as tenant namespaces. */
  treeOnlyCollections?: Collection[];
}

export function setupCollectionsEndpoints({
  collections,
  rootCollection = createMockCollection(ROOT_COLLECTION),
  trashCollection = mockTrashCollection,
  currentUserId,
  treeOnlyCollections = [],
}: CollectionEndpoints) {
  fetchMock.get("path:/api/collection/root", rootCollection, {
    name: "collection-root",
  });
  fetchMock.get(`path:/api/collection/trash`, trashCollection, {
    name: "collection-trash",
  });
  fetchMock.get(`path:/api/collection/${trashCollection.id}`, trashCollection, {
    name: `collection-${trashCollection.id}`,
  });
  fetchMock.get(
    "path:/api/collection",
    (call) => {
      const url = new URL(call.url);

      const excludeOtherUserCollections =
        url.searchParams.get("exclude-other-user-collections") === "true";

      return collections.filter((collection) => {
        // Filter out other users' personal collections if requested
        // But keep the current user's personal collection
        if (
          excludeOtherUserCollections &&
          typeof collection.personal_owner_id === "number" &&
          collection.personal_owner_id !== currentUserId
        ) {
          return false;
        }

        return true;
      });
    },
    {
      name: "collection-list",
    },
  );

  fetchMock.get(
    "path:/api/collection/tree",
    (call) => {
      const url = new URL(call.url);
      const excludeArchived =
        url.searchParams.get("exclude-archived") === "true";

      const excludeOtherUserCollections =
        url.searchParams.get("exclude-other-user-collections") === "true";

      // Support both singular "namespace" and plural "namespaces" params
      const namespace = url.searchParams.get("namespace");
      const namespaces = url.searchParams.getAll("namespaces");
      const requestedNamespaces =
        namespaces.length > 0 ? namespaces : namespace ? [namespace] : null;

      return [...collections, ...treeOnlyCollections].filter((collection) => {
        // Filter out other users' personal collections if requested
        // But keep the current user's personal collection
        if (
          excludeOtherUserCollections &&
          typeof collection.personal_owner_id === "number" &&
          collection.personal_owner_id !== currentUserId
        ) {
          return false;
        }

        // Filter out archived collections, and the trash, if requested
        if (
          excludeArchived &&
          (collection.archived || collection.type === "trash")
        ) {
          return false;
        }

        // Filter by namespace(s) if specified
        if (requestedNamespaces) {
          const collectionNamespace = collection.namespace ?? "";
          if (!requestedNamespaces.includes(collectionNamespace)) {
            return false;
          }
        } else {
          // By default, exclude tenant collections unless explicitly requested via namespace
          const isTenantCollection =
            collection.namespace === "shared-tenant-collection";
          if (isTenantCollection) {
            return false;
          }
        }

        return true;
      });
    },
    { name: "collection-tree" },
  );
}

function matchesPinnedState(item: CollectionItem, pinnedState: string | null) {
  if (pinnedState === "is_pinned") {
    return item.collection_position != null;
  }
  if (pinnedState === "is_not_pinned") {
    return item.collection_position == null;
  }
  return true;
}

function handleCollectionItemsResponse({
  call,
  collectionItems: unarchivedItems,
  archivedItems = [],
  modelsParam,
}: {
  call: { url: string };
  collectionItems: CollectionItem[];
  archivedItems?: CollectionItem[];
  modelsParam?: string[];
}) {
  const url = new URL(call.url);
  // As in the API, archived items are only listed when they are requested.
  const collectionItems =
    url.searchParams.get("archived") === "true"
      ? [...unarchivedItems, ...archivedItems]
      : unarchivedItems;
  const models = modelsParam ?? url.searchParams.getAll("models");
  const pinnedState = url.searchParams.get("pinned-state");

  // As in the API, requesting no models at all returns every item.
  const matchedItems: CollectionItem[] = models.includes("no_models")
    ? []
    : collectionItems
        .filter(({ model }) => models.length === 0 || models.includes(model))
        .filter((item) => matchesPinnedState(item, pinnedState));

  const q = url.searchParams.get("q")?.toLowerCase().trim();
  const searchedItems = q
    ? matchedItems.filter(({ name }) => name.toLowerCase().includes(q))
    : matchedItems;

  // As in the API, `limit=0` is a count-only request: no rows, just `total`.
  const limitParam = url.searchParams.get("limit");
  const limit = limitParam === null ? searchedItems.length : Number(limitParam);
  const offset = Number(url.searchParams.get("offset")) || 0;

  return {
    data: searchedItems.slice(offset, offset + limit),
    total: searchedItems.length,
    models,
    limit,
    offset,
  };
}

// Mirrors GET /api/collection/:id/items/metadata: available models and the item
// count for the requested models, independent of any search filter.
function collectionItemsMetadata(
  call: { url: string },
  collectionItems: CollectionItem[],
) {
  const models = new URL(call.url).searchParams.getAll("models");
  const requestedItems =
    models.length === 0
      ? collectionItems
      : collectionItems.filter((item) => models.includes(item.model));

  return {
    available_models: Array.from(
      new Set(requestedItems.map((item) => item.model)),
    ),
    total_items: requestedItems.length,
  };
}

export function setupCollectionItemsEndpoint({
  collection,
  collectionItems = [],
  archivedItems,
  models: modelsParam,
}: {
  collection: Pick<Collection, "id">;
  collectionItems: CollectionItem[];
  /** Items that are only listed when the request asks for `archived=true`. */
  archivedItems?: CollectionItem[];
  models?: string[];
}) {
  const itemsName = `collection-${collection.id}-items`;
  const metadataName = `collection-${collection.id}-items-metadata`;
  fetchMock.removeRoutes({
    names: [itemsName, metadataName],
    includeFallback: false,
  });
  fetchMock.get(
    `path:/api/collection/${collection.id}/items`,
    (call) => {
      return handleCollectionItemsResponse({
        call,
        collectionItems,
        archivedItems,
        modelsParam,
      });
    },
    { name: itemsName },
  );
  fetchMock.get(
    `path:/api/collection/${collection.id}/items/metadata`,
    (call) => collectionItemsMetadata(call, collectionItems),
    { name: metadataName },
  );
}

export function setupTenantCollectionItemsEndpoint({
  collection,
  collectionItems = [],
  models: modelsParam,
}: {
  collection: Pick<Collection, "id">;
  collectionItems: CollectionItem[];
  models?: string[];
}) {
  fetchMock.get(
    `path:/api/collection/${collection.id}/items`,
    (call: { url: string }) => {
      // Check if this is a tenant collection request
      if (call.url.includes("namespace=shared-tenant-collection")) {
        return handleCollectionItemsResponse({
          call,
          collectionItems,
          modelsParam,
        });
      }

      throw new Error("MOCK_SKIP");
    },
    {
      name: `tenant-collection-${collection.id}-items`,
    },
  );
}

export function setupRootCollectionItemsEndpoint({
  rootCollectionItems,
  archivedRootItems = [],
  tenantRootItems = [],
}: {
  rootCollectionItems: CollectionItem[];
  /** Items, like the trash, that are only listed with `archived=true`. */
  archivedRootItems?: CollectionItem[];
  tenantRootItems?: CollectionItem[];
}) {
  fetchMock.get(
    `path:/api/collection/root/items`,
    (call: { url: string }) => {
      const url = new URL(call.url);
      const models = url.searchParams.getAll("models");

      // Check if it's a tenant request
      if (call.url.includes("namespace=shared-tenant-collection")) {
        return {
          data: tenantRootItems,
          total: tenantRootItems.length,
          models,
          limit: null,
          offset: null,
        };
      }

      const items =
        url.searchParams.get("archived") === "true"
          ? [...rootCollectionItems, ...archivedRootItems]
          : rootCollectionItems;

      return {
        data: items,
        total: items.length,
        models,
        limit: null,
        offset: null,
      };
    },
    { name: "root-collection-items" },
  );
}

/**
 * Serves the root collection of each namespace. `GET /api/collection/root`
 * returns `rootCollection` with the requested `namespace`.
 * `GET /api/collection/root/items` returns `rootCollectionItems` without a
 * `namespace`, the items in `namespaceRootItems` for a listed namespace, and no
 * items for other namespaces.
 *
 * Register it before `setupCollectionsEndpoints` and
 * `setupCollectionByIdEndpoint`: fetch-mock answers with the first route that
 * matches.
 */
export function setupNamespacedRootCollectionEndpoints({
  rootCollection,
  rootCollectionItems,
  namespaceRootItems = {},
  delay,
}: {
  rootCollection: Collection;
  rootCollectionItems: CollectionItem[];
  namespaceRootItems?: Partial<
    Record<NonNullable<CollectionNamespace>, CollectionItem[]>
  >;
  delay?: number;
}) {
  const getNamespace = (url: string) =>
    new URL(url).searchParams.get("namespace");
  const itemsByNamespace = new Map<string, CollectionItem[]>(
    Object.entries(namespaceRootItems),
  );

  fetchMock.get(
    "path:/api/collection/root",
    (call) => ({ ...rootCollection, namespace: getNamespace(call.url) }),
    { name: "namespaced-collection-root", delay },
  );
  fetchMock.get(
    "path:/api/collection/root/items",
    (call) => {
      const namespace = getNamespace(call.url);
      const items =
        namespace == null
          ? rootCollectionItems
          : (itemsByNamespace.get(namespace) ?? []);
      return {
        data: items,
        total: items.length,
        models: [],
        limit: null,
        offset: null,
      };
    },
    { name: "namespaced-root-collection-items", delay },
  );
}

export function setupDashboardItemsEndpoint({
  dashboard,
  dashboardItems,
  models: modelsParam,
}: {
  dashboard: Dashboard;
  dashboardItems: CollectionItem[];
  models?: string[];
}) {
  fetchMock.get(`path:/api/dashboard/${dashboard.id}/items`, (call) => {
    const url = new URL(call.url);
    const models = modelsParam ?? url.searchParams.getAll("models") ?? ["card"];
    const limit =
      Number(url.searchParams.get("limit")) || dashboardItems.length;
    const offset = Number(url.searchParams.get("offset")) || 0;

    return {
      data: dashboardItems.slice(offset, offset + limit),
      total: dashboardItems.length,
      models,
      limit,
      offset,
    };
  });
}

export function setupCollectionsWithError({
  error,
  status = 500,
}: {
  error: string;
  status?: number;
}) {
  fetchMock.get("path:/api/collection", {
    body: error,
    status,
  });
}

export function setupUnauthorizedCollectionsEndpoints(
  collections: Collection[],
) {
  collections.forEach(setupUnauthorizedCollectionEndpoints);
}

export function setupUnauthorizedCollectionEndpoints(collection: Collection) {
  fetchMock.get(`path:/api/collection/${collection.id}`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
  fetchMock.get(`path:/api/collection/${collection.id}/items`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
}

export function setupCollectionByIdEndpoint({
  collections,
  error,
}: {
  collections: Collection[];
  error?: string;
}) {
  if (error) {
    setupCollectionWithErrorById({ error });
    return;
  }
  // https://regexr.com/8jbva
  const collectionPathRegex =
    /api\/collection\/(\d+|root)(\?namespace=[\w\-]+)*$/;
  fetchMock.get(collectionPathRegex, (call) => {
    const urlString = call.url;
    const collectionIdParam = collectionPathRegex.exec(urlString)?.[1];
    const collectionId =
      collectionIdParam === "root" ? "root" : Number(collectionIdParam);

    const collection = collections.find(
      (collection) => collection.id === collectionId,
    );

    return collection || { status: 404, body: "Collection not found" };
  });
}

function setupCollectionWithErrorById({
  error,
  status = 500,
}: {
  error: string;
  status?: number;
}) {
  fetchMock.get(/api\/collection\/\d+|root$/, {
    body: error,
    status,
  });
}

export function setupDashboardCollectionItemsEndpoint(dashboards: Dashboard[]) {
  fetchMock.get(/api\/collection\/(\d+|root)\/items/, (call) => {
    const urlString = call.url;
    const parts = urlString.split("/");
    const collectionIdParam = parts[parts.indexOf("collection") + 1];
    const collectionId =
      collectionIdParam !== "root" ? Number(collectionIdParam) : null;

    const dashboardsOfCollection = dashboards.filter(
      (dashboard) => dashboard.collection_id === collectionId,
    );

    return {
      total: dashboardsOfCollection.length,
      data: dashboardsOfCollection,
    };
  });
}

export function setupDashboardQuestionCandidatesEndpoint(
  dashboardQuestionCandidates: DashboardQuestionCandidate[],
) {
  fetchMock.get("express:/api/collection/:id/dashboard-question-candidates", {
    total: dashboardQuestionCandidates.length,
    data: dashboardQuestionCandidates,
  });
}

/**
 * Mocks the stale item count request (`GET /api/ee/stale/:id?limit=0`). When
 * `collectionId` or `beforeDate` is given, a request for another collection or
 * cutoff date gets a total of 0.
 */
export function setupStaleItemsEndpoint(
  total: number,
  {
    collectionId,
    beforeDate,
  }: { collectionId?: CollectionId; beforeDate?: string } = {},
) {
  fetchMock.get(
    "express:/api/ee/stale/:id",
    ({ url, expressParams }) => {
      const params = new URL(url).searchParams;
      const isMatch =
        (collectionId === undefined ||
          expressParams?.id === String(collectionId)) &&
        (beforeDate === undefined ||
          params.get("before_date") === beforeDate) &&
        params.get("limit") === "0";
      return { data: [], total: isMatch ? total : 0, limit: 0, offset: 0 };
    },
    { name: "stale-items" },
  );
}

export function setupCreateCollectionEndpoint(
  collection: MockResponse<Collection> = createMockCollection(),
) {
  fetchMock.post("path:/api/collection", collection, {
    name: "create-collection",
  });
}

export function setupUpdateCollectionEndpoint(
  collection: Collection,
  response: Collection | Promise<Collection> = collection,
) {
  fetchMock.put(`path:/api/collection/${collection.id}`, response, {
    name: `update-collection-${collection.id}`,
  });
}

export function setupUpdateCollectionEndpointWithError(
  collectionId: CollectionId,
) {
  fetchMock.put(`path:/api/collection/${collectionId}`, 500, {
    name: `update-collection-${collectionId}`,
  });
}

export function setupDeleteCollectionEndpoint(collectionId: number) {
  fetchMock.delete(
    `path:/api/collection/${collectionId}`,
    { success: true },
    {
      name: `delete-collection-${collectionId}`,
    },
  );
}

export function setupGetCollectionEndpoint(collection: Collection) {
  fetchMock.get(`path:/api/collection/${collection.id}`, collection, {
    name: `get-collection-${collection.id}`,
  });
}

/**
 * Setup a simple collection tree endpoint that returns collections without filtering.
 * Use this when you need to test components that use useListCollectionsTreeQuery
 * without the complexity of namespace filtering.
 */
export function setupCollectionTreeEndpoint(
  collections: Collection[],
  {
    namespace,
    delay,
  }: {
    /** When set, other namespaces get an empty tree. */
    namespace?: NonNullable<CollectionNamespace>;
    delay?: number;
  } = {},
) {
  fetchMock.removeRoute("collection-tree-simple");
  fetchMock.get(
    "path:/api/collection/tree",
    (call) => {
      const requestedNamespace = new URL(call.url).searchParams.get(
        "namespace",
      );
      return namespace == null || requestedNamespace === namespace
        ? collections
        : [];
    },
    { name: "collection-tree-simple", delay },
  );
}
