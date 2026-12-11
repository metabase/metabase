import fetchMock from "fetch-mock";

import type { CollectionItem, SearchResult } from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
} from "metabase-types/api/mocks";

interface SetupLibraryEndpointsOpts {
  hasLibrary?: boolean;
  library?: Partial<CollectionItem>;
}

function createLibraryItem(library?: Partial<CollectionItem>) {
  return createMockCollectionItem({
    id: 6464,
    name: "Library",
    type: "library",
    model: "collection",
    location: "/",
    here: ["collection"],
    below: ["dataset", "metric"],
    ...library,
  });
}

export const setupLibraryEndpoints = ({
  hasLibrary = false,
  library,
}: SetupLibraryEndpointsOpts = {}) => {
  if (hasLibrary) {
    fetchMock.get("path:/api/ee/library", createLibraryItem(library));
  } else {
    // yep, a 200 with a not found message
    fetchMock.get("path:/api/ee/library", {
      message: "not found",
    });
  }
};

/**
 * Answers searches scoped to the Library from `setupLibraryEndpoints`, with the
 * results of the requested models. Set it up before `setupSearchEndpoints`,
 * which answers every other search.
 */
export function setupLibrarySearchEndpoint(searchResults: SearchResult[]) {
  fetchMock.get({
    url: "path:/api/search",
    query: { collection: 6464 },
    response: (call) => {
      const url = new URL(call.url);
      const models = url.searchParams.getAll("models");
      const databaseId = url.searchParams.get("table_db_id");
      const data = searchResults.filter(
        (result) =>
          models.includes(result.model) &&
          (databaseId == null || result.database_id === Number(databaseId)),
      );
      return { data, total: data.length, models };
    },
  });
}

/**
 * Serves the Library from `setupLibraryEndpoints` from a store that the POST
 * handler changes: after a POST creates the Library, GET returns it.
 *
 * Register it before `setupLibraryEndpoints`: fetch-mock answers with the
 * first route that matches.
 */
export function setupLibraryStoreEndpoints({
  hasLibrary = false,
  library,
}: SetupLibraryEndpointsOpts = {}) {
  const libraryItem = createLibraryItem(library);
  let isLibraryCreated = hasLibrary;

  fetchMock.get(
    "path:/api/ee/library",
    () => (isLibraryCreated ? libraryItem : { message: "not found" }),
    { name: "library-store" },
  );
  fetchMock.post(
    "path:/api/ee/library",
    () => {
      isLibraryCreated = true;
      return createMockCollection({
        id: libraryItem.id,
        name: libraryItem.name,
      });
    },
    { name: "library-store-create" },
  );
}

export function setupCreateLibraryEndpoint(
  collection = createMockCollection(),
) {
  fetchMock.post("path:/api/ee/library", collection);
}

export function setupCreateLibraryEndpointError() {
  fetchMock.post("path:/api/ee/library", { status: 500 });
}
