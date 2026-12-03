import type { ReactElement } from "react";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { ApiKeyUsageUpsellPage } from "metabase/monitor/api-key-usage/ApiKeyUsageUpsellPage";
import { ContentDiagnosticsUpsellPage } from "metabase/monitor/content-diagnostics/ContentDiagnosticsUpsellPage";
import { DependencyDiagnosticsUpsellPage } from "metabase/monitor/dependency-diagnostics/DependencyDiagnosticsUpsellPage";
import { SessionManagementUpsellPage } from "metabase/monitor/session-management/SessionManagementUpsellPage";
import { MonitorUpsell } from "metabase/monitor/tools/components/MonitorUpsell/MonitorUpsell";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { BaseUpsellPage } from "./BaseUpsellPage";

type SetupOpts = {
  page?: ReactElement;
};

const setup = ({
  page = (
    <BaseUpsellPage
      campaign="monitor"
      location="monitor-upsell"
      header="Monitor"
      title="Test title"
      description="Test description"
    />
  ),
}: SetupOpts = {}) => {
  setupEnterpriseOnlyPlugin("license");

  return renderWithProviders(page, {
    storeInitialState: createMockState({
      currentUser: createMockUser({ is_superuser: true }),
      settings: mockSettings({
        "is-hosted?": false,
        "token-features": createMockTokenFeatures(),
      }),
    }),
  });
};

const getUpgradeLinkUrl = () =>
  new URL(
    screen.getByRole("link", { name: "Upgrade to Pro" }).getAttribute("href") ??
      "",
  );

describe("BaseUpsellPage (monitor)", () => {
  it("links unlicensed self-hosted admins to the store upgrade entry point", () => {
    setup();

    expect(
      screen.queryByRole("button", { name: "Upgrade to Pro" }),
    ).not.toBeInTheDocument();
    const link = screen.getByRole("link", { name: "Upgrade to Pro" });
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
    const url = new URL(link.getAttribute("href") ?? "");
    expect(url.origin + url.pathname).toBe(
      "https://store.staging.metabase.com/upgrade",
    );
    expect(url.searchParams.get("utm_campaign")).toBe("monitor");
    expect(url.searchParams.get("utm_content")).toBe("monitor-upsell");
    expect(url.searchParams.get("email")).toBe("user@metabase.test");
    expect(url.searchParams.has("next")).toBe(false);
  });

  // The store picks the landing page from these values
  it.each([
    {
      page: <DependencyDiagnosticsUpsellPage />,
      location: "data-studio-dependency-diagnostics-page",
      feature: null,
    },
    {
      page: <ApiKeyUsageUpsellPage />,
      location: "monitor-api-key-usage-page",
      feature: null,
    },
    {
      page: <ContentDiagnosticsUpsellPage />,
      location: "monitor-content-diagnostics-page",
      feature: "content_diagnostics",
    },
    {
      page: <SessionManagementUpsellPage />,
      location: "monitor-session-management-page",
      feature: "session-management",
    },
    {
      page: <MonitorUpsell />,
      location: "settings-tools",
      feature: "audit_app",
    },
  ])(
    "sends $location with feature $feature to the store",
    ({ page, location, feature }) => {
      setup({ page });

      const url = getUpgradeLinkUrl();
      expect(url.origin + url.pathname).toBe(
        "https://store.staging.metabase.com/upgrade",
      );
      expect(url.searchParams.get("utm_content")).toBe(location);
      expect(url.searchParams.get("feature")).toBe(feature);
    },
  );
});
