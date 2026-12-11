import fetchMock from "fetch-mock";

import type {
  BaseEntityId,
  CollectionId,
  Timeline,
  TimelineEvent,
  TimelineEventId,
} from "metabase-types/api";
import { createMockTimelineEvent } from "metabase-types/api/mocks";

import { getRouteRequestBodies, parseObjectRequestBody } from "./util";

type TimelineResponse = Timeline[] | (() => Promise<Timeline[]>);

export function setupTimelinesEndpoints(response: TimelineResponse) {
  fetchMock.get("path:/api/timeline", response);
}

export function setupTimelineByEntityIdEndpoint(
  entityId: BaseEntityId,
  timeline: Timeline,
) {
  fetchMock.get(`path:/api/timeline/${entityId}`, timeline);
}

export function setupTimelineEventByEntityIdEndpoint(
  entityId: BaseEntityId,
  event: TimelineEvent,
) {
  fetchMock.get(`path:/api/timeline-event/${entityId}`, event);
}

export function setupCollectionTimelinesEndpoint(
  collectionId: CollectionId,
  response: TimelineResponse,
) {
  fetchMock.get(`path:/api/timeline/collection/${collectionId}`, response);
}

/**
 * Serves timelines from a store that `POST /api/timeline-event` changes: the
 * created event, with the id `createdEventId`, is added to its timeline.
 * Like the backend, `GET /api/timeline` returns the events only when the
 * request has `include=events`.
 */
export function setupTimelineStoreEndpoints({
  timelines,
  createdEventId,
}: {
  timelines: Timeline[];
  createdEventId: TimelineEventId;
}) {
  let storedTimelines = timelines;
  const createRouteName = "timeline-store-create-event";
  fetchMock.get(
    "path:/api/timeline",
    (call) =>
      new URL(call.url).searchParams.get("include") === "events"
        ? storedTimelines
        : storedTimelines.map(({ events: _events, ...timeline }) => timeline),
    { name: "timeline-store-list" },
  );
  fetchMock.post(
    "path:/api/timeline-event",
    (call) => {
      const created = createMockTimelineEvent(
        Object.assign({}, parseObjectRequestBody(call), {
          id: createdEventId,
        }),
      );
      storedTimelines = storedTimelines.map((timeline) =>
        timeline.id === created.timeline_id
          ? { ...timeline, events: [...(timeline.events ?? []), created] }
          : timeline,
      );
      return created;
    },
    { name: createRouteName },
  );

  return {
    /** The POST bodies of the created events, in the order they arrived. */
    getCreateEventRequests: () => getRouteRequestBodies(createRouteName),
  };
}
