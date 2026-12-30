import { createMockSettingsState, createMockState } from "__support__/state";
import { renderHookWithProviders } from "__support__/ui";
import { withUserDetails, withUtmParams } from "metabase/selectors/settings";
import { createMockUser } from "metabase-types/api/mocks";

import { useStoreUrl } from "./use-store-url";

type SetupOpts = {
  storeUrl: string;
};

const setup = ({ storeUrl }: SetupOpts) =>
  renderHookWithProviders(
    () =>
      useStoreUrl(
        "account/storage",
        withUserDetails,
        withUtmParams({ campaign: "storage", location: "settings" }),
      ),
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ email: "jane@example.com" }),
        settings: createMockSettingsState({ "store-url": storeUrl }),
      }),
    },
  );

describe("useStoreUrl", () => {
  it("applies every modifier to the store path", () => {
    const { result } = setup({ storeUrl: "https://test-store.metabase.com" });

    const url = new URL(result.current);
    expect(url.origin + url.pathname).toBe(
      "https://test-store.metabase.com/account/storage",
    );
    expect(url.searchParams.get("email")).toBe("jane@example.com");
    expect(url.searchParams.get("utm_campaign")).toBe("storage");
  });

  it("keeps the path on the default store when the store URL is invalid", () => {
    const { result } = setup({ storeUrl: "false" });

    const url = new URL(result.current);
    expect(url.origin + url.pathname).toBe(
      "https://store.metabase.com/account/storage",
    );
    expect(url.searchParams.get("email")).toBe("jane@example.com");
  });
});
