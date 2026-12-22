import { userEvent } from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { callMockEvent } from "__support__/events";
import {
  setupDatabasesEndpoints,
  setupGroupsEndpoint,
  setupPermissionsGraphEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { delay } from "__support__/utils";
import { DataPermissionsPage } from "metabase/admin/permissions/pages/DataPermissionsPage/DataPermissionsPage";
import { DatabasesPermissionsPage } from "metabase/admin/permissions/pages/DatabasePermissionsPage/DatabasesPermissionsPage";
import { getBeforeUnloadUnsavedMessage } from "metabase/common/hooks/use-before-unload";
import {
  PLUGIN_ADMIN_PERMISSIONS_TABLE_GROUP_ROUTES,
  reinitialize,
} from "metabase/plugins";
import { Route } from "metabase/router";
import { setLocalization } from "metabase/utils/i18n";
import { defer } from "metabase/utils/promise";
import {
  DataPermission,
  DataPermissionValue,
  type Database,
  type EnterpriseSettings,
  type Group,
  type PermissionsGraph,
} from "metabase-types/api";
import {
  createMockDatabase,
  createMockPermissionsGraph,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import { createMockGroup } from "metabase-types/api/mocks/group";
import {
  ORDERS_ID,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { ROUTED_DATABASE } from "../routed-database";
const TEST_DATABASE = createSampleDatabase();

const TEST_GROUPS = [
  createMockGroup({
    id: 1,
    name: "All internal users",
    magic_group_type: "all-internal-users",
  }),
  createMockGroup({ id: 2, name: "Administrators", magic_group_type: "admin" }),
];

interface SetupOpts {
  shouldWaitForLoader?: boolean;
  showUpdatedPermissionModal?: boolean;
  deferDatabaseMetadata?: boolean;
  /** Holds the database's permissions graph until the test resolves it. */
  deferDatabasePermissions?: boolean;
  databases?: Database[];
  initialRoute?: string;
  groups?: Omit<Group, "members">[];
  permissionsByGroupId?: Parameters<typeof setupPermissionsGraphEndpoints>[2];
  settings?: Partial<EnterpriseSettings>;
}

const setup = async ({
  shouldWaitForLoader = true,
  showUpdatedPermissionModal = false,
  deferDatabaseMetadata = false,
  deferDatabasePermissions = false,
  databases = [TEST_DATABASE],
  initialRoute = `/admin/permissions/data/database/${databases[0].id}`,
  groups = TEST_GROUPS,
  permissionsByGroupId,
  settings,
}: SetupOpts = {}) => {
  const databasePermissions = defer<PermissionsGraph>();
  if (deferDatabasePermissions) {
    // Registered first, so it answers before the default route below
    fetchMock.get(
      `path:/api/permissions/graph/db/${databases[0].id}`,
      () => databasePermissions.promise,
    );
  }

  setupDatabasesEndpoints(databases);
  setupPermissionsGraphEndpoints(groups, databases, permissionsByGroupId);
  setupGroupsEndpoint(groups);

  const databaseMetadata = defer<Database>();

  // GET /api/database/:id/metadata does not return router_user_attribute
  databases.forEach((database) => {
    fetchMock.get(
      `path:/api/database/${database.id}/metadata`,
      deferDatabaseMetadata
        ? () => databaseMetadata.promise
        : { ...database, router_user_attribute: undefined },
    );
  });

  const mockEventListener = jest.spyOn(window, "addEventListener");

  renderWithProviders(
    <Route path="/admin/permissions/data" element={<DataPermissionsPage />}>
      {/*
       * v7 cannot parse v3 optional groups, so the app spells each depth out as
       * its own route (see DATABASES_PERMISSIONS_PATHS in permissions/routes.tsx).
       * Mirror that here.
       */}
      {[
        "database",
        "database/:databaseId",
        "database/:databaseId/schema/:schemaName",
        "database/:databaseId/schema/:schemaName/table/:tableId",
      ].map((path) => (
        <Route key={path} path={path} element={<DatabasesPermissionsPage />}>
          {PLUGIN_ADMIN_PERMISSIONS_TABLE_GROUP_ROUTES}
        </Route>
      ))}
    </Route>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: {
        settings: mockSettings({
          "show-updated-permission-modal": showUpdatedPermissionModal,
          ...settings,
        }),
      },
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

  return { mockEventListener, databaseMetadata, databasePermissions };
};

const editDatabasePermission = async () => {
  const row = await screen.findByRole("row", { name: /All internal users/i });
  const permissionSelect = within(row).getAllByTestId("permissions-select")[0];
  await userEvent.click(permissionSelect);

  const clickElement = screen.getByLabelText(/close icon/);
  await userEvent.click(clickElement);

  await delay(0);
};

describe("DatabasesPermissionsPage", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("rendering", () => {
    it("should keep the permissions tabs visible while data is loading", async () => {
      const { databasePermissions } = await setup({
        shouldWaitForLoader: false,
        deferDatabasePermissions: true,
      });

      expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
      expect(screen.getByRole("tab", { name: "Data" })).toBeInTheDocument();
      expect(
        screen.getByRole("tab", { name: "Collections" }),
      ).toBeInTheDocument();

      databasePermissions.resolve(
        createMockPermissionsGraph({
          groups: TEST_GROUPS,
          databases: [TEST_DATABASE],
        }),
      );
      await waitForLoaderToBeRemoved();
    });

    it("draws the editor as a skeleton with a row per group while the database's permissions load", async () => {
      const { databasePermissions } = await setup({
        shouldWaitForLoader: false,
        deferDatabasePermissions: true,
      });

      // Once the page has loaded, the editor's skeleton has a header row, then
      // one row per group, where the page's had typical ones
      const getSkeletonRows = () =>
        within(screen.getByTestId("loading-indicator")).getAllByRole("row", {
          hidden: true,
        });
      await waitFor(() =>
        expect(getSkeletonRows()).toHaveLength(TEST_GROUPS.length + 1),
      );
      expect(screen.getByRole("status")).toHaveTextContent("Loading...");
      expect(
        screen.queryByRole("row", { name: /All internal users/i }),
      ).not.toBeInTheDocument();

      databasePermissions.resolve(
        createMockPermissionsGraph({
          groups: TEST_GROUPS,
          databases: [TEST_DATABASE],
        }),
      );

      await waitForLoaderToBeRemoved();
      expect(
        await screen.findByRole("row", { name: /All internal users/i }),
      ).toBeInTheDocument();
    });

    it("should open the split permissions modal only after data has loaded", async () => {
      const { databaseMetadata } = await setup({
        shouldWaitForLoader: false,
        showUpdatedPermissionModal: true,
        deferDatabaseMetadata: true,
      });

      await delay(0);
      expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

      databaseMetadata.resolve(TEST_DATABASE);

      await waitForLoaderToBeRemoved();
      expect(
        await screen.findByRole("dialog", {
          name: "Your data permissions may look different, but the access hasn’t changed.",
        }),
      ).toBeInTheDocument();
    });

    it("should show 'Cancel' and 'Save Changes' when user makes changes to permissions", async () => {
      await setup();

      await editDatabasePermission();
      expect(screen.getByText("Cancel")).toBeInTheDocument();
      expect(screen.getByText("Save changes")).toBeInTheDocument();
    });

    it("does not show the view data column without a token", async () => {
      await setup();

      expect(
        within(screen.getByTestId("permission-table")).getByRole(
          "columnheader",
          { name: /Create queries/ },
        ),
      ).toBeInTheDocument();
      expect(screen.queryByText("View data")).not.toBeInTheDocument();
    });

    it("marks a database with routing enabled in the breadcrumbs", async () => {
      await setup({
        databases: [TEST_DATABASE, ROUTED_DATABASE],
        initialRoute: `/admin/permissions/data/database/${ROUTED_DATABASE.id}`,
      });

      expect(
        within(screen.getByTestId("permissions-editor-breadcrumbs")).getByText(
          "(Database routing enabled)",
        ),
      ).toBeInTheDocument();
    });
  });

  describe("in a non-default locale (metabase#33035)", () => {
    // The special groups keep their English names in the app DB; the UI
    // translates them. Anything that identifies a group by its displayed name
    // breaks once these differ.
    const SPECIAL_GROUPS = [
      createMockGroup({
        id: 1,
        name: "All Users",
        magic_group_type: "all-internal-users",
      }),
      createMockGroup({
        id: 2,
        name: "Administrators",
        magic_group_type: "admin",
      }),
      createMockGroup({ id: 3, name: "Marketing" }),
    ];

    const DE_LOCALE = {
      headers: {
        language: "de",
        "plural-forms": "nplurals=2; plural=(n != 1);",
      },
      translations: {
        "": {
          "All Users": { msgstr: ["Alle Benutzer"] },
          Administrators: { msgstr: ["Administratoren"] },
          "Group name": { msgstr: ["Gruppenname"] },
        },
      },
    };

    const EN_LOCALE = {
      headers: {
        language: "en",
        "plural-forms": "nplurals=2; plural=(n != 1);",
      },
      translations: { "": {} },
    };

    afterEach(() => {
      setLocalization(EN_LOCALE);
    });

    it.each([
      { language: "en", locale: EN_LOCALE, groupNameHeader: "Group name" },
      { language: "de", locale: DE_LOCALE, groupNameHeader: "Gruppenname" },
    ])(
      "renders the database permissions page in $language",
      async ({ locale, groupNameHeader }) => {
        setLocalization(locale);
        await setup({ groups: SPECIAL_GROUPS });

        expect(
          await screen.findByRole("columnheader", { name: groupNameHeader }),
        ).toBeInTheDocument();
        expect(await screen.findByText("Orders")).toBeInTheDocument();
        expect(
          screen.getByRole("row", { name: /Marketing/ }),
        ).toBeInTheDocument();
      },
    );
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

  describe("transforms permission", () => {
    const ALL_USERS_GROUP = createMockGroup({
      id: 1,
      name: "All Users",
      magic_group_type: "all-internal-users",
    });
    const MARKETING_GROUP = createMockGroup({ id: 3, name: "Marketing" });
    const GROUPS = [
      ALL_USERS_GROUP,
      createMockGroup({
        id: 2,
        name: "Administrators",
        magic_group_type: "admin",
      }),
      MARKETING_GROUP,
    ];
    const TOKEN_FEATURES = createMockTokenFeatures({
      advanced_permissions: true,
      "transforms-basic": true,
    });

    beforeEach(() => {
      mockSettings({ "token-features": TOKEN_FEATURES });
      setupEnterpriseOnlyPlugin("feature_level_permissions");
    });

    afterEach(() => {
      reinitialize();
    });

    const setupTransforms = (initialRoute: string) =>
      setup({
        initialRoute,
        groups: GROUPS,
        settings: {
          "transforms-enabled": true,
          "token-features": TOKEN_FEATURES,
        },
        permissionsByGroupId: {
          // All Users can't write queries yet, so transforms are out of reach
          [ALL_USERS_GROUP.id]: {
            [DataPermission.CREATE_QUERIES]: DataPermissionValue.NO,
            [DataPermission.TRANSFORMS]: DataPermissionValue.NO,
          },
          [MARKETING_GROUP.id]: {
            [DataPermission.TRANSFORMS]: DataPermissionValue.NO,
          },
        },
      });

    function getPermissionSelect(groupName: string, columnName: string) {
      const table = screen.getByTestId("permission-table");
      const columnIndex = within(table)
        .getAllByRole("columnheader")
        .findIndex((header) => header.textContent?.startsWith(columnName));
      const row = within(table).getByRole("row", {
        name: new RegExp(groupName),
      });
      const cell = within(row).getAllByRole("cell")[columnIndex];
      return within(cell).getByTestId("permissions-select");
    }

    async function changePermission(
      groupName: string,
      columnName: string,
      value: string,
    ) {
      await userEvent.click(getPermissionSelect(groupName, columnName));
      await userEvent.click(
        await within(await screen.findByRole("dialog")).findByText(value),
      );
    }

    it("shows the Transforms column at the database level only", async () => {
      await setupTransforms(
        `/admin/permissions/data/database/${TEST_DATABASE.id}/schema/PUBLIC`,
      );

      expect(
        await screen.findByRole("columnheader", { name: /Create queries/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("columnheader", { name: /Transforms/ }),
      ).not.toBeInTheDocument();
    });

    it("enables the transforms permission once the group can write native queries, and saves it", async () => {
      fetchMock.put("path:/api/permissions/graph", (call) => {
        const body: unknown = JSON.parse(String(call.options.body));
        if (
          typeof body !== "object" ||
          body === null ||
          !("revision" in body) ||
          typeof body.revision !== "number"
        ) {
          throw new Error("The saved permissions graph has no revision");
        }
        return { ...body, revision: body.revision + 1 };
      });
      await setupTransforms(
        `/admin/permissions/data/database/${TEST_DATABASE.id}`,
      );

      expect(
        await screen.findByRole("columnheader", { name: /Create queries/ }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("columnheader", { name: /Transforms/ }),
      ).toBeInTheDocument();

      const allUsersTransforms = getPermissionSelect("All Users", "Transforms");
      expect(allUsersTransforms).toHaveTextContent("No");
      expect(allUsersTransforms).toHaveAttribute("aria-disabled", "true");
      expect(getPermissionSelect("Marketing", "Transforms")).toHaveAttribute(
        "aria-disabled",
        "false",
      );

      await changePermission(
        "All Users",
        "Create queries",
        "Query builder and native",
      );
      expect(getPermissionSelect("All Users", "Transforms")).toHaveAttribute(
        "aria-disabled",
        "false",
      );

      await changePermission("All Users", "Transforms", "Yes");
      expect(getPermissionSelect("All Users", "Transforms")).toHaveTextContent(
        "Yes",
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Save changes" }),
      );
      await userEvent.click(
        await within(await screen.findByRole("dialog")).findByRole("button", {
          name: "Yes",
        }),
      );

      await waitFor(() =>
        expect(
          fetchMock.callHistory.called("path:/api/permissions/graph", {
            method: "PUT",
          }),
        ).toBe(true),
      );
      const [saveCall] = fetchMock.callHistory.calls(
        "path:/api/permissions/graph",
        { method: "PUT" },
      );
      const savedGraph: unknown = JSON.parse(String(saveCall.options.body));
      expect(savedGraph).toEqual(
        expect.objectContaining({
          groups: {
            [ALL_USERS_GROUP.id]: expect.objectContaining({
              [TEST_DATABASE.id]: expect.objectContaining({
                [DataPermission.CREATE_QUERIES]:
                  DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
                [DataPermission.TRANSFORMS]: DataPermissionValue.YES,
              }),
            }),
          },
        }),
      );

      await waitFor(() =>
        expect(
          screen.queryByRole("button", { name: "Save changes" }),
        ).not.toBeInTheDocument(),
      );
      expect(getPermissionSelect("All Users", "Transforms")).toHaveTextContent(
        "Yes",
      );
      expect(getPermissionSelect("Marketing", "Transforms")).toHaveTextContent(
        "No",
      );
    });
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

    it("does not list the instance analytics database in the databases sidebar", async () => {
      await setup({
        initialRoute: "/admin/permissions/data/database",
        databases: [AUDIT_DATABASE, TEST_DATABASE],
      });

      const sidebar = await screen.findByRole("complementary");
      expect(
        await within(sidebar).findByText(TEST_DATABASE.name),
      ).toBeInTheDocument();
      expect(
        within(sidebar).queryByText(AUDIT_DATABASE.name),
      ).not.toBeInTheDocument();
    });
  });

  // Initializing the plugin is global for this file, so this block runs last
  describe("table metadata permission (pro self-hosted)", () => {
    const GROUPS = [
      ...TEST_GROUPS,
      createMockGroup({ id: 3, name: "Marketing" }),
    ];
    const MARKETING_GROUP_ID = 3;

    beforeEach(() => {
      mockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
      });
      setupEnterpriseOnlyPlugin("feature_level_permissions");
    });

    function getPermissionCell(groupName: RegExp, columnName: string) {
      const columnIndex = screen
        .getAllByRole("columnheader")
        .findIndex((header) => header.textContent?.startsWith(columnName));
      expect(columnIndex).toBeGreaterThan(0);
      const row = screen.getByRole("row", { name: groupName });
      return within(row).getAllByRole("cell")[columnIndex];
    }

    it("saves the table metadata permission for a whole database", async () => {
      // Stands in for the backend: it stores the groups it receives and
      // answers with the next revision.
      fetchMock.put("path:/api/permissions/graph", (call) => {
        const body = JSON.parse(String(call.options.body));
        return { groups: body.groups, revision: body.revision + 1 };
      });
      await setup({ groups: GROUPS });

      const marketingCell = getPermissionCell(
        /Marketing/,
        "Manage table metadata",
      );
      expect(marketingCell).toHaveTextContent("No");
      await userEvent.click(
        within(marketingCell).getByTestId("permissions-select"),
      );
      await userEvent.click(
        within(await screen.findByRole("listbox")).getByRole("option", {
          name: /Yes$/,
        }),
      );

      await userEvent.click(
        screen.getByRole("button", { name: "Save changes" }),
      );
      const modal = await screen.findByRole("dialog", {
        name: "Save permissions?",
      });
      expect(
        within(modal).getByText("Are you sure you want to do this?"),
      ).toBeInTheDocument();
      await userEvent.click(within(modal).getByRole("button", { name: "Yes" }));

      await waitFor(() => {
        expect(
          screen.queryByRole("button", { name: "Save changes" }),
        ).not.toBeInTheDocument();
      });
      const call = fetchMock.callHistory.lastCall(
        "path:/api/permissions/graph",
        { method: "PUT" },
      );
      const body = JSON.parse(String(call?.options.body));
      expect(Object.keys(body.groups)).toEqual([String(MARKETING_GROUP_ID)]);
      expect(
        body.groups[MARKETING_GROUP_ID][TEST_DATABASE.id]["data-model"],
      ).toEqual({ schemas: "all" });
      expect(
        getPermissionCell(/Marketing/, "Manage table metadata"),
      ).toHaveTextContent("Yes");
      expect(
        getPermissionCell(/All internal users/, "Manage table metadata"),
      ).toHaveTextContent("No");
    });
  });

  // Initializing the plugin is global for this file, so this block runs last
  describe("download results permission", () => {
    const ALL_USERS = createMockGroup({
      id: 1,
      name: "All Users",
      magic_group_type: "all-internal-users",
    });
    const ADMINISTRATORS = createMockGroup({
      id: 2,
      name: "Administrators",
      magic_group_type: "admin",
    });
    const MARKETING = createMockGroup({ id: 3, name: "Marketing" });
    const GROUPS = [ALL_USERS, ADMINISTRATORS, MARKETING];

    const DATABASE_ROUTE = `/admin/permissions/data/database/${SAMPLE_DB_ID}`;
    const ORDERS_TABLE_ROUTE = `${DATABASE_ROUTE}/schema/PUBLIC/table/${ORDERS_ID}`;

    beforeEach(() => {
      mockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
      });
      setupEnterpriseOnlyPlugin("advanced_permissions");
      setupEnterpriseOnlyPlugin("feature_level_permissions");
    });

    // Stands in for the backend: the PUT handler stores the groups it gets,
    // and the GET handlers return what is stored. Like the real endpoint, it
    // rejects a save whose revision is not the stored one with a 409.
    const setupStoredPermissionsGraph = () => {
      setupDatabasesEndpoints([TEST_DATABASE]);
      setupGroupsEndpoint(GROUPS);
      fetchMock.get(`path:/api/database/${SAMPLE_DB_ID}/metadata`, {
        ...TEST_DATABASE,
        router_user_attribute: undefined,
      });

      let graph = createMockPermissionsGraph({
        groups: GROUPS,
        databases: [TEST_DATABASE],
      });
      const putBodies: PermissionsGraph[] = [];

      fetchMock.get("path:/api/permissions/graph", () => graph);
      fetchMock.get(
        `path:/api/permissions/graph/db/${SAMPLE_DB_ID}`,
        () => graph,
      );
      GROUPS.forEach((group) => {
        fetchMock.get(
          `path:/api/permissions/graph/group/${group.id}`,
          () => graph,
        );
      });
      fetchMock.put("path:/api/permissions/graph", (call) => {
        const body: PermissionsGraph = JSON.parse(String(call.options.body));
        putBodies.push(body);
        if (body.revision !== graph.revision) {
          return {
            status: 409,
            body: "Looks like someone else edited the permissions",
          };
        }
        graph = {
          groups: { ...graph.groups, ...body.groups },
          revision: graph.revision + 1,
        };
        return graph;
      });

      return { putBodies };
    };

    const renderPage = (initialRoute: string) => {
      return renderWithProviders(
        <Route path="/admin/permissions/data" element={<DataPermissionsPage />}>
          {[
            "database/:databaseId",
            "database/:databaseId/schema/:schemaName/table/:tableId",
          ].map((path) => (
            <Route
              key={path}
              path={path}
              element={<DatabasesPermissionsPage />}
            >
              {PLUGIN_ADMIN_PERMISSIONS_TABLE_GROUP_ROUTES}
            </Route>
          ))}
        </Route>,
        { withRouter: true, initialRoute },
      );
    };

    const getDownloadCell = async (groupName: string) => {
      const row = await screen.findByRole("row", {
        name: `${groupName} permissions`,
      });
      const columnIndex = screen
        .getAllByRole("columnheader")
        .findIndex(
          (header) => header.textContent?.trim() === "Download results",
        );
      return within(row).getAllByRole("cell")[columnIndex];
    };

    const changeDownloadPermission = async (
      groupName: string,
      from: string,
      to: string,
    ) => {
      await userEvent.click(
        within(await getDownloadCell(groupName)).getByText(from),
      );
      await userEvent.click(
        within(await screen.findByRole("dialog")).getByText(to),
      );
    };

    const saveChanges = async () => {
      await userEvent.click(
        await screen.findByRole("button", { name: "Save changes" }),
      );
      const modal = await screen.findByRole("dialog", {
        name: "Save permissions?",
      });
      expect(
        within(modal).getByText("Are you sure you want to do this?"),
      ).toBeInTheDocument();
      await userEvent.click(within(modal).getByRole("button", { name: "Yes" }));
    };

    it("saves a database-level download permission and shows it after a reload", async () => {
      const { putBodies } = setupStoredPermissionsGraph();
      const { unmount } = renderPage(DATABASE_ROUTE);
      await waitForLoaderToBeRemoved();

      await changeDownloadPermission("All Users", "1 million rows", "No");
      await saveChanges();

      await waitFor(() => expect(putBodies).toHaveLength(1));
      expect(putBodies[0].revision).toBe(1);
      expect(Object.keys(putBodies[0].groups)).toEqual([String(ALL_USERS.id)]);
      expect(
        putBodies[0].groups[ALL_USERS.id][SAMPLE_DB_ID][DataPermission.DOWNLOAD]
          ?.schemas,
      ).toBe(DataPermissionValue.NONE);

      unmount();
      renderPage(DATABASE_ROUTE);
      await waitForLoaderToBeRemoved();

      expect(await getDownloadCell("All Users")).toHaveTextContent("No");
      expect(await getDownloadCell("Marketing")).toHaveTextContent(
        "1 million rows",
      );
    });

    it("saves a table-level download permission and shows it after a reload", async () => {
      const { putBodies } = setupStoredPermissionsGraph();
      const { unmount } = renderPage(DATABASE_ROUTE);
      await waitForLoaderToBeRemoved();

      await changeDownloadPermission("All Users", "1 million rows", "No");
      await saveChanges();
      await waitFor(() => expect(putBodies).toHaveLength(1));

      await userEvent.click(
        within(await screen.findByRole("complementary")).getByText("Orders"),
      );
      await changeDownloadPermission("All Users", "No", "1 million rows");
      await saveChanges();

      await waitFor(() => expect(putBodies).toHaveLength(2));
      // The second save sends the revision the first save's response returned.
      expect(putBodies[1].revision).toBe(2);
      expect(Object.keys(putBodies[1].groups)).toEqual([String(ALL_USERS.id)]);
      expect(
        putBodies[1].groups[ALL_USERS.id][SAMPLE_DB_ID][DataPermission.DOWNLOAD]
          ?.schemas,
      ).toEqual({
        PUBLIC: expect.objectContaining({
          [ORDERS_ID]: DataPermissionValue.FULL,
          [PRODUCTS_ID]: DataPermissionValue.NONE,
        }),
      });

      unmount();
      renderPage(ORDERS_TABLE_ROUTE);
      await waitForLoaderToBeRemoved();

      expect(await getDownloadCell("All Users")).toHaveTextContent(
        "1 million rows",
      );
    });
  });
});
