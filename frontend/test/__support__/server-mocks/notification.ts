import fetchMock, { type CallLog, type UserRouteConfig } from "fetch-mock";

import type {
  AdminNotification,
  AdminNotificationCountsResponse,
  AdminNotificationDetail,
  AdminNotificationListResponse,
  CreateNotificationRequest,
  DashboardId,
  DashboardNotification,
  ListNotificationsRequest,
  Notification,
  NotificationId,
  SendNotificationResponse,
  UndoUnsubscribeResponse,
  UnsubscribeResponse,
  UserId,
} from "metabase-types/api";
import {
  createMockDashboardNotification,
  createMockNotification,
} from "metabase-types/api/mocks";

import type { MockResponse } from "./types";

export const setupUnsubscribeFromNotificationByEmailEndpoint = (
  response: MockResponse<UnsubscribeResponse>,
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
  notifications: Notification[] | (() => Notification[]),
) => {
  fetchMock.get("path:/api/notification", notifications, {
    query: {
      card_id: card_id ? card_id.toString() : "",
      include_inactive: false.toString(),
    },
  });
};

export const setupListUserNotificationsEndpoint = (
  {
    creator_or_recipient_id,
    payload_type,
  }: {
    creator_or_recipient_id: UserId;
    payload_type: Notification["payload_type"];
  },
  notifications: Notification[],
) => {
  fetchMock.get("path:/api/notification", notifications, {
    query: {
      creator_or_recipient_id: creator_or_recipient_id.toString(),
      include_inactive: false.toString(),
      payload_type,
    },
  });
};

export const setupListDashboardNotificationsEndpoint = (
  { dashboard_id }: { dashboard_id: DashboardId },
  notifications: MockResponse<DashboardNotification[]>,
  { delay }: { delay?: number } = {},
) => {
  fetchMock.get("path:/api/notification", notifications, {
    query: { dashboard_id: dashboard_id.toString() },
    delay,
  });
};

export const setupGetNotificationEndpoint = (notification: Notification) => {
  fetchMock.get(`path:/api/notification/${notification.id}`, notification);
};

export const setupCreateNotificationEndpoint = () => {
  fetchMock.post("path:/api/notification", ({ options }) => {
    // the body is the CreateNotificationRequest sent by the client under test
    const body = JSON.parse(String(options.body)) as CreateNotificationRequest;
    return body.payload_type === "notification/dashboard"
      ? createMockDashboardNotification(body)
      : createMockNotification(body);
  });
};

export const setupUpdateNotificationEndpoint = (notification: Notification) => {
  fetchMock.put(`path:/api/notification/${notification.id}`, notification);
};

export const setupUnsubscribeFromNotificationEndpoint = (
  id: NotificationId,
) => {
  fetchMock.post(`path:/api/notification/${id}/unsubscribe`, 204);
};

export const setupSendUnsavedNotificationEndpoint = (
  response: SendNotificationResponse = { status: "sent" },
) => {
  fetchMock.post("path:/api/notification/send", response);
};

export const setupAdminNotificationCountsEndpoint = (
  response: AdminNotificationCountsResponse,
  options?: UserRouteConfig,
) => {
  fetchMock.get("path:/api/notification/admin/counts", response, options);
};

export const setupAdminNotificationCountsErrorEndpoint = () => {
  fetchMock.get("path:/api/notification/admin/counts", { status: 500 });
};

export const setupAdminListNotificationsEndpoint = (
  response:
    | AdminNotification[]
    | ((
        call: CallLog,
      ) =>
        | AdminNotificationListResponse
        | Promise<AdminNotificationListResponse>) = [],
  overrides: Partial<AdminNotificationListResponse> = {},
) => {
  const body =
    typeof response === "function"
      ? response
      : {
          data: response,
          total: response.length,
          limit: null,
          offset: null,
          ...overrides,
        };
  fetchMock.get("path:/api/notification/admin", body);
};

export const setupAdminNotificationDetailEndpoint = (
  notification: AdminNotification | AdminNotificationDetail,
  options?: { delay?: number },
) => {
  fetchMock.get(
    `path:/api/notification/admin/${notification.id}`,
    notification,
    options,
  );
};

export const setupAdminNotificationDetailErrorEndpoint = (
  id: NotificationId,
) => {
  fetchMock.get(`path:/api/notification/admin/${id}`, { status: 500 });
};

export const setupBulkNotificationActionEndpoint = (
  response: { updated: number } = { updated: 1 },
) => {
  fetchMock.post("path:/api/notification/admin/bulk", response);
};
