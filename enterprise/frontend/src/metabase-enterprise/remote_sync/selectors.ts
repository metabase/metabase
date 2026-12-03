import { getUser, getUserIsAdmin } from "metabase/current-user";
import type { State } from "metabase/redux/store";
import { getSetting } from "metabase/settings";
import type {
  RemoteSyncWorktree,
  RemoteSyncWorktreeId,
} from "metabase-types/api";

export function getCurrentWorktree(state: State): RemoteSyncWorktree | null {
  return getUser(state)?.worktree ?? null;
}

export function getCurrentWorktreeId(
  state: State,
): RemoteSyncWorktreeId | null {
  return getCurrentWorktree(state)?.id ?? null;
}

export function getIsRemoteSyncReadOnly(state: State): boolean {
  return (
    Boolean(getSetting(state, "remote-sync-enabled")) &&
    getSetting(state, "remote-sync-type") !== "read-write"
  );
}

function getIsRemoteSyncConfigured(state: State): boolean {
  return (
    getUserIsAdmin(state) &&
    Boolean(getSetting(state, "remote-sync-enabled")) &&
    Boolean(getSetting(state, "remote-sync-branch"))
  );
}

export function getIsSyncUiVisible(state: State): boolean {
  return getIsRemoteSyncConfigured(state) && !getIsRemoteSyncReadOnly(state);
}

export function getIsSyncedContentReadOnly(state: State): boolean {
  const isEnabled = Boolean(getSetting(state, "remote-sync-enabled"));
  const isMainBranchProtected = Boolean(
    getSetting(state, "remote-sync-protect-main-branch"),
  );
  const currentWorktree = getCurrentWorktree(state);

  return (
    getIsRemoteSyncReadOnly(state) ||
    (isEnabled && isMainBranchProtected && currentWorktree == null)
  );
}
