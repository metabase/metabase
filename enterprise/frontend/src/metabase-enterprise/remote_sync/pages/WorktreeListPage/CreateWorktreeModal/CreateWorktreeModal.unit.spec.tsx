import userEvent from "@testing-library/user-event";

import {
  setupRemoteSyncBranchesEndpoint,
  setupRemoteSyncBranchesEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type { RemoteSyncType, RemoteSyncWorktree } from "metabase-types/api";
import {
  createMockGetBranchesResponse,
  createMockSettings,
} from "metabase-types/api/mocks";

import { CreateWorktreeModal } from "./CreateWorktreeModal";

type SetupOpts = {
  syncType?: RemoteSyncType;
  hasBranchesError?: boolean;
};

function setup({
  syncType = "read-write",
  hasBranchesError = false,
}: SetupOpts = {}) {
  if (hasBranchesError) {
    setupRemoteSyncBranchesEndpointError();
  } else {
    setupRemoteSyncBranchesEndpoint(
      createMockGetBranchesResponse({ items: ["main", "develop"] }),
    );
  }
  renderWithProviders(
    <CreateWorktreeModal
      opened
      onCreate={jest.fn<void, [RemoteSyncWorktree]>()}
      onClose={jest.fn<void, []>()}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings(
          createMockSettings({ "git-sync-type": syncType }),
        ),
      }),
    },
  );
}

describe("CreateWorktreeModal", () => {
  it("shows enabled branch picker once branches load", async () => {
    setup();

    expect(
      await screen.findByPlaceholderText("Pick or type a branch"),
    ).toBeEnabled();
    expect(screen.queryByText("An error occurred")).not.toBeInTheDocument();
  });

  it("offers new branch on read-write instances", async () => {
    setup();

    await userEvent.type(
      await screen.findByPlaceholderText("Pick or type a branch"),
      "feature",
    );

    expect(
      await screen.findByText("Create new branch", { exact: false }),
    ).toBeInTheDocument();
  });

  it("offers only existing branches on read-only instances", async () => {
    setup({ syncType: "read-only" });

    await userEvent.type(
      await screen.findByPlaceholderText("Pick a branch"),
      "feature",
    );

    expect(await screen.findByText("No branches found")).toBeInTheDocument();
    expect(
      screen.queryByText("Create new branch", { exact: false }),
    ).not.toBeInTheDocument();
  });

  it("shows error instead of branch picker when branches can't be loaded", async () => {
    setup({ hasBranchesError: true });

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(
      screen.queryByPlaceholderText("Pick or type a branch"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Create worktree" }),
    ).not.toBeInTheDocument();
  });
});
