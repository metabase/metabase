import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupRemoteSyncCurrentTaskEndpoint,
  setupRemoteSyncHasRemoteChangesEndpoint,
  setupRemoteSyncImportEndpoint,
  setupRemoteSyncIsDirtyEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import type { RemoteSyncType } from "metabase-types/api";
import {
  createMockHasRemoteChangesResponse,
  createMockRemoteSyncIsDirtyResponse,
  createMockRemoteSyncTask,
  createMockRemoteSyncWorktree,
  createMockSettings,
  createMockUser,
} from "metabase-types/api/mocks";

import { AppBarControls } from "./AppBarControls";

type SetupOpts = {
  syncType?: RemoteSyncType;
  isDirty?: boolean;
  hasRemoteChanges?: boolean;
};

function setup({
  syncType = "read-write",
  isDirty = false,
  hasRemoteChanges = false,
}: SetupOpts = {}) {
  setupRemoteSyncCurrentTaskEndpoint(
    createMockRemoteSyncTask({ id: 1, progress: 0.5 }),
  );
  setupRemoteSyncHasRemoteChangesEndpoint(
    createMockHasRemoteChangesResponse({
      has_changes: hasRemoteChanges,
      local_version: hasRemoteChanges ? "local" : "remote",
    }),
  );
  setupRemoteSyncIsDirtyEndpoint(
    createMockRemoteSyncIsDirtyResponse({ is_dirty: isDirty }),
  );
  setupRemoteSyncImportEndpoint();

  renderWithProviders(<AppBarControls />, {
    storeInitialState: createMockState({
      currentUser: createMockUser({
        is_superuser: true,
        worktree: createMockRemoteSyncWorktree({
          id: 1,
          branch: "",
          is_default: true,
        }),
      }),
      settings: mockSettings(
        createMockSettings({
          "git-sync-enabled": true,
          "git-sync-branch": "main",
          "git-sync-type": syncType,
        }),
      ),
    }),
  });
}

function wasCalled(path: string) {
  return fetchMock.callHistory.called(`path:/api/ee/remote-sync/${path}`);
}

async function openSyncMenu() {
  await userEvent.click(screen.getByRole("button", { name: /main/ }));
  return screen.findByRole("menu");
}

describe("AppBarControls", () => {
  it("shows synced branch", () => {
    setup();

    expect(screen.getByTestId("git-sync-controls")).toHaveTextContent("main");
    expect(
      screen.queryByRole("textbox", { name: "Branch" }),
    ).not.toBeInTheDocument();
  });

  it("offers only pulling on read-only instances", async () => {
    setup({ syncType: "read-only", hasRemoteChanges: true });
    await openSyncMenu();

    await waitFor(() =>
      expect(
        screen.getByRole("menuitem", { name: /Pull changes/ }),
      ).toBeEnabled(),
    );
    expect(
      screen.queryByRole("menuitem", { name: /Push changes/ }),
    ).not.toBeInTheDocument();
  });

  it("fetches pull and push status only once menu opens", async () => {
    setup();

    expect(screen.getByTestId("git-sync-controls")).toBeInTheDocument();
    expect(wasCalled("is-dirty")).toBe(false);
    expect(wasCalled("has-remote-changes")).toBe(false);

    await openSyncMenu();

    await waitFor(() => expect(wasCalled("is-dirty")).toBe(true));
    expect(wasCalled("has-remote-changes")).toBe(true);
  });

  it("disables pulling and pushing when there is nothing to pull or push", async () => {
    setup();
    const menu = await openSyncMenu();

    // Both items are disabled while their status loads, so wait for it first.
    await waitFor(() => expect(wasCalled("is-dirty")).toBe(true));
    expect(wasCalled("has-remote-changes")).toBe(true);
    await waitFor(() =>
      expect(
        within(menu).queryByTestId("loading-indicator"),
      ).not.toBeInTheDocument(),
    );
    expect(
      screen.getByRole("menuitem", { name: /Pull changes/ }),
    ).toBeDisabled();
    expect(
      screen.getByRole("menuitem", { name: /Push changes/ }),
    ).toBeDisabled();
  });

  it("enables pulling and pushing when there are changes", async () => {
    setup({
      isDirty: true,
      hasRemoteChanges: true,
    });
    await openSyncMenu();

    await waitFor(() =>
      expect(
        screen.getByRole("menuitem", { name: /Pull changes/ }),
      ).toBeEnabled(),
    );
    await waitFor(() =>
      expect(
        screen.getByRole("menuitem", { name: /Push changes/ }),
      ).toBeEnabled(),
    );
  });

  it("pulls right away without unpushed changes and shows task progress", async () => {
    setup({ hasRemoteChanges: true });
    await openSyncMenu();
    const pullItem = screen.getByRole("menuitem", { name: /Pull changes/ });
    await waitFor(() => expect(pullItem).toBeEnabled());

    await userEvent.click(pullItem);

    expect(await screen.findByText("Pulling changes")).toBeInTheDocument();
    const [importCall] = fetchMock.callHistory.calls(
      "path:/api/ee/remote-sync/import",
    );
    expect(await importCall?.request?.json()).toEqual({});
  });

  it("asks what to do with unpushed changes before pulling", async () => {
    setup({
      isDirty: true,
      hasRemoteChanges: true,
    });
    await openSyncMenu();
    const pullItem = screen.getByRole("menuitem", { name: /Pull changes/ });
    await waitFor(() => expect(pullItem).toBeEnabled());

    await userEvent.click(pullItem);
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep my changes" }),
    );

    expect(await screen.findByText("Pulling changes")).toBeInTheDocument();
    const [importCall] = fetchMock.callHistory.calls(
      "path:/api/ee/remote-sync/import",
    );
    expect(await importCall?.request?.json()).toEqual({
      merge: true,
      force: false,
    });
  });
});
