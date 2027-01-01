import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { createMockMetabotInfo } from "metabase-types/api/mocks";

import { MetabotVerifiedContentConfigurationPane } from "./MetabotVerifiedContentConfigurationPane";

type SetupOpts = {
  useVerifiedContent: boolean;
  gitSyncEnabled?: boolean;
  markSyncedContentOfficial?: boolean;
};

function setup({
  useVerifiedContent,
  gitSyncEnabled = false,
  markSyncedContentOfficial = false,
}: SetupOpts) {
  renderWithProviders(
    <MetabotVerifiedContentConfigurationPane
      metabot={createMockMetabotInfo({
        use_verified_content: useVerifiedContent,
      })}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "git-sync-enabled": gitSyncEnabled,
          "git-sync-mark-official": markSyncedContentOfficial,
        }),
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

  it("describes synced collections when they are marked official", () => {
    setup({
      useVerifiedContent: true,
      gitSyncEnabled: true,
      markSyncedContentOfficial: true,
    });
    expect(
      screen.getByText(
        /content in synced collections or published to the library/,
      ),
    ).toBeInTheDocument();
  });

  it("describes verified items and official collections with the Git sync switch off", () => {
    setup({ useVerifiedContent: true, gitSyncEnabled: true });
    expect(
      screen.getByText(/verified, in an official collection, or published/),
    ).toBeInTheDocument();
  });
});
