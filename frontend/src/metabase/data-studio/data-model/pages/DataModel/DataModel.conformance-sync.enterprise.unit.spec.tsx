import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCardDataset,
  setupConformanceGroupEndpoint,
  setupDatabasesEndpoints,
  setupListConformanceDeclarationsEndpoint,
  setupListDatabaseConformanceGroupsEndpoint,
  setupTableSearchEndpoint,
  setupTablesBulkEndpoints,
  setupUpdateConformanceCloseRuleEndpoint,
  setupUserAcknowledgementEndpoints,
  setupUsersEndpoints,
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
import { getDataStudioMetadataRoutes } from "metabase/data-studio/data-model/routes";
import { Outlet, Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { registerVisualizations } from "metabase/visualizations/register";
import type { Database, TableId } from "metabase-types/api";
import {
  createMockConformanceGroup,
  createMockConformanceGroupDetails,
  createMockConformanceGroupTable,
  createMockConformanceSchemaSet,
  createMockDatabase,
  createMockField,
  createMockListDatabaseConformanceGroupsResponse,
  createMockTable,
  createMockTokenFeatures,
  createMockUser,
  createMockUserListResult,
} from "metabase-types/api/mocks";

registerVisualizations();

const DB_ID = 10;
const EVENT_ID_FIELD = createMockField({
  id: 3011,
  table_id: 301,
  name: "event_id",
  display_name: "Event ID",
});
const EVENTS_1 = createMockTable({
  id: 301,
  db_id: DB_ID,
  schema: "analytics",
  name: "events_2026_11_01",
  display_name: "Events 2026 11 01",
  fields: [EVENT_ID_FIELD],
});
const EVENTS_2 = createMockTable({
  id: 302,
  db_id: DB_ID,
  schema: "analytics",
  name: "events_2026_11_02",
  display_name: "Events 2026 11 02",
  closed_at: "2026-11-20T00:00:00Z",
});
const ACME_CUSTOMERS = createMockTable({
  id: 311,
  db_id: DB_ID,
  schema: "tenant_acme",
  name: "customers",
  display_name: "Customers",
});
const BETA_CUSTOMERS = createMockTable({
  id: 312,
  db_id: DB_ID,
  schema: "tenant_beta",
  name: "customers",
  display_name: "Customers",
});
const DATABASE = createMockDatabase({
  id: DB_ID,
  name: "Conformance demo",
  tables: [EVENTS_1, EVENTS_2, ACME_CUSTOMERS, BETA_CUSTOMERS],
});

const EVENTS_GROUP = createMockConformanceGroup({
  id: 1,
  axis: "PARTITION",
  schema_scope: "INTRA_SCHEMA",
  name_template: "events_{date}",
  member_count: 2,
  canonical_table_id: EVENTS_1.id,
  canonical_schema: "analytics",
  schema: "analytics",
  ordered_parameter: "DATE",
  close_rule: { mode: "LAST_N", value: 1 },
  open_count: 1,
});
const CUSTOMERS_GROUP = createMockConformanceGroup({
  id: 2,
  axis: "SHARD",
  schema_scope: "CROSS_SCHEMA",
  name_template: "customers",
  member_count: 2,
  canonical_table_id: ACME_CUSTOMERS.id,
  canonical_schema: "tenant_acme",
  schema: null,
});
const GROUPS = createMockListDatabaseConformanceGroupsResponse({
  groups: [EVENTS_GROUP, CUSTOMERS_GROUP],
  schema_sets: [
    createMockConformanceSchemaSet({
      label: "tenant_*",
      schemas: ["tenant_acme", "tenant_beta"],
      group_ids: [CUSTOMERS_GROUP.id],
    }),
  ],
});
const EVENTS_GROUP_DETAILS = createMockConformanceGroupDetails({
  ...EVENTS_GROUP,
  tables: [EVENTS_1, EVENTS_2].map((table) =>
    createMockConformanceGroupTable({
      id: table.id,
      schema: table.schema,
      name: table.name,
      display_name: table.display_name,
      closed_at: table.closed_at ?? null,
    }),
  ),
});

const FLAT_DB_ID = 20;
const createFlatTable = (id: TableId, name: string) =>
  createMockTable({
    id,
    db_id: FLAT_DB_ID,
    schema: "public",
    name,
    display_name: name,
  });
const FLAT_ORDERS_1 = createFlatTable(401, "orders_1");
const FLAT_ORDERS_2 = createFlatTable(402, "orders_2");
const FLAT_DATABASE = createMockDatabase({
  id: FLAT_DB_ID,
  name: "Flat database",
  tables: [FLAT_ORDERS_1, FLAT_ORDERS_2],
});
const FLAT_GROUPS = createMockListDatabaseConformanceGroupsResponse({
  groups: [
    createMockConformanceGroup({
      id: 5,
      name_template: "orders_{n}",
      member_count: 2,
      canonical_table_id: FLAT_ORDERS_1.id,
      canonical_schema: "public",
      schema: "public",
    }),
  ],
});

type SetupOpts = {
  initialRoute?: string;
  databases?: Database[];
};

function setup({
  initialRoute = Urls.dataStudioData(),
  databases = [DATABASE],
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ height: 40, width: 800 });
  setupDatabasesEndpoints(databases);
  setupListDatabaseConformanceGroupsEndpoint(DB_ID, GROUPS);
  setupListDatabaseConformanceGroupsEndpoint(FLAT_DB_ID, FLAT_GROUPS);
  setupConformanceGroupEndpoint(EVENTS_GROUP_DETAILS);
  setupUpdateConformanceCloseRuleEndpoint(EVENTS_GROUP.id, EVENTS_GROUP);
  setupCardDataset();
  setupTablesBulkEndpoints();
  setupUsersEndpoints([createMockUserListResult()]);
  setupUserAcknowledgementEndpoints({
    key: "seen-publish-tables-info",
    value: false,
  });

  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({ conformance_sync: true }),
    }),
  });
  setupEnterpriseOnlyPlugin("conformance_sync");

  const { router } = renderWithProviders(
    <Route path="data-studio/data">
      {getDataStudioMetadataRoutes(Outlet)}
    </Route>,
    { withRouter: true, initialRoute, storeInitialState: state },
  );

  return { getLocation: () => router?.location };
}

function getTreeRows() {
  return screen.getAllByTestId("tree-item");
}

function getGroupRow(groupId: number) {
  const row = getTreeRows().find(
    (row) => row.getAttribute("data-group-id") === String(groupId),
  );
  if (row == null) {
    throw new Error(`No tree row for group ${groupId}`);
  }
  return row;
}

async function findRowByText(text: string) {
  await screen.findByText(text);
  const row = screen
    .getAllByTestId("tree-item")
    .find((row) => within(row).queryByText(text) != null);
  if (row == null) {
    throw new Error(`No tree row for ${text}`);
  }
  return row;
}

describe("DataModel > conformance group entries", () => {
  it("lists a schema entry before the schemas, and a table entry first in its schema", async () => {
    setup();

    const schemaGroupRow = await findRowByText("tenant_*");
    expect(schemaGroupRow).toHaveAttribute("data-type", "schema-group");
    expect(within(schemaGroupRow).getByTestId("group-count")).toHaveTextContent(
      "2 shards",
    );
    expect(
      within(schemaGroupRow).queryByRole("checkbox"),
    ).not.toBeInTheDocument();

    const names = getTreeRows().map((row) => row.textContent);
    expect(names.indexOf(schemaGroupRow.textContent)).toBeLessThan(
      names.findIndex((name) => name === "analytics"),
    );

    await userEvent.click(await findRowByText("analytics"));
    const tableGroupRow = await findRowByText("events_{date}");
    expect(tableGroupRow).toHaveAttribute("data-type", "table-group");
    expect(within(tableGroupRow).getByTestId("group-count")).toHaveTextContent(
      "2 partitions · 1 open",
    );
    expect(
      within(tableGroupRow).queryByRole("checkbox"),
    ).not.toBeInTheDocument();
    expect(
      within(tableGroupRow).queryByTestId("table-owner"),
    ).not.toBeInTheDocument();

    const rows = getTreeRows();
    const schemaIndex = rows.findIndex(
      (row) => row.getAttribute("data-schema-name") === "analytics",
    );
    expect(rows[schemaIndex + 1]).toBe(tableGroupRow);
    expect(rows[schemaIndex + 2]).toHaveTextContent("Events 2026 11 01");
  });

  it("lists a table entry first in the tables of a database with one schema", async () => {
    setup({ databases: [FLAT_DATABASE] });

    const tableGroupRow = await findRowByText("orders_{n}");
    const rows = getTreeRows();
    expect(rows.map((row) => row.getAttribute("data-type"))).toEqual([
      "database",
      "table-group",
      "table",
      "table",
    ]);
    expect(rows[1]).toBe(tableGroupRow);
  });

  it("expands a schema entry to its tables in shards", async () => {
    setup();

    await userEvent.click(await findRowByText("tenant_*"));

    const tableGroupRow = await findRowByText("customers");
    expect(tableGroupRow).toHaveAttribute("data-type", "table-group");
    expect(tableGroupRow).toHaveAttribute(
      "data-group-id",
      String(CUSTOMERS_GROUP.id),
    );
    expect(within(tableGroupRow).getByTestId("group-count")).toHaveTextContent(
      /^· 2 shards$/,
    );
  });

  it("shows a lock after the name of a closed table only", async () => {
    setup();

    await userEvent.click(await findRowByText("analytics"));

    const closedRow = await findRowByText("Events 2026 11 02");
    expect(
      within(closedRow).getByLabelText("Closed partition"),
    ).toBeInTheDocument();
    const openRow = await findRowByText("Events 2026 11 01");
    expect(
      within(openRow).queryByLabelText("Closed partition"),
    ).not.toBeInTheDocument();
  });

  it("opens the sample table with the group, marks the entry and shows the partitioned table card last", async () => {
    const { getLocation } = setup();

    await userEvent.click(await findRowByText("analytics"));
    await userEvent.click(await findRowByText("events_{date}"));

    await waitFor(() => {
      const location = getLocation();
      expect(`${location?.pathname}${location?.search}`).toBe(
        Urls.dataStudioData({
          databaseId: DB_ID,
          schemaName: "analytics",
          tableId: EVENTS_1.id,
          groupId: EVENTS_GROUP.id,
        }),
      );
    });

    const card = await screen.findByTestId("group-settings");
    // nothing in the Details tab comes after the card
    expect(screen.getByRole("tabpanel", { name: "Details" })).toHaveTextContent(
      /Takes effect at the next sync\.$/,
    );
    expect(
      screen
        .getByText("Metadata")
        .compareDocumentPosition(within(card).getByText("Partitioned table")),
    ).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
    expect(within(card).getByLabelText("Name template")).toHaveTextContent(
      "events_{date}",
    );
    expect(within(card).getByLabelText("Stands for")).toHaveTextContent(
      "2 partitions in analytics",
    );
    expect(within(card).getByLabelText("Sample partition")).toHaveTextContent(
      "events_2026_11_01",
    );
    expect(within(card).queryAllByRole("link")).toHaveLength(0);

    expect(getGroupRow(EVENTS_GROUP.id)).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(await findRowByText("Events 2026 11 01")).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("keeps the group in the links of the fields and tabs of the table", async () => {
    const tablePath = {
      databaseId: DB_ID,
      schemaName: "analytics",
      tableId: EVENTS_1.id,
    };
    const { getLocation } = setup({
      initialRoute: Urls.dataStudioData({
        ...tablePath,
        tab: "field",
        groupId: EVENTS_GROUP.id,
      }),
    });

    const fieldHref = Urls.dataStudioData({
      ...tablePath,
      tab: "field",
      fieldId: EVENT_ID_FIELD.id,
      groupId: EVENTS_GROUP.id,
    });
    await waitFor(() => {
      const fieldLinks = screen
        .getAllByRole("link")
        .filter((link) => link.getAttribute("href") === fieldHref);
      expect(fieldLinks).toHaveLength(1);
    });

    await userEvent.click(screen.getByRole("tab", { name: "Segments" }));

    await waitFor(() => {
      const location = getLocation();
      expect(`${location?.pathname}${location?.search}`).toBe(
        Urls.dataStudioData({
          ...tablePath,
          tab: "segments",
          groupId: EVENTS_GROUP.id,
        }),
      );
    });
  });

  it("updates the count of the group entry when the card saves a rule", async () => {
    setup({
      initialRoute: Urls.dataStudioData({
        databaseId: DB_ID,
        schemaName: "analytics",
        tableId: EVENTS_1.id,
        groupId: EVENTS_GROUP.id,
      }),
    });

    await waitFor(() => {
      expect(
        within(getGroupRow(EVENTS_GROUP.id)).getByTestId("group-count"),
      ).toHaveTextContent("2 partitions · 1 open");
    });

    const groupWithoutRule = { ...EVENTS_GROUP, close_rule: null };
    fetchMock.modifyRoute(`conformance-groups-${DB_ID}`, {
      response: { ...GROUPS, groups: [groupWithoutRule, CUSTOMERS_GROUP] },
    });
    await userEvent.click(
      within(await screen.findByTestId("group-settings")).getByRole(
        "checkbox",
        { name: "Close partitions?" },
      ),
    );

    await waitFor(() => {
      expect(
        within(getGroupRow(EVENTS_GROUP.id)).getByTestId("group-count"),
      ).toHaveTextContent(/^· 2 partitions$/);
    });
  });

  it("does not show group entries in search results", async () => {
    setup();
    setupTableSearchEndpoint([EVENTS_1, EVENTS_2]);

    await findRowByText("tenant_*");
    await userEvent.type(screen.getByPlaceholderText("Search tables"), "ev");

    await waitFor(() => {
      expect(screen.queryByText("tenant_*")).not.toBeInTheDocument();
    });
    expect(screen.queryByText("events_{date}")).not.toBeInTheDocument();
  });
});

describe("DataModel > grouping a selection by hand", () => {
  it("offers to group 2 checked tables of one schema as a partitioned table", async () => {
    setupListConformanceDeclarationsEndpoint(DB_ID, []);
    setup();

    await userEvent.click(await findRowByText("analytics"));
    await userEvent.click(
      within(await findRowByText("Events 2026 11 01")).getByRole("checkbox"),
    );
    await userEvent.click(
      within(await findRowByText("Events 2026 11 02")).getByRole("checkbox"),
    );

    expect(
      await screen.findByRole("button", {
        name: /Group as partitioned table$/,
      }),
    ).toBeInTheDocument();
  });

  it("offers to group 2 checked schemas as shards when one is not a shard yet", async () => {
    setupListConformanceDeclarationsEndpoint(DB_ID, []);
    setup();

    await userEvent.click(
      within(await findRowByText("tenant_acme")).getByRole("checkbox"),
    );
    await userEvent.click(
      within(await findRowByText("analytics")).getByRole("checkbox"),
    );

    expect(
      await screen.findByRole("button", { name: /Group as shards$/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Group as partitioned table$/ }),
    ).not.toBeInTheDocument();
  });
});
