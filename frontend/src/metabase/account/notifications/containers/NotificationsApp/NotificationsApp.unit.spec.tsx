import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupListUserNotificationsEndpoint } from "__support__/server-mocks/notification";
import { setupSubscriptionsEndpoint } from "__support__/server-mocks/pulse";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { Route } from "metabase/router";
import {
  createMockChannel,
  createMockDashboardSubscription,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { NotificationsApp } from "./NotificationsApp";

const ADMIN = createMockUser({ id: 1, common_name: "Admin User" });
const CURRENT_USER = createMockUser({ id: 2, common_name: "Robert Tableton" });

const emailChannel = createMockChannel({
  channel_type: "email",
  schedule_type: "hourly",
  recipients: [CURRENT_USER],
});

const OWN_SUBSCRIPTION = createMockDashboardSubscription({
  id: 1,
  name: "Own digest",
  creator: CURRENT_USER,
  creator_id: CURRENT_USER.id,
  channels: [emailChannel],
  created_at: "2024-01-01T00:00:00Z",
});

const ADMIN_SUBSCRIPTION = createMockDashboardSubscription({
  id: 2,
  name: "Subscription",
  creator: ADMIN,
  creator_id: ADMIN.id,
  channels: [emailChannel],
  created_at: "2024-01-02T00:00:00Z",
});

type SetupOpts = {
  canAccessSubscription: boolean;
};

function setup({ canAccessSubscription }: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ advanced_permissions: true }),
  });
  setupEnterpriseOnlyPlugin("application_permissions");

  setupSubscriptionsEndpoint([OWN_SUBSCRIPTION, ADMIN_SUBSCRIPTION], {
    query: { creator_or_recipient: true },
  });
  setupListUserNotificationsEndpoint(
    { creator_or_recipient_id: CURRENT_USER.id },
    [],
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

describe("NotificationsApp > Enterprise", () => {
  it("lists the subscriptions a user receives without the unsubscribe and delete actions when the subscriptions permission is revoked", async () => {
    setup({ canAccessSubscription: false });

    const list = await findNotificationsList();
    expect(within(list).getByText("Subscription")).toBeInTheDocument();
    expect(within(list).getByText("Own digest")).toBeInTheDocument();
    expect(within(list).queryByLabelText("close icon")).not.toBeInTheDocument();
  });

  it("offers the unsubscribe and delete actions when the subscriptions permission is granted", async () => {
    setup({ canAccessSubscription: true });

    const list = await findNotificationsList();
    expect(within(list).getByText("Subscription")).toBeInTheDocument();
    expect(within(list).getByText("Own digest")).toBeInTheDocument();
    expect(within(list).getAllByLabelText("close icon")).toHaveLength(2);
  });
});
