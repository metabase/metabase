import userEvent from "@testing-library/user-event";

import { setupRevertRevisionErrorEndpoint } from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import * as Analytics from "metabase/analytics";
import type { Dashboard } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockDashboard,
  createMockDashboardCard,
} from "metabase-types/api/mocks";
import { createMockRevision } from "metabase-types/api/mocks/revision";

import { setup } from "./setup";

jest.mock("metabase/common/utils/dashboard", () => ({
  ...jest.requireActual("metabase/common/utils/dashboard"),
  DASHBOARD_DESCRIPTION_MAX_LENGTH: 20,
}));

describe("DashboardInfoSidebar", () => {
  it("should render the component", async () => {
    await setup();

    expect(screen.getByText("Info")).toBeInTheDocument();
    expect(screen.getByTestId("sidesheet")).toBeInTheDocument();
  });

  it("should render sections instead of tabs", async () => {
    await setup();

    expect(screen.queryByRole("tab")).not.toBeInTheDocument();
    ["Description", "Details", "Contents", "History"].forEach((title) => {
      expect(screen.getByText(title)).toBeInTheDocument();
    });
    const descriptionSection = screen
      .getAllByTestId("sidebar-section")
      .find((section) =>
        within(section).queryByRole("heading", { name: "Description" }),
      );
    expect(descriptionSection).toHaveStyle({
      "--stack-gap": "var(--mantine-spacing-lg)",
    });
    expect(screen.getByTestId("dashboard-history-list")).toBeInTheDocument();
  });

  it("should track reverting to an old version and show the revert error in a toast", async () => {
    const trackSimpleEvent = jest.spyOn(Analytics, "trackSimpleEvent");
    setupRevertRevisionErrorEndpoint({
      message: "Cannot revert: missing dashboard",
    });
    await setup({
      revisions: [
        createMockRevision({
          id: 2,
          description: "renamed this",
          is_creation: false,
        }),
        createMockRevision({ id: 1 }),
      ],
    });

    await userEvent.click(await screen.findByTestId("question-revert-button"));

    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "revert_version_clicked",
      event_detail: "dashboard",
    });
    expect(
      within(await screen.findByTestId("toast-undo")).getByText(
        "Cannot revert: missing dashboard",
      ),
    ).toBeInTheDocument();
  });

  it("should never show an Insights link in OSS, even to admins", async () => {
    await setup({ user: { is_superuser: true } });

    expect(await screen.findByText("Details")).toBeVisible();
    expect(
      screen.queryByRole("link", { name: /Insights/i }),
    ).not.toBeInTheDocument();
  });

  it("should list the dashboard's cards under Contents", async () => {
    const card = createMockCard({ id: 1, name: "Orders by month" });
    await setup({
      dashboard: createMockDashboard({
        dashcards: [createMockDashboardCard({ card_id: card.id, card })],
      }),
    });

    expect(
      screen.getByRole("link", { name: /Orders by month/ }),
    ).toBeInTheDocument();
  });

  it("should close when clicking the close button", async () => {
    const { onClose } = await setup();
    await userEvent.click(screen.getByRole("button", { name: "Close" }));

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
  });

  it("should allow to set description", async () => {
    const { dashboard, setDashboardAttribute } = await setup();

    await userEvent.click(screen.getByTestId("editable-text"));
    await userEvent.type(
      screen.getByPlaceholderText("Add description"),
      "some description",
    );
    await userEvent.tab();

    expect(setDashboardAttribute).toHaveBeenCalledWith({
      id: dashboard.id,
      attributes: { description: "some description" },
    });
  });

  it("should validate description length", async () => {
    const expectedErrorMessage = "Must be 20 characters or less";
    const { setDashboardAttribute } = await setup();

    await userEvent.click(screen.getByTestId("editable-text"));
    await userEvent.type(
      screen.getByPlaceholderText("Add description"),
      "in incididunt incididunt laboris ut elit culpa sit dolor amet",
    );
    await userEvent.tab();

    expect(screen.getByText(expectedErrorMessage)).toBeInTheDocument();

    await userEvent.click(screen.getByTestId("editable-text"));
    expect(screen.queryByText(expectedErrorMessage)).not.toBeInTheDocument();

    await userEvent.tab();
    expect(screen.getByText(expectedErrorMessage)).toBeInTheDocument();

    expect(setDashboardAttribute).not.toHaveBeenCalled();
  });

  it("should allow to clear description", async () => {
    const { dashboard, setDashboardAttribute } = await setup({
      dashboard: createMockDashboard({ description: "some description" }),
    });

    await userEvent.click(screen.getByTestId("editable-text"));
    await userEvent.clear(screen.getByPlaceholderText("Add description"));
    await userEvent.tab();

    expect(setDashboardAttribute).toHaveBeenCalledWith({
      id: dashboard.id,
      attributes: { description: "" },
    });
  });

  it("should show last edited info", async () => {
    await setup({
      dashboard: createMockDashboard({
        "last-edit-info": {
          timestamp: "1793-09-22T00:00:00",
          first_name: "Frodo",
          last_name: "Baggins",
          email: "dontlikejewelry@example.com",
          id: 7,
        },
      }),
    });
    expect(screen.getByText("Last edited")).toBeInTheDocument();
    expect(screen.getByText("September 22, 1793")).toBeInTheDocument();
    expect(screen.getByText("by Frodo Baggins")).toBeInTheDocument();
  });

  it("should show creator info", async () => {
    await setup({
      dashboard: createMockDashboard({
        creator_id: 1,
        "last-edit-info": {
          timestamp: "1793-09-22T00:00:00",
          first_name: "Frodo",
          last_name: "Baggins",
          email: "dontlikejewelry@example.com",
          id: 7,
        },
      }),
    });

    expect(await screen.findByText("Created")).toBeInTheDocument();
    expect(await screen.findByText("January 1, 2024")).toBeInTheDocument();
    expect(screen.getByText("by Testy Tableton")).toBeInTheDocument();
  });

  it("should show collection", async () => {
    await setup({
      dashboard: createMockDashboard({
        collection: createMockCollection({
          name: "My little collection ",
        }),
      }),
    });

    expect(screen.getByText("Saved in")).toBeInTheDocument();
    expect(await screen.findByText("My little collection")).toBeInTheDocument();
  });

  it("should show root collection", async () => {
    await setup({
      dashboard: createMockDashboard({
        collection_id: null,
        collection: createMockCollection({
          name: "Our analytics",
          // @ts-expect-error - ye olde null root collection bugbear
          id: null,
        }),
      }),
    });

    expect(screen.getByText("Saved in")).toBeInTheDocument();
    expect(await screen.findByText("Our analytics")).toHaveAttribute(
      "href",
      "/collection/root",
    );
  });

  it("should not show Visibility section when not shared publicly", async () => {
    await setup();
    expect(screen.queryByText("Visibility")).not.toBeInTheDocument();
  });

  it("should show Visibility section when dashboard has a public link", async () => {
    await setup({ dashboard: createMockDashboard({ public_uuid: "123" }) });
    expect(screen.getByText("Visibility")).toBeInTheDocument();
  });

  it("should show visibility section when embedding is enabled", async () => {
    await setup({ dashboard: createMockDashboard({ enable_embedding: true }) });
    expect(screen.getByText("Visibility")).toBeInTheDocument();
    expect(screen.getByText("Embedded")).toBeInTheDocument();
  });

  describe("DashboardInfoSidebar > enterprise", () => {
    describe("entity id display", () => {
      it("should not show entity ids without serialization feature", async () => {
        const dashboard = createMockDashboard({
          // Unjustified type cast. FIXME
          entity_id: "jenny8675309" as Dashboard["entity_id"],
        });
        await setup({ dashboard });

        expect(screen.queryByText("Entity ID info")).not.toBeInTheDocument();
        expect(screen.queryByText("jenny8675309")).not.toBeInTheDocument();
      });
    });
  });
});
