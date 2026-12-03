import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { BaseUpsellPage } from "./BaseUpsellPage";

const setup = () => {
  setupEnterpriseOnlyPlugin("license");

  return renderWithProviders(
    <BaseUpsellPage
      campaign="monitor"
      location="monitor-upsell"
      header="Monitor"
      title="Test title"
      description="Test description"
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
        settings: mockSettings({
          "is-hosted?": false,
          "token-features": createMockTokenFeatures(),
        }),
      }),
    },
  );
};

describe("BaseUpsellPage (monitor)", () => {
  it("links unlicensed self-hosted admins to the store upgrade entry point", () => {
    setup();

    expect(
      screen.queryByRole("button", { name: "Upgrade to Pro" }),
    ).not.toBeInTheDocument();
    const link = screen.getByRole("link", { name: "Upgrade to Pro" });
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
    const url = new URL(link.getAttribute("href") ?? "");
    expect(url.pathname).toBe("/upgrade");
    expect(url.searchParams.get("utm_content")).toBe("monitor-upsell");
    expect(url.searchParams.has("next")).toBe(false);
  });
});
