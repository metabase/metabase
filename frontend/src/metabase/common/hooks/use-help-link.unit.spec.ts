import { setupBugReportingDetailsEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderHookWithProviders, waitFor } from "__support__/ui";
import type { Settings, User } from "metabase-types/api";
import {
  createMockMetabaseInfo,
  createMockSettings,
  createMockTokenStatus,
  createMockUser,
} from "metabase-types/api/mocks";

import { useHelpLink } from "./use-help-link";

type SetupOpts = {
  user?: User;
  settings?: Settings;
};

function setup({
  user = createMockUser(),
  settings = createMockSettings(),
}: SetupOpts = {}) {
  return renderHookWithProviders(() => useHelpLink(), {
    storeInitialState: createMockState({
      currentUser: user,
      settings: mockSettings(settings),
    }),
  });
}

const defaultHelpLink =
  "https://www.metabase.com/help?utm_source=in-product&utm_medium=menu&utm_campaign=help&instance_version=v1";
const premiumHelpLink =
  "https://www.metabase.com/help-premium?utm_source=in-product&utm_medium=menu&utm_campaign=help&instance_version=v1";

describe("useHelpLink", () => {
  beforeEach(() => {
    setupBugReportingDetailsEndpoint();
  });

  it.each([
    {
      name: "unpaid admins",
      user: createMockUser({ is_superuser: true }),
      settings: createMockSettings(),
    },
    {
      name: "paid regular users",
      user: createMockUser(),
      settings: createMockSettings({
        "token-status": createMockTokenStatus({ valid: true }),
      }),
    },
    {
      name: "unpaid regular users",
      user: createMockUser(),
      settings: createMockSettings(),
    },
  ])("returns the standard link for $name", ({ user, settings }) => {
    const { result } = setup({ user, settings });
    expect(result.current.href).toBe(defaultHelpLink);
    expect(result.current.visible).toBe(true);
  });

  it("includes diagnostics in the premium help link for paid admins", async () => {
    const { result } = setup({
      user: createMockUser({ is_superuser: true }),
      settings: createMockSettings({
        "token-status": createMockTokenStatus({ valid: true }),
      }),
    });
    const diagnostics = encodeURIComponent(
      JSON.stringify(createMockMetabaseInfo()),
    );

    await waitFor(() =>
      expect(result.current.href).toBe(
        `${premiumHelpLink}&diag=${diagnostics}`,
      ),
    );
    expect(result.current.visible).toBe(true);
  });

  it("hides the help link when configured as hidden", () => {
    const { result } = setup({
      user: createMockUser({ is_superuser: true }),
      settings: createMockSettings({
        "token-status": createMockTokenStatus({ valid: true }),
        "help-link": "hidden",
      }),
    });

    expect(result.current.visible).toBe(false);
  });

  it("includes diagnostics in the premium help link when the help link is hidden", async () => {
    const { result } = setup({
      user: createMockUser({ is_superuser: true }),
      settings: createMockSettings({
        "token-status": createMockTokenStatus({ valid: true }),
        "help-link": "hidden",
      }),
    });
    const diagnostics = encodeURIComponent(
      JSON.stringify(createMockMetabaseInfo()),
    );

    await waitFor(() =>
      expect(result.current.href).toBe(
        `${premiumHelpLink}&diag=${diagnostics}`,
      ),
    );
  });

  it("preserves the custom destination for paid admins", () => {
    const { result } = setup({
      user: createMockUser({ is_superuser: true }),
      settings: createMockSettings({
        "token-status": createMockTokenStatus({ valid: true }),
        "help-link-custom-destination": "https://custom-destination.com/help",
        "help-link": "custom",
      }),
    });

    expect(result.current.href).toBe("https://custom-destination.com/help");
    expect(result.current.visible).toBe(true);
  });
});
