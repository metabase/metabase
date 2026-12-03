import { createMockSettingsState, createMockState } from "__support__/state";
import { act, renderHookWithProviders } from "__support__/ui";
import type { UpsellAction } from "metabase/common/components/upsells/components/UpsellCta";
import { createMockUser } from "metabase-types/api/mocks";

import { useDefaultUpsellFlow } from "./use-upgrade-url";

type SetupOpts = {
  isHosted: boolean;
  isAdmin?: boolean;
};

const setup = ({ isHosted, isAdmin = true }: SetupOpts) =>
  renderHookWithProviders(
    () =>
      useDefaultUpsellFlow({
        campaign: "sso",
        location: "settings",
      }),
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({
          is_superuser: isAdmin,
          email: "jane@example.com",
        }),
        settings: createMockSettingsState({
          "is-hosted?": isHosted,
          // admin-only setting
          "store-url": isAdmin
            ? "https://store.staging.metabase.com"
            : undefined,
        }),
      }),
    },
  );

function getCallbackOnClick(upsellAction: UpsellAction) {
  if (upsellAction.kind !== "callback") {
    throw new Error(
      `Expected a callback upsell action, got "${upsellAction.kind}"`,
    );
  }
  return upsellAction.onClick;
}

function getExternalUrl(upsellAction: UpsellAction) {
  if (upsellAction.kind !== "externalLink") {
    throw new Error(
      `Expected an externalLink upsell action, got "${upsellAction.kind}"`,
    );
  }
  return new URL(upsellAction.url);
}

describe("useDefaultUpsellFlow", () => {
  it("opens the upgrade modal on hosted instances", () => {
    const { result, store } = setup({ isHosted: true });

    const onClick = getCallbackOnClick(result.current);
    expect(store.getState().modal.id).toBeNull();

    act(() => onClick());

    expect(store.getState().modal.id).toBe("upgrade");
  });

  it("links self-hosted OSS admins to the store with their details", () => {
    const { result } = setup({ isHosted: false });

    const url = getExternalUrl(result.current);
    expect(url.origin + url.pathname).toBe(
      "https://store.staging.metabase.com/upgrade",
    );
    expect(url.searchParams.get("email")).toBe("jane@example.com");
    expect(url.searchParams.get("utm_campaign")).toBe("sso");
    expect(url.searchParams.get("utm_content")).toBe("settings");
    expect(url.searchParams.has("next")).toBe(false);
  });

  it("links self-hosted OSS non-admins to the store without their details", () => {
    const { result } = setup({ isHosted: false, isAdmin: false });

    const url = getExternalUrl(result.current);
    expect(url.origin + url.pathname).toBe(
      "https://store.metabase.com/upgrade",
    );
    expect(url.searchParams.has("email")).toBe(false);
    expect(url.searchParams.get("utm_campaign")).toBe("sso");
  });
});
