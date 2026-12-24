import { getUser, getUserIsAdmin } from "metabase/current-user";
import type { State } from "metabase/redux/store";
import { getSetting } from "metabase/settings";
import type { RemoteSyncWorktree } from "metabase-types/api";

export function getCurrentWorktree(state: State): RemoteSyncWorktree | null {
  return getUser(state)?.worktree ?? null;
}

export function getIsDefaultWorktree(state: State): boolean {
  return getCurrentWorktree(state)?.is_default ?? true;
}

export function getCurrentBranch(state: State): string | null {
  return getIsDefaultWorktree(state)
    ? (getSetting(state, "git-sync-branch") ?? null)
    : (getCurrentWorktree(state)?.branch ?? null);
}

export function getIsCurrentWorktreeReadOnly(state: State): boolean {
  const isEnabled = Boolean(getSetting(state, "git-sync-enabled"));
  const isReadOnly = getSetting(state, "git-sync-type") !== "read-write";
  const isBranchReadOnly = Boolean(
    getSetting(state, "git-sync-branch-read-only"),
  );

  return (
    isEnabled &&
    (isReadOnly || (isBranchReadOnly && getIsDefaultWorktree(state)))
  );
}

export function getIsReadWrite(state: State): boolean {
  return getSetting(state, "git-sync-type") === "read-write";
}

export function getCanPush(state: State): boolean {
  const isReadWrite = getIsReadWrite(state);
  const isBranchReadOnly = Boolean(
    getSetting(state, "git-sync-branch-read-only"),
  );
  const isSyncedBranch =
    getCurrentBranch(state) === getSetting(state, "git-sync-branch");

  return isReadWrite && !(isBranchReadOnly && isSyncedBranch);
}

function getIsRemoteSyncConfigured(state: State): boolean {
  return (
    getUserIsAdmin(state) &&
    Boolean(getSetting(state, "git-sync-enabled")) &&
    getSetting(state, "git-sync-mode") !== "folder" &&
    Boolean(getSetting(state, "git-sync-branch"))
  );
}

export function getIsSyncUiVisible(state: State): boolean {
  return getIsRemoteSyncConfigured(state);
}
