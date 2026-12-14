import userEvent from "@testing-library/user-event";

import {
  setupDashboardCreationEndpoints,
  setupDatabasesEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { NewItemButton } from "./NewItemButton";

function setup() {
  setupDatabasesEndpoints([]);
  setupUserMetabotPermissionsEndpoint();
  setupDashboardCreationEndpoints();
  renderWithProviders(<NewItemButton />, {
    withRouter: true,
    storeInitialState: createMockState({
      currentUser: createMockUser({
        permissions: createMockUserPermissions({
          can_create_queries: true,
          can_create_native_queries: true,
        }),
        can_write_any_collection: true,
      }),
    }),
  });
}

describe("NewItemButton", () => {
  it("opens the creation menu", async () => {
    setup();
    await userEvent.click(screen.getByRole("button", { name: "New" }));
    expect(
      await screen.findByRole("menuitem", { name: /Question$/ }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("menuitem", { name: /Dashboard$/ }),
    ).toBeInTheDocument();
  });

  it("opens and closes dashboard creation", async () => {
    setup();
    await userEvent.click(screen.getByRole("button", { name: "New" }));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Dashboard$/ }),
    );
    expect(
      await screen.findByRole("dialog", { name: "New dashboard" }),
    ).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
});
