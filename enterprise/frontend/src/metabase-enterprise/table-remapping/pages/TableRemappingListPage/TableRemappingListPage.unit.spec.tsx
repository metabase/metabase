import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  createMockRemoteSyncWorktree,
  createMockUser,
} from "metabase-types/api/mocks";

import { TableRemappingListPage } from "./TableRemappingListPage";

type SetupOpts = {
  isAdmin?: boolean;
  isDefaultWorktree?: boolean;
  isSyncEnabled?: boolean;
};

function setup({
  isAdmin = true,
  isDefaultWorktree = false,
  isSyncEnabled = true,
}: SetupOpts = {}) {
  renderWithProviders(
    <Route
      path={Urls.tableRemappingList()}
      element={<TableRemappingListPage />}
    />,
    {
      withRouter: true,
      initialRoute: Urls.tableRemappingList(),
      storeInitialState: createMockState({
        currentUser: createMockUser({
          is_superuser: isAdmin,
          worktree: createMockRemoteSyncWorktree({
            is_default: isDefaultWorktree,
          }),
        }),
        settings: mockSettings({
          "git-sync-enabled": isSyncEnabled,
          "git-sync-branch": "main",
        }),
      }),
    },
  );
}

describe("TableRemappingListPage", () => {
  it("shows an empty state without remappings", async () => {
    setup();

    expect(
      await screen.findByText("No table remappings yet"),
    ).toBeInTheDocument();
  });

  it("explains in the default worktree that tables can only be remapped in others", async () => {
    setup({ isDefaultWorktree: true });

    expect(
      await screen.findByText("Tables can only be remapped in a worktree"),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Go to worktrees" }),
    ).toHaveAttribute("href", Urls.dataStudioWorktrees());
    expect(
      screen.queryByRole("button", { name: /New/ }),
    ).not.toBeInTheDocument();
  });

  it("does not link to the worktrees when Git sync is off", async () => {
    setup({ isDefaultWorktree: true, isSyncEnabled: false });

    expect(
      await screen.findByText("Tables can only be remapped in a worktree"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "Go to worktrees" }),
    ).not.toBeInTheDocument();
  });

  it("is not found for a user who is not an admin", async () => {
    setup({ isAdmin: false });

    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();
  });
});
