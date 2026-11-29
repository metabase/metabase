import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupConformanceGroupEndpoint,
  setupDatabasesEndpoints,
  setupListDatabaseConformanceGroupsEndpoint,
  setupSearchEndpoints,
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
import { registerVisualizations } from "metabase/visualizations/register";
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
} from "metabase-types/api/mocks";

import { DataModelV1 } from "./DataModelV1";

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

const ROUTE_PATHS = [
  "admin/datamodel",
  "admin/datamodel/database/:databaseId",
  "admin/datamodel/database/:databaseId/schema/:schemaId",
  "admin/datamodel/database/:databaseId/schema/:schemaId/table/:tableId",
  "admin/datamodel/database/:databaseId/schema/:schemaId/table/:tableId/field/:fieldId",
];

type SetupOpts = {
  initialRoute?: string;
};

function setup({ initialRoute = Urls.dataModel() }: SetupOpts = {}) {
  mockGetBoundingClientRect();
  setupDatabasesEndpoints([DATABASE]);
  setupSearchEndpoints([]);
  setupListDatabaseConformanceGroupsEndpoint(DB_ID, GROUPS);
  setupConformanceGroupEndpoint(EVENTS_GROUP_DETAILS);

  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({ conformance_sync: true }),
    }),
  });
  setupEnterpriseOnlyPlugin("conformance_sync");

  const { router } = renderWithProviders(
    <>
      {ROUTE_PATHS.map((path) => (
        <Route key={path} path={path} element={<DataModelV1 />} />
      ))}
    </>,
    { withRouter: true, initialRoute, storeInitialState: state },
  );

  return { getLocation: () => router?.location };
}

function getTreeRows() {
  return screen.getAllByTestId("tree-item");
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

describe("DataModelV1 > conformance group entries", () => {
  it("lists a schema entry before the schemas, and a table entry first in its schema", async () => {
    setup();

    const schemaGroupRow = await findRowByText("tenant_*");
    expect(schemaGroupRow).toHaveAttribute("data-type", "schema-group");
    expect(within(schemaGroupRow).getByTestId("group-count")).toHaveTextContent(
      "2 shards",
    );
    const types = () => getTreeRows().map((row) => row.dataset.type);
    expect(types().indexOf("schema-group")).toBeLessThan(
      types().indexOf("schema"),
    );

    await userEvent.click(await findRowByText("analytics"));
    const tableGroupRow = await findRowByText("events_{date}");
    expect(tableGroupRow).toHaveAttribute("data-type", "table-group");
    expect(within(tableGroupRow).getByTestId("group-count")).toHaveTextContent(
      "2 partitions · 1 open",
    );
    expect(
      within(tableGroupRow).queryByRole("button", { name: /table/ }),
    ).not.toBeInTheDocument();

    const rows = getTreeRows();
    const schemaIndex = rows.indexOf(await findRowByText("analytics"));
    expect(rows[schemaIndex + 1]).toBe(tableGroupRow);
    expect(rows[schemaIndex + 2]).toHaveTextContent("Events 2026 11 01");
    expect(
      within(rows[schemaIndex + 2]).getByRole("button", { name: "Hide table" }),
    ).toBeInTheDocument();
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

  it("opens the sample table with the group, marks the entry and shows the partitioned table section", async () => {
    const { getLocation } = setup();

    await userEvent.click(await findRowByText("analytics"));
    await userEvent.click(await findRowByText("events_{date}"));

    await waitFor(() => {
      const location = getLocation();
      expect(`${location?.pathname}${location?.search}`).toBe(
        Urls.dataModel({
          databaseId: DB_ID,
          schemaName: "analytics",
          tableId: EVENTS_1.id,
          groupId: EVENTS_GROUP.id,
        }),
      );
    });

    const section = await screen.findByTestId("group-settings");
    expect(within(section).getByText("Partitioned table")).toBeInTheDocument();
    expect(within(section).getByLabelText("Name template")).toHaveTextContent(
      "events_{date}",
    );
    expect(within(section).getByLabelText("Stands for")).toHaveTextContent(
      "2 partitions in analytics",
    );
    expect(
      within(section).getByLabelText("Sample partition"),
    ).toHaveTextContent("events_2026_11_01");
    expect(
      within(section).getByRole("checkbox", { name: "Close partitions?" }),
    ).toBeChecked();
    expect(within(section).getByLabelText("Partitions")).toHaveValue("1");

    expect(
      getTreeRows().find(
        (row) => row.dataset.groupId === String(EVENTS_GROUP.id),
      ),
    ).toHaveAttribute("aria-selected", "true");
    expect(await findRowByText("Events 2026 11 01")).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("keeps the group in the field links of the table", async () => {
    const tablePath = {
      databaseId: DB_ID,
      schemaName: "analytics",
      tableId: EVENTS_1.id,
    };
    setup({
      initialRoute: Urls.dataModel({ ...tablePath, groupId: EVENTS_GROUP.id }),
    });

    const fieldHref = Urls.dataModel({
      ...tablePath,
      fieldId: EVENT_ID_FIELD.id,
      groupId: EVENTS_GROUP.id,
    });
    await waitFor(() => {
      const fieldLinks = screen
        .getAllByRole("link")
        .filter((link) => link.getAttribute("href") === fieldHref);
      expect(fieldLinks).toHaveLength(1);
    });
  });
});
