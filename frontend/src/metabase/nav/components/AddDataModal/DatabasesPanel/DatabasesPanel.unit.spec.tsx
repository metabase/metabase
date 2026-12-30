import userEvent from "@testing-library/user-event";

import { setupEnginesEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { Settings, User } from "metabase-types/api";
import {
  createMockEngines,
  createMockSettings,
  createMockUser,
} from "metabase-types/api/mocks";

import { DatabasesPanel } from "./DatabasesPanel";

type SetupOpts = {
  user?: User;
  settings?: Settings;
  returnToSetupGuide?: string;
};

function setup({
  user = createMockUser({ is_superuser: true }),
  settings = createMockSettings(),
  returnToSetupGuide,
}: SetupOpts = {}) {
  setupEnginesEndpoint(createMockEngines());

  return renderWithProviders(
    <Route
      path="*"
      element={<DatabasesPanel returnToSetupGuide={returnToSetupGuide} />}
    />,
    {
      withRouter: true,
      storeInitialState: {
        currentUser: user,
        settings: mockSettings(settings),
      },
    },
  );
}

describe("DatabasesPanel", () => {
  it("opens the database form with the engine an admin selects", async () => {
    const { router } = setup();
    expect(
      await screen.findByPlaceholderText("Search databases"),
    ).toBeInTheDocument();

    await userEvent.click(
      await screen.findByRole("option", { name: "PostgreSQL" }),
    );

    expect(router?.location).toMatchObject({
      pathname: "/admin/databases/create",
      search: "?engine=postgres",
    });
  });

  it("keeps the setup guide path so the flow can return there", async () => {
    const { router } = setup({ returnToSetupGuide: "/embedding/get-started" });

    await userEvent.click(
      await screen.findByRole("option", { name: "PostgreSQL" }),
    );

    expect(
      new URLSearchParams(router?.location.search).get(
        "returnToEmbeddingSetupGuide",
      ),
    ).toBe("/embedding/get-started");
  });

  it("tells a regular user to contact the admin", () => {
    setup({
      user: createMockUser({ is_superuser: false }),
      settings: createMockSettings({ "admin-email": "admin@example.com" }),
    });

    expect(
      screen.getByRole("heading", { name: "Add a database" }),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        "Start exploring in minutes. We support more than 20 data connectors.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByRole("alert")).toHaveTextContent(
      "To add a new database, please contact your administrator at admin@example.com.",
    );
  });

  it("leaves the admin email out when there isn't one", () => {
    setup({
      user: createMockUser({ is_superuser: false }),
      settings: createMockSettings({ "admin-email": null }),
    });

    expect(screen.getByRole("alert")).toHaveTextContent(
      "To add a new database, please contact your administrator.",
    );
  });
});
