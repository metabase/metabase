import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupDeleteRemoteSyncWorktreeEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { createMockRemoteSyncWorktree } from "metabase-types/api/mocks";

import { DeleteWorktreeModal } from "./DeleteWorktreeModal";

function setup(isolationSchema: string | null) {
  const worktree = createMockRemoteSyncWorktree({
    use_isolation_schema: isolationSchema != null,
    isolation_schema: isolationSchema,
  });
  const onDelete = jest.fn<void, []>();
  setupDeleteRemoteSyncWorktreeEndpoint(worktree.id);
  renderWithProviders(
    <DeleteWorktreeModal
      worktree={worktree}
      onDelete={onDelete}
      onClose={jest.fn<void, []>()}
    />,
  );
  return { onDelete };
}

async function deleteWorktree(onDelete: jest.Mock<void, []>) {
  await userEvent.click(
    screen.getByRole("button", { name: "Delete worktree" }),
  );
  await waitFor(() => expect(onDelete).toHaveBeenCalled());
  return fetchMock.callHistory.lastCall()?.url;
}

describe("DeleteWorktreeModal", () => {
  it("keeps schema by default", async () => {
    const { onDelete } = setup("mb__isolation__1");

    expect(
      screen.getByRole("checkbox", { name: /delete the schema/ }),
    ).not.toBeChecked();
    expect(await deleteWorktree(onDelete)).toContain(
      "drop-isolation-schema=false",
    );
  });

  it("deletes schema when asked to", async () => {
    const { onDelete } = setup("mb__isolation__1");

    await userEvent.click(
      screen.getByRole("checkbox", { name: /delete the schema/ }),
    );
    expect(await deleteWorktree(onDelete)).toContain(
      "drop-isolation-schema=true",
    );
  });

  it("does not mention schema when worktree has none", () => {
    setup(null);

    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
    expect(screen.queryByText(/schema/)).not.toBeInTheDocument();
  });
});
