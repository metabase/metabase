import { getUser, getUserIsAdmin } from "metabase/current-user";
import type { State } from "metabase/redux/store";
import { getSetting } from "metabase/settings";
import type { RemoteSyncWorktree } from "metabase-types/api";

export function getCurrentWorktree(state: State): RemoteSyncWorktree | null {
  return getUser(state)?.worktree ?? null;
}

export function getIsCurrentWorktreeReadOnly(state: State): boolean {
  const isEnabled = Boolean(getSetting(state, "remote-sync-enabled"));
  const isReadOnly = getSetting(state, "remote-sync-type") !== "read-write";
  const isBranchReadOnly = Boolean(
    getSetting(state, "remote-sync-branch-read-only"),
  );
  const isDefaultWorktree = getCurrentWorktree(state)?.is_default ?? true;

  return isEnabled && (isReadOnly || (isBranchReadOnly && isDefaultWorktree));
}

function getIsRemoteSyncConfigured(state: State): boolean {
  return (
    getUserIsAdmin(state) &&
    Boolean(getSetting(state, "remote-sync-enabled")) &&
    Boolean(getSetting(state, "remote-sync-branch"))
  );
}

export function getIsRemoteSyncVisible(state: State): boolean {
  return (
    getIsRemoteSyncConfigured(state) &&
    getSetting(state, "remote-sync-type") === "read-write"
  );
}
