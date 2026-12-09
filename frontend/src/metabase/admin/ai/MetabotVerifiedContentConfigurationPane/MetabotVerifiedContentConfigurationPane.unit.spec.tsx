import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { createMockMetabotInfo } from "metabase-types/api/mocks";

import { MetabotVerifiedContentConfigurationPane } from "./MetabotVerifiedContentConfigurationPane";

type SetupOpts = {
  isRemoteSyncEnabled: boolean;
  useVerifiedContent: boolean;
};

function setup({ isRemoteSyncEnabled, useVerifiedContent }: SetupOpts) {
  renderWithProviders(
    <MetabotVerifiedContentConfigurationPane
      metabot={createMockMetabotInfo({
        use_verified_content: useVerifiedContent,
      })}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({ "remote-sync-enabled": isRemoteSyncEnabled }),
      }),
    },
  );
}

const SWITCH_NAME = "Only use verified or curated content";

describe("MetabotVerifiedContentConfigurationPane", () => {
  it("should show switch when remote sync is off", () => {
    setup({ isRemoteSyncEnabled: false, useVerifiedContent: false });
    expect(screen.getByRole("switch", { name: SWITCH_NAME })).not.toBeChecked();
  });

  it("should hide switch when remote sync is on and switch is off", () => {
    setup({ isRemoteSyncEnabled: true, useVerifiedContent: false });
    expect(
      screen.queryByRole("switch", { name: SWITCH_NAME }),
    ).not.toBeInTheDocument();
  });

  it("should keep switch when remote sync is on and switch is on", () => {
    setup({ isRemoteSyncEnabled: true, useVerifiedContent: true });
    expect(screen.getByRole("switch", { name: SWITCH_NAME })).toBeChecked();
  });
});
