import fetchMock from "fetch-mock";

import type {
  ExportPreflightResponse,
  GetBranchesResponse,
  HasRemoteChangesResponse,
  RemoteSyncDirtyItem,
  RemoteSyncHasSyncedContentResponse,
  RemoteSyncIsDirtyResponse,
  RemoteSyncTableRemapping,
  RemoteSyncTableRemappingId,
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
  createMockRemoteSyncHasSyncedContentResponse,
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
}

export function setupRemoteSyncDirtyEndpointError() {
  fetchMock.get("path:/api/ee/remote-sync/dirty", 500);
}

export function setupRemoteSyncHasSyncedContentEndpoint(
  response: RemoteSyncHasSyncedContentResponse = createMockRemoteSyncHasSyncedContentResponse(),
) {
  fetchMock.get("path:/api/ee/remote-sync/has-synced-content", response);
}

export function setupRemoteSyncHasSyncedContentEndpointError() {
  fetchMock.get("path:/api/ee/remote-sync/has-synced-content", 500);
}

export function setupRemoteSyncIsDirtyEndpoint(
  response: RemoteSyncIsDirtyResponse = createMockRemoteSyncIsDirtyResponse(),
) {
  fetchMock.get("path:/api/ee/remote-sync/is-dirty", response);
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

export function setupCheckoutRemoteSyncWorktreeEndpoint() {
  fetchMock.put("path:/api/ee/remote-sync/checkout", 204);
}

export function setupRemoteSyncWorktreesEndpointError() {
  fetchMock.get("path:/api/ee/remote-sync/worktree", 500);
}

export function setupRemoteSyncTableRemappingsEndpoint(
  remappings: RemoteSyncTableRemapping[],
) {
  fetchMock.get("path:/api/ee/remote-sync/table-remapping", remappings, {
    name: "remote-sync-table-remappings",
  });
}

export function setupRemoteSyncTableRemappingsEndpointError() {
  fetchMock.get("path:/api/ee/remote-sync/table-remapping", 500);
}

export function setupDeleteRemoteSyncTableRemappingEndpoint(
  id: RemoteSyncTableRemappingId,
) {
  fetchMock.delete(`path:/api/ee/remote-sync/table-remapping/${id}`, 204);
}

export function setupDeleteRemoteSyncTableRemappingEndpointError(
  id: RemoteSyncTableRemappingId,
) {
  fetchMock.delete(`path:/api/ee/remote-sync/table-remapping/${id}`, {
    status: 404,
    body: "Not found.",
  });
}
