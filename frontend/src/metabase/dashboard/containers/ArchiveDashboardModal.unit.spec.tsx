import fetchMock from "fetch-mock";

import {
  setupDashboardEndpoints,
  setupDashboardNotFoundEndpoint,
} from "__support__/server-mocks";
import { createMockDashboardState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { Route } from "metabase/router";
import type { Dashboard } from "metabase-types/api";
import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
} from "metabase-types/api/mocks";

import { ArchiveDashboardModalConnectedInner } from "./ArchiveDashboardModal";

const TEST_DASHBOARD = createMockDashboard({ id: 1, name: "Sales overview" });

type SetupOpts = {
  slug?: string;
  onClose?: () => void;
  /** The dashboard already open under the modal, if any. */
  openDashboard?: Dashboard;
};

const setup = ({
  slug = "1-sales-overview",
  onClose = jest.fn(),
  openDashboard,
}: SetupOpts = {}) => {
  const modal = <ArchiveDashboardModalConnectedInner onClose={onClose} />;
  renderWithProviders(
    <>
      <Route path="/dashboard" element={modal} />
      <Route path="/dashboard/:slug" element={modal} />
    </>,
    {
      withRouter: true,
      initialRoute: slug ? `/dashboard/${slug}` : "/dashboard",
      storeInitialState: openDashboard && {
        dashboard: createMockDashboardState({
          dashboardId: openDashboard.id,
          dashboards: {
            [openDashboard.id]: {
              ...openDashboard,
              dashcards: openDashboard.dashcards.map(({ id }) => id),
            },
          },
          dashcards: Object.fromEntries(
            openDashboard.dashcards.map((dashcard) => [dashcard.id, dashcard]),
          ),
        }),
      },
    },
  );

  return { onClose };
};

describe("ArchiveDashboardModalConnected", () => {
  it("uses the dashboard open under it, so it can be used at once", () => {
    const card = createMockCard({ dashboard_id: TEST_DASHBOARD.id });
    setup({
      openDashboard: {
        ...TEST_DASHBOARD,
        dashcards: [createMockDashboardCard({ card_id: card.id, card })],
      },
    });

    const modal = screen.getByRole("dialog");
    expect(
      within(modal).getByText(
        "This will trash the dashboard and the questions that are saved in it. Are you sure you want to do this?",
      ),
    ).toBeInTheDocument();
    expect(
      within(modal).getByRole("button", { name: "Move to trash" }),
    ).toBeEnabled();
    expect(fetchMock.callHistory.called("path:/api/dashboard/1")).toBe(false);
  });

  it("fetches the dashboard from the slug and renders the archive modal", async () => {
    setupDashboardEndpoints(TEST_DASHBOARD);

    setup();

    expect(
      await screen.findByText("Are you sure you want to do this?"),
    ).toBeInTheDocument();
    expect(
      screen.getByText("Move this dashboard to trash?"),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Move to trash" })).toBeEnabled();
  });

  it("shows the modal with a loading skeleton while the dashboard is loading", () => {
    setupDashboardEndpoints(TEST_DASHBOARD);

    setup();

    const modal = screen.getByRole("dialog");
    expect(modal).toHaveTextContent("Move this dashboard to trash?");
    expect(within(modal).getByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      within(modal).getByRole("button", { name: "Move to trash" }),
    ).toBeDisabled();
    expect(
      screen.queryByText("Are you sure you want to do this?"),
    ).not.toBeInTheDocument();
  });

  it("keeps the same modal open once the dashboard loads, enabling its button", async () => {
    setupDashboardEndpoints(TEST_DASHBOARD);

    setup();

    const modal = screen.getByRole("dialog");
    const button = within(modal).getByRole("button", { name: "Move to trash" });
    expect(button).toBeDisabled();

    expect(
      await within(modal).findByText("Are you sure you want to do this?"),
    ).toBeInTheDocument();
    expect(modal).toBeInTheDocument();
    expect(button).toBeInTheDocument();
    expect(button).toBeEnabled();
    expect(
      within(modal).queryByTestId("loading-indicator"),
    ).not.toBeInTheDocument();
  });

  it("moves focus into the modal while the dashboard is loading", async () => {
    setupDashboardEndpoints(TEST_DASHBOARD, { delay: 1000 });

    setup();

    const modal = screen.getByRole("dialog");
    await waitFor(() =>
      expect(modal.contains(document.activeElement)).toBe(true),
    );
    expect(
      within(modal).getByRole("button", { name: "Move to trash" }),
    ).toBeDisabled();
  });

  it("shows an error and does not render the modal when the dashboard cannot be found", async () => {
    setupDashboardNotFoundEndpoint(TEST_DASHBOARD);

    setup();

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(
      screen.queryByText("Move this dashboard to trash?"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing when the slug has no id", () => {
    setup({ slug: "" });

    expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
    expect(
      screen.queryByText("Move this dashboard to trash?"),
    ).not.toBeInTheDocument();
  });
});
