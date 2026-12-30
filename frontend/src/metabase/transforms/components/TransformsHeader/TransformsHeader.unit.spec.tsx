import userEvent from "@testing-library/user-event";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupDatabasesEndpoints,
  setupRemoteSyncTableRemappingsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import { getDataStudioTransformRoutes } from "metabase/transforms/routes";
import * as Urls from "metabase/urls";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { TransformsHeader } from "./TransformsHeader";

type SetupOpts = {
  isAdmin?: boolean;
  hasRemoteSync?: boolean;
  isRemoteSyncConfigured?: boolean;
};

function setup({
  isAdmin = true,
  hasRemoteSync = true,
  isRemoteSyncConfigured = true,
}: SetupOpts = {}) {
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: isAdmin }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        remote_sync: hasRemoteSync,
      }),
      "git-sync-enabled": isRemoteSyncConfigured,
      "git-sync-branch": isRemoteSyncConfigured ? "main" : null,
    }),
  });
  setupDatabasesEndpoints([]);
  setupRemoteSyncTableRemappingsEndpoint([]);
  setupEnterprisePlugins();

  renderWithProviders(
    <Route path="/">
      <Route index element={<TransformsHeader />} />
      <Route path="data-studio/transforms">
        {getDataStudioTransformRoutes()}
      </Route>
    </Route>,
    { withRouter: true, initialRoute: "/", storeInitialState: state },
  );
}

describe("TransformsHeader", () => {
  afterEach(() => {
    reinitialize();
  });

  it("opens the worktree tables page from its tab", async () => {
    setup();

    const tab = screen.getByRole("tab", { name: "Worktree tables" });
    expect(tab).toHaveAttribute("href", Urls.transformTableRemappingList());
    await userEvent.click(tab);

    const page = await screen.findByTestId("table-remapping-list");
    expect(
      within(page).getByRole("tab", { name: "Worktree tables" }),
    ).toHaveAttribute("aria-selected", "true");
    expect(within(page).getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "aria-selected",
      "false",
    );
    await waitFor(() => {
      expect(document.title).toContain("Worktree tables");
    });
  });

  it("has no worktree tables tab for users who are not admins", () => {
    setup({ isAdmin: false });

    expect(screen.getByText("Runs")).toBeInTheDocument();
    expect(screen.queryByText("Worktree tables")).not.toBeInTheDocument();
  });

  it("has no worktree tables tab when remote sync is not set up", () => {
    setup({ isRemoteSyncConfigured: false });

    expect(screen.getByText("Runs")).toBeInTheDocument();
    expect(screen.queryByText("Worktree tables")).not.toBeInTheDocument();
  });

  it("has no worktree tables tab without the feature", () => {
    setup({ hasRemoteSync: false });

    expect(screen.getByText("Runs")).toBeInTheDocument();
    expect(screen.queryByText("Worktree tables")).not.toBeInTheDocument();
  });
});
