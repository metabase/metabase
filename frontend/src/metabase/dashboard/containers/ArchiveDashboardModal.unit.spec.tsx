import {
  setupDashboardEndpoints,
  setupDashboardNotFoundEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, within } from "__support__/ui";
import { Route } from "metabase/router";
import { createMockDashboard } from "metabase-types/api/mocks";

import { ArchiveDashboardModalConnectedInner } from "./ArchiveDashboardModal";

const TEST_DASHBOARD = createMockDashboard({ id: 1, name: "Sales overview" });

const setup = ({
  slug = "1-sales-overview",
  onClose = jest.fn(),
}: {
  slug?: string;
  onClose?: () => void;
} = {}) => {
  const modal = <ArchiveDashboardModalConnectedInner onClose={onClose} />;
  renderWithProviders(
    <>
      <Route path="/dashboard" element={modal} />
      <Route path="/dashboard/:slug" element={modal} />
    </>,
    {
      withRouter: true,
      initialRoute: slug ? `/dashboard/${slug}` : "/dashboard",
    },
  );

  return { onClose };
};

describe("ArchiveDashboardModalConnected", () => {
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
