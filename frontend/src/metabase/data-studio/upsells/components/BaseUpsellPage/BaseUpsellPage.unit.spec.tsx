import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupTrialAvailableEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { BaseUpsellPage } from "./BaseUpsellPage";

type SetupOpts = {
  isHosted: boolean;
};

const setup = ({ isHosted }: SetupOpts) => {
  setupEnterpriseOnlyPlugin("license");
  setupTrialAvailableEndpoint({ available: false, plan_alias: "pro-cloud" });

  return renderWithProviders(
    <BaseUpsellPage
      campaign="data-studio"
      location="data-studio-upsell"
      header="Data Studio"
      title="Test title"
      description="Test description"
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
        settings: mockSettings({
          "is-hosted?": isHosted,
          "token-features": createMockTokenFeatures({ hosting: isHosted }),
        }),
      }),
      withRouter: true,
    },
  );
};

describe("BaseUpsellPage (data studio)", () => {
  it("links unlicensed self-hosted admins to the store upgrade entry point", () => {
    setup({ isHosted: false });

    expect(
      screen.queryByRole("button", { name: "Upgrade to Pro" }),
    ).not.toBeInTheDocument();
    const link = screen.getByRole("link", { name: "Upgrade to Pro" });
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
    const url = new URL(link.getAttribute("href") ?? "");
    expect(url.pathname).toBe("/upgrade");
    expect(url.searchParams.get("utm_content")).toBe("data-studio-upsell");
    expect(url.searchParams.has("next")).toBe(false);
  });

  it("opens the upgrade modal on hosted instances", async () => {
    const { store } = setup({ isHosted: true });

    await userEvent.click(
      await screen.findByRole("button", { name: "Upgrade to Pro" }),
    );

    expect(store.getState().modal.id).toBe("upgrade");
  });
});
