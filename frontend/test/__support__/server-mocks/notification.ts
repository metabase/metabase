import fetchMock from "fetch-mock";

import type {
  ListNotificationsRequest,
  Notification,
  UndoUnsubscribeResponse,
  UnsubscribeResponse,
} from "metabase-types/api";

import type { MockResponse } from "./types";

export const setupUnsubscribeFromNotificationByEmailEndpoint = (
  response: MockResponse<UnsubscribeResponse | UndoUnsubscribeResponse>,
  { status = 200 }: { status?: number } = {},
) => {
  fetchMock.post("path:/api/notification/unsubscribe", async (call) => ({
    status,
    body: typeof response === "function" ? await response(call) : response,
  }));
};

export const setupUndoUnsubscribeFromNotificationByEmailEndpoint = (
  response: MockResponse<UndoUnsubscribeResponse | string>,
  { status = 200 }: { status?: number } = {},
) => {
  fetchMock.post("path:/api/notification/unsubscribe/undo", async (call) => ({
    status,
    body: typeof response === "function" ? await response(call) : response,
  }));
};

export const setupListNotificationEndpoints = (
  { card_id }: Partial<ListNotificationsRequest>,
  notifications: Notification[],
) => {
  fetchMock.get("path:/api/notification", notifications, {
    query: {
      card_id: card_id ? card_id.toString() : "",
      include_inactive: false.toString(),
    },
  });
};
