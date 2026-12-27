import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupDatabasesEndpoints,
  setupDeleteTableRemappingEndpoint,
  setupListTableRemappingsEndpoint,
  setupListTableRemappingsEndpointError,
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
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TableRemapping } from "metabase-types/api";
import {
  createMockDatabase,
  createMockRemoteSyncWorktree,
  createMockTableRemapping,
  createMockTableRemappingCreator,
  createMockUser,
} from "metabase-types/api/mocks";

import { TableRemappingListPage } from "./TableRemappingListPage";

const POSTGRES = createMockDatabase({
  id: 1,
  name: "Warehouse",
  engine: "postgres",
  features: ["schemas"],
});

const MYSQL = createMockDatabase({
  id: 2,
  name: "Shop",
  engine: "mysql",
  features: [],
});

const ORDERS_REMAPPING = createMockTableRemapping({
  id: 1,
  database_id: 1,
});

const CARTS_REMAPPING = createMockTableRemapping({
  id: 2,
  database_id: 2,
  from_schema: null,
  from_table_name: "carts",
  to_schema: null,
  to_table_name: "carts_copy",
  creator: createMockTableRemappingCreator({
    first_name: "Ada",
    last_name: "Lovelace",
    common_name: "Ada Lovelace",
  }),
});

type SetupOpts = {
  remappings?: TableRemapping[];
  isAdmin?: boolean;
  isDefaultWorktree?: boolean;
  isSyncEnabled?: boolean;
  hasError?: boolean;
};

function setup({
  remappings = [],
  isAdmin = true,
  isDefaultWorktree = false,
  isSyncEnabled = true,
  hasError = false,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1200, height: 600 });
  setupDatabasesEndpoints([POSTGRES, MYSQL]);
  if (hasError) {
    setupListTableRemappingsEndpointError();
  } else {
    setupListTableRemappingsEndpoint(remappings);
  }
  remappings.forEach(({ id }) => setupDeleteTableRemappingEndpoint(id));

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

async function findRow(name: string) {
  const rows = await screen.findAllByRole("row");
  const row = rows.find((row) => within(row).queryByText(name) != null);
  if (row == null) {
    throw new Error(`No row with ${name}`);
  }
  return row;
}

describe("TableRemappingListPage", () => {
  it("lists the remappings", async () => {
    setup({ remappings: [ORDERS_REMAPPING, CARTS_REMAPPING] });

    const ordersRow = await findRow("public.orders");
    expect(within(ordersRow).getByText("Warehouse")).toBeInTheDocument();
    expect(
      within(ordersRow).getByText("staging.orders_copy"),
    ).toBeInTheDocument();
    expect(within(ordersRow).getByText("Testy Tableton")).toBeInTheDocument();

    const cartsRow = await findRow("carts");
    expect(within(cartsRow).getByText("Shop")).toBeInTheDocument();
    expect(within(cartsRow).getByText("carts_copy")).toBeInTheDocument();
    expect(within(cartsRow).getByText("Ada Lovelace")).toBeInTheDocument();
  });

  it("filters the remappings by search", async () => {
    setup({ remappings: [ORDERS_REMAPPING, CARTS_REMAPPING] });
    await findRow("public.orders");

    await userEvent.type(screen.getByPlaceholderText("Search..."), "carts_c");
    await waitFor(() => {
      expect(screen.queryByText("public.orders")).not.toBeInTheDocument();
    });
    expect(screen.getByText("carts_copy")).toBeInTheDocument();

    await userEvent.type(screen.getByPlaceholderText("Search..."), "zzz");
    expect(
      await screen.findByText("No table remappings found"),
    ).toBeInTheDocument();
  });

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

  it("shows an error when the remappings do not load", async () => {
    setup({ hasError: true });

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
  });

  it("is not found for a user who is not an admin", async () => {
    setup({ isAdmin: false });

    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();
  });

  it("deletes a remapping after a confirmation", async () => {
    setup({ remappings: [ORDERS_REMAPPING] });
    const row = await findRow("public.orders");

    await userEvent.click(
      within(row).getByRole("button", { name: "Table remapping options" }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Delete/ }),
    );
    const modal = await screen.findByRole("dialog");
    expect(
      within(modal).getByText(
        "Queries will read public.orders again. This doesn’t delete staging.orders_copy.",
      ),
    ).toBeInTheDocument();
    await userEvent.click(
      within(modal).getByRole("button", { name: "Delete remapping" }),
    );

    await waitFor(() => {
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
    expect(
      fetchMock.callHistory.called("path:/api/ee/table-remapping/1", {
        method: "DELETE",
      }),
    ).toBe(true);
  });
});
