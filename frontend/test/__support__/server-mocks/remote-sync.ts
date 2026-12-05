import fetchMock from "fetch-mock";

import type {
  ExportPreflightResponse,
  GetBranchesResponse,
  HasRemoteChangesResponse,
  RemoteSyncDirtyItem,
  RemoteSyncTask,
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
  fetchMock.put("path:/api/ee/remote-sync/settings", response);
}

export function setupRemoteSyncSettingsEndpointError(
  error: RemoteSyncUnsyncedDependenciesErrorData | string,
) {
  fetchMock.put(
    "path:/api/ee/remote-sync/settings",
    { status: 400, body: error },
    { repeat: 1 },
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

export function setupRemoteSyncWorktreesEndpointError() {
  fetchMock.get("path:/api/ee/remote-sync/worktree", 500);
}

type SetupRemoteSyncEndpointsOpts = {
  dirty?: RemoteSyncDirtyItem[];
  hasRemoteChanges?: boolean;
  currentTask?: RemoteSyncTask | null;
  settingsResponse?:
    | UpdateRemoteSyncSettingsResponse
    | (() => UpdateRemoteSyncSettingsResponse);
  settingsError?: RemoteSyncUnsyncedDependenciesErrorData | string;
  worktrees?: RemoteSyncWorktree[];
  hasWorktreesError?: boolean;
};

export function setupRemoteSyncEndpoints({
  dirty = [],
  hasRemoteChanges = false,
  currentTask = null,
  settingsResponse = createMockUpdateRemoteSyncSettingsResponse(),
  settingsError,
  worktrees = [],
  hasWorktreesError = false,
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
  if (settingsError != null) {
    setupRemoteSyncSettingsEndpointError(settingsError);
  }
  setupRemoteSyncSettingsEndpoint(settingsResponse);
  setupRemoteSyncTestConnectionEndpoint();
  if (hasWorktreesError) {
    setupRemoteSyncWorktreesEndpointError();
  } else {
    setupRemoteSyncWorktreesEndpoint(worktrees);
  }
}
