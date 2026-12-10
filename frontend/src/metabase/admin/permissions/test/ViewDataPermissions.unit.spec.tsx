import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { setupCollectionPermissionsGraphEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { screen, waitFor, within } from "__support__/ui";
import { DataPermissionValue as V } from "metabase-types/api";
import { createMockTokenFeatures } from "metabase-types/api/mocks";
import { ORDERS, ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  ALL_USERS_GROUP,
  COLLECTION_GROUP,
  CREATE_QUERIES,
  DOWNLOAD,
  EE_GROUPS,
  POSTGRES_DATABASE,
  PRO_SELF_HOSTED_FEATURES,
  SAMPLE_DATABASE,
  SAMPLE_TABLE_NAMES,
  type ServerGraph,
  VIEW_DATA,
  createDefaultGraph,
  expectCellDisabled,
  expectPermissionTable,
  getLocation,
  getPermissionCell,
  modifyPermission,
  openPermissionSelect,
  renderDataPermissions,
  savePermissions,
  selectSidebarItem,
} from "./data-permissions-harness";

const QB_ONLY = "Query builder only";
const QB_AND_NATIVE = "Query builder and native";
const RCS = "Row and column security";

const SAMPLE_DB_ID = SAMPLE_DATABASE.id;
const ALL_USERS_ID = ALL_USERS_GROUP.id;

const TABLE_IDS = Object.fromEntries(
  (SAMPLE_DATABASE.tables ?? []).map((table) => [table.display_name, table.id]),
);

/** The PUBLIC schema value of a granular permission. */
const tableValues = <T extends string>(value: (table: string) => T) => ({
  PUBLIC: Object.fromEntries(
    SAMPLE_TABLE_NAMES.map((table) => [TABLE_IDS[table], value(table)]),
  ),
});

// The plugins read the token features once, when they initialize, so this
// edition is set up once for the whole file, as the e2e tests activated the
// pro-self-hosted token.
beforeAll(() => {
  mockSettings({
    "token-features": createMockTokenFeatures(PRO_SELF_HOSTED_FEATURES),
  });
  setupEnterprisePlugins();
});

interface SetupOpts {
  initialRoute: string;
  graph?: ServerGraph;
  withPostgres?: boolean;
}

const setup = ({ initialRoute, graph, withPostgres = false }: SetupOpts) => {
  const databases = withPostgres
    ? [SAMPLE_DATABASE, POSTGRES_DATABASE]
    : [SAMPLE_DATABASE];
  return renderDataPermissions({
    databases,
    groups: EE_GROUPS,
    graph,
    initialRoute,
    tokenFeatures: PRO_SELF_HOSTED_FEATURES,
  });
};

const drillInto = async (name: string) => {
  await userEvent.click(
    within(screen.getByTestId("permission-table")).getByText(name),
  );
  await screen.findByText("Orders");
};

const expectAlertModal = async (text: string, button: string) => {
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByText(text)).toBeInTheDocument();
  await userEvent.click(within(dialog).getByRole("button", { name: button }));
};

/** Fills the row and column security modal, as makeOrdersSandboxed did. */
const configureOrdersSandbox = async () => {
  const dialog = await screen.findByRole("dialog");
  expect(
    await within(dialog).findByText(
      "Configure row and column security for this table",
    ),
  ).toBeInTheDocument();
  expect(
    await within(dialog).findByRole("button", { name: "Save" }),
  ).toBeDisabled();

  await userEvent.click(await within(dialog).findByText("Pick a column"));
  await userEvent.click(await screen.findByText("User ID"));
  await userEvent.click(
    within(dialog).getByPlaceholderText("Pick a user attribute"),
  );
  await userEvent.click(await screen.findByText("attr_uid"));
  await userEvent.click(
    await within(dialog).findByRole("button", { name: "Save" }),
  );

  await waitFor(() =>
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
  );
};

const ORDERS_SANDBOX = {
  group_id: ALL_USERS_ID,
  table_id: ORDERS_ID,
  attribute_remappings: {
    attr_uid: [
      "dimension",
      ["field", ORDERS.USER_ID, expect.anything()],
      expect.anything(),
    ],
  },
};

const hoverWarning = async (item: string, index: number) => {
  await userEvent.hover(
    within(getPermissionCell(item, index)).getByLabelText("warning icon"),
  );
  return screen.findByRole("tooltip");
};

describe("view data permissions", () => {
  describe("blocked", () => {
    it("saves 'Blocked' on a table and disables create queries and download", async () => {
      const { server } = await setup({
        initialRoute: `/admin/permissions/data/database/${SAMPLE_DB_ID}/schema/PUBLIC/table/${ORDERS_ID}`,
      });

      expect(getPermissionCell("All Users", VIEW_DATA)).toHaveTextContent(
        "Can view",
      );
      expect(getPermissionCell("All Users", CREATE_QUERIES)).toHaveTextContent(
        "No",
      );
      expect(getPermissionCell("All Users", DOWNLOAD)).toHaveTextContent(
        "1 million rows",
      );
      expectCellDisabled("All Users", CREATE_QUERIES, false);
      expectCellDisabled("All Users", DOWNLOAD, false);

      await modifyPermission("All Users", VIEW_DATA, "Blocked");

      const expectBlocked = () => {
        expect(getPermissionCell("All Users", VIEW_DATA)).toHaveTextContent(
          "Blocked",
        );
        expect(
          getPermissionCell("All Users", CREATE_QUERIES),
        ).toHaveTextContent("No");
        expect(getPermissionCell("All Users", DOWNLOAD)).toHaveTextContent(
          "No",
        );
        expectCellDisabled("All Users", VIEW_DATA, false);
        expectCellDisabled("All Users", CREATE_QUERIES, true);
        expectCellDisabled("All Users", DOWNLOAD, true);
      };

      expectBlocked();
      await savePermissions();
      expect(server.lastPutBody()?.groups).toEqual({
        [ALL_USERS_ID]: {
          [SAMPLE_DB_ID]: expect.objectContaining({
            "view-data": tableValues((table) =>
              table === "Orders" ? V.BLOCKED : V.UNRESTRICTED,
            ),
            "create-queries": tableValues(() => V.NO),
          }),
        },
      });
      expectBlocked();

      const tooltip = await hoverWarning("All Users", VIEW_DATA);
      expect(tooltip).toHaveTextContent(
        /Groups with a database, schema, or table set to Blocked can't view native queries on this database/,
      );

      await userEvent.click(
        within(screen.getByTestId("permissions-editor-breadcrumbs")).getByText(
          SAMPLE_DATABASE.name,
        ),
      );
      await waitFor(() =>
        expect(getLocation()).toBe(
          `/admin/permissions/data/database/${SAMPLE_DB_ID}`,
        ),
      );
      expect(getPermissionCell("All Users", VIEW_DATA)).toHaveTextContent(
        "Granular",
      );
      expect(getPermissionCell("All Users", CREATE_QUERIES)).toHaveTextContent(
        "No",
      );
      expect(getPermissionCell("All Users", DOWNLOAD)).toHaveTextContent(
        "Granular",
      );

      await modifyPermission("All Users", VIEW_DATA, "Blocked");
      expectBlocked();
      await savePermissions();
      expect(server.putCount()).toBe(2);
      expect(server.lastPutBody()?.groups).toEqual({
        [ALL_USERS_ID]: {
          [SAMPLE_DB_ID]: expect.objectContaining({
            "view-data": V.BLOCKED,
            "create-queries": V.NO,
          }),
        },
      });
      expectBlocked();
    });

    it("does not upgrade create queries of a table next to a blocked one, and upgrades view data of the database when a child is blocked", async () => {
      await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}/database/${SAMPLE_DB_ID}`,
      });

      await modifyPermission("Orders", VIEW_DATA, "Blocked");
      await modifyPermission("Products", CREATE_QUERIES, QB_ONLY);
      expect(getPermissionCell("Orders", VIEW_DATA)).toHaveTextContent(
        "Blocked",
      );
      expect(getPermissionCell("Products", CREATE_QUERIES)).toHaveTextContent(
        QB_ONLY,
      );

      await selectSidebarItem(ALL_USERS_GROUP.name);
      expect(
        getPermissionCell(SAMPLE_DATABASE.name, VIEW_DATA),
      ).toHaveTextContent("Granular");

      await modifyPermission(SAMPLE_DATABASE.name, CREATE_QUERIES, QB_ONLY);
      await expectAlertModal(
        "This will also set the View Data permission to “Can View” to allow this group to create queries. Okay?",
        "Okay",
      );

      expect(
        getPermissionCell(SAMPLE_DATABASE.name, VIEW_DATA),
      ).toHaveTextContent("Can view");
      expect(
        getPermissionCell(SAMPLE_DATABASE.name, CREATE_QUERIES),
      ).toHaveTextContent(QB_ONLY);
    });
  });

  describe("granular", () => {
    it("makes view data granular in the database focused view", async () => {
      const { server } = await setup({
        initialRoute: `/admin/permissions/data/database/${SAMPLE_DB_ID}`,
      });

      await modifyPermission("All Users", VIEW_DATA, "Granular");
      await screen.findByText("Orders");
      expect(getLocation()).toContain(
        `/admin/permissions/data/group/${ALL_USERS_ID}/database/${SAMPLE_DB_ID}`,
      );

      await modifyPermission("Orders", VIEW_DATA, RCS);
      await waitFor(() =>
        expect(getLocation()).toContain(
          `/admin/permissions/data/group/${ALL_USERS_ID}/database/${SAMPLE_DB_ID}/schema/PUBLIC/${ORDERS_ID}/segmented`,
        ),
      );
      await configureOrdersSandbox();

      await selectSidebarItem(ALL_USERS_GROUP.name);
      await expectPermissionTable([
        [
          SAMPLE_DATABASE.name,
          "Granular",
          "No",
          "1 million rows",
          "No",
          "No",
          "No",
        ],
      ]);

      await savePermissions({
        message: "All Users will be given access to 1 table in Sample Database",
      });
      expect(server.lastPutBody()).toEqual(
        expect.objectContaining({
          groups: {
            [ALL_USERS_ID]: {
              [SAMPLE_DB_ID]: expect.objectContaining({
                "view-data": tableValues((table) =>
                  table === "Orders" ? V.SANDBOXED : V.UNRESTRICTED,
                ),
              }),
            },
          },
          sandboxes: [ORDERS_SANDBOX],
        }),
      );
    });

    it("keeps the database value for the tables when it becomes granular", async () => {
      await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}`,
      });

      await modifyPermission(SAMPLE_DATABASE.name, VIEW_DATA, "Blocked");
      await modifyPermission(SAMPLE_DATABASE.name, VIEW_DATA, "Granular");

      await screen.findByText("Orders");
      SAMPLE_TABLE_NAMES.forEach((table) => {
        expect(getPermissionCell(table, VIEW_DATA)).toHaveTextContent(
          "Blocked",
        );
      });
    });

    it("makes view data granular in the group focused view, and infers the database value when every table has the same value", async () => {
      const { server } = await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}`,
      });

      await modifyPermission(SAMPLE_DATABASE.name, VIEW_DATA, "Granular");
      await screen.findByText("Orders");
      expect(getLocation()).toContain(
        `/admin/permissions/data/group/${ALL_USERS_ID}/database/${SAMPLE_DB_ID}`,
      );

      await modifyPermission("Orders", VIEW_DATA, RCS);
      await configureOrdersSandbox();

      await selectSidebarItem(ALL_USERS_GROUP.name);
      await expectPermissionTable([
        [
          SAMPLE_DATABASE.name,
          "Granular",
          "No",
          "1 million rows",
          "No",
          "No",
          "No",
        ],
      ]);

      await savePermissions({
        message: "All Users will be given access to 1 table in Sample Database",
      });
      expect(server.lastPutBody()).toEqual(
        expect.objectContaining({
          groups: {
            [ALL_USERS_ID]: {
              [SAMPLE_DB_ID]: expect.objectContaining({
                "view-data": tableValues((table) =>
                  table === "Orders" ? V.SANDBOXED : V.UNRESTRICTED,
                ),
              }),
            },
          },
          sandboxes: [ORDERS_SANDBOX],
        }),
      );

      await drillInto(SAMPLE_DATABASE.name);
      await modifyPermission("Orders", VIEW_DATA, "Can view");
      await selectSidebarItem(ALL_USERS_GROUP.name);
      await expectPermissionTable([
        [
          SAMPLE_DATABASE.name,
          "Can view",
          "No",
          "1 million rows",
          "No",
          "No",
          "No",
        ],
      ]);
    });
  });

  describe("impersonated", () => {
    const POSTGRES = POSTGRES_DATABASE.name;
    const POSTGRES_ID = POSTGRES_DATABASE.id;

    const configureImpersonation = async (attribute: string) => {
      const dialog = await screen.findByRole("dialog");
      await userEvent.click(
        await within(dialog).findByPlaceholderText("Pick a user attribute"),
      );
      await userEvent.click(
        await screen.findByRole("option", { name: attribute }),
      );
      await userEvent.click(
        await within(dialog).findByRole("button", { name: "Save" }),
      );
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    };

    const databaseRow = (name: string, viewData: string) => [
      name,
      viewData,
      "No",
      "1 million rows",
      "No",
      "No",
      "No",
    ];

    const goBackToGroup = async () => {
      await userEvent.click(
        within(screen.getByTestId("permissions-editor-breadcrumbs")).getByText(
          "All Users group",
        ),
      );
      await screen.findByText(SAMPLE_DATABASE.name);
    };

    it("saves impersonated view data, and edits it", async () => {
      const { server } = await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}`,
        withPostgres: true,
      });

      // H2 does not support impersonation
      const options = await openPermissionSelect(
        SAMPLE_DATABASE.name,
        VIEW_DATA,
      );
      expect(within(options).getByText("Blocked")).toBeInTheDocument();
      expect(
        within(options).queryByText("Impersonated"),
      ).not.toBeInTheDocument();
      await userEvent.keyboard("{Escape}");

      await modifyPermission(POSTGRES, VIEW_DATA, "Impersonated");
      await configureImpersonation("role");
      await savePermissions();
      expect(server.lastPutBody()).toEqual(
        expect.objectContaining({
          groups: {
            [ALL_USERS_ID]: expect.objectContaining({
              [POSTGRES_ID]: expect.objectContaining({
                "view-data": V.IMPERSONATED,
              }),
            }),
          },
          impersonations: [
            { db_id: POSTGRES_ID, group_id: ALL_USERS_ID, attribute: "role" },
          ],
        }),
      );

      await expectPermissionTable([
        databaseRow(SAMPLE_DATABASE.name, "Can view"),
        databaseRow(POSTGRES, "Impersonated"),
      ]);

      await drillInto(POSTGRES);
      await expectPermissionTable(
        SAMPLE_TABLE_NAMES.map((table) => [
          table,
          "Impersonated",
          "No",
          "1 million rows",
          "No",
        ]),
      );

      await goBackToGroup();
      await modifyPermission(POSTGRES, VIEW_DATA, "Edit Impersonated");
      await configureImpersonation("attr_uid");
      await savePermissions();
      expect(server.putCount()).toBe(2);
      expect(server.lastPutBody()).toEqual(
        expect.objectContaining({
          impersonations: [
            {
              db_id: POSTGRES_ID,
              group_id: ALL_USERS_ID,
              attribute: "attr_uid",
            },
          ],
        }),
      );

      await expectPermissionTable([
        databaseRow(SAMPLE_DATABASE.name, "Can view"),
        databaseRow(POSTGRES, "Impersonated"),
      ]);
    });

    it("warns when All Users has more access than the impersonated group", async () => {
      const { server } = await setup({
        initialRoute: `/admin/permissions/data/group/${COLLECTION_GROUP.id}`,
        withPostgres: true,
      });

      await modifyPermission(POSTGRES, VIEW_DATA, "Impersonated");
      await expectAlertModal(
        'Revoke access even though "All Users" has greater access?',
        "Revoke access",
      );
      await configureImpersonation("role");
      await savePermissions();
      expect(server.lastPutBody()).toEqual(
        expect.objectContaining({
          groups: {
            [COLLECTION_GROUP.id]: expect.objectContaining({
              [POSTGRES_ID]: expect.objectContaining({
                "view-data": V.IMPERSONATED,
              }),
            }),
          },
          impersonations: [
            {
              db_id: POSTGRES_ID,
              group_id: COLLECTION_GROUP.id,
              attribute: "role",
            },
          ],
        }),
      );

      const tooltip = await hoverWarning(POSTGRES, VIEW_DATA);
      expect(tooltip).toHaveTextContent(
        'The "All Users" group has a higher level of access than this, which will override this setting. You should limit or revoke the "All Users" group\'s access to this item.',
      );
    });

    it("gives the tables 'Can view' when an unsaved impersonated database becomes granular", async () => {
      await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}`,
        withPostgres: true,
      });

      await modifyPermission(POSTGRES, VIEW_DATA, "Impersonated");
      await configureImpersonation("role");
      await modifyPermission(POSTGRES, VIEW_DATA, "Granular");

      await screen.findByText("Orders");
      SAMPLE_TABLE_NAMES.forEach((table) => {
        expect(getPermissionCell(table, VIEW_DATA)).toHaveTextContent(
          "Can view",
        );
      });
    });

    it("gives the tables and the database 'Can view' when a saved impersonated database becomes granular", async () => {
      await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}`,
        withPostgres: true,
      });

      await modifyPermission(POSTGRES, VIEW_DATA, "Impersonated");
      await configureImpersonation("role");
      await savePermissions();

      await modifyPermission(POSTGRES, VIEW_DATA, "Granular");
      await screen.findByText("Orders");
      await expectPermissionTable(
        SAMPLE_TABLE_NAMES.map((table) => [
          table,
          "Can view",
          "No",
          "1 million rows",
          "No",
        ]),
      );

      await goBackToGroup();
      await expectPermissionTable([
        databaseRow(SAMPLE_DATABASE.name, "Can view"),
        databaseRow(POSTGRES, "Can view"),
      ]);
    });

    it("shows the leave confirmation over the impersonation modal", async () => {
      await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}`,
        withPostgres: true,
      });

      await modifyPermission(POSTGRES, VIEW_DATA, "Impersonated");
      await configureImpersonation("role");
      await modifyPermission(POSTGRES, VIEW_DATA, "Edit Impersonated");

      const impersonationModal = await screen.findByRole("dialog");
      await userEvent.click(
        await within(impersonationModal).findByRole("link", {
          name: "Edit settings",
        }),
      );

      const leaveConfirmation = await screen.findByTestId("leave-confirmation");
      expect(
        within(leaveConfirmation).getByText("Discard your changes?"),
      ).toBeInTheDocument();
      // jsdom has no layout. Every modal has the same z-index, so the one
      // rendered later in the document is on top.
      expect(
        impersonationModal.compareDocumentPosition(leaveConfirmation) &
          Node.DOCUMENT_POSITION_FOLLOWING,
      ).toBeTruthy();

      await userEvent.click(
        within(leaveConfirmation).getByRole("button", { name: "Cancel" }),
      );
      await waitFor(() =>
        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument(),
      );
      expect(
        within(screen.getByRole("dialog")).getByText(
          "Map a user attribute to database roles",
        ),
      ).toBeInTheDocument();
      expect(getLocation()).toContain(
        `/admin/permissions/data/group/${ALL_USERS_ID}/impersonated/database/${POSTGRES_ID}`,
      );

      await userEvent.click(
        within(screen.getByRole("dialog")).getByRole("link", {
          name: "Edit settings",
        }),
      );
      await userEvent.click(
        within(await screen.findByTestId("leave-confirmation")).getByRole(
          "button",
          { name: "Discard changes" },
        ),
      );

      // the database form focuses the field named in the hash
      await waitFor(() =>
        expect(getLocation()).toBe(`/admin/databases/${POSTGRES_ID}/edit#user`),
      );
    });
  });

  describe("legacy no self-service", () => {
    it("does not offer 'No self-service' when it is not the current value", async () => {
      await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}`,
      });

      // with a token, the view data column is there
      expect(
        screen.getByRole("columnheader", { name: /View data/ }),
      ).toBeInTheDocument();

      const options = await openPermissionSelect(
        SAMPLE_DATABASE.name,
        VIEW_DATA,
      );
      expect(within(options).getByText("Blocked")).toBeInTheDocument();
      expect(
        within(options).queryByText("No self-service (Deprecated)"),
      ).not.toBeInTheDocument();
      await userEvent.keyboard("{Escape}");

      expectCellDisabled(SAMPLE_DATABASE.name, CREATE_QUERIES, false);
      expect(
        getPermissionCell(SAMPLE_DATABASE.name, CREATE_QUERIES),
      ).toHaveTextContent("No");
    });

    it("offers 'No self-service' when it is the current value, and keeps create queries at 'No' with it", async () => {
      const { server } = await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}`,
        // the graph the e2e test stubbed: only this group, on this database
        graph: {
          [ALL_USERS_ID]: {
            [SAMPLE_DB_ID]: {
              "view-data": V.LEGACY_NO_SELF_SERVICE,
              "create-queries": V.NO,
              download: { schemas: V.FULL },
            },
          },
        },
      });

      await expectPermissionTable([
        [
          SAMPLE_DATABASE.name,
          "No self-service (Deprecated)",
          "No",
          "1 million rows",
          "No",
          "No",
          "No",
        ],
      ]);
      expectCellDisabled(SAMPLE_DATABASE.name, CREATE_QUERIES, true);

      await modifyPermission(SAMPLE_DATABASE.name, VIEW_DATA, "Can view");
      expectCellDisabled(SAMPLE_DATABASE.name, CREATE_QUERIES, false);
      await modifyPermission(
        SAMPLE_DATABASE.name,
        CREATE_QUERIES,
        QB_AND_NATIVE,
      );
      expect(
        getPermissionCell(SAMPLE_DATABASE.name, CREATE_QUERIES),
      ).toHaveTextContent(QB_AND_NATIVE);
      await modifyPermission(
        SAMPLE_DATABASE.name,
        VIEW_DATA,
        "No self-service (Deprecated)",
      );
      await modifyPermission(SAMPLE_DATABASE.name, DOWNLOAD, "No");

      const finalRows = [
        [
          SAMPLE_DATABASE.name,
          "No self-service (Deprecated)",
          "No",
          "No",
          "No",
          "No",
          "No",
        ],
      ];
      await expectPermissionTable(finalRows);

      await savePermissions();
      expect(server.lastPutBody()?.groups).toEqual({
        [ALL_USERS_ID]: {
          [SAMPLE_DB_ID]: expect.objectContaining({
            "view-data": V.LEGACY_NO_SELF_SERVICE,
            "create-queries": V.NO,
            download: { schemas: V.NONE },
          }),
        },
      });
      await expectPermissionTable(finalRows);
    });
  });

  describe("row and column security", () => {
    const EXPECTED_DATABASE_VIEW_ROWS = [
      ["Administrators", "Can view", QB_AND_NATIVE, "1 million rows", "Yes"],
      // create queries drops to query builder only once a table is sandboxed
      ["All Users", RCS, QB_ONLY, "1 million rows", "No"],
      ["Data Analysts", "Blocked", "No", "No", "Yes"],
      ["collection", "Can view", "No", "1 million rows", "No"],
      ["data", "Can view", QB_AND_NATIVE, "1 million rows", "No"],
      ["nosql", "Can view", QB_ONLY, "1 million rows", "No"],
      ["readonly", "Can view", "No", "1 million rows", "No"],
    ];

    it("allows editing row and column security in the database focused view", async () => {
      const { server } = await setup({
        initialRoute: `/admin/permissions/data/database/${SAMPLE_DB_ID}`,
      });

      await modifyPermission("All Users", CREATE_QUERIES, QB_AND_NATIVE);

      await selectSidebarItem("Orders");
      await modifyPermission("All Users", VIEW_DATA, RCS);
      await expectAlertModal(
        "Change access to this database to “Row and column security”?",
        "Change",
      );

      const sandboxUrl = `/admin/permissions/data/database/${SAMPLE_DB_ID}/schema/PUBLIC/table/${ORDERS_ID}/segmented/group/${ALL_USERS_ID}`;
      await waitFor(() => expect(getLocation()).toContain(sandboxUrl));
      await configureOrdersSandbox();

      await expectPermissionTable(EXPECTED_DATABASE_VIEW_ROWS);

      await modifyPermission(
        "All Users",
        VIEW_DATA,
        "Edit row and column security",
      );
      await waitFor(() => expect(getLocation()).toContain(sandboxUrl));
      const dialog = await screen.findByRole("dialog");
      expect(
        await within(dialog).findByText(
          "Configure row and column security for this table",
        ),
      ).toBeInTheDocument();
      await userEvent.click(
        await within(dialog).findByRole("button", { name: "Save" }),
      );
      await waitFor(() =>
        expect(
          screen.queryByText(
            "Configure row and column security for this table",
          ),
        ).not.toBeInTheDocument(),
      );

      await savePermissions();
      expect(server.lastPutBody()).toEqual(
        expect.objectContaining({
          groups: {
            [ALL_USERS_ID]: {
              [SAMPLE_DB_ID]: expect.objectContaining({
                "view-data": tableValues((table) =>
                  table === "Orders" ? V.SANDBOXED : V.UNRESTRICTED,
                ),
                "create-queries": { PUBLIC: V.QUERY_BUILDER },
              }),
            },
          },
          sandboxes: [ORDERS_SANDBOX],
        }),
      );
      await expectPermissionTable(EXPECTED_DATABASE_VIEW_ROWS);
    });

    const EXPECTED_GROUP_VIEW_ROWS = SAMPLE_TABLE_NAMES.map((table) => [
      table,
      table === "Orders" ? RCS : "Can view",
      QB_ONLY,
      "1 million rows",
      "No",
    ]);

    it("allows editing row and column security in the group focused view", async () => {
      const { server } = await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}`,
      });

      await modifyPermission(
        SAMPLE_DATABASE.name,
        CREATE_QUERIES,
        QB_AND_NATIVE,
      );
      await drillInto(SAMPLE_DATABASE.name);

      await modifyPermission("Orders", VIEW_DATA, RCS);
      await expectAlertModal(
        "Change access to this database to “Row and column security”?",
        "Change",
      );

      const sandboxUrl = `/admin/permissions/data/group/${ALL_USERS_ID}/database/${SAMPLE_DB_ID}/schema/PUBLIC/${ORDERS_ID}/segmented`;
      await waitFor(() => expect(getLocation()).toContain(sandboxUrl));
      await configureOrdersSandbox();

      await expectPermissionTable(EXPECTED_GROUP_VIEW_ROWS);

      await modifyPermission(
        "Orders",
        VIEW_DATA,
        "Edit row and column security",
      );
      await waitFor(() => expect(getLocation()).toContain(sandboxUrl));
      const dialog = await screen.findByRole("dialog");
      expect(
        await within(dialog).findByText(
          "Configure row and column security for this table",
        ),
      ).toBeInTheDocument();
      await userEvent.click(
        await within(dialog).findByRole("button", { name: "Save" }),
      );
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
      expect(getLocation()).toContain(
        `/admin/permissions/data/group/${ALL_USERS_ID}/database/${SAMPLE_DB_ID}/schema/PUBLIC`,
      );

      await savePermissions({
        message: "All Users will be given access to 1 table in Sample Database",
      });
      expect(server.lastPutBody()).toEqual(
        expect.objectContaining({
          groups: {
            [ALL_USERS_ID]: {
              [SAMPLE_DB_ID]: expect.objectContaining({
                "view-data": tableValues((table) =>
                  table === "Orders" ? V.SANDBOXED : V.UNRESTRICTED,
                ),
                "create-queries": { PUBLIC: V.QUERY_BUILDER },
              }),
            },
          },
          sandboxes: [ORDERS_SANDBOX],
        }),
      );
      expect(getLocation()).toContain(
        `/admin/permissions/data/group/${ALL_USERS_ID}/database/${SAMPLE_DB_ID}/schema/PUBLIC`,
      );
      await expectPermissionTable(EXPECTED_GROUP_VIEW_ROWS);
    });

    const stageOrdersSandboxInDatabaseView = async () => {
      await selectSidebarItem("Orders");
      await modifyPermission("All Users", VIEW_DATA, RCS);
      await configureOrdersSandbox();
      expect(getPermissionCell("All Users", VIEW_DATA)).toHaveTextContent(RCS);
      expect(
        screen.getByRole("button", { name: "Save changes" }),
      ).toBeInTheDocument();
    };

    it("drops a staged sandbox with the page's other changes on Cancel", async () => {
      await setup({
        initialRoute: `/admin/permissions/data/database/${SAMPLE_DB_ID}`,
      });
      await stageOrdersSandboxInDatabaseView();

      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

      await waitFor(() =>
        expect(
          screen.queryByRole("button", { name: "Save changes" }),
        ).not.toBeInTheDocument(),
      );
      expect(getPermissionCell("All Users", VIEW_DATA)).toHaveTextContent(
        "Can view",
      );
    });

    it("drops a staged sandbox with the page's other changes when leaving with 'Discard changes'", async () => {
      setupCollectionPermissionsGraphEndpoint({ revision: 1, groups: {} });
      fetchMock.get("path:/api/collection/tree", []);
      await setup({
        initialRoute: `/admin/permissions/data/database/${SAMPLE_DB_ID}`,
      });
      await stageOrdersSandboxInDatabaseView();

      await userEvent.click(screen.getByRole("tab", { name: "Collections" }));
      await userEvent.click(
        within(await screen.findByTestId("leave-confirmation")).getByRole(
          "button",
          { name: "Discard changes" },
        ),
      );
      await waitFor(() =>
        expect(getLocation()).toContain("/admin/permissions/collections"),
      );
      await userEvent.click(screen.getByRole("tab", { name: "Data" }));
      await selectSidebarItem("All Users");

      expect(
        screen.queryByRole("button", { name: "Save changes" }),
      ).not.toBeInTheDocument();
      expect(
        getPermissionCell(SAMPLE_DATABASE.name, VIEW_DATA),
      ).toHaveTextContent("Can view");
    });

    it("loads a group's table permissions with the schema in the URL (metabase#37774)", async () => {
      const graph = createDefaultGraph([SAMPLE_DATABASE], EE_GROUPS);
      graph[ALL_USERS_ID][SAMPLE_DB_ID] = {
        ...graph[ALL_USERS_ID][SAMPLE_DB_ID],
        "view-data": tableValues((table) =>
          table === "Orders" ? V.SANDBOXED : V.UNRESTRICTED,
        ),
        "create-queries": V.QUERY_BUILDER,
      };

      await setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_ID}/database/${SAMPLE_DB_ID}/schema/PUBLIC`,
        graph,
      });

      await expectPermissionTable(EXPECTED_GROUP_VIEW_ROWS);
    });
  });
});
