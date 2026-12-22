import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import type { RemoteSyncType, RemoteSyncWorktree } from "metabase-types/api";
import {
  createMockRemoteSyncWorktree,
  createMockSettings,
  createMockUser,
} from "metabase-types/api/mocks";

import {
  getCanPush,
  getCurrentBranch,
  getIsCurrentWorktreeReadOnly,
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
  areWorktreesReadOnly?: boolean;
  worktree: RemoteSyncWorktree;
};

function setup({
  type,
  isBranchReadOnly,
  areWorktreesReadOnly = false,
  worktree,
}: SetupOpts) {
  return createMockState({
    currentUser: createMockUser({ is_superuser: true, worktree }),
    settings: mockSettings(
      createMockSettings({
        "git-sync-enabled": true,
        "git-sync-branch": "main",
        "git-sync-type": type,
        "git-sync-branch-read-only": isBranchReadOnly,
        "git-sync-worktrees-read-only": areWorktreesReadOnly,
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
    },
  );

  it.each([
    { worktree: DEFAULT_WORKTREE, isReadOnly: false, canPush: true },
    {
      worktree: createMockRemoteSyncWorktree({ branch: "feature" }),
      isReadOnly: true,
      canPush: false,
    },
  ])(
    "keeps only worktrees other than the default one read-only when worktrees are read-only: $worktree.is_default",
    ({ worktree, isReadOnly, canPush }) => {
      const state = setup({
        type: "read-write",
        isBranchReadOnly: false,
        areWorktreesReadOnly: true,
        worktree,
      });

      expect(getIsCurrentWorktreeReadOnly(state)).toBe(isReadOnly);
      expect(getCanPush(state)).toBe(canPush);
    },
  );
});
