import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { callMockEvent } from "__support__/events";
import {
  setupDatabasesEndpoints,
  setupGroupsEndpoint,
  setupPermissionsGraphEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { delay } from "__support__/utils";
import { DataPermissionsPage } from "metabase/admin/permissions/pages/DataPermissionsPage/DataPermissionsPage";
import { GroupsPermissionsPage } from "metabase/admin/permissions/pages/GroupDataPermissionsPage/GroupsPermissionsPage";
import { getBeforeUnloadUnsavedMessage } from "metabase/common/hooks/use-before-unload";
import {
  PLUGIN_ADMIN_PERMISSIONS_TABLE_ROUTES,
  reinitialize,
} from "metabase/plugins";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import {
  DataPermissionValue,
  type Database,
  type DatabasePermissions,
  type EnterpriseSettings,
  type Group,
  type GroupId,
  type PermissionsGraph,
  type Table,
} from "metabase-types/api";
import {
  createMockDatabase,
  createMockPermissionsGraph,
  createMockTable,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import { createMockGroup } from "metabase-types/api/mocks/group";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { ROUTED_DATABASE } from "../routed-database";
const NATIVE_QUERIES_PERMISSION_INDEX = 0;

const TEST_DATABASE = createSampleDatabase();

const TEST_GROUPS = [
  createMockGroup({
    id: 2,
    name: "Administrators",
    magic_group_type: "admin",
    member_count: 1,
  }),
  createMockGroup({
    id: 1,
    name: "All internal users",
    magic_group_type: "all-internal-users",
    member_count: 3,
  }),
];

const HIDDEN_TABLES = [
  "Accounts",
  "Analytic Events",
  "Feedback",
  "Invoices",
].map((displayName, index) =>
  createMockTable({
    id: 100 + index,
    db_id: TEST_DATABASE.id,
    schema: "PUBLIC",
    name: displayName.toUpperCase().replace(" ", "_"),
    display_name: displayName,
    data_layer: "hidden",
  }),
);

interface SetupOpts {
  initialRoute?: string;
  databases?: Database[];
  settings?: Partial<EnterpriseSettings>;
  permissionsByGroupId?: Partial<Record<GroupId, Partial<DatabasePermissions>>>;
  /** Tables the metadata endpoint returns only with `include_hidden=true`. */
  hiddenTables?: Table[];
  groups?: Omit<Group, "members">[];
  /** Holds this group's permissions graph until the test resolves it. */
  deferPermissionsOfGroupId?: GroupId;
  shouldWaitForLoader?: boolean;
}

const setup = async ({
  initialRoute = `/admin/permissions/data/group/${TEST_GROUPS[1].id}`,
  databases = [TEST_DATABASE],
  settings,
  permissionsByGroupId,
  hiddenTables = [],
  groups = TEST_GROUPS,
  deferPermissionsOfGroupId,
  shouldWaitForLoader = true,
}: SetupOpts = {}) => {
  const groupPermissions = defer<PermissionsGraph>();
  if (deferPermissionsOfGroupId != null) {
    // Registered first, so it answers before the default route below
    fetchMock.get(
      `path:/api/permissions/graph/group/${deferPermissionsOfGroupId}`,
      () => groupPermissions.promise,
    );
  }

  setupDatabasesEndpoints(databases);
  setupPermissionsGraphEndpoints(groups, databases, permissionsByGroupId);
  setupGroupsEndpoint(groups);

  // GET /api/database/:id/metadata does not return router_user_attribute,
  // and returns hidden tables only when asked to
  databases.forEach((database) => {
    fetchMock.get(`path:/api/database/${database.id}/metadata`, (call) => {
      const includeHidden =
        new URL(call.url).searchParams.get("include_hidden") === "true";
      return {
        ...database,
        tables: [
          ...(database.tables ?? []),
          ...(includeHidden ? hiddenTables : []),
        ],
        router_user_attribute: undefined,
      };
    });
  });

  const mockEventListener = jest.spyOn(window, "addEventListener");

  const { router } = renderWithProviders(
    <Route path="/admin/permissions/data" element={<DataPermissionsPage />}>
      {/*
       * v7 cannot parse v3 optional groups, so the app spells each depth out as
       * its own route (see GROUPS_PERMISSIONS_PATHS in permissions/routes.tsx).
       * Mirror that here.
       */}
      {[
        "group",
        "group/:groupId",
        "group/:groupId/database/:databaseId",
        "group/:groupId/database/:databaseId/schema/:schemaName",
      ].map((path) => (
        <Route key={path} path={path} element={<GroupsPermissionsPage />}>
          {PLUGIN_ADMIN_PERMISSIONS_TABLE_ROUTES}
        </Route>
      ))}
    </Route>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState:
        settings != null
          ? createMockState({ settings: mockSettings(settings) })
          : undefined,
    },
  );

  if (shouldWaitForLoader) {
    await waitForLoaderToBeRemoved();
  } else {
    // The page is still loading on purpose here, so there is nothing to wait
    // on. Flush the updates it is about to make, which the caller cannot do
    // once this has returned.
    await waitFor(() => {});
  }

  return { mockEventListener, router, groupPermissions };
};

const getPermissionTableRows = () =>
  within(screen.getByTestId("permission-table"))
    .getAllByRole("row")
    .slice(1) // header row
    .map((row) => [
      within(row).getAllByRole("cell")[0].textContent,
      ...within(row)
        .getAllByTestId("permissions-select")
        .map((select) => select.textContent),
    ]);

const editDatabasePermission = async () => {
  const permissionsSelectElem = (
    await screen.findAllByTestId("permissions-select")
  )[NATIVE_QUERIES_PERMISSION_INDEX];
  await userEvent.click(permissionsSelectElem);

  const clickElement = await screen.findByLabelText(/close icon/);
  await userEvent.click(clickElement);

  await delay(0);
};

describe("GroupsPermissionsPage", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("rendering", () => {
    it("should prompt to pick a group when none is selected", async () => {
      await setup({ initialRoute: "/admin/permissions/data/group" });

      expect(
        await screen.findByText("Select a group to see its data permissions"),
      ).toBeVisible();
    });

    it("draws the editor as a skeleton with a row per database while the group's permissions load", async () => {
      const analysts = createMockGroup({ id: 3, name: "Analysts" });
      const groups = [...TEST_GROUPS, analysts];
      const databases = [
        TEST_DATABASE,
        createMockDatabase({ id: 5, name: "Warehouse" }),
      ];
      const { groupPermissions } = await setup({
        initialRoute: `/admin/permissions/data/group/${analysts.id}`,
        groups,
        databases,
        deferPermissionsOfGroupId: analysts.id,
        shouldWaitForLoader: false,
      });

      // Once the page has loaded, the editor's skeleton has a header row, then
      // one row per database, where the page's had typical ones
      await waitFor(() =>
        expect(
          within(screen.getByTestId("loading-indicator")).getAllByRole("row", {
            hidden: true,
          }),
        ).toHaveLength(databases.length + 1),
      );
      expect(screen.getByRole("status")).toHaveTextContent("Loading...");
      expect(
        screen.queryByRole("row", { name: /Warehouse/ }),
      ).not.toBeInTheDocument();

      groupPermissions.resolve(
        createMockPermissionsGraph({ groups: [analysts], databases }),
      );

      await waitForLoaderToBeRemoved();
      expect(
        await screen.findByRole("row", { name: /Warehouse/ }),
      ).toBeInTheDocument();
    });

    it("shows a group it has loaded before at once, while it refetches its permissions", async () => {
      const analysts = createMockGroup({ id: 3, name: "Analysts" });
      const analystsPermissions = createMockPermissionsGraph({
        groups: [analysts],
        databases: [TEST_DATABASE],
      });
      const refetch = defer<PermissionsGraph>();
      let isRefetching = false;
      // Registered first, so it answers before the default route
      fetchMock.get(`path:/api/permissions/graph/group/${analysts.id}`, () =>
        isRefetching ? refetch.promise : analystsPermissions,
      );
      await setup({
        initialRoute: `/admin/permissions/data/group/${analysts.id}`,
        groups: [...TEST_GROUPS, analysts],
      });

      await userEvent.click(
        screen.getByRole("menuitem", { name: "Administrators" }),
      );
      isRefetching = true;
      await userEvent.click(screen.getByRole("menuitem", { name: "Analysts" }));

      expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
      expect(
        screen.getByRole("row", { name: /Sample Database/ }),
      ).toBeInTheDocument();

      refetch.resolve(analystsPermissions);
      await waitFor(() => {});
    });

    it("should show 'Cancel' and 'Save Changes' when user makes changes to permissions", async () => {
      await setup();

      await editDatabasePermission();

      expect(screen.getByText("Cancel")).toBeInTheDocument();
      expect(screen.getByText("Save changes")).toBeInTheDocument();
    });
  });

  describe("permission table", () => {
    it("lists the hidden tables of a database", async () => {
      await setup({
        initialRoute: `/admin/permissions/data/group/${TEST_GROUPS[1].id}/database/${TEST_DATABASE.id}`,
        hiddenTables: HIDDEN_TABLES,
        permissionsByGroupId: {
          1: { "create-queries": DataPermissionValue.NO },
        },
      });

      expect(await screen.findByText("Analytic Events")).toBeInTheDocument();
      expect(getPermissionTableRows()).toEqual([
        ["Accounts", "No"],
        ["Analytic Events", "No"],
        ["Feedback", "No"],
        ["Invoices", "No"],
        ["Orders", "No"],
        ["People", "No"],
        ["Products", "No"],
        ["Reviews", "No"],
      ]);
    });

    it("does not show the View data column in OSS", async () => {
      await setup();

      const table = await screen.findByTestId("permission-table");
      expect(
        within(table).getByRole("columnheader", { name: "Database name" }),
      ).toBeInTheDocument();
      expect(
        within(table).getByRole("columnheader", { name: "Create queries" }),
      ).toBeInTheDocument();
      // The EE positive control, with the View data column, is in
      // GroupsPermissionsPageTenants.unit.spec.tsx
      expect(
        within(table).queryByRole("columnheader", { name: "View data" }),
      ).not.toBeInTheDocument();
    });

    it("shows the Administrators permissions down to the tables", async () => {
      const { router } = await setup({
        // All internal users is the open group, and has other values, so the
        // values below can only come from the Administrators graph
        permissionsByGroupId: {
          1: { "create-queries": DataPermissionValue.NO },
        },
      });
      expect(getPermissionTableRows()).toEqual([["Sample Database", "No"]]);

      await userEvent.click(
        screen.getByRole("menuitem", { name: /Administrators/ }),
      );

      expect(router?.location.pathname).toBe(
        `/admin/permissions/data/group/${TEST_GROUPS[0].id}`,
      );
      expect(
        await screen.findByText("Permissions for the Administrators group"),
      ).toBeInTheDocument();
      expect(screen.getByText("1 person")).toBeInTheDocument();
      expect(getPermissionTableRows()).toEqual([
        ["Sample Database", "Query builder and native"],
      ]);

      await userEvent.click(
        within(screen.getByTestId("permission-table")).getByText(
          "Sample Database",
        ),
      );

      expect(await screen.findByText("Orders")).toBeInTheDocument();
      expect(getPermissionTableRows()).toEqual([
        ["Orders", "Query builder and native"],
        ["People", "Query builder and native"],
        ["Products", "Query builder and native"],
        ["Reviews", "Query builder and native"],
      ]);
    });
  });

  describe("database routing", () => {
    it("marks a database with routing enabled in the group's database list", async () => {
      await setup({ databases: [ROUTED_DATABASE] });

      expect(
        within(screen.getByTestId("permission-table")).getByText(
          "(Database routing enabled)",
        ),
      ).toBeInTheDocument();
    });

    it("marks a database with routing enabled in the breadcrumbs of the group's table list", async () => {
      await setup({
        databases: [TEST_DATABASE, ROUTED_DATABASE],
        initialRoute: `/admin/permissions/data/group/${TEST_GROUPS[1].id}/database/${ROUTED_DATABASE.id}`,
      });

      expect(
        within(
          await screen.findByTestId("permissions-editor-breadcrumbs"),
        ).getByText("(Database routing enabled)"),
      ).toBeInTheDocument();
    });
  });

  describe("triggering beforeunload events", () => {
    it("should generate beforeunload event when user edits database permissions", async () => {
      const { mockEventListener } = await setup();

      await editDatabasePermission();

      const mockEvent = callMockEvent(mockEventListener, "beforeunload");

      expect(mockEvent.preventDefault).toHaveBeenCalled();
      expect(mockEvent.returnValue).toBe(getBeforeUnloadUnsavedMessage());
    });

    it("should not have beforeunload event when permissions are unedited", async function () {
      const { mockEventListener } = await setup();
      const mockEvent = callMockEvent(mockEventListener, "beforeunload");
      expect(mockEvent.preventDefault).not.toHaveBeenCalled();
      expect(mockEvent.returnValue).toBe(undefined);
    });
  });

  describe("transforms permission column", () => {
    afterEach(() => {
      reinitialize();
    });

    async function expectDatabaseNameColumn() {
      expect(
        await screen.findByRole("columnheader", { name: "Database name" }),
      ).toBeInTheDocument();
    }

    it("does not show the Transforms column in OSS, even with transforms enabled", async () => {
      await setup({
        settings: {
          "transforms-enabled": true,
          "token-features": createMockTokenFeatures(),
        },
      });

      await expectDatabaseNameColumn();
      expect(
        screen.queryByRole("columnheader", { name: /Transforms/ }),
      ).not.toBeInTheDocument();
    });

    it.each([
      { transformsEnabled: false, showsColumn: false },
      { transformsEnabled: true, showsColumn: true },
    ])(
      "shows the Transforms column in pro self-hosted only when transforms are enabled (enabled: $transformsEnabled)",
      async ({ transformsEnabled, showsColumn }) => {
        const tokenFeatures = createMockTokenFeatures({
          advanced_permissions: true,
          "transforms-basic": true,
        });
        mockSettings({ "token-features": tokenFeatures });
        setupEnterpriseOnlyPlugin("feature_level_permissions");

        await setup({
          settings: {
            "transforms-enabled": transformsEnabled,
            "token-features": tokenFeatures,
          },
        });

        await expectDatabaseNameColumn();
        expect(
          screen.getByRole("columnheader", { name: /Manage database/ }),
        ).toBeInTheDocument();
        expect(
          screen.queryAllByRole("columnheader", { name: /Transforms/ }),
        ).toHaveLength(showsColumn ? 1 : 0);
      },
    );
  });

  // Initializing the plugin is global for this file, so this block runs last
  describe("instance analytics database (metabase#44856)", () => {
    const AUDIT_DATABASE = createMockDatabase({
      id: 13371337,
      name: "Internal Metabase database",
      is_audit: true,
    });

    beforeEach(() => {
      mockSettings({
        "token-features": createMockTokenFeatures({ audit_app: true }),
      });
      setupEnterpriseOnlyPlugin("audit_app");
    });

    it("does not list the instance analytics database in a group's permissions", async () => {
      await setup({
        initialRoute: `/admin/permissions/data/group/${TEST_GROUPS[0].id}`,
        databases: [AUDIT_DATABASE, TEST_DATABASE],
      });

      const table = await screen.findByTestId("permission-table");
      expect(within(table).getByText(TEST_DATABASE.name)).toBeInTheDocument();
      expect(
        within(table).queryByText(AUDIT_DATABASE.name),
      ).not.toBeInTheDocument();
    });
  });
});
