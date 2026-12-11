import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderHookWithProviders } from "__support__/ui";
import {
  createMockCard,
  createMockDashboard,
  createMockUser,
} from "metabase-types/api/mocks";

import { useCardMenuItems, useDashboardMenuItems } from "./hooks";

type SetupOpts = {
  isRemoteSyncMarkOfficial: boolean;
};

function getStoreInitialState({ isRemoteSyncMarkOfficial }: SetupOpts) {
  return createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings({
      "git-sync-enabled": true,
      "git-sync-mark-official": isRemoteSyncMarkOfficial,
    }),
  });
}

function setupCardMenuItems(opts: SetupOpts) {
  const { result } = renderHookWithProviders(
    () => useCardMenuItems(createMockCard()),
    { storeInitialState: getStoreInitialState(opts) },
  );
  return result.current.map((item) => item.key);
}

function setupDashboardMenuItems(opts: SetupOpts) {
  const { result } = renderHookWithProviders(
    () => useDashboardMenuItems(createMockDashboard()),
    { storeInitialState: getStoreInitialState(opts) },
  );
  return result.current.map((item) => item.key);
}

describe("useCardMenuItems", () => {
  it("offers verification while synced content is not official", () => {
    expect(setupCardMenuItems({ isRemoteSyncMarkOfficial: false })).toEqual([
      "moderation-verify-action",
    ]);
  });

  it("offers no verification while synced content is official", () => {
    expect(setupCardMenuItems({ isRemoteSyncMarkOfficial: true })).toEqual([]);
  });
});

describe("useDashboardMenuItems", () => {
  it("offers verification while synced content is not official", () => {
    expect(
      setupDashboardMenuItems({ isRemoteSyncMarkOfficial: false }),
    ).toEqual(["moderation-verify-action"]);
  });

  it("offers no verification while synced content is official", () => {
    expect(setupDashboardMenuItems({ isRemoteSyncMarkOfficial: true })).toEqual(
      [],
    );
  });
});
