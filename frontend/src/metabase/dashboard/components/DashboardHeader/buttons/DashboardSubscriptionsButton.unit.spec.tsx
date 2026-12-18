import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupUserRecipientsEndpoint } from "__support__/server-mocks";
import { setupNotificationChannelsEndpoints } from "__support__/server-mocks/channel";
import { setupListDashboardNotificationsEndpoint } from "__support__/server-mocks/notification";
import { mockSettings } from "__support__/settings";
import { createMockDashboardState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { DashboardSidebars } from "metabase/dashboard/components/DashboardSidebars";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";
import { getIsSharing } from "metabase/dashboard/selectors";
import { Route } from "metabase/router";
import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { DashboardSubscriptionsButton } from "./DashboardSubscriptionsButton";

const DASHCARD = createMockDashboardCard({
  card: createMockCard({ display: "pie" }),
});

const setup = ({
  isAdmin = false,
  hasEmailSetup = false,
  hasSlackSetup = false,
  canManageSubscriptions,
  isEnterprise = false,
  dashboard: dashboardOverrides = {},
  withSidebars = false,
}: {
  isAdmin?: boolean;
  hasEmailSetup?: boolean;
  hasSlackSetup?: boolean;
  canManageSubscriptions?: boolean;
  isEnterprise?: boolean;
  dashboard?: Partial<ReturnType<typeof createMockDashboard>>;
  withSidebars?: boolean;
} = {}) => {
  const dashboard = createMockDashboard({
    dashcards: [DASHCARD],
    ...dashboardOverrides,
  });

  if (isEnterprise) {
    setupEnterpriseOnlyPlugin("application_permissions");
  }

  const currentUser = createMockUser({
    is_superuser: isAdmin,
  });

  setupListDashboardNotificationsEndpoint({ dashboard_id: dashboard.id }, []);
  setupUserRecipientsEndpoint({ users: [] });
  setupNotificationChannelsEndpoints({
    email: { configured: hasEmailSetup },
    slack: { configured: hasSlackSetup },
  });

  const { store } = renderWithProviders(
    <Route
      path="*"
      element={
        <MockDashboardContext
          dashboardId={dashboard.id}
          dashboard={dashboard}
          isFullscreen={false}
          onFullscreenChange={jest.fn()}
          parameterQueryParams={{}}
        >
          <DashboardSubscriptionsButton />
          {withSidebars && <DashboardSidebars />}
        </MockDashboardContext>
      }
    />,
    {
      withRouter: true,
      storeInitialState: {
        currentUser: isEnterprise
          ? {
              ...currentUser,
              permissions: {
                can_access_subscription: canManageSubscriptions ?? false,
              },
            }
          : currentUser,
        ...(isEnterprise && {
          settings: mockSettings(
            createMockSettings({
              "token-features": createMockTokenFeatures({
                advanced_permissions: true,
              }),
            }),
          ),
        }),
        dashboard: createMockDashboardState({
          dashboardId: dashboard.id,
          dashboards: {
            [dashboard.id]: {
              ...dashboard,
              dashcards: dashboard.dashcards.map((c) => c.id),
            },
          },
          dashcards: Object.fromEntries(
            dashboard.dashcards.map((dashcard) => [
              dashcard.id,
              { ...dashcard, isDirty: false, isRemoved: false },
            ]),
          ),
        }),
      },
    },
  );

  return { store };
};

const getButton = () => screen.getByTestId("dashboard-subscriptions-button");

describe("DashboardSubscriptionsButton", () => {
  describe("admins", () => {
    it("should show an enabled button if email and slack are not setup", async () => {
      setup({ isAdmin: true, hasEmailSetup: false, hasSlackSetup: false });

      const button = await screen.findByTestId(
        "dashboard-subscriptions-button",
      );
      expect(button).toBeEnabled();

      await userEvent.hover(button);
      expect(await screen.findByText("Subscriptions")).toBeInTheDocument();
    });

    it("should show an enabled button if email and slack are setup", async () => {
      setup({ isAdmin: true, hasEmailSetup: true, hasSlackSetup: true });
      expect(
        await screen.findByTestId("dashboard-subscriptions-button"),
      ).toBeEnabled();
    });

    it("should toggle the subscriptions sidebar on click", async () => {
      const { store } = setup({ isAdmin: true });
      expect(getIsSharing(store.getState())).toBe(false);

      await userEvent.click(getButton());
      expect(getIsSharing(store.getState())).toBe(true);

      await userEvent.click(getButton());
      expect(getIsSharing(store.getState())).toBe(false);
    });

    it("should open a sidebar that links to the email and Slack settings, and close it on a second click", async () => {
      setup({
        isAdmin: true,
        hasEmailSetup: false,
        hasSlackSetup: false,
        withSidebars: true,
      });

      await userEvent.click(
        await screen.findByTestId("dashboard-subscriptions-button"),
      );

      expect(
        await screen.findByRole("link", { name: /set up email/i }),
      ).toHaveAttribute("href", "/admin/settings/email");
      expect(
        screen.getByRole("link", { name: /configure slack/i }),
      ).toHaveAttribute("href", "/admin/settings/slack");

      await userEvent.click(getButton());

      await waitFor(() =>
        expect(
          screen.queryByRole("link", { name: /set up email/i }),
        ).not.toBeInTheDocument(),
      );
      expect(
        screen.queryByRole("link", { name: /configure slack/i }),
      ).not.toBeInTheDocument();
    });

    it("should not render for a dashboard without cards (metabase#15077)", () => {
      setup({ isAdmin: true, dashboard: { dashcards: [] } });
      expect(
        screen.queryByTestId("dashboard-subscriptions-button"),
      ).not.toBeInTheDocument();
    });

    it("should not render if there are no data cards", () => {
      setup({
        isAdmin: true,
        dashboard: {
          dashcards: [
            createMockDashboardCard({
              card: createMockCard({ display: "text" }),
            }),
          ],
        },
      });
      expect(
        screen.queryByTestId("dashboard-subscriptions-button"),
      ).not.toBeInTheDocument();
    });
  });

  describe("cards without read access", () => {
    it("should not render when some question card cannot be read (metabase#87692)", () => {
      const unreadableDashcard = createMockDashboardCard({
        id: 2,
        card_id: 2,
        card: createMockCard({ id: 2 }),
      });
      Reflect.deleteProperty(unreadableDashcard.card, "dataset_query");
      setup({
        isAdmin: true,
        dashboard: { dashcards: [DASHCARD, unreadableDashcard] },
      });

      expect(
        screen.queryByTestId("dashboard-subscriptions-button"),
      ).not.toBeInTheDocument();
    });
  });

  describe("non-admins", () => {
    it("should show an enabled button when email is set up", async () => {
      setup({ isAdmin: false, hasEmailSetup: true, hasSlackSetup: false });
      await waitFor(() => expect(getButton()).toBeEnabled());
    });

    it("should show an enabled button when slack is set up", async () => {
      setup({ isAdmin: false, hasEmailSetup: false, hasSlackSetup: true });
      await waitFor(() => expect(getButton()).toBeEnabled());
    });

    it("should not render when neither email nor slack is set up", async () => {
      setup({ isAdmin: false, hasEmailSetup: false, hasSlackSetup: false });

      // Wait for channel info to load so we don't assert on the pre-fetch state
      await waitFor(() => {
        expect(
          screen.queryByTestId("dashboard-subscriptions-button"),
        ).not.toBeInTheDocument();
      });
    });

    it("should not render if there are no data cards", () => {
      setup({
        isAdmin: false,
        hasEmailSetup: true,
        dashboard: {
          dashcards: [
            createMockDashboardCard({
              card: createMockCard({ display: "heading" }),
            }),
          ],
        },
      });
      expect(
        screen.queryByTestId("dashboard-subscriptions-button"),
      ).not.toBeInTheDocument();
    });
  });

  describe("enterprise", () => {
    it("should render for non-admins with subscription permissions when a channel is set up", async () => {
      setup({
        canManageSubscriptions: true,
        hasEmailSetup: true,
        isEnterprise: true,
        isAdmin: false,
      });
      expect(
        await screen.findByTestId("dashboard-subscriptions-button"),
      ).toBeInTheDocument();
    });

    it("should not render for non-admins with subscription permissions when no channel is set up", async () => {
      setup({
        canManageSubscriptions: true,
        hasEmailSetup: false,
        hasSlackSetup: false,
        isEnterprise: true,
        isAdmin: false,
      });

      await waitFor(() => {
        expect(
          screen.queryByTestId("dashboard-subscriptions-button"),
        ).not.toBeInTheDocument();
      });
    });

    it("should not render for non-admins without subscription permissions", async () => {
      setup({
        canManageSubscriptions: false,
        hasEmailSetup: true,
        isEnterprise: true,
        isAdmin: false,
      });

      // With the permission, the button appears once the channel setup loads.
      // Without it, the channel setup is never requested.
      await waitForRequestsToSettle();
      expect(fetchMock.callHistory.called("path:/api/channel/form-input")).toBe(
        false,
      );
      expect(
        screen.queryByTestId("dashboard-subscriptions-button"),
      ).not.toBeInTheDocument();
    });
  });
});
