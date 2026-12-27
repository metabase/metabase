import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCurrentUserEndpoint,
  setupDatabasesEndpoints,
  setupDeleteTransformTableRemappingEndpoint,
  setupDeleteTransformTableRemappingEndpointError,
  setupListTransformTableRemappingsEndpoint,
  setupListTransformTableRemappingsEndpointError,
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
import { transformApi } from "metabase/api/transform";
import { transformJobApi } from "metabase/api/transform-job";
import { currentUserApi } from "metabase/current-user";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { remoteSyncApi } from "metabase-enterprise/api";
import type { TransformTableRemapping } from "metabase-types/api";
import {
  createMockDatabase,
  createMockTransformTableRemapping,
  createMockTransformTableRemappingCreator,
  createMockUser,
} from "metabase-types/api/mocks";

import { TransformTableRemappingListPage } from "./TransformTableRemappingListPage";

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

const ORDERS_REMAPPING = createMockTransformTableRemapping({
  id: 1,
  database_id: 1,
});

const CARTS_REMAPPING = createMockTransformTableRemapping({
  id: 2,
  database_id: 2,
  from_schema: "sales",
  from_table_name: "carts",
  to_schema: "dev",
  to_table_name: "carts_copy",
  created_at: "2026-02-03T12:00:00Z",
  creator: createMockTransformTableRemappingCreator({
    first_name: "Ada",
    last_name: "Lovelace",
    common_name: "Ada Lovelace",
  }),
});

type SetupOpts = {
  remappings?: TransformTableRemapping[];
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
  if (hasError) {
    setupListTransformTableRemappingsEndpointError();
  } else {
    setupListTransformTableRemappingsEndpoint(remappings);
  }
  remappings.forEach(({ id }) =>
    hasDeleteError
      ? setupDeleteTransformTableRemappingEndpointError(id)
      : setupDeleteTransformTableRemappingEndpoint(id),
  );

  return renderWithProviders(
    <Route
      path={Urls.transformTableRemappingList()}
      element={<TransformTableRemappingListPage />}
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

function updateRemappings(remappings: TransformTableRemapping[]) {
  fetchMock.removeRoutes({ names: ["transform-table-remappings"] });
  setupListTransformTableRemappingsEndpoint(remappings);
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

describe("TransformTableRemappingListPage", () => {
  it("lists the remappings", async () => {
    setup({ remappings: [ORDERS_REMAPPING, CARTS_REMAPPING] });

    const ordersRow = await findRow("public.orders");
    expect(within(ordersRow).getByText("Warehouse")).toBeInTheDocument();
    expect(
      within(ordersRow).getByText("staging.orders_copy"),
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
    expect(within(row).getByText("staging.orders_copy")).toBeInTheDocument();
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
      name: "a transform runs",
      url: "path:/api/transform/1/run",
      request: (store: Store) =>
        store.dispatch(transformApi.endpoints.runTransform.initiate(1)),
    },
    {
      name: "a transform job runs",
      url: "path:/api/transform-job/1/run",
      request: (store: Store) =>
        store.dispatch(transformJobApi.endpoints.runTransformJob.initiate(1)),
    },
    {
      name: "the user switches to another worktree",
      url: "path:/api/ee/remote-sync/checkout",
      request: (store: Store) => {
        // the app keeps the current user loaded, which the switch loads again
        store.dispatch(currentUserApi.endpoints.getCurrentUser.initiate());
        return store.dispatch(
          remoteSyncApi.endpoints.checkoutWorktree.initiate({ worktree_id: 2 }),
        );
      },
    },
  ])("loads the remappings again when $name", async ({ url, request }) => {
    const { store } = setup({ remappings: [ORDERS_REMAPPING] });
    await findRow("public.orders");

    updateRemappings([CARTS_REMAPPING]);
    fetchMock.any(url, {});
    await act(async () => {
      await request(store);
    });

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
      "Queries will read public.orders, and fail if it doesn’t exist. staging.orders_copy isn’t deleted. While table remapping is on, the next run of the transform creates the remapping again.",
    );
    updateRemappings([]);
    await userEvent.click(
      within(modal).getByRole("button", { name: "Delete remapping" }),
    );

    await waitFor(() => {
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
    expect(
      fetchMock.callHistory.called("path:/api/ee/transform-table-remapping/1", {
        method: "DELETE",
      }),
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
