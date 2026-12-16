import { renderWithProviders, screen } from "__support__/ui";
import { createMockMetabotInfo } from "metabase-types/api/mocks";

import { MetabotVerifiedContentConfigurationPane } from "./MetabotVerifiedContentConfigurationPane";

type SetupOpts = {
  useVerifiedContent: boolean;
};

function setup({ useVerifiedContent }: SetupOpts) {
  renderWithProviders(
    <MetabotVerifiedContentConfigurationPane
      metabot={createMockMetabotInfo({
        use_verified_content: useVerifiedContent,
      })}
    />,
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
});
