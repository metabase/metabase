import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  findRequests,
  setupDatabaseAnonymousReachEndpoint,
  setupDatabaseEndpoints,
  setupDatabaseListEndpoint,
  setupDatabaseNotFoundEndpoint,
  setupDatabaseSettingsAvailableEndpoint,
  setupDatabaseSettingsAvailableEndpointError,
  setupDatabaseStoreEndpoints,
  setupDatabaseUsageInfoEndpoint,
  setupDeleteDatabaseEndpointError,
  setupEnginesEndpoint,
  setupListSyncableDatabaseSchemasEndpoint,
  setupListSyncableDatabaseSchemasEndpointError,
  setupListTransformsEndpoint,
  setupListTransformsEndpointError,
  setupUserAttributesEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import type {
  Database,
  DatabaseId,
  GetDatabaseSettingsAvailableResponse,
  TokenFeatures,
} from "metabase-types/api";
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
  /** Hold the settings-available response until the test releases it. */
  holdSettingsAvailable?: boolean;
  settingsAvailableFails?: boolean;
  transformsFail?: boolean;
  syncableSchemasFail?: boolean;
  updateDatabase?: Parameters<
    typeof setupDatabaseStoreEndpoints
  >[1]["updateDatabase"];
}

const SECTION_ERROR = "Could not load the settings";

/** The requests that only the sections of enterprise plugins need. */
const getPluginRequestPaths = async () => {
  const gets = await findRequests("GET");
  return gets
    .map(({ url }) => new URL(url))
    .filter(
      ({ pathname, searchParams }) =>
        pathname.endsWith("/anonymous-reach") ||
        pathname.endsWith("/syncable_schemas") ||
        pathname === "/api/mt/user/attributes" ||
        pathname === "/api/transform" ||
        searchParams.has("router_database_id"),
    )
    .map(({ pathname }) => pathname)
    .sort();
};

const setup = ({
  database,
  hasNullDetails = false,
  hasEnterprisePlugins = false,
  tokenFeatures = {},
  isAdmin = true,
  holdSettingsAvailable = false,
  settingsAvailableFails = false,
  transformsFail = false,
  syncableSchemasFail = false,
  updateDatabase,
}: SetupOpts) => {
  if (updateDatabase) {
    // Registered before `setupDatabaseEndpoints` so that these routes match first.
    setupDatabaseStoreEndpoints(database, { updateDatabase });
  }
  if (hasNullDetails) {
    // Registered before `setupDatabaseEndpoints` so that this route matches
    // first. The backend can send `details: null`, which `Database` does not allow.
    fetchMock.get(`path:/api/database/${database.id}`, {
      ...database,
      details: null,
    });
  }
  // Registered before `setupDatabaseEndpoints`, which also serves the schemas.
  if (syncableSchemasFail) {
    setupListSyncableDatabaseSchemasEndpointError(database.id, 500);
  } else {
    setupListSyncableDatabaseSchemasEndpoint(database.id, [
      "public",
      "sandbox",
    ]);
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
  setupDatabaseListEndpoint([]);
  if (transformsFail) {
    setupListTransformsEndpointError(403);
  } else {
    setupListTransformsEndpoint([]);
  }
  // The backend leaves a setting out when the token lacks its feature.
  const settingsAvailable: GetDatabaseSettingsAvailableResponse = {
    settings: {
      ...(tokenFeatures.workspaces && {
        "database-enable-workspaces": { enabled: true },
      }),
      ...(tokenFeatures.remote_sync && {
        "database-transform-table-remapping-enabled": { enabled: true },
      }),
    },
  };
  const heldSettingsAvailable = defer<GetDatabaseSettingsAvailableResponse>();
  if (settingsAvailableFails) {
    setupDatabaseSettingsAvailableEndpointError(database.id, {
      status: 500,
      message: SECTION_ERROR,
    });
  } else {
    setupDatabaseSettingsAvailableEndpoint(
      database.id,
      holdSettingsAvailable ? heldSettingsAvailable.promise : settingsAvailable,
    );
  }

  const settings = mockSettings({
    "token-features": createMockTokenFeatures(tokenFeatures),
  });
  if (hasEnterprisePlugins) {
    setupEnterpriseOnlyPlugin("database_routing");
    setupEnterpriseOnlyPlugin("workspaces");
    setupEnterpriseOnlyPlugin("remote_sync");
  }

  renderDatabaseEditApp(database.id, settings, isAdmin);

  return {
    releaseSettingsAvailable: () =>
      heldSettingsAvailable.resolve(settingsAvailable),
  };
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
      withUndos: true,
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

  describe("loading", () => {
    it("shows one loader until everything that the sections need has loaded", async () => {
      const { releaseSettingsAvailable } = setup({
        database: createMockDatabase({ features: ["actions"] }),
        holdSettingsAvailable: true,
      });
      await waitForRequestsToSettle();

      expect(screen.getAllByTestId("loading-indicator")).toHaveLength(1);
      expect(
        screen.queryByTestId("database-header-section"),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByTestId("database-connection-info-section"),
      ).not.toBeInTheDocument();

      releaseSettingsAvailable();

      expect(
        await screen.findByTestId("database-connection-info-section"),
      ).toBeInTheDocument();
      expect(
        screen.getByTestId("database-data-actions-section"),
      ).toBeInTheDocument();
      expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
    });

    it("shows one error instead of the sections when the data of a section fails to load", async () => {
      setup({
        database: createMockDatabase({ features: ["actions"] }),
        settingsAvailableFails: true,
      });

      expect(await screen.findByText(SECTION_ERROR)).toBeInTheDocument();
      expect(
        screen.queryByTestId("database-header-section"),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByTestId("database-connection-info-section"),
      ).not.toBeInTheDocument();
    });

    it("requests nothing for the sections of plugins that are not enabled", async () => {
      setup({
        database: createMockDatabase({
          "can-manage": true,
          features: ["database-routing", "transforms/table"],
        }),
        tokenFeatures: { database_routing: true, remote_sync: true },
      });

      expect(
        await screen.findByTestId("database-connection-info-section"),
      ).toBeInTheDocument();
      await waitForRequestsToSettle();
      expect(await getPluginRequestPaths()).toEqual([]);
    });

    it("requests the data of the sections of enabled plugins", async () => {
      const database = createMockDatabase({
        "can-manage": true,
        features: ["database-routing", "transforms/table"],
      });
      setup({
        database,
        hasEnterprisePlugins: true,
        tokenFeatures: { database_routing: true, remote_sync: true },
      });

      expect(
        await screen.findByTestId("database-routing-section"),
      ).toBeInTheDocument();
      expect(await getPluginRequestPaths()).toEqual([
        "/api/database",
        `/api/database/${database.id}/anonymous-reach`,
        `/api/database/${database.id}/syncable_schemas`,
        "/api/mt/user/attributes",
        "/api/transform",
      ]);
    });

    it("skips the requests that only an admin may make", async () => {
      setup({
        database: createMockDatabase({
          features: ["database-routing"],
          router_user_attribute: "region",
        }),
        hasEnterprisePlugins: true,
        tokenFeatures: { database_routing: true },
        isAdmin: false,
      });

      expect(
        await screen.findByTestId("database-routing-section"),
      ).toBeInTheDocument();
      expect(await getPluginRequestPaths()).toEqual(["/api/database"]);
    });

    it("shows the sections when the transforms and the schemas can't be listed", async () => {
      setup({
        database: createMockDatabase({
          "can-manage": true,
          features: ["database-routing", "transforms/table"],
          settings: { "database-transform-table-remapping-enabled": true },
        }),
        hasEnterprisePlugins: true,
        tokenFeatures: { database_routing: true, remote_sync: true },
        transformsFail: true,
        syncableSchemasFail: true,
      });

      expect(
        await screen.findByTestId("database-routing-section"),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("combobox", { name: "Schema for replacement tables" }),
      ).toBeInTheDocument();
    });
  });

  describe("updates", () => {
    const database = createMockDatabase({ features: ["actions"] });

    it("shows a change before the server answers", async () => {
      const response = defer<Database>();
      setup({ database, updateDatabase: () => response.promise });

      const toggle = await screen.findByLabelText("Data actions");
      expect(toggle).not.toBeChecked();
      await userEvent.click(toggle);

      await waitFor(() => expect(toggle).toBeChecked());

      response.resolve({
        ...database,
        settings: { "database-enable-actions": true },
      });
      await waitForRequestsToSettle();
      expect(screen.getByLabelText("Data actions")).toBeChecked();
    });

    it("takes a change back and shows a toast when the server rejects it", async () => {
      const response = defer<{ status: number; message: string }>();
      setup({ database, updateDatabase: () => response.promise });

      const toggle = await screen.findByLabelText("Data actions");
      await userEvent.click(toggle);
      await waitFor(() => expect(toggle).toBeChecked());

      response.resolve({ status: 400, message: "Not allowed" });

      const toast = await screen.findByTestId("toast-undo");
      expect(within(toast).getByText("Not allowed")).toBeInTheDocument();
      expect(screen.getByLabelText("Data actions")).not.toBeChecked();
      expect(
        within(screen.getByTestId("database-data-actions-section")).queryByText(
          "Not allowed",
        ),
      ).not.toBeInTheDocument();
    });
  });

  it("offers the schemas that the page loaded for the table remapping section", async () => {
    setup({
      database: createMockDatabase({
        "can-manage": true,
        features: ["transforms/table"],
        settings: { "database-transform-table-remapping-enabled": true },
      }),
      hasEnterprisePlugins: true,
      tokenFeatures: { remote_sync: true },
    });

    await userEvent.click(
      await screen.findByRole("combobox", {
        name: "Schema for replacement tables",
      }),
    );

    expect(await screen.findByText("sandbox")).toBeInTheDocument();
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

  it("shows the table remapping section when the token has remote sync", async () => {
    setup({
      database: createMockDatabase({
        "can-manage": true,
        features: ["transforms/table"],
      }),
      hasEnterprisePlugins: true,
      tokenFeatures: { remote_sync: true },
    });

    expect(
      await screen.findByTestId("table-remapping-database-section"),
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
    await waitForRequestsToSettle();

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
