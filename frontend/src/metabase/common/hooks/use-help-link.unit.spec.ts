import { setupBugReportingDetailsEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderHookWithProviders, waitFor } from "__support__/ui";
import type { HelpLinkSetting } from "metabase-types/api";
import {
  createMockMetabaseInfo,
  createMockTokenStatus,
  createMockUser,
  createMockVersion,
} from "metabase-types/api/mocks";

import { useHelpLink } from "./use-help-link";

type SetupOpts = {
  customLinkDestination?: string;
  helpLinkSetting?: HelpLinkSetting;
  isAdmin?: boolean;
  isPaidPlan?: boolean;
};

function setup({
  customLinkDestination,
  helpLinkSetting = "metabase",
  isAdmin = false,
  isPaidPlan = false,
}: SetupOpts = {}) {
  const storeInitialState = createMockState({
    currentUser: createMockUser({ is_superuser: isAdmin }),
    settings: mockSettings({
      "token-status": isPaidPlan
        ? createMockTokenStatus({ valid: true })
        : undefined,
      version: createMockVersion({ tag: "0.2" }),
      "help-link-custom-destination": customLinkDestination,
      "help-link": helpLinkSetting,
    }),
  });
  return renderHookWithProviders(() => useHelpLink(), { storeInitialState });
}

const defaultHelpLink =
  "https://www.metabase.com/help?utm_source=in-product&utm_medium=menu&utm_campaign=help&instance_version=0.2";
const premiumHelpLink =
  "https://www.metabase.com/help-premium?utm_source=in-product&utm_medium=menu&utm_campaign=help&instance_version=0.2";

describe("useHelpLink", () => {
  beforeEach(() => {
    setupBugReportingDetailsEndpoint();
  });

  it.each([
    { isAdmin: true, isPaidPlan: false },
    { isAdmin: false, isPaidPlan: true },
    { isAdmin: false, isPaidPlan: false },
  ])(
    "returns the standard link for isAdmin=$isAdmin and isPaidPlan=$isPaidPlan",
    ({ isAdmin, isPaidPlan }) => {
      const { result } = setup({ isAdmin, isPaidPlan });

      expect(result.current.href).toBe(defaultHelpLink);
      expect(result.current.visible).toBe(true);
    },
  );

  it("includes diagnostics in the premium help link for paid admins", async () => {
    const { result } = setup({ isAdmin: true, isPaidPlan: true });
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
      isAdmin: true,
      isPaidPlan: true,
      helpLinkSetting: "hidden",
    });

    expect(result.current.visible).toBe(false);
  });

  it("preserves the custom destination for paid admins", () => {
    const { result } = setup({
      isAdmin: true,
      isPaidPlan: true,
      customLinkDestination: "https://custom-destination.com/help",
      helpLinkSetting: "custom",
    });

    expect(result.current.href).toBe("https://custom-destination.com/help");
    expect(result.current.visible).toBe(true);
  });
});
