import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupListUserNotificationsEndpoint } from "__support__/server-mocks/notification";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { Route } from "metabase/router";
import type {
  CardNotification,
  DashboardNotification,
} from "metabase-types/api";
import {
  createMockCard,
  createMockDashboardNotification,
  createMockNotification,
  createMockNotificationDashboardHandlerEmail,
  createMockNotificationDashboardPayload,
  createMockNotificationRecipientUser,
  createMockTokenFeatures,
  createMockUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import { NotificationsApp } from "./NotificationsApp";

const ADMIN = createMockUser({ id: 1, common_name: "Admin User" });
const CURRENT_USER = createMockUser({ id: 2, common_name: "Robert Tableton" });

const RECIPIENT_HANDLER = createMockNotificationDashboardHandlerEmail({
  recipients: [createMockNotificationRecipientUser({ user_id: CURRENT_USER.id })],
});

const createSubscription = ({
  id,
  name,
  creatorId,
  archived = false,
  createdAt,
}: {
  id: number;
  name: string;
  creatorId: number;
  archived?: boolean;
  createdAt: string;
}) =>
  createMockDashboardNotification({
    id,
    payload: createMockNotificationDashboardPayload({
      dashboard_id: id,
      dashboard: { id, name, archived },
    }),
    creator: createMockUserInfo({ id: creatorId }),
    creator_id: creatorId,
    handlers: [RECIPIENT_HANDLER],
    created_at: createdAt,
  });

const OWN_SUBSCRIPTION = createSubscription({
  id: 1,
  name: "Own digest",
  creatorId: CURRENT_USER.id,
  createdAt: "2024-01-01T00:00:00Z",
});

const ADMIN_SUBSCRIPTION = createSubscription({
  id: 2,
  name: "Admin digest",
  creatorId: ADMIN.id,
  createdAt: "2024-01-02T00:00:00Z",
});

const ARCHIVED_DASHBOARD_SUBSCRIPTION = createSubscription({
  id: 3,
  name: "Archived digest",
  creatorId: ADMIN.id,
  archived: true,
  createdAt: "2024-01-03T00:00:00Z",
});

const ALERT = createMockNotification({
  id: 4,
  payload: {
    card_id: 1,
    card: createMockCard({ id: 1, name: "Revenue alert" }),
    send_once: false,
    send_condition: "has_result",
  },
  creator: createMockUserInfo({ id: ADMIN.id }),
  creator_id: ADMIN.id,
  created_at: "2024-01-04T00:00:00Z",
});

type SetupOpts = {
  canAccessSubscription?: boolean;
  alerts?: CardNotification[];
  subscriptions?: DashboardNotification[];
};

function setup({
  canAccessSubscription = true,
  alerts = [],
  subscriptions = [OWN_SUBSCRIPTION, ADMIN_SUBSCRIPTION],
}: SetupOpts = {}) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ advanced_permissions: true }),
  });
  setupEnterpriseOnlyPlugin("application_permissions");

  setupListUserNotificationsEndpoint(
    {
      creator_or_recipient_id: CURRENT_USER.id,
      payload_type: "notification/card",
    },
    alerts,
  );
  setupListUserNotificationsEndpoint(
    {
      creator_or_recipient_id: CURRENT_USER.id,
      payload_type: "notification/dashboard",
    },
    subscriptions,
  );

  renderWithProviders(
    <Route path="/account/notifications" element={<NotificationsApp />} />,
    {
      withRouter: true,
      initialRoute: "/account/notifications",
      storeInitialState: createMockState({
        settings,
        currentUser: {
          ...CURRENT_USER,
          permissions: { can_access_subscription: canAccessSubscription },
        },
      }),
    },
  );
}

const findNotificationsList = () => screen.findByTestId("notifications-list");

describe("NotificationsApp", () => {
  it("lists alerts and dashboard subscriptions, newest first", async () => {
    setup({ alerts: [ALERT] });

    const list = await findNotificationsList();
    await within(list).findByText("Revenue alert");
    await within(list).findByText("Own digest");
    const titles = within(list)
      .getAllByRole("link")
      .map((link) => link.textContent);
    expect(titles).toEqual(["Revenue alert", "Admin digest", "Own digest"]);
  });

  it("hides subscriptions to archived dashboards", async () => {
    setup({
      subscriptions: [OWN_SUBSCRIPTION, ARCHIVED_DASHBOARD_SUBSCRIPTION],
    });

    const list = await findNotificationsList();
    expect(within(list).getByText("Own digest")).toBeInTheDocument();
    expect(
      within(list).queryByText("Archived digest"),
    ).not.toBeInTheDocument();
  });
});

describe("NotificationsApp > Enterprise", () => {
  it("lists the subscriptions a user receives without the unsubscribe and delete actions when the subscriptions permission is revoked", async () => {
    setup({ canAccessSubscription: false });

    const list = await findNotificationsList();
    expect(within(list).getByText("Admin digest")).toBeInTheDocument();
    expect(within(list).getByText("Own digest")).toBeInTheDocument();
    expect(within(list).queryByLabelText("close icon")).not.toBeInTheDocument();
  });

  it("offers the unsubscribe and delete actions when the subscriptions permission is granted", async () => {
    setup({ canAccessSubscription: true });

    const list = await findNotificationsList();
    expect(within(list).getByText("Admin digest")).toBeInTheDocument();
    expect(within(list).getByText("Own digest")).toBeInTheDocument();
    expect(within(list).getAllByLabelText("close icon")).toHaveLength(2);
  });
});
