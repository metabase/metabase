import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type { RemoteSyncType } from "metabase-types/api";
import { createMockSettings } from "metabase-types/api/mocks";

import { WorktreeListEmptyState } from "./WorktreeListEmptyState";

function setup(syncType: RemoteSyncType) {
  renderWithProviders(<WorktreeListEmptyState onCreate={jest.fn()} />, {
    storeInitialState: createMockState({
      settings: mockSettings(createMockSettings({ "git-sync-type": syncType })),
    }),
  });
}

describe("WorktreeListEmptyState", () => {
  it("describes editing and pushing on read-write instances", () => {
    setup("read-write");

    expect(screen.getByText("Pull and push")).toBeInTheDocument();
    expect(screen.queryByText("Read-only")).not.toBeInTheDocument();
  });

  it("describes pulling only on read-only instances", () => {
    setup("read-only");

    expect(screen.getByText("Read-only")).toBeInTheDocument();
    expect(screen.queryByText("Pull and push")).not.toBeInTheDocument();
  });
});
