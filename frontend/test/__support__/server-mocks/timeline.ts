import fetchMock from "fetch-mock";

import type {
  CollectionId,
  Timeline,
  TimelineEvent,
  TimelineEventId,
} from "metabase-types/api";
import { createMockTimelineEvent } from "metabase-types/api/mocks";

import { getRouteRequestBodies, parseObjectRequestBody } from "./util";

type TimelineResponse =
  | Timeline[]
  | (() => Promise<Timeline[]>)
  | { status: number; body: unknown };

export function setupTimelinesEndpoints(response: TimelineResponse) {
  fetchMock.get("path:/api/timeline", response);
}

export function setupCollectionTimelinesEndpoint(
  collectionId: CollectionId,
  response: TimelineResponse,
) {
  fetchMock.get(`path:/api/timeline/collection/${collectionId}`, response);
}

type TimelineStoreOpts = {
  timelines: Timeline[];
  /**
   * The id of the event that `POST /api/timeline-event` creates. A function
   * gives the id of each new event.
   */
  createdEventId: TimelineEventId | (() => TimelineEventId);
  /**
   * Builds the timeline that `POST /api/timeline` creates from the request
   * body. Without it, the store does not answer `POST /api/timeline`.
   */
  buildCreatedTimeline?: (body: Record<string, unknown>) => Timeline;
};

/**
 * Serves timelines and their events from a store that the write handlers
 * change, the way the backend stores a write:
 *
 * - `POST /api/timeline-event` adds the created event to its timeline. An
 *   event for a timeline that is not in the store gets a 404.
 * - `PUT /api/timeline-event/:id` merges the body into the event, and moves
 *   it when `timeline_id` changes.
 * - `POST /api/timeline` adds the timeline that `buildCreatedTimeline` builds.
 *
 * Like the backend, `GET /api/timeline` returns the events only when the
 * request has `include=events`, and leaves out archived events.
 * `GET /api/timeline-event/:id` returns any stored event.
 */
export function setupTimelineStoreEndpoints({
  timelines,
  createdEventId,
  buildCreatedTimeline,
}: TimelineStoreOpts) {
  let storedTimelines = timelines;
  const createRouteName = "timeline-store-create-event";
  const notFound = { status: 404, body: {} };
  const getCreatedEventId =
    typeof createdEventId === "function"
      ? createdEventId
      : () => createdEventId;
  const findEvent = (id: TimelineEventId) =>
    storedTimelines
      .flatMap((timeline) => timeline.events ?? [])
      .find((event) => event.id === id);

  fetchMock.get(
    "path:/api/timeline",
    (call) =>
      new URL(call.url).searchParams.get("include") === "events"
        ? storedTimelines.map((timeline) => ({
            ...timeline,
            events: (timeline.events ?? []).filter((event) => !event.archived),
          }))
        : storedTimelines.map(({ events: _events, ...timeline }) => timeline),
    { name: "timeline-store-list" },
  );
  fetchMock.post(
    "path:/api/timeline-event",
    (call) => {
      const body = parseObjectRequestBody(call);
      if (!storedTimelines.some(({ id }) => id === body.timeline_id)) {
        return notFound;
      }
      const created = createMockTimelineEvent(
        Object.assign({}, body, { id: getCreatedEventId() }),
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
  fetchMock.get(
    "express:/api/timeline-event/:id",
    (call) => findEvent(Number(call.expressParams?.id)) ?? notFound,
    { name: "timeline-store-get-event" },
  );
  fetchMock.put(
    "express:/api/timeline-event/:id",
    (call) => {
      const event = findEvent(Number(call.expressParams?.id));
      if (event == null) {
        return notFound;
      }
      const updated: TimelineEvent = Object.assign(
        {},
        event,
        parseObjectRequestBody(call),
        { id: event.id },
      );
      storedTimelines = storedTimelines.map((timeline) => ({
        ...timeline,
        events: [
          ...(timeline.events ?? []).filter(({ id }) => id !== event.id),
          ...(timeline.id === updated.timeline_id ? [updated] : []),
        ],
      }));
      return updated;
    },
    { name: "timeline-store-update-event" },
  );
  if (buildCreatedTimeline != null) {
    fetchMock.post(
      "path:/api/timeline",
      (call) => {
        const created = buildCreatedTimeline(parseObjectRequestBody(call));
        storedTimelines = [...storedTimelines, created];
        return created;
      },
      { name: "timeline-store-create-timeline" },
    );
  }

  return {
    /** The POST bodies of the created events, in the order they arrived. */
    getCreateEventRequests: () => getRouteRequestBodies(createRouteName),
  };
}
