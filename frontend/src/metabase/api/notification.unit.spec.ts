import { waitFor } from "@testing-library/react";
import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import {
  findRequests,
  setupDashboardStoreEndpoints,
} from "__support__/server-mocks";
import {
  setupCreateNotificationEndpoint,
  setupGetNotificationEndpoint,
  setupListDashboardNotificationsEndpoint,
  setupUnsubscribeFromNotificationEndpoint,
} from "__support__/server-mocks/notification";
import type { DashboardNotification, Notification } from "metabase-types/api";
import {
  createMockDashboard,
  createMockDashboardNotification,
  createMockNotification,
  createMockNotificationCronSubscription,
  createMockNotificationDashboardHandlerEmail,
  createMockNotificationDashboardPayload,
} from "metabase-types/api/mocks";

import { Api } from "./api";
import { dashboardApi } from "./dashboard";
import { notificationApi } from "./notification";

const DASHBOARD = createMockDashboard({ id: 2 });

const DASHBOARD_NOTIFICATION = createMockDashboardNotification({
  payload: createMockNotificationDashboardPayload({ dashboard_id: 2 }),
});

let activeStore: ReturnType<typeof getStore> | undefined;

interface SetupOpts {
  notifications?: DashboardNotification[];
}

async function setup({
  notifications = [DASHBOARD_NOTIFICATION],
}: SetupOpts = {}) {
  setupListDashboardNotificationsEndpoint({ dashboard_id: 2 }, notifications);

  const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
    Api.middleware,
  ]);
  activeStore = store;

  const listCalls = async () =>
    (await findRequests("GET")).filter(
      (request) => new URL(request.url).pathname === "/api/notification",
    );

  const result = await store.dispatch(
    notificationApi.endpoints.listDashboardNotifications.initiate({
      dashboard_id: 2,
      include_inactive: false,
    }),
  );
  await waitFor(async () => expect(await listCalls()).toHaveLength(1));

  return { store, result, listCalls };
}

describe("notificationApi.listDashboardNotifications", () => {
  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
    fetchMock.removeRoutes().clearHistory();
  });

  it("lists the notifications of a dashboard by dashboard_id", async () => {
    const { result, listCalls } = await setup();

    const [request] = await listCalls();
    const params = new URL(request.url).searchParams;
    expect(params.get("dashboard_id")).toBe("2");
    expect(params.get("include_inactive")).toBe("false");
    expect(result.data).toEqual([DASHBOARD_NOTIFICATION]);
  });

  it("refetches after a notification is created", async () => {
    setupCreateNotificationEndpoint();
    const { store, listCalls } = await setup();

    await store.dispatch(
      notificationApi.endpoints.createNotification.initiate({
        payload_type: "notification/dashboard",
        payload: createMockNotificationDashboardPayload({ dashboard_id: 2 }),
        handlers: [createMockNotificationDashboardHandlerEmail()],
        subscriptions: [createMockNotificationCronSubscription()],
      }),
    );

    await waitFor(async () => expect(await listCalls()).toHaveLength(2));
  });

  it("refetches after the dashboard is updated", async () => {
    setupDashboardStoreEndpoints(DASHBOARD);
    const { store, listCalls } = await setup();

    await store.dispatch(
      dashboardApi.endpoints.updateDashboard.initiate({
        id: 2,
        name: "Renamed",
      }),
    );

    await waitFor(async () => expect(await listCalls()).toHaveLength(2));
  });
});

describe("notificationApi.unsubscribeFromNotification", () => {
  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
    fetchMock.removeRoutes().clearHistory();
  });

  it.each<[string, Notification]>([
    ["card", createMockNotification({ id: 5 })],
    [
      "dashboard",
      createMockDashboardNotification({
        id: 5,
        payload: createMockNotificationDashboardPayload({ dashboard_id: 2 }),
      }),
    ],
  ])(
    "refetches the cached %s notification after unsubscribing",
    async (_payloadType, notification) => {
      setupGetNotificationEndpoint(notification);
      setupUnsubscribeFromNotificationEndpoint(notification.id);

      const store = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
        Api.middleware,
      ]);
      activeStore = store;

      const getCalls = async () =>
        (await findRequests("GET")).filter(
          (request) =>
            new URL(request.url).pathname ===
            `/api/notification/${notification.id}`,
        );

      store.dispatch(
        notificationApi.endpoints.getNotification.initiate(notification.id),
      );
      await waitFor(async () => expect(await getCalls()).toHaveLength(1));

      const result = await store.dispatch(
        notificationApi.endpoints.unsubscribeFromNotification.initiate(
          notification.id,
        ),
      );
      expect(result.error).toBeUndefined();

      await waitFor(async () => expect(await getCalls()).toHaveLength(2));
    },
  );
});
