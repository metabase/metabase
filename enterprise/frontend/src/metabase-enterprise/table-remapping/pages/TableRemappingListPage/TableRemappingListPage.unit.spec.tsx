import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateTableRemappingEndpoint,
  setupCreateTableRemappingEndpointError,
  setupDatabasesEndpoints,
  setupDeleteTableRemappingEndpoint,
  setupListTableRemappingsEndpoint,
  setupListTableRemappingsEndpointError,
  setupSchemaTablesNotFoundEndpoint,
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
  createMockTable,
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
  tables: [
    createMockTable({ id: 1, db_id: 1, schema: "public", name: "orders" }),
    createMockTable({ id: 2, db_id: 1, schema: "staging", name: "people" }),
  ],
});

const MYSQL = createMockDatabase({
  id: 2,
  name: "Shop",
  engine: "mysql",
  features: [],
  tables: [createMockTable({ id: 3, db_id: 2, schema: "", name: "carts" })],
});

const MONGO = createMockDatabase({
  id: 3,
  name: "Documents",
  engine: "mongo",
  features: [],
  tables: [],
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
  createError?: string;
};

function setup({
  remappings = [],
  isAdmin = true,
  isDefaultWorktree = false,
  isSyncEnabled = true,
  hasError = false,
  createError,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1200, height: 600 });
  setupDatabasesEndpoints([POSTGRES, MYSQL, MONGO]);
  if (hasError) {
    setupListTableRemappingsEndpointError();
  } else {
    setupListTableRemappingsEndpoint(remappings);
  }
  if (createError != null) {
    setupCreateTableRemappingEndpointError(createError);
  } else {
    setupCreateTableRemappingEndpoint(createMockTableRemapping());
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

async function openNewModal() {
  await userEvent.click(
    await screen.findByRole("button", { name: "New remapping" }),
  );
  return screen.findByRole("dialog");
}

async function pickOption(label: string, option: string) {
  await userEvent.click(await screen.findByLabelText(label));
  await userEvent.click(await screen.findByRole("option", { name: option }));
}

async function typeOption(label: string, option: string) {
  await userEvent.type(await screen.findByLabelText(label), option);
  await userEvent.click(
    await screen.findByRole("option", { name: `Use ${option}` }),
  );
}

async function getCreateRequestBody(): Promise<unknown> {
  await waitFor(() => {
    expect(
      fetchMock.callHistory.calls("path:/api/ee/table-remapping", {
        method: "POST",
      }),
    ).toHaveLength(1);
  });
  const call = fetchMock.callHistory.lastCall("path:/api/ee/table-remapping", {
    method: "POST",
  });
  const body: unknown = await call?.request?.json();
  return body;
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

  it("creates a remapping in a database with schemas", async () => {
    setup();
    setupSchemaTablesNotFoundEndpoint(POSTGRES.id, "scratch");
    const modal = await openNewModal();

    await pickOption("Database", "Warehouse");
    await pickOption("Original schema", "public");
    await pickOption("Original table", "orders");
    await typeOption("Replacement schema", "scratch");
    await typeOption("Replacement table", "orders_copy");
    await userEvent.click(
      within(modal).getByRole("button", { name: "Create remapping" }),
    );

    expect(await getCreateRequestBody()).toEqual({
      database_id: 1,
      from_schema: "public",
      from_table_name: "orders",
      to_schema: "scratch",
      to_table_name: "orders_copy",
    });
    await waitFor(() => {
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
  });

  it("sends null schemas for a database without schemas", async () => {
    setup();
    const modal = await openNewModal();

    await pickOption("Database", "Shop");
    await pickOption("Original table", "carts");
    expect(screen.queryByLabelText("Original schema")).not.toBeInTheDocument();
    expect(
      screen.queryByLabelText("Replacement schema"),
    ).not.toBeInTheDocument();
    await typeOption("Replacement table", "carts_copy");
    await userEvent.click(
      within(modal).getByRole("button", { name: "Create remapping" }),
    );

    expect(await getCreateRequestBody()).toEqual({
      database_id: 2,
      from_schema: null,
      from_table_name: "carts",
      to_schema: null,
      to_table_name: "carts_copy",
    });
  });

  it("offers the known tables as replacements", async () => {
    setup();
    const modal = await openNewModal();

    await pickOption("Database", "Warehouse");
    await pickOption("Original schema", "public");
    await pickOption("Original table", "orders");
    await pickOption("Replacement schema", "staging");
    await pickOption("Replacement table", "people");
    await userEvent.click(
      within(modal).getByRole("button", { name: "Create remapping" }),
    );

    expect(await getCreateRequestBody()).toMatchObject({
      to_schema: "staging",
      to_table_name: "people",
    });
  });

  it("offers only SQL databases", async () => {
    setup();
    await openNewModal();

    await userEvent.click(screen.getByLabelText("Database"));
    expect(
      await screen.findByRole("option", { name: "Shop" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("option", { name: "Documents" }),
    ).not.toBeInTheDocument();
  });

  it("clears the tables when the database changes", async () => {
    setup();
    await openNewModal();
    await pickOption("Database", "Warehouse");
    await pickOption("Original schema", "public");
    await pickOption("Original table", "orders");

    await pickOption("Database", "Shop");

    expect(screen.getByLabelText("Original table")).toHaveValue("");
  });

  it("shows why a remapping was refused", async () => {
    setup({ createError: "public.orders already has a remapping." });
    const modal = await openNewModal();
    await pickOption("Database", "Shop");
    await pickOption("Original table", "carts");
    await typeOption("Replacement table", "carts_copy");
    await userEvent.click(
      within(modal).getByRole("button", { name: "Create remapping" }),
    );

    expect(
      await screen.findByText("public.orders already has a remapping."),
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
