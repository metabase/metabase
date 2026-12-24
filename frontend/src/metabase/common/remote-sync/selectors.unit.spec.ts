import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import type {
  GitSyncMode,
  RemoteSyncType,
  RemoteSyncWorktree,
} from "metabase-types/api";
import {
  createMockRemoteSyncWorktree,
  createMockSettings,
  createMockUser,
} from "metabase-types/api/mocks";

import {
  getCanPush,
  getCurrentBranch,
  getIsCurrentWorktreeReadOnly,
  getIsReadWrite,
  getIsSyncUiVisible,
} from "./selectors";

const DEFAULT_WORKTREE = createMockRemoteSyncWorktree({
  id: 1,
  branch: "",
  is_default: true,
  creator_id: null,
});

type SetupOpts = {
  type: RemoteSyncType;
  isBranchReadOnly: boolean;
  worktree: RemoteSyncWorktree;
};

function setup({ type, isBranchReadOnly, worktree }: SetupOpts) {
  return createMockState({
    currentUser: createMockUser({ is_superuser: true, worktree }),
    settings: mockSettings(
      createMockSettings({
        "git-sync-enabled": true,
        "git-sync-branch": "main",
        "git-sync-type": type,
        "git-sync-branch-read-only": isBranchReadOnly,
      }),
    ),
  });
}

describe("remote sync selectors", () => {
  it.each([
    {
      type: "read-only" as const,
      isBranchReadOnly: false,
      worktree: DEFAULT_WORKTREE,
      branch: "main",
      isReadOnly: true,
      canPush: false,
    },
    {
      type: "read-only" as const,
      isBranchReadOnly: false,
      worktree: createMockRemoteSyncWorktree({ branch: "feature" }),
      branch: "feature",
      isReadOnly: true,
      canPush: false,
    },
    {
      type: "read-write" as const,
      isBranchReadOnly: false,
      worktree: DEFAULT_WORKTREE,
      branch: "main",
      isReadOnly: false,
      canPush: true,
    },
    {
      type: "read-write" as const,
      isBranchReadOnly: true,
      worktree: DEFAULT_WORKTREE,
      branch: "main",
      isReadOnly: true,
      canPush: false,
    },
    {
      type: "read-write" as const,
      isBranchReadOnly: true,
      worktree: createMockRemoteSyncWorktree({ branch: "feature" }),
      branch: "feature",
      isReadOnly: false,
      canPush: true,
    },
    {
      type: "read-write" as const,
      isBranchReadOnly: true,
      worktree: createMockRemoteSyncWorktree({ branch: "main" }),
      branch: "main",
      isReadOnly: false,
      canPush: false,
    },
  ])(
    "reads $type instance with read-only branch $isBranchReadOnly in worktree of $worktree.branch",
    ({ type, isBranchReadOnly, worktree, branch, isReadOnly, canPush }) => {
      const state = setup({ type, isBranchReadOnly, worktree });

      expect(getCurrentBranch(state)).toBe(branch);
      expect(getIsCurrentWorktreeReadOnly(state)).toBe(isReadOnly);
      expect(getCanPush(state)).toBe(canPush);
      expect(getIsReadWrite(state)).toBe(type === "read-write");
    },
  );

  it.each([
    { mode: "git" as const, type: "read-only" as const, isVisible: true },
    { mode: "git" as const, type: "read-write" as const, isVisible: true },
    { mode: "folder" as const, type: "read-only" as const, isVisible: false },
    { mode: "folder" as const, type: "read-write" as const, isVisible: false },
  ])(
    "sync UI visibility is $isVisible in $mode mode of $type instance with a branch setting",
    ({
      mode,
      type,
      isVisible,
    }: {
      mode: GitSyncMode;
      type: RemoteSyncType;
      isVisible: boolean;
    }) => {
      const state = createMockState({
        currentUser: createMockUser({ is_superuser: true }),
        settings: mockSettings(
          createMockSettings({
            "git-sync-enabled": true,
            "git-sync-branch": "main",
            "git-sync-mode": mode,
            "git-sync-type": type,
          }),
        ),
      });

      expect(getIsSyncUiVisible(state)).toBe(isVisible);
    },
  );
});
