import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { createMockUser } from "metabase-types/api/mocks";

import { SettingsLicense } from "./SettingsLicense";

const setup = () => {
  renderWithProviders(<SettingsLicense />, {
    storeInitialState: createMockState({
      currentUser: createMockUser({ is_superuser: true }),
    }),
  });
};

describe("SettingsLicense", () => {
  it("links to the store upgrade entry point with the license location", () => {
    setup();

    const url = new URL(
      screen
        .getByRole("link", { name: "Explore our paid plans" })
        .getAttribute("href") ?? "",
    );
    expect(url.origin + url.pathname).toBe(
      "https://store.staging.metabase.com/upgrade",
    );
    expect(url.searchParams.get("utm_content")).toBe("license");
    expect(url.searchParams.get("email")).toBe("user@metabase.test");
  });
});
