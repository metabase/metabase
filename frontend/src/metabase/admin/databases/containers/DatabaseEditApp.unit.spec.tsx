import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupDatabaseAnonymousReachEndpoint,
  setupDatabaseEndpoints,
  setupDatabaseNotFoundEndpoint,
  setupDatabaseUsageInfoEndpoint,
  setupDeleteDatabaseEndpointError,
  setupEnginesEndpoint,
  setupListTransformsEndpoint,
  setupUserAttributesEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import type { Database, DatabaseId, TokenFeatures } from "metabase-types/api";
import {
  createMockDatabase,
  createMockDatabaseAnonymousReach,
  createMockEngines,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { DatabaseEditApp } from "./DatabaseEditApp";

const NON_EXISTING_DATABASE_ID = 999;

const SAMPLE_DATABASE = createMockDatabase({
  name: "Sample Database",
  is_sample: true,
});

interface SetupOpts {
  database: Database;
  hasNullDetails?: boolean;
  hasEnterprisePlugins?: boolean;
  tokenFeatures?: Partial<TokenFeatures>;
  isAdmin?: boolean;
}

const setup = ({
  database,
  hasNullDetails = false,
  hasEnterprisePlugins = false,
  tokenFeatures = {},
  isAdmin = true,
}: SetupOpts) => {
  if (hasNullDetails) {
    // Registered before `setupDatabaseEndpoints` so that this route matches
    // first. The backend can send `details: null`, which `Database` does not allow.
    fetchMock.get(`path:/api/database/${database.id}`, {
      ...database,
      details: null,
    });
  }
  setupEnginesEndpoint({});
  setupDatabaseEndpoints(database);
  setupEnginesEndpoint(createMockEngines());
  setupDatabaseUsageInfoEndpoint(database, {
    question: 0,
    dataset: 0,
    metric: 0,
    segment: 0,
    transform: 0,
  });
  setupDatabaseAnonymousReachEndpoint(
    database,
    createMockDatabaseAnonymousReach(),
  );
  setupUserAttributesEndpoint([]);
  setupListTransformsEndpoint([]);
  // The backend leaves a setting out when the token lacks its feature.
  fetchMock.get(`path:/api/database/${database.id}/settings-available`, {
    settings: {
      ...(tokenFeatures.workspaces && {
        "database-enable-workspaces": { enabled: true },
      }),
      ...(tokenFeatures["transform-table-remapping"] && {
        "database-transform-table-remapping-enabled": { enabled: true },
      }),
    },
  });

  const settings = mockSettings({
    "token-features": createMockTokenFeatures(tokenFeatures),
  });
  if (hasEnterprisePlugins) {
    setupEnterpriseOnlyPlugin("database_routing");
    setupEnterpriseOnlyPlugin("workspaces");
    setupEnterpriseOnlyPlugin("transform-table-remapping");
  }

  renderDatabaseEditApp(database.id, settings, isAdmin);
};

const setupNonExistingDatabase = () => {
  setupEnginesEndpoint(createMockEngines());
  setupDatabaseNotFoundEndpoint(NON_EXISTING_DATABASE_ID);
  fetchMock.get(
    `path:/api/database/${NON_EXISTING_DATABASE_ID}/settings-available`,
    { status: 404, body: "Not found." },
  );

  renderDatabaseEditApp(NON_EXISTING_DATABASE_ID);
};

const renderDatabaseEditApp = (
  databaseId: DatabaseId,
  settings = mockSettings({}),
  isAdmin = true,
) => {
  renderWithProviders(
    <Route path="/admin/databases/:databaseId" element={<DatabaseEditApp />} />,
    {
      withRouter: true,
      initialRoute: `/admin/databases/${databaseId}`,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
        settings,
      }),
    },
  );
};

const openDatabaseRemoval = async () => {
  await userEvent.click(
    await screen.findByRole("button", { name: "Remove this database" }),
  );
  return screen.findByRole("dialog");
};

const submitDatabaseRemoval = async (databaseName: string) => {
  const modal = await openDatabaseRemoval();
  await userEvent.type(
    within(modal).getByPlaceholderText("Are you completely sure?"),
    databaseName,
  );
  await userEvent.click(within(modal).getByRole("button", { name: "Delete" }));
  return modal;
};

const cancelDatabaseRemoval = async () => {
  await userEvent.click(
    within(screen.getByRole("dialog")).getByRole("button", { name: "Cancel" }),
  );
  await waitFor(() =>
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
  );
};

describe("DatabaseEditApp", () => {
  afterEach(() => {
    reinitialize();
  });

  it("shows every section for a regular database", async () => {
    setup({ database: createMockDatabase({ features: ["actions"] }) });

    expect(
      await screen.findByTestId("database-connection-info-section"),
    ).toBeInTheDocument();
    expect(
      screen.getByTestId("database-data-actions-section"),
    ).toBeInTheDocument();
    expect(
      screen.getByTestId("database-danger-zone-section"),
    ).toBeInTheDocument();
  });

  it("shows only the connection and danger zone sections for a stub database", async () => {
    setup({
      database: createMockDatabase({ features: ["actions"], is_stub: true }),
    });

    expect(
      await screen.findByTestId("database-connection-info-section"),
    ).toBeInTheDocument();
    expect(
      screen.queryByTestId("database-data-actions-section"),
    ).not.toBeInTheDocument();
    expect(
      screen.getByTestId("database-danger-zone-section"),
    ).toBeInTheDocument();
  });

  describe("workspaces", () => {
    it("shows the Workspaces section when the token has the workspaces feature", async () => {
      setup({
        database: createMockDatabase(),
        hasEnterprisePlugins: true,
        tokenFeatures: { workspaces: true },
      });

      expect(
        await screen.findByTestId("workspace-database-section"),
      ).toBeInTheDocument();
    });

    it("hides the Workspaces section when the token lacks the workspaces feature", async () => {
      setup({ database: createMockDatabase(), hasEnterprisePlugins: true });

      expect(
        await screen.findByTestId("database-connection-info-section"),
      ).toBeInTheDocument();
      expect(
        screen.queryByTestId("workspace-database-section"),
      ).not.toBeInTheDocument();
    });

    it("hides the Workspaces section without the enterprise plugin", async () => {
      setup({
        database: createMockDatabase(),
        tokenFeatures: { workspaces: true },
      });

      expect(
        await screen.findByTestId("database-connection-info-section"),
      ).toBeInTheDocument();
      expect(
        screen.queryByTestId("workspace-database-section"),
      ).not.toBeInTheDocument();
    });
  });

  it("shows the table remapping section when the token has its feature", async () => {
    setup({
      database: createMockDatabase({
        "can-manage": true,
        features: ["transforms/table"],
      }),
      hasEnterprisePlugins: true,
      tokenFeatures: { "transform-table-remapping": true },
    });

    expect(
      await screen.findByTestId("transform-table-remapping-database-section"),
    ).toBeInTheDocument();
  });

  describe("database routing", () => {
    const routableDatabase = createMockDatabase({
      engine: "postgres",
      features: ["database-routing"],
    });

    it("hides the database routing section when the token lacks the database_routing feature", async () => {
      setup({ database: routableDatabase, hasEnterprisePlugins: true });

      expect(
        await screen.findByTestId("database-connection-info-section"),
      ).toBeInTheDocument();
      expect(
        screen.queryByTestId("database-routing-section"),
      ).not.toBeInTheDocument();
    });

    it("shows the database routing section when the token has the database_routing feature", async () => {
      setup({
        database: routableDatabase,
        hasEnterprisePlugins: true,
        tokenFeatures: { database_routing: true },
      });

      expect(
        await screen.findByTestId("database-routing-section"),
      ).toBeInTheDocument();
    });

    it("hides the database routing section without the enterprise plugin", async () => {
      setup({
        database: routableDatabase,
        tokenFeatures: { database_routing: true },
      });

      expect(
        await screen.findByTestId("database-connection-info-section"),
      ).toBeInTheDocument();
      expect(
        screen.queryByTestId("database-routing-section"),
      ).not.toBeInTheDocument();
    });
  });

  it("shows the database and lets admins remove it when its details are null (metabase#25715)", async () => {
    setup({ database: SAMPLE_DATABASE, hasNullDetails: true });

    expect(
      await screen.findByTestId("database-connection-info-section"),
    ).toBeInTheDocument();
    expect(screen.getByTestId("breadcrumbs")).toHaveTextContent(
      "Sample Database",
    );
    expect(
      screen.getByRole("button", { name: "Remove this database" }),
    ).toBeEnabled();
  });

  it.each([
    { role: "a database manager", isAdmin: false },
    { role: "an admin", isAdmin: true },
  ])(
    "shows the sync actions to $role and the removal only to an admin (metabase#22293)",
    async ({ isAdmin }) => {
      setup({ database: SAMPLE_DATABASE, isAdmin });

      const connectionSection = await screen.findByTestId(
        "database-connection-info-section",
      );
      expect(
        within(connectionSection).getByRole("button", {
          name: "Sync database schema",
        }),
      ).toBeInTheDocument();
      expect(
        within(connectionSection).getByRole("button", {
          name: "Re-scan field values",
        }),
      ).toBeInTheDocument();

      const dangerZone = screen.getByTestId("database-danger-zone-section");
      expect(
        within(dangerZone).getByRole("button", {
          name: "Discard saved field values",
        }),
      ).toBeInTheDocument();
      expect(
        within(dangerZone).queryAllByRole("button", {
          name: "Remove this database",
        }),
      ).toHaveLength(isAdmin ? 1 : 0);
    },
  );

  it("shows a cloud-attached database without editing, removing or data actions", async () => {
    setup({
      database: {
        ...SAMPLE_DATABASE,
        features: ["actions"],
        is_attached_dwh: true,
      },
      hasNullDetails: true,
    });

    const connectionSection = await screen.findByTestId(
      "database-connection-info-section",
    );
    expect(screen.getByTestId("breadcrumbs")).toHaveTextContent(
      "Sample Database",
    );
    expect(
      within(connectionSection).getByRole("button", {
        name: "Edit connection details",
      }),
    ).toBeDisabled();
    expect(
      screen.queryByRole("button", { name: "Remove this database" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("database-data-actions-section"),
    ).not.toBeInTheDocument();
  });

  it("shows that data actions are enabled for the database", async () => {
    setup({
      database: createMockDatabase({
        features: ["actions"],
        settings: { "database-enable-actions": true },
      }),
    });

    expect(await screen.findByLabelText("Data actions")).toBeChecked();
  });

  it("shows removal error in open modal and clears it on reopen (metabase#69309)", async () => {
    const database = createMockDatabase({ name: "Test Database" });
    setup({ database });
    setupDeleteDatabaseEndpointError({
      databaseId: database.id,
      status: 400,
      body: { message: "Cannot remove this database" },
    });

    const modal = await submitDatabaseRemoval(database.name);
    expect(
      await within(modal).findByText("Cannot remove this database"),
    ).toBeInTheDocument();

    await cancelDatabaseRemoval();
    expect(
      within(await openDatabaseRemoval()).queryByText(
        "Cannot remove this database",
      ),
    ).not.toBeInTheDocument();
  });

  it("does not show removal error on reopen when removal fails after cancel (metabase#69309)", async () => {
    const database = createMockDatabase({ name: "Test Database" });
    setup({ database });
    setupDeleteDatabaseEndpointError({
      databaseId: database.id,
      status: 400,
      body: { message: "Cannot remove this database" },
      delay: 300,
    });

    await submitDatabaseRemoval(database.name);
    await cancelDatabaseRemoval();
    await fetchMock.callHistory.flush(true);

    expect(
      within(await openDatabaseRemoval()).queryByText(
        "Cannot remove this database",
      ),
    ).not.toBeInTheDocument();
  });

  it("shows an error instead of the database sections when the database does not exist (metabase#11037)", async () => {
    setupNonExistingDatabase();

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      screen.queryByTestId("database-connection-info-section"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("database-danger-zone-section"),
    ).not.toBeInTheDocument();
  });
});
