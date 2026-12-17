import fetchMock from "fetch-mock";

import {
  setupDashboardEndpoints,
  setupDashboardNotFoundEndpoint,
} from "__support__/server-mocks";
import { act, renderHookWithProviders } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import type { Dashboard } from "metabase-types/api";
import {
  createMockDashboard,
  createMockDashboardCard,
} from "metabase-types/api/mocks";

import { useNavigateToDashboardQuestion } from "./use-navigate-to-dashboard-question";

const DASHBOARD = createMockDashboard({
  id: 3,
  name: "Growth",
  dashcards: [createMockDashboardCard({ id: 9, card_id: 1 })],
});

type SetupOpts = {
  dashboard?: Dashboard;
  isDashboardFound?: boolean;
};

const setup = ({
  dashboard = DASHBOARD,
  isDashboardFound = true,
}: SetupOpts = {}) => {
  if (isDashboardFound) {
    setupDashboardEndpoints(dashboard);
  } else {
    setupDashboardNotFoundEndpoint(dashboard);
  }
  const { result, router } = renderHookWithProviders(
    () => useNavigateToDashboardQuestion(),
    { withRouter: true },
  );
  return {
    navigateToDashboardQuestion: result.current,
    router: checkNotNull(router),
  };
};

const getDashboardFetches = () =>
  fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD.id}`);

describe("useNavigateToDashboardQuestion", () => {
  it("opens the dashboard in edit mode, on the tab, at the question's card", async () => {
    const { navigateToDashboardQuestion, router } = setup();

    await act(() =>
      navigateToDashboardQuestion({ dashboardId: 3, cardId: 1, tabId: 4 }),
    );

    expect(router.location.pathname).toBe("/dashboard/3-growth");
    expect(router.location.search).toBe("?tab=4");
    expect(router.location.hash).toBe("#edit&scrollTo=9");
  });

  it("loads the dashboard again each time, since a cached one may not have the card yet", async () => {
    const { navigateToDashboardQuestion } = setup();

    await act(() => navigateToDashboardQuestion({ dashboardId: 3, cardId: 1 }));
    await act(() => navigateToDashboardQuestion({ dashboardId: 3, cardId: 1 }));

    expect(getDashboardFetches()).toHaveLength(2);
  });

  it("opens the dashboard without scrolling when the card isn't on it", async () => {
    const { navigateToDashboardQuestion, router } = setup();

    await act(() => navigateToDashboardQuestion({ dashboardId: 3, cardId: 2 }));

    expect(router.location.pathname).toBe("/dashboard/3-growth");
    expect(router.location.hash).toBe("#edit");
  });

  it("opens the dashboard without scrolling when it can't be loaded", async () => {
    const { navigateToDashboardQuestion, router } = setup({
      isDashboardFound: false,
    });

    await act(() =>
      navigateToDashboardQuestion({ dashboardId: 3, cardId: 1, tabId: 4 }),
    );

    expect(router.location.pathname).toBe("/dashboard/3");
    expect(router.location.search).toBe("?tab=4");
    expect(router.location.hash).toBe("#edit");
  });
});
