import fetchMock from "fetch-mock";

import type {
  ExportPreflightResponse,
  GetBranchesResponse,
  HasRemoteChangesResponse,
  RemoteSyncDirtyItem,
  RemoteSyncTask,
  RemoteSyncTaskId,
  RemoteSyncUnsyncedDependenciesErrorData,
  RemoteSyncWorktree,
  UpdateRemoteSyncSettingsResponse,
} from "metabase-types/api";
import {
  createMockExportChangesResponse,
  createMockExportPreflightResponse,
  createMockGetBranchesResponse,
  createMockHasRemoteChangesResponse,
  createMockImportChangesResponse,
  createMockRemoteSyncChangesResponse,
  createMockRemoteSyncIsDirtyResponse,
  createMockStashChangesResponse,
  createMockTestRemoteSyncConnectionResponse,
  createMockUpdateRemoteSyncSettingsResponse,
} from "metabase-types/api/mocks";

const REMOTE_SYNC_SETTINGS_ROUTE = "remote-sync-settings";

export function setupRemoteSyncBranchesEndpoint(
  response: GetBranchesResponse = createMockGetBranchesResponse(),
) {
  fetchMock.get("path:/api/ee/remote-sync/branches", response);
}

export function setupRemoteSyncDirtyEndpoint(
  dirty: RemoteSyncDirtyItem[] = [],
) {
  fetchMock.get(
    "path:/api/ee/remote-sync/dirty",
    createMockRemoteSyncChangesResponse({ dirty }),
  );
  fetchMock.get(
    "path:/api/ee/remote-sync/is-dirty",
    createMockRemoteSyncIsDirtyResponse({ is_dirty: dirty.length > 0 }),
    { name: "remote-sync-is-dirty" },
  );
}

export function setupRemoteSyncHasRemoteChangesEndpoint(
  response: HasRemoteChangesResponse = createMockHasRemoteChangesResponse(),
) {
  fetchMock.get("path:/api/ee/remote-sync/has-remote-changes", response);
}

export function setupRemoteSyncCurrentTaskEndpoint(
  task: RemoteSyncTask | null = null,
) {
  fetchMock.get("path:/api/ee/remote-sync/current-task", task ?? 204);
}

export function setupRemoteSyncCancelTaskEndpoint() {
  fetchMock.post("path:/api/ee/remote-sync/current-task/cancel", 200);
}

export function setupRemoteSyncExportPreflightEndpoint(
  response: ExportPreflightResponse = createMockExportPreflightResponse(),
) {
  fetchMock.get("path:/api/ee/remote-sync/export-preflight", response);
}

export function setupRemoteSyncImportEndpoint() {
  fetchMock.post(
    "path:/api/ee/remote-sync/import",
    createMockImportChangesResponse(),
  );
}

export function setupRemoteSyncExportEndpoint() {
  fetchMock.post(
    "path:/api/ee/remote-sync/export",
    createMockExportChangesResponse(),
  );
}

export function setupRemoteSyncStashEndpoint() {
  fetchMock.post(
    "path:/api/ee/remote-sync/stash",
    createMockStashChangesResponse(),
  );
}

/** Pass a function to change server state when the settings are saved. */
export function setupRemoteSyncSettingsEndpoint(
  response:
    | UpdateRemoteSyncSettingsResponse
    | (() => UpdateRemoteSyncSettingsResponse) = createMockUpdateRemoteSyncSettingsResponse(),
) {
  fetchMock.removeRoute(REMOTE_SYNC_SETTINGS_ROUTE);
  fetchMock.put("path:/api/ee/remote-sync/settings", response, {
    name: REMOTE_SYNC_SETTINGS_ROUTE,
  });
}

export function setupRemoteSyncSettingsEndpointError(
  error: RemoteSyncUnsyncedDependenciesErrorData | string,
) {
  fetchMock.removeRoute(REMOTE_SYNC_SETTINGS_ROUTE);
  fetchMock.put(
    "path:/api/ee/remote-sync/settings",
    { status: 400, body: error },
    { name: REMOTE_SYNC_SETTINGS_ROUTE },
  );
}

export function setupRemoteSyncTestConnectionEndpoint() {
  fetchMock.post(
    "path:/api/ee/remote-sync/test-connection",
    createMockTestRemoteSyncConnectionResponse(),
  );
}

export function setupRemoteSyncWorktreesEndpoint(
  worktrees: RemoteSyncWorktree[] = [],
) {
  fetchMock.get("path:/api/ee/remote-sync/worktree", worktrees);
}

type SetupRemoteSyncEndpointsOpts = {
  dirty?: RemoteSyncDirtyItem[];
  hasRemoteChanges?: boolean;
  currentTask?: RemoteSyncTask | null;
  settingsTaskId?: RemoteSyncTaskId;
  worktrees?: RemoteSyncWorktree[];
};

export function setupRemoteSyncEndpoints({
  dirty = [],
  hasRemoteChanges = false,
  currentTask = null,
  settingsTaskId,
  worktrees = [],
}: SetupRemoteSyncEndpointsOpts = {}) {
  setupRemoteSyncBranchesEndpoint(
    createMockGetBranchesResponse({ items: ["main", "develop"] }),
  );
  setupRemoteSyncDirtyEndpoint(dirty);
  setupRemoteSyncHasRemoteChangesEndpoint(
    createMockHasRemoteChangesResponse({
      has_changes: hasRemoteChanges,
      local_version: hasRemoteChanges ? "local" : "remote",
    }),
  );
  setupRemoteSyncCurrentTaskEndpoint(currentTask);
  setupRemoteSyncCancelTaskEndpoint();
  setupRemoteSyncExportPreflightEndpoint();
  setupRemoteSyncImportEndpoint();
  setupRemoteSyncExportEndpoint();
  setupRemoteSyncStashEndpoint();
  setupRemoteSyncSettingsEndpoint(
    createMockUpdateRemoteSyncSettingsResponse(
      settingsTaskId != null ? { task_id: settingsTaskId } : {},
    ),
  );
  setupRemoteSyncTestConnectionEndpoint();
  setupRemoteSyncWorktreesEndpoint(worktrees);
}
