import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAutoDashboardEndpoints,
  setupDatabaseListEndpoint,
} from "__support__/server-mocks";
import { createMockDashboardState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  renderWithProviders,
  screen,
  waitFor,
  waitForDashboardToLoad,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import {
  createMockDashboard,
  createMockDashboardQueryMetadata,
  createMockDatabase,
} from "metabase-types/api/mocks";

import { AutomaticDashboardApp } from "./AutomaticDashboardApp";

const TEST_DATABASE_WITH_ACTIONS = createMockDatabase({
  settings: { "database-enable-actions": true },
});

type SetupOpts = {
  isDashboardLoaded?: boolean;
};

const setup = async ({ isDashboardLoaded = true }: SetupOpts = {}) => {
  const mockDashboard = createMockDashboard();
  const dashboardId = mockDashboard.id;

  setupAutoDashboardEndpoints(
    mockDashboard,
    createMockDashboardQueryMetadata({
      databases: [TEST_DATABASE_WITH_ACTIONS],
    }),
  );
  setupDatabaseListEndpoint([TEST_DATABASE_WITH_ACTIONS]);

  const { store } = renderWithProviders(
    <Route path="/auto/dashboard/*" element={<AutomaticDashboardApp />} />,
    {
      withRouter: true,
      initialRoute: `/auto/dashboard/table/${dashboardId}`,
      storeInitialState: {
        dashboard: createMockDashboardState({ dashboardId }),
        entities: createMockEntitiesState({
          databases: [TEST_DATABASE_WITH_ACTIONS],
        }),
      },
    },
  );

  if (isDashboardLoaded) {
    await waitForDashboardToLoad();
  }

  return {
    dashboardId,
    store,
  };
};

describe("AutomaticDashboardApp", () => {
  it("shows the error page when the x-ray request fails", async () => {
    const dashboardId = createMockDashboard().id;
    fetchMock.get(`path:/api/automagic-dashboards/table/${dashboardId}`, {
      status: 400,
      body: { message: "This table needs a filter" },
    });
    const { store } = await setup({ isDashboardLoaded: false });

    await waitFor(() =>
      expect(store.getState().app.errorPage).toMatchObject({ status: 400 }),
    );
  });

  it("Shows 'See it' link next to Save button when dashboard is saved", async () => {
    const { dashboardId } = await setup();
    await userEvent.click(screen.getByRole("button", { name: "Save this" }));
    const savedButton = await screen.findByRole("button", { name: "Saved" });
    expect(savedButton).toBeDisabled();
    const seeItLink = within(
      screen.getByTestId("automatic-dashboard-header"),
    ).getByRole("link", { name: "See it" });
    expect(seeItLink).toHaveAttribute(
      "href",
      `/dashboard/${dashboardId}-dashboard`,
    );
  });
});
