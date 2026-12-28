import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupDeleteRemoteSyncWorktreeEndpoint,
  setupDeleteRemoteSyncWorktreeEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type { RemoteSyncType } from "metabase-types/api";
import {
  createMockRemoteSyncWorktree,
  createMockSettings,
} from "metabase-types/api/mocks";

import { DeleteWorktreeModal } from "./DeleteWorktreeModal";

const WORKTREE_ID = 2;

type SetupOpts = {
  syncType?: RemoteSyncType;
  errorMessage?: string;
  response?: Promise<number>;
};

function setup({
  syncType = "read-write",
  errorMessage,
  response,
}: SetupOpts = {}) {
  const onDelete = jest.fn<void, []>();
  const onClose = jest.fn<void, []>();
  if (errorMessage != null) {
    setupDeleteRemoteSyncWorktreeEndpointError(WORKTREE_ID, errorMessage);
  } else {
    setupDeleteRemoteSyncWorktreeEndpoint(WORKTREE_ID, response);
  }
  renderWithProviders(
    <DeleteWorktreeModal
      worktree={createMockRemoteSyncWorktree({
        id: WORKTREE_ID,
        branch: "tickets",
      })}
      onDelete={onDelete}
      onClose={onClose}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings(
          createMockSettings({ "git-sync-type": syncType }),
        ),
      }),
    },
  );
  return { onDelete, onClose };
}

function isDeletedWith(deleteTables: boolean) {
  return fetchMock.callHistory.called(
    `path:/api/ee/remote-sync/worktree/${WORKTREE_ID}`,
    { method: "DELETE", query: { "delete-tables": String(deleteTables) } },
  );
}

describe("DeleteWorktreeModal", () => {
  it("names the branch of the worktree in its title", () => {
    setup();

    expect(
      screen.getByRole("dialog", { name: "Delete the worktree for tickets?" }),
    ).toBeInTheDocument();
  });

  it("warns on read-write instances that unpushed changes are lost", () => {
    setup({ syncType: "read-write" });

    expect(
      screen.getByText(
        "Its changes that aren’t pushed are lost. The branch stays in the repository.",
      ),
    ).toBeInTheDocument();
  });

  it("warns on read-only instances that the content is deleted", () => {
    setup({ syncType: "read-only" });

    expect(
      screen.getByText(
        "Its content is deleted, including anything created or changed in it. The branch stays in the repository.",
      ),
    ).toBeInTheDocument();
  });

  it("deletes the replacement tables of the worktree by default", async () => {
    const { onDelete } = setup();

    expect(
      screen.getByRole("checkbox", {
        name: "Delete its replacement tables from their databases, with their data",
      }),
    ).toBeChecked();
    await userEvent.click(
      screen.getByRole("button", { name: "Delete worktree" }),
    );

    await waitFor(() => expect(onDelete).toHaveBeenCalled());
    expect(isDeletedWith(true)).toBe(true);
  });

  it("keeps the replacement tables when their checkbox is cleared", async () => {
    const { onDelete } = setup();

    await userEvent.click(screen.getByRole("checkbox"));
    await userEvent.click(
      screen.getByRole("button", { name: "Delete worktree" }),
    );

    await waitFor(() => expect(onDelete).toHaveBeenCalled());
    expect(isDeletedWith(false)).toBe(true);
  });

  it("shows the server's message when the worktree can't be deleted", async () => {
    const { onDelete } = setup({ errorMessage: "Couldn't drop the table" });

    await userEvent.click(
      screen.getByRole("button", { name: "Delete worktree" }),
    );

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Couldn't drop the table",
    );
    expect(onDelete).not.toHaveBeenCalled();
  });

  it("can't be submitted again while the worktree is being deleted", async () => {
    const { promise, resolve } = defer<number>();
    const { onDelete } = setup({ response: promise });
    const submitButton = screen.getByRole("button", {
      name: "Delete worktree",
    });

    await userEvent.click(submitButton);

    await waitFor(() => expect(submitButton).toBeDisabled());
    expect(onDelete).not.toHaveBeenCalled();

    resolve(204);

    await waitFor(() => expect(onDelete).toHaveBeenCalled());
  });

  it("closes and deletes nothing when it is canceled", async () => {
    const { onDelete, onClose } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

    expect(onClose).toHaveBeenCalled();
    expect(onDelete).not.toHaveBeenCalled();
    expect(
      fetchMock.callHistory.called(
        `path:/api/ee/remote-sync/worktree/${WORKTREE_ID}`,
      ),
    ).toBe(false);
  });
});
