import userEvent from "@testing-library/user-event";

import { screen, within } from "__support__/ui";
import type { Dashboard } from "metabase-types/api";
import {
  createMockDashboard,
  createMockDashboardTab,
  createMockModerationReview,
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import { createMockEntityId } from "metabase-types/api/mocks/entity-id";

import type { SetupOpts } from "./setup";
import { setup } from "./setup";

const setupEnterprise = (opts: SetupOpts) => {
  return setup({
    ...opts,
    settings: createMockSettings({
      "token-features": createMockTokenFeatures({
        content_verification: true,
        cache_granular_controls: true,
        serialization: true,
        audit_app: true,
      }),
    }),
    enterprisePlugins: ["official_collections"],
  });
};

describe("DashboardInfoSidebar > enterprise", () => {
  describe("entity id display", () => {
    it("should show entity ids in the footer with the serialization feature", async () => {
      const dashboard = createMockDashboard({
        // Unjustified type cast. FIXME
        entity_id: "jenny8675309" as Dashboard["entity_id"],
      });
      await setupEnterprise({ dashboard });

      await userEvent.click(
        screen.getByRole("button", { name: "Entity ID info" }),
      );

      expect(await screen.findByText("This dashboard")).toBeInTheDocument();
      expect(screen.getByText("jenny8675309")).toBeInTheDocument();
    });

    it("should list the dashboard's tabs with their entity ids", async () => {
      const tabs = [
        createMockDashboardTab({
          id: 1,
          name: "Tab 1",
          entity_id: createMockEntityId("tab-1-entity-id"),
        }),
        createMockDashboardTab({
          id: 2,
          name: "Tab 2",
          entity_id: createMockEntityId("tab-2-entity-id"),
        }),
      ];
      await setupEnterprise({ dashboard: createMockDashboard({ tabs }) });

      await userEvent.click(
        screen.getByRole("button", { name: "Entity ID info" }),
      );

      const labels = await screen.findAllByRole("term");
      expect(labels.map((label) => label.textContent)).toEqual([
        "This dashboard",
        "Tab 1",
        "Tab 2",
      ]);
      tabs.forEach((tab) => {
        expect(screen.getByText(String(tab.entity_id))).toBeInTheDocument();
      });
    });
  });

  describe("Insights link", () => {
    const setupWithAuditApp = (opts: SetupOpts) =>
      setup({
        ...opts,
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({ audit_app: true }),
        }),
        enterprisePlugins: ["audit_app", "official_collections"],
      });

    it("should show an Insights link to users who can see usage analytics", async () => {
      await setupWithAuditApp({ dashboard: createMockDashboard({ id: 2 }) });

      expect(
        await screen.findByRole("link", { name: /Insights/i }),
      ).toHaveAttribute("href", "/dashboard/201?dashboard_id=2");
    });

    it("should not show an Insights link to users without access to usage analytics", async () => {
      await setupWithAuditApp({
        dashboard: createMockDashboard({ id: 2 }),
        auditInfo: {},
      });

      expect(await screen.findByText("Details")).toBeVisible();
      expect(
        screen.queryByRole("link", { name: /Insights/i }),
      ).not.toBeInTheDocument();
    });
  });

  describe("verification history", () => {
    const setupWithVerification = ({
      isSyncedContentOfficial,
    }: {
      isSyncedContentOfficial: boolean;
    }) =>
      setup({
        dashboard: createMockDashboard({
          moderation_reviews: [createMockModerationReview()],
        }),
        settings: createMockSettings({
          "token-features": createMockTokenFeatures({
            content_verification: true,
          }),
          "git-sync-enabled": isSyncedContentOfficial,
          "git-sync-mark-official": isSyncedContentOfficial,
        }),
        enterprisePlugins: ["content_verification"],
      });

    it("should show verification events", async () => {
      await setupWithVerification({ isSyncedContentOfficial: false });

      const history = await screen.findByTestId("dashboard-history-list");
      expect(within(history).getByText(/verified this/)).toBeInTheDocument();
    });

    it("should not show verification events when synced content is official", async () => {
      await setupWithVerification({ isSyncedContentOfficial: true });

      const history = await screen.findByTestId("dashboard-history-list");
      expect(
        within(history).queryByText(/verified this/),
      ).not.toBeInTheDocument();
    });
  });
});
