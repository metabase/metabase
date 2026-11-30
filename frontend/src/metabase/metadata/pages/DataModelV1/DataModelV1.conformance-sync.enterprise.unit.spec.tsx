import userEvent from "@testing-library/user-event";

import {
  CUSTOMERS_GROUP,
  DATABASE,
  DB_ID,
  EVENTS_1,
  EVENTS_GROUP,
  EVENTS_GROUP_DETAILS,
  EVENT_ID_FIELD,
  GROUPS,
  findRowByText,
  getTreeRows,
  setupConformanceSyncPlugin,
} from "__support__/conformance-sync";
import {
  setupConformanceGroupEndpoint,
  setupDatabasesEndpoints,
  setupListDatabaseConformanceGroupsEndpoint,
  setupSearchEndpoints,
} from "__support__/server-mocks";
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

import { DataModelV1 } from "./DataModelV1";

registerVisualizations();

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

  const state = setupConformanceSyncPlugin();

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
