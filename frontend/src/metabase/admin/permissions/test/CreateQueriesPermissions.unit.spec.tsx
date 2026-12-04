import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { screen, within } from "__support__/ui";
import { DataPermissionValue as V } from "metabase-types/api";

import {
  ALL_USERS_GROUP,
  COLLECTION_GROUP,
  DATA_GROUP,
  OSS_GROUPS,
  READONLY_GROUP,
  SAMPLE_DATABASE,
  SAMPLE_TABLE_NAMES,
  expectPermissionTable,
  modifyPermission,
  openPermissionSelect,
  renderDataPermissions,
  savePermissions,
  selectSidebarItem,
} from "./data-permissions-harness";

// Without a token there is no "View data" column, so "Create queries" is the
// first one.
const CREATE_QUERIES = 0;

const QB_ONLY = "Query builder only";
const QB_AND_NATIVE = "Query builder and native";

const setup = ({ initialRoute }: { initialRoute: string }) =>
  renderDataPermissions({
    databases: [SAMPLE_DATABASE],
    groups: OSS_GROUPS,
    initialRoute,
  });

const tableRows = (value: string | ((table: string) => string)) =>
  SAMPLE_TABLE_NAMES.map((table) => [
    table,
    typeof value === "string" ? value : value(table),
  ]);

const drillIntoSampleDatabase = async () => {
  await userEvent.click(
    within(screen.getByTestId("permission-table")).getByText(
      SAMPLE_DATABASE.name,
    ),
  );
  await screen.findByText("Orders");
};

const tableIdsByName = Object.fromEntries(
  (SAMPLE_DATABASE.tables ?? []).map((table) => [table.display_name, table.id]),
);

describe("create queries permissions (OSS)", () => {
  it("allows configuring granular permissions in the group view", async () => {
    const { server } = await setup({
      initialRoute: `/admin/permissions/data/group/${ALL_USERS_GROUP.id}`,
    });

    await modifyPermission(SAMPLE_DATABASE.name, CREATE_QUERIES, QB_AND_NATIVE);
    await modifyPermission(SAMPLE_DATABASE.name, CREATE_QUERIES, "Granular");

    await expectPermissionTable(tableRows(QB_AND_NATIVE));

    await modifyPermission("Orders", CREATE_QUERIES, "No");
    const dialog = await screen.findByRole("dialog");
    expect(
      within(dialog).getByText("Change access to this database to “Granular”?"),
    ).toBeInTheDocument();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Change" }),
    );

    // the other tables lose native access, which only a database can have
    await expectPermissionTable(
      tableRows((table) => (table === "Orders" ? "No" : QB_ONLY)),
    );

    const options = await openPermissionSelect("Orders", CREATE_QUERIES);
    expect(within(options).getByText(QB_ONLY)).toBeInTheDocument();
    expect(within(options).queryByText(QB_AND_NATIVE)).not.toBeInTheDocument();
    await userEvent.keyboard("{Escape}");

    await selectSidebarItem(ALL_USERS_GROUP.name);
    await expectPermissionTable([[SAMPLE_DATABASE.name, "Granular"]]);

    await savePermissions();
    expect(server.lastPutBody()?.groups).toEqual({
      [ALL_USERS_GROUP.id]: {
        [SAMPLE_DATABASE.id]: expect.objectContaining({
          "create-queries": {
            PUBLIC: Object.fromEntries(
              SAMPLE_TABLE_NAMES.map((table) => [
                tableIdsByName[table],
                table === "Orders" ? V.NO : V.QUERY_BUILDER,
              ]),
            ),
          },
        }),
      },
    });

    // the database value is inferred once every table has the same value
    await drillIntoSampleDatabase();
    await modifyPermission("Orders", CREATE_QUERIES, QB_ONLY);
    await selectSidebarItem(ALL_USERS_GROUP.name);
    await expectPermissionTable([[SAMPLE_DATABASE.name, QB_ONLY]]);
  });

  it("allows setting 'query builder and native' and then 'no' in the group view (metabase#37811)", async () => {
    const { server } = await setup({ initialRoute: "/admin/permissions" });

    await selectSidebarItem(COLLECTION_GROUP.name);
    await expectPermissionTable([[SAMPLE_DATABASE.name, "No"]]);

    await drillIntoSampleDatabase();
    await expectPermissionTable(tableRows("No"));

    // a table cannot get native access on its own
    const options = await openPermissionSelect("Orders", CREATE_QUERIES);
    expect(within(options).getByText(QB_ONLY)).toBeInTheDocument();
    expect(within(options).queryByText(QB_AND_NATIVE)).not.toBeInTheDocument();
    await userEvent.keyboard("{Escape}");

    await selectSidebarItem(COLLECTION_GROUP.name);
    await modifyPermission(SAMPLE_DATABASE.name, CREATE_QUERIES, QB_AND_NATIVE);
    await expectPermissionTable([[SAMPLE_DATABASE.name, QB_AND_NATIVE]]);

    await drillIntoSampleDatabase();
    await expectPermissionTable(tableRows(QB_AND_NATIVE));

    await savePermissions({
      message:
        "collection will be able to use the query builder and write native queries for Sample Database.",
    });
    expect(server.lastPutBody()).toEqual(
      expect.objectContaining({
        revision: 1,
        groups: {
          [COLLECTION_GROUP.id]: {
            [SAMPLE_DATABASE.id]: expect.objectContaining({
              "create-queries": V.QUERY_BUILDER_AND_NATIVE,
            }),
          },
        },
      }),
    );
    await expectPermissionTable(tableRows(QB_AND_NATIVE));

    // After a save, another group can be edited without a reload (metabase#37811)
    await selectSidebarItem(DATA_GROUP.name);
    expect(
      fetchMock.callHistory.calls(
        `path:/api/permissions/graph/group/${DATA_GROUP.id}`,
      ),
    ).toHaveLength(1);
    await modifyPermission(SAMPLE_DATABASE.name, CREATE_QUERIES, "No");
    await expectPermissionTable([[SAMPLE_DATABASE.name, "No"]]);
    expect(
      screen.queryByRole("button", { name: "Refresh the page" }),
    ).not.toBeInTheDocument();

    await savePermissions();
    expect(server.putCount()).toBe(2);
    expect(server.lastPutBody()).toEqual(
      expect.objectContaining({
        revision: 2,
        groups: {
          [DATA_GROUP.id]: {
            [SAMPLE_DATABASE.id]: expect.objectContaining({
              "create-queries": V.NO,
            }),
          },
        },
      }),
    );
    await expectPermissionTable([[SAMPLE_DATABASE.name, "No"]]);

    await drillIntoSampleDatabase();
    await expectPermissionTable(tableRows("No"));

    // the database can get native access back
    await selectSidebarItem(DATA_GROUP.name);
    await modifyPermission(SAMPLE_DATABASE.name, CREATE_QUERIES, QB_AND_NATIVE);
    await expectPermissionTable([[SAMPLE_DATABASE.name, QB_AND_NATIVE]]);
  });

  it("allows setting 'query builder only' and then 'query builder and native' in the database view", async () => {
    const { server } = await setup({ initialRoute: "/admin/permissions" });

    await userEvent.click(
      await screen.findByRole("tab", { name: "Databases" }),
    );
    expect(
      await screen.findByText("Select a database to see group permissions"),
    ).toBeInTheDocument();

    await selectSidebarItem(SAMPLE_DATABASE.name);

    const rows = (readonly: string) => [
      ["Administrators", QB_AND_NATIVE],
      ["All Users", "No"],
      ["collection", "No"],
      ["data", QB_AND_NATIVE],
      ["nosql", QB_ONLY],
      ["readonly", readonly],
    ];
    await expectPermissionTable(rows("No"));

    for (const { value, graphValue, message } of [
      {
        value: QB_ONLY,
        graphValue: V.QUERY_BUILDER,
        message:
          "readonly will only be able to use the query builder for Sample Database.",
      },
      {
        value: QB_AND_NATIVE,
        graphValue: V.QUERY_BUILDER_AND_NATIVE,
        message:
          "readonly will be able to use the query builder and write native queries for Sample Database.",
      },
    ]) {
      await modifyPermission(READONLY_GROUP.name, CREATE_QUERIES, value);
      await expectPermissionTable(rows(value));

      await selectSidebarItem("Orders");
      await expectPermissionTable(rows(value));

      await userEvent.click(
        within(screen.getByTestId("permissions-editor-breadcrumbs")).getByText(
          SAMPLE_DATABASE.name,
        ),
      );
      await expectPermissionTable(rows(value));

      await savePermissions({ message });
      expect(server.lastPutBody()?.groups).toEqual({
        [READONLY_GROUP.id]: {
          [SAMPLE_DATABASE.id]: expect.objectContaining({
            "create-queries": graphValue,
          }),
        },
      });
      await expectPermissionTable(rows(value));
    }
    expect(server.putCount()).toBe(2);
  });

  it("allows setting 'query builder only' in the group view", async () => {
    const { server } = await setup({ initialRoute: "/admin/permissions" });

    await selectSidebarItem(COLLECTION_GROUP.name);
    await expectPermissionTable([[SAMPLE_DATABASE.name, "No"]]);

    await drillIntoSampleDatabase();
    await expectPermissionTable(tableRows("No"));

    await selectSidebarItem(COLLECTION_GROUP.name);
    await modifyPermission(SAMPLE_DATABASE.name, CREATE_QUERIES, QB_ONLY);
    await expectPermissionTable([[SAMPLE_DATABASE.name, QB_ONLY]]);

    await drillIntoSampleDatabase();
    await expectPermissionTable(tableRows(QB_ONLY));

    await savePermissions({
      message:
        "collection will only be able to use the query builder for Sample Database.",
    });
    expect(server.lastPutBody()?.groups).toEqual({
      [COLLECTION_GROUP.id]: {
        [SAMPLE_DATABASE.id]: expect.objectContaining({
          "create-queries": V.QUERY_BUILDER,
        }),
      },
    });
    await expectPermissionTable(tableRows(QB_ONLY));
  });

  it("sets the whole database to 'query builder only' when a table gets it while the database has native access", async () => {
    const { server } = await setup({ initialRoute: "/admin/permissions" });

    await selectSidebarItem(COLLECTION_GROUP.name);
    await expectPermissionTable([[SAMPLE_DATABASE.name, "No"]]);

    await modifyPermission(SAMPLE_DATABASE.name, CREATE_QUERIES, QB_AND_NATIVE);

    await drillIntoSampleDatabase();
    await expectPermissionTable(tableRows(QB_AND_NATIVE));

    await modifyPermission("Orders", CREATE_QUERIES, QB_ONLY);
    const dialog = await screen.findByRole("dialog");
    expect(
      within(dialog).getByText("Change access to this database to “Granular”?"),
    ).toBeInTheDocument();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Change" }),
    );

    await expectPermissionTable(tableRows(QB_ONLY));

    await selectSidebarItem(COLLECTION_GROUP.name);
    await expectPermissionTable([[SAMPLE_DATABASE.name, QB_ONLY]]);

    await savePermissions({
      message:
        "collection will only be able to use the query builder for Sample Database.",
    });
    expect(server.lastPutBody()?.groups).toEqual({
      [COLLECTION_GROUP.id]: {
        [SAMPLE_DATABASE.id]: expect.objectContaining({
          "create-queries": V.QUERY_BUILDER,
        }),
      },
    });

    await drillIntoSampleDatabase();
    await expectPermissionTable(tableRows(QB_ONLY));
  });
});
