import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupApplicationPermissionsGraphEndpoints,
  setupGroupsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { Route } from "metabase/router";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";
import { createMockGroup } from "metabase-types/api/mocks/group";

import ApplicationPermissionsPage from "./ApplicationPermissionsPage";

const ADMIN_GROUP = createMockGroup({
  id: 2,
  name: "Administrators",
  magic_group_type: "admin",
});
const ALL_USERS_GROUP = createMockGroup({ id: 1, name: "All Users" });
const DATA_GROUP = createMockGroup({
  id: 3,
  name: "Data team",
  magic_group_type: null,
});

const GRAPH = {
  revision: 7,
  groups: {
    [ADMIN_GROUP.id]: {
      setting: "yes",
      monitoring: "yes",
      subscription: "yes",
    },
    [ALL_USERS_GROUP.id]: {
      setting: "no",
      monitoring: "no",
      subscription: "yes",
    },
    [DATA_GROUP.id]: {
      setting: "no",
      monitoring: "yes",
      subscription: "yes",
    },
  },
} as const;

const GRAPH_URL = "path:/api/ee/advanced-permissions/application/graph";

function setup() {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ advanced_permissions: true }),
  });
  setupEnterpriseOnlyPlugin("application_permissions");

  setupGroupsEndpoint([ADMIN_GROUP, ALL_USERS_GROUP, DATA_GROUP]);
  setupApplicationPermissionsGraphEndpoints(GRAPH);

  renderWithProviders(
    <Route
      path="/admin/permissions/application"
      element={<ApplicationPermissionsPage />}
    />,
    {
      withRouter: true,
      initialRoute: "/admin/permissions/application",
      storeInitialState: createMockState({
        settings,
        currentUser: createMockUser({ is_superuser: true }),
      }),
    },
  );
}

async function getPermissionSelect(groupName: string, columnName: string) {
  const table = await screen.findByTestId("permission-table");
  const columnIndex = within(table)
    .getAllByRole("columnheader")
    .findIndex((header) => within(header).queryByText(columnName) != null);
  const row = within(table).getByRole("row", { name: new RegExp(groupName) });
  const cell = within(row).getAllByRole("cell")[columnIndex];
  return within(cell).getByTestId("permissions-select");
}

describe("ApplicationPermissionsPage", () => {
  it("saves a revoked subscriptions permission for All Users after confirmation", async () => {
    setup();

    await userEvent.click(
      await getPermissionSelect("All Users", "Subscriptions and Alerts"),
    );
    const options = await screen.findByRole("dialog");
    await userEvent.click(within(options).getByText("No"));

    await userEvent.click(screen.getByRole("button", { name: "Save changes" }));
    const modal = await screen.findByRole("dialog");
    expect(within(modal).getByText("Save permissions?")).toBeInTheDocument();
    expect(
      within(modal).getByText("Are you sure you want to do this?"),
    ).toBeInTheDocument();
    await userEvent.click(within(modal).getByRole("button", { name: "Yes" }));

    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls(GRAPH_URL, { method: "PUT" }),
      ).toHaveLength(1),
    );
    const body: unknown = JSON.parse(
      String(
        fetchMock.callHistory.lastCall(GRAPH_URL, { method: "PUT" })?.options
          .body,
      ),
    );
    expect(body).toEqual({
      revision: 7,
      groups: {
        [ADMIN_GROUP.id]: GRAPH.groups[ADMIN_GROUP.id],
        [ALL_USERS_GROUP.id]: {
          setting: "no",
          monitoring: "no",
          subscription: "no",
        },
        [DATA_GROUP.id]: GRAPH.groups[DATA_GROUP.id],
      },
    });
  });
});
