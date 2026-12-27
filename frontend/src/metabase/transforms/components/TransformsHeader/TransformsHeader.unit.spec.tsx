import userEvent from "@testing-library/user-event";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupDatabasesEndpoints,
  setupListTransformTableRemappingsEndpoint,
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
  hasTransformTableRemapping?: boolean;
};

function setup({
  isAdmin = true,
  hasTransformTableRemapping = true,
}: SetupOpts = {}) {
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: isAdmin }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        "transform-table-remapping": hasTransformTableRemapping,
      }),
    }),
  });
  setupDatabasesEndpoints([]);
  setupListTransformTableRemappingsEndpoint([]);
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

  it("opens the table remapping page from its tab", async () => {
    setup();

    const tab = screen.getByRole("tab", { name: "Table remapping" });
    expect(tab).toHaveAttribute("href", Urls.transformTableRemappingList());
    await userEvent.click(tab);

    const page = await screen.findByTestId("transform-table-remapping-list");
    expect(
      within(page).getByRole("tab", { name: "Table remapping" }),
    ).toHaveAttribute("aria-selected", "true");
    expect(within(page).getByRole("tab", { name: "Runs" })).toHaveAttribute(
      "aria-selected",
      "false",
    );
    await waitFor(() => {
      expect(document.title).toContain("Table remapping");
    });
  });

  it("has no table remapping tab for users who are not admins", () => {
    setup({ isAdmin: false });

    expect(screen.getByText("Runs")).toBeInTheDocument();
    expect(screen.queryByText("Table remapping")).not.toBeInTheDocument();
  });

  it("has no table remapping tab without the feature", () => {
    setup({ hasTransformTableRemapping: false });

    expect(screen.getByText("Runs")).toBeInTheDocument();
    expect(screen.queryByText("Table remapping")).not.toBeInTheDocument();
  });
});
