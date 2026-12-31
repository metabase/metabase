import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCheckoutRemoteSyncWorktreeEndpoint,
  setupCurrentUserEndpoint,
  setupRemoteSyncCurrentTaskEndpoint,
  setupRemoteSyncTableRemappingsEndpoint,
  setupRemoteSyncTableRemappingsEndpointError,
  setupRunTransformEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Api, transformApi } from "metabase/api";
import { invalidateRemoteSyncContentTags } from "metabase/api/tags";
import { currentUserApi } from "metabase/current-user";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { remoteSyncApi } from "metabase-enterprise/api";
import type { RemoteSyncTableRemapping } from "metabase-types/api";
import {
  createMockRemoteSyncPulledOutcome,
  createMockRemoteSyncTableRemapping,
  createMockRemoteSyncTask,
  createMockRunTransformResponse,
  createMockUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import { SyncTaskModal } from "../../components/SyncTaskModal";

import { TableRemappingListPage } from "./TableRemappingListPage";

const ORDERS_REMAPPING = createMockRemoteSyncTableRemapping({
  id: 1,
  database_id: 1,
  database: { id: 1, name: "Warehouse" },
});

const CARTS_REMAPPING = createMockRemoteSyncTableRemapping({
  id: 2,
  database_id: 2,
  database: { id: 2, name: "Shop" },
  from_schema: "sales",
  from_table_name: "carts",
  to_schema: "mb__isolation",
  to_table_name: "00112233445566778899aabbccddeeff",
  created_at: "2026-02-03T12:00:00Z",
  creator: createMockUserInfo({
    first_name: "Ada",
    last_name: "Lovelace",
    common_name: "Ada Lovelace",
  }),
});

// its creator has no names
const TICKETS_REMAPPING = createMockRemoteSyncTableRemapping({
  id: 3,
  database_id: 3,
  database: { id: 3, name: "Archive" },
  from_table_name: "tickets",
  to_table_name: "feature_tickets",
  created_at: "2025-12-01T00:00:00Z",
  creator: createMockUserInfo({
    first_name: null,
    last_name: null,
    email: "zoe@metabase.test",
  }),
});

type SetupOpts = {
  remappings?: RemoteSyncTableRemapping[];
  isAdmin?: boolean;
  isRemoteSyncConfigured?: boolean;
  hasError?: boolean;
  /** Shows the modal of a running pull beside the page. */
  isPulling?: boolean;
};

function setup({
  remappings = [],
  isAdmin = true,
  isRemoteSyncConfigured = true,
  hasError = false,
  isPulling = false,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1200, height: 600 });
  setupCurrentUserEndpoint(createMockUser({ is_superuser: isAdmin }));
  setupCheckoutRemoteSyncWorktreeEndpoint();
  if (hasError) {
    setupRemoteSyncTableRemappingsEndpointError();
  } else {
    setupRemoteSyncTableRemappingsEndpoint(remappings);
  }

  return renderWithProviders(
    <Route
      path={Urls.transformTableRemappingList()}
      element={
        <>
          <TableRemappingListPage />
          {isPulling && (
            <SyncTaskModal
              title="Pull"
              taskId={1}
              onClose={jest.fn<void, []>()}
            />
          )}
        </>
      }
    />,
    {
      withRouter: true,
      initialRoute: Urls.transformTableRemappingList(),
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
        settings: mockSettings({
          "git-sync-enabled": isRemoteSyncConfigured,
          "git-sync-branch": isRemoteSyncConfigured ? "main" : null,
        }),
      }),
    },
  );
}

type Store = ReturnType<typeof setup>["store"];

function updateRemappings(remappings: RemoteSyncTableRemapping[]) {
  fetchMock.removeRoutes({ names: ["remote-sync-table-remappings"] });
  setupRemoteSyncTableRemappingsEndpoint(remappings);
}

async function findRow(name: string) {
  const rows = await screen.findAllByRole("row");
  const row = rows.find((row) => within(row).queryByText(name) != null);
  if (!row) {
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
        "mb__isolation.0123456789abcdef0123456789abcdef",
      ),
    ).toBeInTheDocument();
    expect(within(ordersRow).getByText("Testy Tableton")).toBeInTheDocument();

    const cartsRow = await findRow("sales.carts");
    expect(within(cartsRow).getByText("Shop")).toBeInTheDocument();
    expect(
      within(cartsRow).getByText(
        "mb__isolation.00112233445566778899aabbccddeeff",
      ),
    ).toBeInTheDocument();
    expect(within(cartsRow).getByText("Ada Lovelace")).toBeInTheDocument();
    expect(within(cartsRow).getByText("February 3, 2026")).toBeInTheDocument();
  });

  it("lists a remapping of an unknown creator", async () => {
    setup({
      remappings: [{ ...ORDERS_REMAPPING, creator: null }],
    });

    const row = await findRow("public.orders");
    expect(
      within(row).getByText("mb__isolation.0123456789abcdef0123456789abcdef"),
    ).toBeInTheDocument();
    expect(row).not.toHaveTextContent("undefined");
  });

  it("filters the remappings by search", async () => {
    setup({ remappings: [ORDERS_REMAPPING, CARTS_REMAPPING] });
    await findRow("public.orders");

    await userEvent.type(
      screen.getByPlaceholderText("Search..."),
      "00112233445566778899aabbccddeeff",
    );
    await waitFor(() => {
      expect(screen.queryByText("public.orders")).not.toBeInTheDocument();
    });
    expect(
      screen.getByText("mb__isolation.00112233445566778899aabbccddeeff"),
    ).toBeInTheDocument();

    await userEvent.type(screen.getByPlaceholderText("Search..."), "zzz");
    expect(
      await screen.findByText("No worktree tables found"),
    ).toBeInTheDocument();
  });

  it("shows the email of a creator without names", async () => {
    setup({ remappings: [TICKETS_REMAPPING] });

    const row = await findRow("public.tickets");
    expect(within(row).getByText("zoe@metabase.test")).toBeInTheDocument();
  });

  it.each([
    {
      column: "Database",
      tables: ["public.tickets", "sales.carts", "public.orders"],
    },
    {
      column: "Original table",
      tables: ["public.orders", "public.tickets", "sales.carts"],
    },
    {
      column: "Replacement table",
      tables: ["sales.carts", "public.orders", "public.tickets"],
    },
    {
      column: "Created by",
      tables: ["sales.carts", "public.orders", "public.tickets"],
    },
    {
      column: "Created at",
      tables: ["public.tickets", "public.orders", "sales.carts"],
    },
  ])("sorts the remappings by $column", async ({ column, tables }) => {
    setup({
      remappings: [ORDERS_REMAPPING, CARTS_REMAPPING, TICKETS_REMAPPING],
    });
    await findRow("public.orders");
    const getTables = () =>
      screen.getAllByText(/^(public|sales)\./).map((cell) => cell.textContent);
    expect(getTables()).toEqual([
      "public.orders",
      "sales.carts",
      "public.tickets",
    ]);

    await userEvent.click(
      screen.getByRole("columnheader", { name: new RegExp(`^${column}`) }),
    );

    expect(getTables()).toEqual(tables);
  });

  it.each([
    {
      name: "the content tags of remote sync are invalidated",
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
      await screen.findByText("No worktree tables yet"),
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

  it("is not found when remote sync is not set up", async () => {
    setup({ isRemoteSyncConfigured: false });

    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();
  });

  it("loads the remappings again after a run of a transform", async () => {
    const transformId = 7;
    const { store } = setup({ remappings: [ORDERS_REMAPPING] });
    setupRunTransformEndpoint(transformId, createMockRunTransformResponse());
    await findRow("public.orders");

    updateRemappings([CARTS_REMAPPING]);
    await act(async () => {
      await store.dispatch(
        transformApi.endpoints.runTransform.initiate(transformId),
      );
    });

    expect(await screen.findByText("sales.carts")).toBeInTheDocument();
    expect(screen.queryByText("public.orders")).not.toBeInTheDocument();
  });

  it("does not search the creation date", async () => {
    setup({ remappings: [CARTS_REMAPPING] });
    await findRow("sales.carts");

    // CARTS_REMAPPING was created at 2026-02-03T12:00:00Z
    await userEvent.type(screen.getByPlaceholderText("Search..."), "2026-02");

    expect(
      await screen.findByText("No worktree tables found"),
    ).toBeInTheDocument();
    expect(screen.queryByText("sales.carts")).not.toBeInTheDocument();
  });

  it.each([
    { column: "database", text: "shop" },
    { column: "original table", text: "SALES.carts" },
    { column: "creator", text: "lovelace" },
  ])("searches the $column", async ({ text }) => {
    setup({ remappings: [ORDERS_REMAPPING, CARTS_REMAPPING] });
    await findRow("public.orders");

    await userEvent.type(screen.getByPlaceholderText("Search..."), text);

    await waitFor(() => {
      expect(screen.queryByText("public.orders")).not.toBeInTheDocument();
    });
    expect(screen.getByText("sales.carts")).toBeInTheDocument();
  });

  it("loads the remappings again after a pull", async () => {
    setupRemoteSyncCurrentTaskEndpoint(
      createMockRemoteSyncTask({
        id: 1,
        status: "successful",
        outcome: createMockRemoteSyncPulledOutcome(),
      }),
      { delay: 500 },
    );
    const { store } = setup({
      remappings: [ORDERS_REMAPPING],
      isPulling: true,
    });
    // the app keeps the current user loaded, which the pull loads again
    store.dispatch(currentUserApi.endpoints.getCurrentUser.initiate());
    expect(await screen.findByText("public.orders")).toBeInTheDocument();

    updateRemappings([CARTS_REMAPPING]);

    expect(await screen.findByText("sales.carts")).toBeInTheDocument();
    expect(screen.queryByText("public.orders")).not.toBeInTheDocument();
  });
});
