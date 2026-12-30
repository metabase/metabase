import { useEffect, useState } from "react";
import _ from "underscore";

import {
  useLazyGetActionQuery,
  useLazyGetCardQuery,
  useLazyGetCollectionQuery,
  useLazyGetDashboardQuery,
  useLazyGetDocumentQuery,
  useLazyGetMeasureQuery,
  useLazyGetSegmentQuery,
  useLazyGetSnippetQuery,
  useLazyGetTimelineEventQuery,
  useLazyGetTimelineQuery,
  useLazyGetTransformQuery,
} from "metabase/api";
import { isAbortError } from "metabase/api/client";
import { setPrefetchedDashboard } from "metabase/dashboard/actions/core";
import { PLUGIN_DATA_TESTING } from "metabase/plugins";
import type { RouteObject } from "metabase/router";
import * as Urls from "metabase/urls";
import { parseHashOptions, stringifyHashOptions } from "metabase/utils/browser";
import type { CardType, Dashboard } from "metabase-types/api";
import { isBaseEntityID } from "metabase-types/api/entity-id";

import {
  type EntityQueryResult,
  type SearchAndHash,
  createEntityRedirect,
} from "./EntityRedirect";

/**
 * Swaps a tab entity ID in `?tab=` and a dashcard entity ID in `#scrollTo=` for their numeric IDs.
 * Returns undefined when the tab entity ID names no tab of the dashboard.
 * Drops a dashcard entity ID that names no dashcard, since `scrollTo` only says where to scroll.
 * Numeric IDs are kept, whether or not the dashboard has them.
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

type EntityRequest = {
  abort: () => void;
};

// What a lazy query hook returns: a function that requests the entity, and the state of that request.
type LazyEntityQuery<Arg, Entity> = readonly [
  (arg: Arg) => EntityRequest,
  EntityQueryResult<Entity> & { isFetching: boolean },
  ...unknown[],
];

/**
 * Requests an entity by its entity ID, or joins a request for it already on its way, and returns nothing until that request is answered, never a copy that the cache kept from an earlier visit.
 * Aborts the request on unmount, so that a late answer does not replace a newer copy in the cache.
 */
function useRequestedEntity<Arg, Entity>(
  [requestEntity, { data, error, isFetching }]: LazyEntityQuery<Arg, Entity>,
  arg: NoInfer<Arg>,
): EntityQueryResult<Entity> {
  // Callers pass a new object at each render, and each address gets a redirect of its own, so the first argument serves the redirect's whole life.
  const [requestArg] = useState(arg);
  const [requestNumber, setRequestNumber] = useState(1);
  // Another redirect for the same entity can abort the request that this one joined; the hook then requests again.
  const isAborted = !isFetching && isAbortError(error);

  useEffect(() => {
    const request = requestEntity(requestArg);
    return () => request.abort();
  }, [requestArg, requestEntity, requestNumber]);

  useEffect(() => {
    if (isAborted) {
      setRequestNumber((number) => number + 1);
    }
  }, [isAborted]);

  if (isFetching || isAborted) {
    return {};
  }

  // After a request that failed, the data is the copy that the cache kept.
  return error ? { error } : { data };
}

/** The app's `/<type>/entity/<entityId>` routes, one per kind of entity. */
export function getEntityIdRoutes(): RouteObject[] {
  // A card opens on the page for its own type, whether the model or the metric route was used.
  // The sub-path belongs to the page for the route's type, so only a card of that type keeps it.
  const createCardEntityRedirect = (routeCardType: CardType) =>
    createEntityRedirect({
      useEntityQuery: (entityId) =>
        useRequestedEntity(useLazyGetCardQuery(), { id: entityId }),
      getUrl: (card) =>
        card.type === "metric" ? Urls.metric(card) : Urls.card(card),
      keepsSubPath: (card) => card.type === routeCardType,
    });

  return [
    {
      path: "question/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetCardQuery(), { id: entityId }),
        // This route has always landed on the bare address, and the query builder moves a model or a metric to its own page.
        getUrl: (card) => Urls.card({ ...card, type: "question" }),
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
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetDashboardQuery(), { id: entityId }),
        getUrl: (dashboard) => Urls.dashboard(dashboard),
        getSearchAndHash: getDashboardSearchAndHash,
        handOver: (dashboard, dispatch) => {
          dispatch(setPrefetchedDashboard(dashboard));
        },
      }),
    },
    {
      path: "collection/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetCollectionQuery(), { id: entityId }),
        getUrl: (collection) => Urls.collection({ ...collection, type: null }),
      }),
    },
    {
      path: "document/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetDocumentQuery(), { id: entityId }),
        getUrl: Urls.document,
      }),
    },
    {
      path: "timeline/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetTimelineQuery(), {
            id: entityId,
            include: "events",
          }),
        getUrl: Urls.timelineInCollection,
      }),
    },
    {
      path: "timeline-event/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetTimelineEventQuery(), entityId),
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
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetTransformQuery(), entityId),
        getUrl: (transform) => Urls.transform(transform),
      }),
    },
    ...(PLUGIN_DATA_TESTING.isEnabled
      ? [
          {
            path: "transform-test/entity/:entityId/*",
            element: createEntityRedirect({
              useEntityQuery: (entityId) =>
                useRequestedEntity(
                  PLUGIN_DATA_TESTING.useLazyGetTransformTestQuery(),
                  entityId,
                ),
              getUrl: (test) =>
                Urls.transformTest({ id: test.transform_id }, test.id),
            }),
          },
        ]
      : []),
    {
      path: "snippet/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetSnippetQuery(), entityId),
        getUrl: (snippet) => Urls.dataStudioSnippet(snippet),
      }),
    },
    {
      path: "action/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetActionQuery(), { id: entityId }),
        getUrl: (action) => Urls.dataStudioAction(action),
      }),
    },
    {
      path: "segment/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetSegmentQuery(), entityId),
        // The address names the table, which the response includes.
        getUrl: ({ id, name, table }) => {
          if (!table) {
            return undefined;
          }
          return Urls.dataStudioDataModelSegment({
            databaseId: table.db_id,
            schemaName: table.schema,
            tableId: table.id,
            segmentId: id,
            segmentName: name,
          });
        },
      }),
    },
    {
      path: "measure/entity/:entityId/*",
      element: createEntityRedirect({
        useEntityQuery: (entityId) =>
          useRequestedEntity(useLazyGetMeasureQuery(), entityId),
        // The address names the table, which the response includes.
        getUrl: ({ id, name, table }) => {
          if (!table) {
            return undefined;
          }
          return Urls.dataStudioDataModelMeasure({
            databaseId: table.db_id,
            schemaName: table.schema,
            tableId: table.id,
            measureId: id,
            measureName: name,
          });
        },
      }),
    },
  ];
}
