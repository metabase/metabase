import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCurrentUserEndpoint,
  setupDeleteRemoteSyncWorktreeEndpoint,
  setupPropertiesEndpoints,
  setupRemoteSyncWorktreesEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { useGetCurrentUserQuery } from "metabase/current-user";
import { Route } from "metabase/router";
import { useGetSettingsQuery } from "metabase/settings";
import { defer } from "metabase/utils/promise";
import {
  createMockRemoteSyncWorktree,
  createMockSettings,
  createMockUser,
} from "metabase-types/api/mocks";

import { WorktreeListPage } from "./WorktreeListPage";

const TICKETS_WORKTREE = createMockRemoteSyncWorktree({
  id: 2,
  branch: "tickets",
});

const TASKS_WORKTREE = createMockRemoteSyncWorktree({
  id: 3,
  branch: "tasks",
});

// The app subscribes to the session properties and the current user at its
// root, so they refetch once a mutation invalidates them.
function AppSubscriptions() {
  useGetSettingsQuery();
  useGetCurrentUserQuery();
  return null;
}

function setup() {
  const currentUser = createMockUser({ is_superuser: true });
  const settings = createMockSettings({
    "git-sync-enabled": true,
    "git-sync-branch": "main",
  });
  const { promise: ticketsDeletion, resolve: endTicketsDeletion } =
    defer<number>();
  mockGetBoundingClientRect({ width: 1200, height: 600 });
  setupPropertiesEndpoints(settings);
  setupCurrentUserEndpoint(currentUser);
  setupRemoteSyncWorktreesEndpoint([TICKETS_WORKTREE, TASKS_WORKTREE]);
  setupDeleteRemoteSyncWorktreeEndpoint(TICKETS_WORKTREE.id, ticketsDeletion);

  renderWithProviders(
    <Route
      path="*"
      element={
        <>
          <AppSubscriptions />
          <WorktreeListPage />
        </>
      }
    />,
    {
      withRouter: true,
      storeInitialState: createMockState({
        currentUser,
        settings: mockSettings(settings),
      }),
    },
  );

  return { endTicketsDeletion: () => endTicketsDeletion(204) };
}

async function openDeleteModal(branch: string) {
  const row = await screen.findByRole("row", { name: new RegExp(branch) });
  await userEvent.click(
    within(row).getByRole("button", { name: "Worktree options" }),
  );
  await userEvent.click(
    await screen.findByRole("menuitem", { name: /Delete/ }),
  );
  return screen.findByRole("dialog", {
    name: `Delete the worktree for ${branch}?`,
  });
}

describe("WorktreeListPage", () => {
  it("closes the confirmation when the deletion of its worktree ends", async () => {
    const { endTicketsDeletion } = setup();
    const ticketsModal = await openDeleteModal("tickets");
    await userEvent.click(
      within(ticketsModal).getByRole("button", { name: "Delete worktree" }),
    );
    expect(ticketsModal).toBeInTheDocument();

    endTicketsDeletion();

    await waitFor(() => expect(ticketsModal).not.toBeInTheDocument());
  });

  it("keeps the confirmation of a worktree open when the deletion of another one ends", async () => {
    const { endTicketsDeletion } = setup();
    const ticketsModal = await openDeleteModal("tickets");
    await userEvent.click(
      within(ticketsModal).getByRole("button", { name: "Delete worktree" }),
    );
    await userEvent.click(
      within(ticketsModal).getByRole("button", { name: "Cancel" }),
    );
    await waitFor(() => expect(ticketsModal).not.toBeInTheDocument());
    const tasksModal = await openDeleteModal("tasks");

    endTicketsDeletion();

    // the page lists the worktrees again once the deletion has ended
    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls("path:/api/ee/remote-sync/worktree"),
      ).toHaveLength(2),
    );
    expect(screen.getByTestId("worktree-list")).toBeInTheDocument();
    expect(tasksModal).toBeInTheDocument();
  });
});
