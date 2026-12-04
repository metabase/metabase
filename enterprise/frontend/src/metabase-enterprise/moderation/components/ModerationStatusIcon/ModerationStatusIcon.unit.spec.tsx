import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { getIcon, queryIcon, renderWithProviders } from "__support__/ui";

import { ModerationStatusIcon } from "./ModerationStatusIcon";

describe("ModerationStatusIcon", () => {
  it("should show an icon when given a real moderation status", () => {
    renderWithProviders(<ModerationStatusIcon status="verified" />);
    expect(getIcon("verified")).toBeInTheDocument();
  });

  it("should not show an icon when given an undefined status", () => {
    renderWithProviders(<ModerationStatusIcon status={undefined} />);
    expect(queryIcon("verified")).not.toBeInTheDocument();
  });

  it("should not show an icon when given a status that does not match any existing moderation status", () => {
    renderWithProviders(<ModerationStatusIcon status="foo" />);
    expect(queryIcon("verified")).not.toBeInTheDocument();
  });

  it("should not show an icon when remote sync is enabled", () => {
    renderWithProviders(<ModerationStatusIcon status="verified" />, {
      storeInitialState: createMockState({
        settings: mockSettings({ "remote-sync-enabled": true }),
      }),
    });
    expect(queryIcon("verified")).not.toBeInTheDocument();
  });
});
