import userEvent from "@testing-library/user-event";
import type { ReactElement } from "react";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupTrialAvailableEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { DataAppsUpsellPage } from "../../pages/DataAppsUpsellPage";
import { DependenciesUpsellPage } from "../../pages/DependenciesUpsellPage";
import { LibraryUpsellPage } from "../../pages/LibraryUpsellPage";
import { RemoteSyncUpsellPage } from "../../pages/RemoteSyncUpsellPage";
import { SchemaViewerUpsellPage } from "../../pages/SchemaViewerUpsellPage";

import { BaseUpsellPage } from "./BaseUpsellPage";

type SetupOpts = {
  isHosted: boolean;
  page?: ReactElement;
};

const setup = ({
  isHosted,
  page = (
    <BaseUpsellPage
      campaign="data-studio"
      location="data-studio-upsell"
      header="Data Studio"
      title="Test title"
      description="Test description"
    />
  ),
}: SetupOpts) => {
  setupEnterpriseOnlyPlugin("license");
  setupTrialAvailableEndpoint({ available: false, plan_alias: "pro-cloud" });

  return renderWithProviders(page, {
    storeInitialState: createMockState({
      currentUser: createMockUser({ is_superuser: true }),
      settings: mockSettings({
        "is-hosted?": isHosted,
        "token-features": createMockTokenFeatures({ hosting: isHosted }),
      }),
    }),
    withRouter: true,
  });
};

const getUpgradeLinkUrl = () =>
  new URL(
    screen.getByRole("link", { name: "Upgrade to Pro" }).getAttribute("href") ??
      "",
  );

describe("BaseUpsellPage (data studio)", () => {
  it("links unlicensed self-hosted admins to the store upgrade entry point", () => {
    setup({ isHosted: false });

    expect(
      screen.queryByRole("button", { name: "Upgrade to Pro" }),
    ).not.toBeInTheDocument();
    const link = screen.getByRole("link", { name: "Upgrade to Pro" });
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
    const url = new URL(link.getAttribute("href") ?? "");
    expect(url.origin + url.pathname).toBe(
      "https://store.staging.metabase.com/upgrade",
    );
    expect(url.searchParams.get("utm_campaign")).toBe("data-studio");
    expect(url.searchParams.get("utm_content")).toBe("data-studio-upsell");
    expect(url.searchParams.get("email")).toBe("user@metabase.test");
    expect(url.searchParams.has("next")).toBe(false);
  });

  // The store picks the landing page from these values
  it.each([
    {
      page: <DataAppsUpsellPage />,
      location: "data-studio-data-apps-page",
      feature: "data-apps",
    },
    {
      page: <DependenciesUpsellPage />,
      location: "data-studio-dependencies-page",
      feature: "dependencies",
    },
    {
      page: <LibraryUpsellPage />,
      location: "data-studio-library-page",
      feature: "library",
    },
    {
      page: <SchemaViewerUpsellPage />,
      location: "data-studio-schema-viewer-page",
      feature: "schema-viewer",
    },
    {
      page: <RemoteSyncUpsellPage />,
      location: "data-studio-remote-sync",
      feature: "remote_sync",
    },
  ])(
    "sends $location with feature $feature to the store",
    ({ page, location, feature }) => {
      setup({ isHosted: false, page });

      const url = getUpgradeLinkUrl();
      expect(url.origin + url.pathname).toBe(
        "https://store.staging.metabase.com/upgrade",
      );
      expect(url.searchParams.get("utm_content")).toBe(location);
      expect(url.searchParams.get("feature")).toBe(feature);
    },
  );

  it("opens the upgrade modal on hosted instances", async () => {
    const { store } = setup({ isHosted: true });

    await userEvent.click(
      await screen.findByRole("button", { name: "Upgrade to Pro" }),
    );

    expect(store.getState().modal.id).toBe("upgrade");
  });
});
