import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { MetabotUpsellPage } from "./MetabotUpsellPage";

const STORE_ORIGIN = "https://test-store.metabase.com";
const ORIGINAL_WINDOW_OPEN = window.open;

const setup = () => {
  setupEnterpriseOnlyPlugin("license");
  const mockWindowOpen = jest.fn((_url: string, _target: string) => null);
  Object.defineProperty(window, "open", {
    value: mockWindowOpen,
    writable: true,
  });

  renderWithProviders(
    <MetabotUpsellPage
      campaign="metabot"
      location="metabot-upsell"
      title="Test title"
      description="Test description"
      image=""
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
        settings: mockSettings({
          "is-hosted?": false,
          "store-url": STORE_ORIGIN,
          "token-features": createMockTokenFeatures(),
        }),
      }),
    },
  );

  return { mockWindowOpen };
};

describe("MetabotUpsellPage", () => {
  afterEach(() => {
    window.open = ORIGINAL_WINDOW_OPEN;
  });

  it("opens the store checkout for unlicensed self-hosted admins", async () => {
    const { mockWindowOpen } = setup();

    expect(
      screen.queryByRole("link", { name: "Upgrade to Pro" }),
    ).not.toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "Upgrade to Pro" }),
    );

    expect(mockWindowOpen).toHaveBeenCalledTimes(1);
    const url = new URL(mockWindowOpen.mock.lastCall?.[0] ?? "");
    expect(url.origin + url.pathname).toBe(
      `${STORE_ORIGIN}/checkout/upgrade/self-hosted`,
    );
    expect(url.searchParams.get("utm_campaign")).toBe("metabot");
  });
});
