import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { createMockMetabotInfo } from "metabase-types/api/mocks";

import { MetabotVerifiedContentConfigurationPane } from "./MetabotVerifiedContentConfigurationPane";

type SetupOpts = {
  useVerifiedContent: boolean;
  isRemoteSyncEnabled?: boolean;
};

function setup({ useVerifiedContent, isRemoteSyncEnabled = false }: SetupOpts) {
  renderWithProviders(
    <MetabotVerifiedContentConfigurationPane
      metabot={createMockMetabotInfo({
        use_verified_content: useVerifiedContent,
      })}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({ "git-sync-enabled": isRemoteSyncEnabled }),
      }),
    },
  );
}

const SWITCH_NAME = "Only use verified or curated content";

describe("MetabotVerifiedContentConfigurationPane", () => {
  it("should show unchecked switch when setting is off", () => {
    setup({ useVerifiedContent: false });
    expect(screen.getByRole("switch", { name: SWITCH_NAME })).not.toBeChecked();
  });

  it("should show checked switch when setting is on", () => {
    setup({ useVerifiedContent: true });
    expect(screen.getByRole("switch", { name: SWITCH_NAME })).toBeChecked();
  });

  it("should count official collections while Git integration is off", () => {
    setup({ useVerifiedContent: true });
    expect(
      screen.getByText(
        /verified, in an official or synced collection, or published/,
      ),
    ).toBeInTheDocument();
  });

  it("should count synced collections while Git integration is on", () => {
    setup({ useVerifiedContent: true, isRemoteSyncEnabled: true });
    expect(
      screen.getByText(/verified, in a synced collection, or published/),
    ).toBeInTheDocument();
    expect(
      screen.getByText(/an Official badge alone doesn't count/),
    ).toBeInTheDocument();
  });
});
