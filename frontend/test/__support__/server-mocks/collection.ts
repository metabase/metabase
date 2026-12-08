import fetchMock from "fetch-mock";

import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type { StaleCollectionItem } from "metabase-enterprise/collection-cleanup/types";
import type {
  Collection,
  CollectionId,
  CollectionItem,
  CollectionNamespace,
  CollectionType,
  Dashboard,
  DashboardQuestionCandidate,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockCollectionItem,
  createMockDashboard,
} from "metabase-types/api/mocks";

import { PERMISSION_ERROR } from "./constants";
import type { MockResponse } from "./types";
import { parseObjectRequestBody } from "./util";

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
      const authorityLevel = url.searchParams.get("authority-level");
      const namespace = url.searchParams.get("namespace");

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

        if (
          authorityLevel != null &&
          collection.authority_level !== authorityLevel
        ) {
          return false;
        }

        if ((collection.namespace ?? null) !== namespace) {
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

/**
 * Serves `GET /api/collection/:id/items` and its `metadata` for every
 * collection, from the items that `getItems` returns for the collection when
 * the request arrives. Thus a write that moves an item shows in the next
 * request. It filters and paginates the items like
 * `setupCollectionItemsEndpoint`.
 */
export function setupCollectionItemsByIdEndpoints(
  getItems: (
    collectionId: CollectionId,
    searchParams: URLSearchParams,
  ) => CollectionItem[],
) {
  const getCollectionId = (id: string | undefined): CollectionId =>
    id === "root" ? "root" : Number(id);
  fetchMock.get("express:/api/collection/:id/items", (call) =>
    handleCollectionItemsResponse({
      call,
      collectionItems: getItems(
        getCollectionId(call.expressParams?.id),
        new URL(call.url).searchParams,
      ),
    }),
  );
  fetchMock.get("express:/api/collection/:id/items/metadata", (call) =>
    collectionItemsMetadata(
      call,
      getItems(
        getCollectionId(call.expressParams?.id),
        new URL(call.url).searchParams,
      ),
    ),
  );
}

function flattenCollectionTree(collections: Collection[]): Collection[] {
  return collections.flatMap((collection) => [
    collection,
    ...flattenCollectionTree(collection.children ?? []),
  ]);
}

function getParentCollectionId({
  location,
  effective_location,
}: Collection): CollectionId {
  const parentId = (effective_location ?? location ?? "/")
    .split("/")
    .filter(Boolean)
    .at(-1);
  return parentId != null ? Number(parentId) : "root";
}

function createChildCollectionItem(
  collection: Collection,
  hasChildCollections: boolean,
): CollectionItem {
  return createMockCollectionItem({
    id: Number(collection.id),
    name: collection.name,
    model: "collection",
    type: collection.type,
    location: collection.location,
    effective_location: collection.effective_location,
    archived: collection.archived,
    authority_level: collection.authority_level,
    personal_owner_id: collection.personal_owner_id,
    is_remote_synced: collection.is_remote_synced,
    is_library_root: collection.is_library_root,
    is_sample: collection.is_sample,
    can_write: collection.can_write,
    here: [
      ...(collection.here ?? []).filter((model) => model !== "collection"),
      ...(hasChildCollections ? ["collection" as const] : []),
    ],
    below: collection.below,
  });
}

const LIBRARY_COLLECTION_TYPES: CollectionType[] = [
  "library",
  "library-data",
  "library-metrics",
  "library-dashboards",
];

function isLibraryCollectionType(type: CollectionType | undefined): boolean {
  return type != null && LIBRARY_COLLECTION_TYPES.includes(type);
}

export function setupCollectionTreeItemsEndpoints(collections: Collection[]) {
  const allCollections = flattenCollectionTree(collections);
  const getChildCollections = (parentId: CollectionId) =>
    allCollections.filter(
      (collection) => getParentCollectionId(collection) === parentId,
    );

  setupCollectionItemsByIdEndpoints((parentId, searchParams) => {
    const includeLibrary = searchParams.get("include-library") === "true";
    return getChildCollections(parentId)
      .filter(
        (collection) =>
          includeLibrary || !isLibraryCollectionType(collection.type),
      )
      .map((collection) =>
        createChildCollectionItem(
          collection,
          getChildCollections(collection.id).length > 0,
        ),
      );
  });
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
  forbiddenNamespaces = [],
  delay,
}: {
  rootCollection: Collection;
  rootCollectionItems: CollectionItem[];
  namespaceRootItems?: Partial<
    Record<NonNullable<CollectionNamespace>, CollectionItem[]>
  >;
  forbiddenNamespaces?: NonNullable<CollectionNamespace>[];
  delay?: number;
}) {
  const getNamespace = (url: string) =>
    new URL(url).searchParams.get("namespace");
  const itemsByNamespace = new Map<string, CollectionItem[]>(
    Object.entries(namespaceRootItems),
  );

  fetchMock.get(
    "path:/api/collection/root",
    (call) => {
      const namespace = getNamespace(call.url);
      const isForbidden = forbiddenNamespaces.some(
        (forbiddenNamespace) => forbiddenNamespace === namespace,
      );
      return isForbidden
        ? { status: 403, body: PERMISSION_ERROR }
        : { ...rootCollection, namespace };
    },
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

export function setupCollectionItemsEndpointWithError({
  collectionId,
  error = "Something went wrong",
  status = 500,
}: {
  collectionId: CollectionId;
  error?: string;
  status?: number;
}) {
  fetchMock.get(`path:/api/collection/${collectionId}/items`, {
    body: error,
    status,
  });
}

export function setupUnauthorizedCollectionsEndpoints(
  collections: Collection[],
) {
  collections.forEach((collection) =>
    setupUnauthorizedCollectionEndpoints(collection),
  );
}

export function setupUnauthorizedCollectionEndpoints(
  collection: Collection,
  { canListItems = false }: { canListItems?: boolean } = {},
) {
  fetchMock.get(`path:/api/collection/${collection.id}`, {
    status: 403,
    body: PERMISSION_ERROR,
  });
  if (!canListItems) {
    fetchMock.get(`path:/api/collection/${collection.id}/items`, {
      status: 403,
      body: PERMISSION_ERROR,
    });
  }
}

/**
 * Answers `GET /api/collection/root` with `collection`. Register it before
 * `setupCollectionsEndpoints`: fetch-mock answers with the first route that
 * matches.
 */
export function setupRootCollectionEndpoint(collection: Collection) {
  fetchMock.get("path:/api/collection/root", collection, {
    name: "root-collection",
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

const STALE_ITEMS_ROUTE_NAME = "stale-items";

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
    { name: STALE_ITEMS_ROUTE_NAME },
  );
}

/**
 * Serves `GET /api/ee/stale/:id` from a store of stale items, the way the
 * backend does: it lists the unarchived items of the collection that were last
 * used before `before_date`, sorts them by `sort_column` and `sort_direction`,
 * and paginates them by `limit` and `offset`. With `is_recursive`, it also
 * lists the items whose collection `location` contains the collection. An item
 * with a `collection_id` of `null` is in the root collection.
 *
 * `PUT /api/card/:id` and `PUT /api/dashboard/:id` store the `archived` flag of
 * the request on the stored item. A request for an id that is not in the store
 * gets a 404.
 */
export function setupStaleItemsStoreEndpoints(
  initialItems: StaleCollectionItem[],
) {
  const items = initialItems.map((item) => ({ ...item }));

  fetchMock.get(
    "express:/api/ee/stale/:id",
    ({ url, expressParams }) => {
      const params = new URL(url).searchParams;
      const collectionId = expressParams?.id ?? "";
      const beforeDate = params.get("before_date") ?? "";
      const isRecursive = params.get("is_recursive") === "true";
      const limit = Number(params.get("limit") ?? 50);
      const offset = Number(params.get("offset") ?? 0);
      const sortColumn = params.get("sort_column") ?? "name";
      const sortDirection = params.get("sort_direction") ?? "asc";

      const isInCollection = (item: StaleCollectionItem) =>
        String(item.collection_id ?? "root") === collectionId ||
        (isRecursive &&
          (collectionId === "root" ||
            (item.collection?.location ?? "").includes(`/${collectionId}/`)));
      const compareItems = (a: StaleCollectionItem, b: StaleCollectionItem) => {
        const order =
          sortColumn === "last_used_at"
            ? a.last_used_at.localeCompare(b.last_used_at)
            : a.name.localeCompare(b.name);
        return sortDirection === "desc" ? -order : order;
      };
      const matchingItems = items
        .filter((item) => !item.archived)
        .filter(isInCollection)
        .filter((item) => item.last_used_at < beforeDate)
        .sort(compareItems);

      return {
        data: matchingItems.slice(offset, offset + limit),
        total: matchingItems.length,
        limit,
        offset,
      };
    },
    { name: STALE_ITEMS_ROUTE_NAME },
  );

  const archiveItem = ({
    id,
    models,
    body,
  }: {
    id: number;
    models: CollectionItem["model"][];
    body: Record<string, unknown>;
  }) => {
    const item = items.find(
      (item) => item.id === id && models.includes(item.model),
    );
    if (item == null) {
      return undefined;
    }
    item.archived = body.archived === true;
    return item.archived;
  };

  fetchMock.put("express:/api/card/:id", (call) => {
    const id = Number(call.expressParams?.id);
    const archived = archiveItem({
      id,
      models: ["card", "dataset", "metric"],
      body: parseObjectRequestBody(call),
    });
    return archived == null ? 404 : createMockCard({ id, archived });
  });
  fetchMock.put("express:/api/dashboard/:id", (call) => {
    const id = Number(call.expressParams?.id);
    const archived = archiveItem({
      id,
      models: ["dashboard"],
      body: parseObjectRequestBody(call),
    });
    return archived == null ? 404 : createMockDashboard({ id, archived });
  });

  return {
    /** The items as the store keeps them now. */
    getItems: () => items.map((item) => ({ ...item })),
    /** The URL of the last request for stale items. */
    getLastRequestUrl: () => {
      const call = fetchMock.callHistory.lastCall(STALE_ITEMS_ROUTE_NAME);
      return call == null ? undefined : new URL(call.url);
    },
  };
}

/**
 * Replaces the route of `setupStaleItemsStoreEndpoints` or
 * `setupStaleItemsEndpoint` with one that answers with `status`.
 */
export function setupStaleItemsEndpointWithError(status = 500) {
  fetchMock.removeRoute(STALE_ITEMS_ROUTE_NAME);
  fetchMock.get("express:/api/ee/stale/:id", status, {
    name: STALE_ITEMS_ROUTE_NAME,
  });
}

export function setupCreateCollectionEndpoint(
  collection: MockResponse<Collection> = createMockCollection(),
) {
  fetchMock.post("path:/api/collection", collection, {
    name: "create-collection",
  });
}

/**
 * Answers `PUT /api/collection/:id` with `response`. A function builds the
 * answer for each request, and a number answers with that status.
 */
export function setupUpdateCollectionEndpoint(
  collection: Collection,
  response:
    | MockResponse<Collection | number>
    | Promise<Collection> = collection,
) {
  fetchMock.put(`path:/api/collection/${collection.id}`, response, {
    name: `update-collection-${collection.id}`,
  });
}

export function setupCreateCollectionEndpointWithError({
  error = "Something went wrong",
  status = 500,
}: {
  error?: string;
  status?: number;
} = {}) {
  fetchMock.post(
    "path:/api/collection",
    { body: error, status },
    { name: "create-collection" },
  );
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
