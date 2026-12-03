import { useEffect } from "react";
import _ from "underscore";

import {
  useGetActionQuery,
  useGetCardQuery,
  useGetCollectionQuery,
  useGetDocumentQuery,
  useGetMeasureQuery,
  useGetSegmentQuery,
  useGetSnippetQuery,
  useGetTimelineEventQuery,
  useGetTimelineQuery,
  useGetTransformQuery,
  useLazyGetDashboardQuery,
} from "metabase/api";
import { setPrefetchedDashboard } from "metabase/dashboard/actions/core";
import { PLUGIN_DATA_TESTING } from "metabase/plugins";
import type { RouteObject } from "metabase/router";
import * as Urls from "metabase/urls";
import { parseHashOptions, stringifyHashOptions } from "metabase/utils/browser";
import type { CardType, Dashboard } from "metabase-types/api";
import {
  type BaseEntityId,
  isBaseEntityID,
} from "metabase-types/api/entity-id";

import {
  type EntityQueryResult,
  type SearchAndHash,
  createEntityRedirect,
} from "./EntityRedirect";

/**
 * Swaps the tab and dashcard entity IDs in a dashboard address for their numeric IDs.
 * Returns undefined when the address names a tab the dashboard does not have.
 * A dashcard the dashboard does not have is dropped from the hash, since it only says where to scroll.
 */
function getDashboardSearchAndHash(
  dashboard: Dashboard,
  { search, hash }: SearchAndHash,
): SearchAndHash | undefined {
  const searchParams = new URLSearchParams(search);
  const tabEntityId = searchParams.get("tab");
  const hashOptions = parseHashOptions(hash);
  const { scrollTo: dashcardEntityId } = hashOptions;
  let nextSearch = search;
  let nextHash = hash;

  if (isBaseEntityID(tabEntityId)) {
    const tab = dashboard.tabs?.find(
      ({ entity_id }) => entity_id === tabEntityId,
    );
    if (!tab) {
      return undefined;
    }
    searchParams.set("tab", String(tab.id));
    nextSearch = `?${searchParams.toString()}`;
  }

  if (isBaseEntityID(dashcardEntityId)) {
    const dashcard = dashboard.dashcards.find(
      ({ entity_id }) => entity_id === dashcardEntityId,
    );
    const nextHashOptions = dashcard
      ? { ...hashOptions, scrollTo: String(dashcard.id) }
      : _.omit(hashOptions, "scrollTo");
    const hashString = stringifyHashOptions(nextHashOptions);
    nextHash = hashString ? `#${hashString}` : "";
  }

  return { search: nextSearch, hash: nextHash };
}

/**
 * Loads a dashboard by its entity ID with a request of its own.
 * The dashboard page starts from this dashboard instead of requesting it, so a copy that the cache kept from an earlier visit will not do.
 */
function useRequestedDashboard(
  entityId: BaseEntityId,
): EntityQueryResult<Dashboard> {
  const [requestDashboard, { data: dashboard, error, isFetching }] =
    useLazyGetDashboardQuery();

  useEffect(() => {
    requestDashboard({ id: entityId });
  }, [entityId, requestDashboard]);

  // While a request is on its way, and after one that failed, the data is the copy that the cache kept.
  const isFresh = !isFetching && !error;

  return { data: isFresh ? dashboard : undefined, error, isFetching };
}

/** The app's `/<type>/entity/<entityId>` routes, one per kind of entity. */
export function getEntityIdRoutes(): RouteObject[] {
  // A card opens on the page for its own type, whichever of the two routes was used.
  // The sub-path belongs to the page for the route's type, so only a card of that type keeps it.
  const createCardEntityRedirect = (routeCardType: CardType) =>
    createEntityRedirect({
      useEntityQuery: (entityId) => useGetCardQuery({ id: entityId }),
      getUrl: (card) =>
        card.type === "metric" ? Urls.metric(card) : Urls.card(card),
      keepsSubPath: (card) => card.type === routeCardType,
    });

  return [
    {
      path: "question/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) => useGetCardQuery({ id: entityId }),
        // This route has always landed on the bare address, and the query builder moves a model or a metric to its own page.
        getUrl: (card) => `/question/${card.id}`,
      }),
    },
    {
      path: "model/entity/:entityId/*",
      element: createCardEntityRedirect("model"),
    },
    {
      path: "metric/entity/:entityId/*",
      element: createCardEntityRedirect("metric"),
    },
    {
      path: "dashboard/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: useRequestedDashboard,
        getUrl: (dashboard) => `/dashboard/${dashboard.id}`,
        getSearchAndHash: getDashboardSearchAndHash,
        handOver: (dashboard, dispatch) => {
          dispatch(setPrefetchedDashboard(dashboard));
        },
      }),
    },
    {
      path: "collection/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) => useGetCollectionQuery({ id: entityId }),
        getUrl: (collection) => `/collection/${collection.id}`,
      }),
    },
    {
      path: "document/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) => useGetDocumentQuery({ id: entityId }),
        getUrl: Urls.document,
      }),
    },
    {
      path: "timeline/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useGetTimelineQuery({ id: entityId, include: "events" }),
        getUrl: Urls.timelineInCollection,
      }),
    },
    {
      path: "timeline-event/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) => useGetTimelineEventQuery(entityId),
        // An event has no page of its own: it opens in its edit form when the app offers one, and in its timeline otherwise.
        getUrl: (event) => {
          const { timeline } = event;
          if (!timeline) {
            return undefined;
          }
          const canEdit = timeline.collection?.can_write && !event.archived;
          return canEdit
            ? Urls.editEventInCollection(event, timeline)
            : Urls.timelineInCollection(timeline);
        },
        // A sub-path would open another page of the timeline, such as its delete dialog.
        keepsSubPath: () => false,
      }),
    },
    {
      path: "transform/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) => useGetTransformQuery(entityId),
        getUrl: (transform) => Urls.transform(transform.id),
      }),
    },
    ...(PLUGIN_DATA_TESTING.isEnabled
      ? [
          {
            path: "transform-test/entity/:entityId/*",
            element: createEntityRedirect({
              useEntityQuery: PLUGIN_DATA_TESTING.useGetTransformTestQuery,
              getUrl: (test) => Urls.transformTest(test.transform_id, test.id),
            }),
          },
        ]
      : []),
    {
      path: "snippet/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) => useGetSnippetQuery(entityId),
        getUrl: (snippet) => Urls.dataStudioSnippet(snippet.id),
      }),
    },
    {
      path: "action/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) => useGetActionQuery({ id: entityId }),
        getUrl: (action) => Urls.dataStudioAction(action.id),
      }),
    },
    {
      path: "segment/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) => useGetSegmentQuery(entityId),
        // The address names the table, which the response includes.
        getUrl: ({ id, table }) => {
          if (!table) {
            return undefined;
          }
          return Urls.dataStudioDataModelSegment({
            databaseId: table.db_id,
            schemaName: table.schema,
            tableId: table.id,
            segmentId: id,
          });
        },
      }),
    },
    {
      path: "measure/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) => useGetMeasureQuery(entityId),
        // The address names the table, which the response includes.
        getUrl: ({ id, table }) => {
          if (!table) {
            return undefined;
          }
          return Urls.dataStudioDataModelMeasure({
            databaseId: table.db_id,
            schemaName: table.schema,
            tableId: table.id,
            measureId: id,
          });
        },
      }),
    },
  ];
}
