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
  createMockCollection,
  createMockExportChangesResponse,
  createMockExportPreflightResponse,
  createMockGetBranchesResponse,
  createMockHasRemoteChangesResponse,
  createMockImportChangesResponse,
  createMockRemoteSyncCardData,
  createMockRemoteSyncChangesResponse,
  createMockRemoteSyncDashboardData,
  createMockRemoteSyncIsDirtyResponse,
  createMockRemoteSyncItem,
  createMockRemoteSyncUnsyncedDependenciesErrorData,
  createMockStashChangesResponse,
  createMockTestRemoteSyncConnectionResponse,
  createMockUpdateRemoteSyncSettingsResponse,
} from "metabase-types/api/mocks";

const UNSYNCED_DEPENDENCIES_ERROR =
  createMockRemoteSyncUnsyncedDependenciesErrorData({
    unsynced_dependencies: [
      createMockRemoteSyncItem({
        model: "card",
        data: createMockRemoteSyncCardData({
          name: "Revenue",
          collection_id: 31,
          collection: createMockCollection({
            id: 31,
            name: "Reports",
            effective_ancestors: [
              createMockCollection({ id: 30, name: "Sales" }),
            ],
          }),
        }),
        used_by: [
          createMockRemoteSyncItem({
            model: "dashboard",
            data: createMockRemoteSyncDashboardData({ name: "Overview" }),
          }),
        ],
      }),
    ],
  });

export function setupRemoteSyncBranchesEndpoint(
  response: GetBranchesResponse = createMockGetBranchesResponse(),
) {
  fetchMock.get("path:/api/ee/remote-sync/branches", response);
}

export function setupRemoteSyncBranchesEndpointError() {
  fetchMock.get("path:/api/ee/remote-sync/branches", 500);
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

export function setupRemoteSyncDirtyEndpointError() {
  fetchMock.get("path:/api/ee/remote-sync/dirty", 500);
  fetchMock.get("path:/api/ee/remote-sync/is-dirty", 500);
}

export function setupRemoteSyncHasRemoteChangesEndpoint(
  response: HasRemoteChangesResponse = createMockHasRemoteChangesResponse(),
) {
  fetchMock.get("path:/api/ee/remote-sync/has-remote-changes", response);
}

export function setupRemoteSyncCurrentTaskEndpoint(
  task: RemoteSyncTask | null = null,
  { delay }: { delay?: number } = {},
) {
  fetchMock.get("path:/api/ee/remote-sync/current-task", task ?? 204, {
    delay,
  });
}

export function setupRemoteSyncCurrentTaskEndpointError() {
  fetchMock.get("path:/api/ee/remote-sync/current-task", 500);
}

export function setupRemoteSyncCancelTaskEndpoint() {
  fetchMock.post("path:/api/ee/remote-sync/current-task/cancel", 200);
}

export function setupRemoteSyncExportPreflightEndpoint(
  response: ExportPreflightResponse = createMockExportPreflightResponse(),
  { delay, repeat }: { delay?: number; repeat?: number } = {},
) {
  fetchMock.get("path:/api/ee/remote-sync/export-preflight", response, {
    delay,
    repeat,
  });
}

export function setupRemoteSyncExportPreflightEndpointError() {
  fetchMock.get("path:/api/ee/remote-sync/export-preflight", 500);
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
  error:
    | RemoteSyncUnsyncedDependenciesErrorData
    | string = "Couldn't reach the repository",
) {
  fetchMock.put("path:/api/ee/remote-sync/settings", {
    status: 400,
    body: error,
  });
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
  hasSettingsError?: boolean;
  hasUnsyncedDependenciesError?: boolean;
  worktrees?: RemoteSyncWorktree[];
  hasWorktreesError?: boolean;
};

export function setupRemoteSyncEndpoints({
  dirty = [],
  hasRemoteChanges = false,
  currentTask = null,
  settingsResponse = createMockUpdateRemoteSyncSettingsResponse(),
  hasSettingsError = false,
  hasUnsyncedDependenciesError = false,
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
  if (hasSettingsError) {
    setupRemoteSyncSettingsEndpointError();
  } else if (hasUnsyncedDependenciesError) {
    setupRemoteSyncSettingsEndpointError(UNSYNCED_DEPENDENCIES_ERROR);
  } else {
    setupRemoteSyncSettingsEndpoint(settingsResponse);
  }
  setupRemoteSyncTestConnectionEndpoint();
  if (hasWorktreesError) {
    setupRemoteSyncWorktreesEndpointError();
  } else {
    setupRemoteSyncWorktreesEndpoint(worktrees);
  }
}
