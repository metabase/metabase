import fetchMock from "fetch-mock";
import { match } from "ts-pattern";
import _ from "underscore";

import type { EmbeddingDataPicker } from "metabase/redux/store/embedding-data-picker";
import type { CollectionItem, SearchResult } from "metabase-types/api";

export function setupSearchEndpoints(
  items: (CollectionItem | SearchResult)[],
  delay?: number,
  {
    nativeQueryContents,
    filterByScope = false,
    curatedIds,
  }: {
    nativeQueryContents?: ReadonlyMap<SearchResult["id"], string>;
    curatedIds?: ReadonlySet<SearchResult["id"]>;
    /**
     * Filter on the `collection` and `include_dashboard_questions` params:
     * a scoped search returns the scoped collection and the items in it or in
     * its descendants (read from the result collection's `effective_ancestors`
     * or `location`), and dashboard questions only on request. It does not
     * check permissions.
     */
    filterByScope?: boolean;
  } = {},
) {
  const name = "search";
  fetchMock.removeRoute(name);
  fetchMock.get(
    "path:/api/search",
    (call) => {
      const url = new URL(call.url);
      const models = url.searchParams.getAll("models");
      const limit = Number(url.searchParams.get("limit")) || 50;
      const offset = Number(url.searchParams.get("offset"));
      const table_db_id = url.searchParams.get("table_db_id") || null;
      // the backend trims `q` (metabase.search.api)
      const queryText = url.searchParams.get("q")?.trim().toLowerCase();
      const searchNativeQuery =
        url.searchParams.get("search_native_query") === "true";

      let matchedItems = items.filter(
        ({ id, name }) =>
          !queryText ||
          name.toLowerCase().includes(queryText) ||
          (searchNativeQuery &&
            nativeQueryContents?.get(id)?.toLowerCase().includes(queryText)),
      );

      if (filterByScope) {
        const collectionId = url.searchParams.get("collection");
        const includeDashboardQuestions =
          url.searchParams.get("include_dashboard_questions") === "true";
        matchedItems = matchedItems.filter(
          (item) =>
            (collectionId == null || isInCollection(item, collectionId)) &&
            (includeDashboardQuestions ||
              !("dashboard" in item) ||
              item.dashboard == null),
        );
      }

      if (curatedIds && url.searchParams.get("curated") === "true") {
        matchedItems = matchedItems.filter(({ id }) => curatedIds.has(id));
      }

      const availableModels = [
        ...new Set(matchedItems.map(({ model }) => model)),
      ];

      const isTypeFilter = url.searchParams.get("context") === "type-filter";
      if (!isTypeFilter) {
        matchedItems = matchedItems.filter(
          ({ model }) => !models.length || models.includes(model),
        );
      }
      const includeModelCounts =
        isTypeFilter || url.searchParams.get("include_model_counts") === "true";
      const modelCounts = _.countBy(matchedItems, "model");
      return {
        data: isTypeFilter ? [] : matchedItems.slice(offset, offset + limit),
        total: matchedItems.length,
        models,
        ...((isTypeFilter ||
          url.searchParams.get("calculate_available_models") === "true") && {
          available_models: availableModels,
        }),
        ...(includeModelCounts && { model_counts: modelCounts }),
        limit,
        offset,
        table_db_id,
      };
    },
    { name, delay },
  );
}

function isInCollection(
  item: CollectionItem | SearchResult,
  collectionId: string,
) {
  if (item.model === "collection" && String(item.id) === collectionId) {
    return true;
  }
  const collection = item.collection;
  if (!collection) {
    return false;
  }
  const location =
    "location" in collection && typeof collection.location === "string"
      ? collection.location
      : "";
  return (
    String(collection.id) === collectionId ||
    ("effective_ancestors" in collection &&
      Array.isArray(collection.effective_ancestors) &&
      collection.effective_ancestors.some(
        (ancestor) => String(ancestor.id) === collectionId,
      )) ||
    location.split("/").includes(collectionId)
  );
}

export function setupSearchErrorEndpoint({
  status = 400,
  message,
}: {
  status?: number;
  /** The plain-text body the API sends for an error with a message. */
  message?: string;
} = {}) {
  const name = "search";
  fetchMock.removeRoute(name);
  fetchMock.get(
    "path:/api/search",
    message === undefined ? { status } : { status, body: message },
    { name },
  );
}

export function setupEmbeddingDataPickerDecisionEndpoints(
  dataPicker: EmbeddingDataPicker,
) {
  const mockEntityCount = match(dataPicker)
    .with("flat", () => 10)
    .with("staged", () => 100)
    .exhaustive();

  fetchMock.get({
    name: "entity-count",
    url: "path:/api/search",
    query: {
      models: ["dataset", "table", "metric"],
      limit: 0,
    },
    response: {
      total: mockEntityCount,
    },
  });
}
