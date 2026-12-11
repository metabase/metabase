import {
  setupRemoteSyncBranchesEndpoint,
  setupRemoteSyncBranchesEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import type { RemoteSyncWorktree } from "metabase-types/api";
import { createMockGetBranchesResponse } from "metabase-types/api/mocks";

import { CreateWorktreeModal } from "./CreateWorktreeModal";

type SetupOpts = {
  hasBranchesError?: boolean;
};

function setup({ hasBranchesError = false }: SetupOpts = {}) {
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
