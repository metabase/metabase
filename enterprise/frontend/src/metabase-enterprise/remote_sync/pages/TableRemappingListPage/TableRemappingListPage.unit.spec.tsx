import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCheckoutRemoteSyncWorktreeEndpoint,
  setupCurrentUserEndpoint,
  setupDatabasesEndpoints,
  setupDeleteRemoteSyncTableRemappingEndpoint,
  setupDeleteRemoteSyncTableRemappingEndpointError,
  setupRemoteSyncTableRemappingsEndpoint,
  setupRemoteSyncTableRemappingsEndpointError,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Api } from "metabase/api";
import { invalidateRemoteSyncContentTags } from "metabase/api/tags";
import { currentUserApi } from "metabase/current-user";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { remoteSyncApi } from "metabase-enterprise/api";
import type { RemoteSyncTableRemapping } from "metabase-types/api";
import {
  createMockDatabase,
  createMockRemoteSyncTableRemapping,
  createMockRemoteSyncWorktreeUser,
  createMockUser,
} from "metabase-types/api/mocks";

import { TableRemappingListPage } from "./TableRemappingListPage";

const POSTGRES = createMockDatabase({
  id: 1,
  name: "Warehouse",
  engine: "postgres",
  features: ["schemas"],
});

const SNOWFLAKE = createMockDatabase({
  id: 2,
  name: "Shop",
  engine: "snowflake",
  features: ["schemas"],
});

const ORDERS_REMAPPING = createMockRemoteSyncTableRemapping({
  id: 1,
  database_id: 1,
});

const CARTS_REMAPPING = createMockRemoteSyncTableRemapping({
  id: 2,
  database_id: 2,
  from_schema: "sales",
  from_table_name: "carts",
  to_schema: "dev",
  to_table_name: "carts_copy",
  created_at: "2026-02-03T12:00:00Z",
  creator: createMockRemoteSyncWorktreeUser({
    first_name: "Ada",
    last_name: "Lovelace",
    common_name: "Ada Lovelace",
  }),
});

type SetupOpts = {
  remappings?: RemoteSyncTableRemapping[];
  isAdmin?: boolean;
  hasError?: boolean;
  hasDeleteError?: boolean;
};

function setup({
  remappings = [],
  isAdmin = true,
  hasError = false,
  hasDeleteError = false,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1200, height: 600 });
  setupCurrentUserEndpoint(createMockUser({ is_superuser: isAdmin }));
  setupDatabasesEndpoints([POSTGRES, SNOWFLAKE]);
  setupCheckoutRemoteSyncWorktreeEndpoint();
  if (hasError) {
    setupRemoteSyncTableRemappingsEndpointError();
  } else {
    setupRemoteSyncTableRemappingsEndpoint(remappings);
  }
  remappings.forEach(({ id }) =>
    hasDeleteError
      ? setupDeleteRemoteSyncTableRemappingEndpointError(id)
      : setupDeleteRemoteSyncTableRemappingEndpoint(id),
  );

  return renderWithProviders(
    <Route
      path={Urls.transformTableRemappingList()}
      element={<TableRemappingListPage />}
    />,
    {
      withRouter: true,
      initialRoute: Urls.transformTableRemappingList(),
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );
}

type Store = ReturnType<typeof setup>["store"];

function updateRemappings(remappings: RemoteSyncTableRemapping[]) {
  fetchMock.removeRoutes({ names: ["remote-sync-table-remappings"] });
  setupRemoteSyncTableRemappingsEndpoint(remappings);
}

async function openDeleteModal(row: HTMLElement) {
  await userEvent.click(
    within(row).getByRole("button", { name: "Table remapping options" }),
  );
  await userEvent.click(
    await screen.findByRole("menuitem", { name: /Delete/ }),
  );
  return screen.findByRole("dialog");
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
      within(ordersRow).getByText(
        "staging.feature_branch_public_orders_1a2b3c4d",
      ),
    ).toBeInTheDocument();
    expect(within(ordersRow).getByText("Testy Tableton")).toBeInTheDocument();

    const cartsRow = await findRow("sales.carts");
    expect(within(cartsRow).getByText("Shop")).toBeInTheDocument();
    expect(within(cartsRow).getByText("dev.carts_copy")).toBeInTheDocument();
    expect(within(cartsRow).getByText("Ada Lovelace")).toBeInTheDocument();
    expect(within(cartsRow).getByText("February 3, 2026")).toBeInTheDocument();
  });

  it("lists a remapping of an unknown creator and database", async () => {
    setup({
      remappings: [{ ...ORDERS_REMAPPING, database_id: 3, creator: null }],
    });

    const row = await findRow("public.orders");
    expect(
      within(row).getByText("staging.feature_branch_public_orders_1a2b3c4d"),
    ).toBeInTheDocument();
    expect(row).not.toHaveTextContent("undefined");
  });

  it("filters the remappings by search", async () => {
    setup({ remappings: [ORDERS_REMAPPING, CARTS_REMAPPING] });
    await findRow("public.orders");

    await userEvent.type(screen.getByPlaceholderText("Search..."), "carts_c");
    await waitFor(() => {
      expect(screen.queryByText("public.orders")).not.toBeInTheDocument();
    });
    expect(screen.getByText("dev.carts_copy")).toBeInTheDocument();

    await userEvent.type(screen.getByPlaceholderText("Search..."), "zzz");
    expect(
      await screen.findByText("No table remappings found"),
    ).toBeInTheDocument();
  });

  it("sorts the remappings by a column", async () => {
    setup({ remappings: [ORDERS_REMAPPING, CARTS_REMAPPING] });
    await findRow("public.orders");
    const getDatabases = () =>
      screen.getAllByText(/^(Shop|Warehouse)$/).map((cell) => cell.textContent);
    expect(getDatabases()).toEqual(["Warehouse", "Shop"]);

    await userEvent.click(
      screen.getByRole("columnheader", { name: /^Database/ }),
    );

    expect(getDatabases()).toEqual(["Shop", "Warehouse"]);
  });

  it.each([
    {
      name: "a run or a pull changes the content",
      request: async (store: Store) => {
        store.dispatch(
          Api.util.invalidateTags(invalidateRemoteSyncContentTags()),
        );
      },
    },
    {
      name: "the user switches to another worktree",
      request: async (store: Store) => {
        // the app keeps the current user loaded, which the switch loads again
        store.dispatch(currentUserApi.endpoints.getCurrentUser.initiate());
        await store.dispatch(
          remoteSyncApi.endpoints.checkoutWorktree.initiate({ worktree_id: 2 }),
        );
      },
    },
  ])("loads the remappings again when $name", async ({ request }) => {
    const { store } = setup({ remappings: [ORDERS_REMAPPING] });
    await findRow("public.orders");

    updateRemappings([CARTS_REMAPPING]);
    await act(() => request(store));

    expect(await screen.findByText("sales.carts")).toBeInTheDocument();
    expect(screen.queryByText("public.orders")).not.toBeInTheDocument();
  });

  it("shows an empty state without remappings", async () => {
    setup();

    expect(
      await screen.findByText("No table remappings yet"),
    ).toBeInTheDocument();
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
    const modal = await openDeleteModal(await findRow("public.orders"));
    expect(modal).toHaveTextContent(
      "Content in this worktree will use public.orders again. Questions will fail if that table, or a column they use, doesn’t exist. staging.feature_branch_public_orders_1a2b3c4d is deleted from the database, with its data. The next run of the transform creates both again.",
    );
    updateRemappings([]);
    await userEvent.click(
      within(modal).getByRole("button", { name: "Delete remapping" }),
    );

    await waitFor(() => {
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
    expect(
      fetchMock.callHistory.called(
        "path:/api/ee/remote-sync/table-remapping/1",
        {
          method: "DELETE",
        },
      ),
    ).toBe(true);
    expect(
      await screen.findByText("No table remappings yet"),
    ).toBeInTheDocument();
  });

  it("keeps the confirmation open when the deletion fails", async () => {
    setup({ remappings: [ORDERS_REMAPPING], hasDeleteError: true });
    const modal = await openDeleteModal(await findRow("public.orders"));

    await userEvent.click(
      within(modal).getByRole("button", { name: "Delete remapping" }),
    );

    expect(await within(modal).findByText("Not found.")).toBeInTheDocument();
  });
});
