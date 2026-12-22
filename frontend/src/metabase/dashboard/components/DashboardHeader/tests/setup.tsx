import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupBookmarksEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionsEndpoints,
} from "__support__/server-mocks";
import { setupNotificationChannelsEndpoints } from "__support__/server-mocks/channel";
import { mockSettings } from "__support__/settings";
import { createMockDashboardState } from "__support__/state";
import { renderWithProviders, waitForLoaderToBeRemoved } from "__support__/ui";
import { getDefaultTab } from "metabase/dashboard/actions";
import { DASHBOARD_APP_ACTIONS } from "metabase/dashboard/containers/DashboardApp/DashboardApp";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";
import { Route } from "metabase/router";
import type { Collection, TokenFeatures } from "metabase-types/api";
import {
  createMockDashboard,
  createMockDashboardCard,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { DashboardHeader } from "../DashboardHeader";

const DASHCARD = createMockDashboardCard();

export const TEST_DASHBOARD = createMockDashboard({
  dashcards: [DASHCARD],
});

export const TEST_DASHBOARD_WITH_TABS = createMockDashboard({
  tabs: [
    getDefaultTab({ tabId: 1, dashId: 1, name: "Tab 1" }),
    getDefaultTab({
      tabId: 2,
      dashId: 1,
      name: "Tab 2",
    }),
  ],
});

export const setup = async ({
  dashboard = TEST_DASHBOARD,
  isAdmin = false,
  email = false,
  slack = false,
  collections = [],
  enterprisePlugins,
  tokenFeatures = {},
  readDashboardFromStore = false,
}: {
  dashboard?: typeof TEST_DASHBOARD;
  isAdmin?: boolean;
  email?: boolean;
  slack?: boolean;
  collections?: Collection[];
  enterprisePlugins?: Parameters<typeof setupEnterpriseOnlyPlugin>[0][];
  tokenFeatures?: Partial<TokenFeatures>;
  /**
   * Read the dashboard from the redux store instead of passing it as a prop,
   * so that refetches (e.g. after a moderation review) reach the header.
   */
  readDashboardFromStore?: boolean;
}) => {
  setupCollectionsEndpoints({ collections });
  setupCollectionByIdEndpoint({ collections });
  setupBookmarksEndpoints([]);

  const settings = mockSettings({
    "token-features": createMockTokenFeatures(tokenFeatures),
  });

  if (enterprisePlugins) {
    enterprisePlugins.forEach((plugin) => {
      setupEnterpriseOnlyPlugin(plugin);
    });
  }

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
      schedules: ["hourly"],
      configured: true,
    };
  }

  if (slack) {
    channelData.channels.slack = {
      type: "slack",
      name: "Slack",
      allows_recipients: false,
      schedules: ["hourly"],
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

  setupNotificationChannelsEndpoints(channelData.channels);

  renderWithProviders(
    <Route
      path="*"
      element={
        <MockDashboardContext
          dashboardId={dashboard.id}
          {...(readDashboardFromStore ? {} : { dashboard })}
          isFullscreen={false}
          isAdditionalInfoVisible={false}
          refreshPeriod={0}
          setRefreshElapsedHook={jest.fn()}
          onRefreshPeriodChange={jest.fn()}
          onFullscreenChange={jest.fn()}
          parameterQueryParams={{}}
          dashboardActions={DASHBOARD_APP_ACTIONS}
        >
          <DashboardHeader />
        </MockDashboardContext>
      }
    />,
    {
      withRouter: true,
      storeInitialState: {
        currentUser: createMockUser({
          is_superuser: isAdmin,
        }),
        settings,
        dashboard: createMockDashboardState({
          dashboardId: dashboard.id,
          dashboards: {
            [dashboard.id]: {
              ...dashboard,
              dashcards: dashboard.dashcards.map((c) => c.id),
            },
          },
          dashcards: {
            [DASHCARD.id]: {
              ...DASHCARD,
              isDirty: false,
              isRemoved: false,
            },
          },
        }),
      },
    },
  );

  await waitForLoaderToBeRemoved();
};
