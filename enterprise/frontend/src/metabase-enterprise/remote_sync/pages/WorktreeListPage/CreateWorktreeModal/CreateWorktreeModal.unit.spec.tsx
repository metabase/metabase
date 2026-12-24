import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateRemoteSyncWorktreeEndpoint,
  setupRemoteSyncBranchesEndpoint,
  setupRemoteSyncBranchesEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { RemoteSyncType, RemoteSyncWorktree } from "metabase-types/api";
import {
  createMockGetBranchesResponse,
  createMockRemoteSyncWorktree,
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
  const onCreate = jest.fn<void, [RemoteSyncWorktree]>();
  setupCreateRemoteSyncWorktreeEndpoint(createMockRemoteSyncWorktree());
  renderWithProviders(
    <CreateWorktreeModal
      opened
      onCreate={onCreate}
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
  return { onCreate };
}

async function pickBranch(branch: string) {
  const input = await screen.findByPlaceholderText("Pick or type a branch");
  await userEvent.clear(input);
  await userEvent.type(input, branch);
  await userEvent.click(await screen.findByRole("option"));
}

async function allowTransformRuns() {
  await userEvent.click(
    await screen.findByRole("checkbox", { name: "Allow transform runs" }),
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

  it("does not allow transform runs by default", async () => {
    setup();

    expect(
      await screen.findByRole("checkbox", { name: "Allow transform runs" }),
    ).not.toBeChecked();
  });

  it("asks for schema with random default when transform runs are allowed", async () => {
    setup();

    await screen.findByPlaceholderText("Pick or type a branch");
    expect(screen.queryByLabelText("Schema")).not.toBeInTheDocument();

    await allowTransformRuns();
    expect(screen.getByLabelText("Schema")).toHaveDisplayValue(
      /^[0-9a-f]{32}$/,
    );
    expect(screen.getByText("mb__isolation__")).toBeInTheDocument();
  });

  it("creates worktree with full schema name", async () => {
    const { onCreate } = setup();

    await pickBranch("develop");
    await allowTransformRuns();
    const input = screen.getByLabelText("Schema");
    await userEvent.clear(input);
    await userEvent.type(input, "ci");
    await userEvent.click(
      screen.getByRole("button", { name: "Create worktree" }),
    );

    await waitFor(() => expect(onCreate).toHaveBeenCalled());
    const call = fetchMock.callHistory.lastCall(
      "path:/api/ee/remote-sync/worktree",
    );
    expect(await call?.request?.json()).toEqual({
      branch: "develop",
      use_isolation_schema: true,
      isolation_schema: "mb__isolation__ci",
    });
  });

  it("requires valid schema when transform runs are allowed", async () => {
    setup();

    await pickBranch("develop");
    await allowTransformRuns();
    const input = screen.getByLabelText("Schema");
    await userEvent.clear(input);
    await userEvent.tab();
    expect(await screen.findByText(/required/i)).toBeInTheDocument();

    await userEvent.type(input, "my-schema");
    await userEvent.tab();
    expect(
      await screen.findByText(/must contain only letters/i),
    ).toBeInTheDocument();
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
