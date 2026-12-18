/* istanbul ignore file */
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupUserRecipientsEndpoint } from "__support__/server-mocks";
import { setupNotificationChannelsEndpoints } from "__support__/server-mocks/channel";
import {
  setupListDashboardNotificationsEndpoint,
  setupSendUnsavedNotificationEndpoint,
} from "__support__/server-mocks/notification";
import { mockSettings } from "__support__/settings";
import { createMockDashboardState, createMockState } from "__support__/state";
import type { Screen } from "__support__/ui";
import { renderWithProviders, screen, within } from "__support__/ui";
import { getNextId } from "__support__/utils";
import { UndoListing } from "metabase/common/components/UndoListing";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";
import { isEmbeddingSdk as mockIsEmbeddingSdk } from "metabase/embedding-sdk/config";
import type { SelectedTabId } from "metabase/redux/store";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import type {
  CreateDashboardNotificationRequest,
  Dashboard,
  DashboardCard,
  DashboardNotification,
  DashboardTab,
  SendNotificationResponse,
  TokenFeatures,
  User,
  UserListResult,
} from "metabase-types/api";
import {
  createMockActionDashboardCard,
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardNotification,
  createMockTokenFeatures,
  createMockUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import DashboardSubscriptionsSidebar from "../DashboardSubscriptionsSidebar";

jest.mock("metabase/embedding-sdk/config", () => ({
  isEmbeddingSdk: jest.fn(() => false),
}));

export const dashcard = createMockDashboardCard();

const actionDashcard = createMockActionDashboardCard({
  id: 2,
});
const linkDashcard = createMockActionDashboardCard({
  id: 3,
  card: createMockCard({ display: "link" }),
});

export const user = createMockUser();

export const CURRENT_USER_ID = 1;

/** A dashboard notification that the current user of `setup` created. */
export const createMockSubscriptionNotification = (
  opts?: Partial<DashboardNotification>,
): DashboardNotification =>
  createMockDashboardNotification({
    creator_id: CURRENT_USER_ID,
    creator: createMockUserInfo({ id: CURRENT_USER_ID }),
    ...opts,
  });

// the server hydrates the user of each user recipient
const hydrateUserRecipients = (
  request: CreateDashboardNotificationRequest,
  users: User[],
): DashboardNotification["handlers"] =>
  request.handlers.map((handler) =>
    handler.channel_type === "channel/email"
      ? {
          ...handler,
          recipients: (handler.recipients ?? []).map((recipient) => {
            const recipientUser =
              recipient.type === "notification-recipient/user"
                ? users.find(({ id }) => id === recipient.user_id)
                : undefined;
            return recipientUser
              ? { ...recipient, user: createMockUserInfo(recipientUser) }
              : recipient;
          }),
        }
      : handler,
  );

const defaultDashcards = [dashcard, actionDashcard, linkDashcard];
const defaultParameters = [
  {
    name: "ID",
    slug: "id",
    id: "abcd1234",
    type: "id",
    sectionId: "id",
  },
];

function createDashboardState(
  dashboard: Dashboard,
  dashcards: DashboardCard[],
  selectedTabId: SelectedTabId = null,
) {
  return createMockDashboardState({
    dashboardId: dashboard.id,
    selectedTabId,
    dashcards: dashcards.reduce(
      (acc, card) => {
        acc[card.id] = card;
        return acc;
      },
      // Unjustified type cast. FIXME
      {} as Record<number, DashboardCard>,
    ),
    dashboards: {
      [dashboard.id]: {
        ...dashboard,
        dashcards: dashcards.map((d) => d.id),
      },
    },
  });
}

type SetupOpts = {
  email?: boolean;
  slack?: boolean;
  tokenFeatures?: Partial<TokenFeatures>;
  enterprisePlugins?: Parameters<typeof setupEnterpriseOnlyPlugin>[0][];
  isAdmin?: boolean;
  dashcards?: DashboardCard[];
  parameters?: UiParameter[];
  tabs?: DashboardTab[];
  selectedTabId?: SelectedTabId;
  isEmbeddingSdk?: boolean;
  setSharing?: (sharing: boolean) => void;
  notifications?: DashboardNotification[];
  currentUser?: {
    firstName: string;
    lastName: string;
  };
  notificationListDelay?: number;
  recipients?: UserListResult[];
  sendResponse?: SendNotificationResponse;
};

export function setup({
  email = true,
  slack = true,
  tokenFeatures = {},
  enterprisePlugins,
  isAdmin = false,
  dashcards = defaultDashcards,
  parameters = defaultParameters,
  tabs,
  selectedTabId = null,
  isEmbeddingSdk = false,
  setSharing,
  notifications = [],
  currentUser,
  notificationListDelay = 0,
  recipients = [user],
  sendResponse,
}: SetupOpts = {}) {
  const dashboard = createMockDashboard({
    dashcards,
    parameters,
    tabs,
  });

  const channelData: {
    channels: {
      email?: any;
      slack?: any;
    };
  } = { channels: {} };

  if (email) {
    channelData.channels.email = {
      type: "email",
      name: "Email",
      allows_recipients: true,
      recipients: ["user", "email"],
      schedules: ["hourly", "daily", "weekly", "monthly"],
      configured: true,
    };
  }

  if (slack) {
    channelData.channels.slack = {
      type: "slack",
      name: "Slack",
      allows_recipients: false,
      schedules: ["hourly", "daily", "weekly", "monthly"],
      configured: true,
      fields: [
        {
          name: "channel",
          type: "select",
          displayName: "Post to",
          options: [
            { displayName: "#general", id: "C001" },
            { displayName: "#random", id: "C002" },
            { displayName: "#alerts", id: "C003" },
          ],
          required: true,
        },
      ],
    };
  }

  // Unjustified type cast. FIXME
  (mockIsEmbeddingSdk as jest.Mock).mockReturnValue(isEmbeddingSdk);

  setupNotificationChannelsEndpoints(channelData.channels);

  setupUserRecipientsEndpoint({
    users: recipients,
  });

  const mockCurrentUser = createMockUser({
    id: CURRENT_USER_ID,
    first_name: currentUser?.firstName,
    last_name: currentUser?.lastName,
    is_superuser: isAdmin,
  });

  setupListDashboardNotificationsEndpoint(
    { dashboard_id: dashboard.id },
    () => notifications,
    // Delay is crucial to reproduce (EMB-1060), otherwise, the state updates too fast which isn't realistic
    { delay: notificationListDelay },
  );

  // Mock POST that updates the GET response
  fetchMock.post("path:/api/notification", ({ options }) => {
    // the body is the CreateDashboardNotificationRequest the sidebar sends
    const request = JSON.parse(
      String(options.body),
    ) as CreateDashboardNotificationRequest;
    const notification = createMockSubscriptionNotification({
      ...request,
      id: getNextId(),
      handlers: hydrateUserRecipients(request, [mockCurrentUser]),
    });
    notifications.push(notification);
    return notification;
  });

  setupSendUnsavedNotificationEndpoint(sendResponse);

  const features = createMockTokenFeatures(tokenFeatures);
  const storeSettings = mockSettings({ "token-features": features });

  if (enterprisePlugins) {
    enterprisePlugins.forEach((plugin) => {
      setupEnterpriseOnlyPlugin(plugin);
    });
  }

  renderWithProviders(
    <MockDashboardContext dashboard={dashboard} setSharing={setSharing}>
      <DashboardSubscriptionsSidebar />
      <UndoListing />
    </MockDashboardContext>,
    {
      storeInitialState: createMockState({
        settings: storeSettings,
        currentUser: mockCurrentUser,
        dashboard: createDashboardState(dashboard, dashcards, selectedTabId),
      }),
    },
  );
}

export const hasAdvancedFilterOptionsHidden = (screen: Screen) => {
  expect(
    screen.queryByText(
      /If a dashboard filter has a default value, it’ll be applied when your subscription is sent./i,
    ),
  ).not.toBeInTheDocument();

  expect(
    screen.queryByText(/set filter values for when this gets sent/i),
  ).not.toBeInTheDocument();

  expect(
    screen.queryByTestId("subscription-parameters-section"),
  ).not.toBeInTheDocument();

  return true;
};

export const selectScheduleTime = async (time = "8:00") => {
  await userEvent.click(screen.getByTestId("select-time"));
  await userEvent.click(screen.getByRole("option", { name: time }));
};

export const pickFrequency = async (frequency: string) => {
  await userEvent.click(screen.getByTestId("select-frequency"));
  await userEvent.click(
    within(await screen.findByRole("listbox")).getByText(frequency),
  );
};

export const hasBasicFilterOptions = (screen: Screen) => {
  expect(
    screen.getByText(
      /If a dashboard filter has a default value, it'll be applied when your subscription is sent./i,
    ),
  ).toBeVisible();

  expect(
    screen.queryByText(/set filter values for when this gets sent/i),
  ).not.toBeInTheDocument();

  return true;
};
