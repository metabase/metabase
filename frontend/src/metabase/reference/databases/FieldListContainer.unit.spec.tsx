import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupDatabaseEndpoints,
  setupDatabaseMetadataEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  renderRoutes,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import type { Database, TableId } from "metabase-types/api";
import {
  createMockDatabase,
  createMockField,
  createMockTable,
  createMockUser,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { getReferenceRoutes } from "../routes";

import FieldListContainer from "./FieldListContainer";

const TOTAL = createMockField({
  id: 100,
  name: "TOTAL",
  display_name: "Total",
  table_id: 10,
});

const TABLE = createMockTable({
  id: 10,
  db_id: 1,
  display_name: "Orders",
  fields: [TOTAL],
});

const DATABASE = createMockDatabase({ id: 1, tables: [TABLE] });

const PEOPLE_FIELD_NAMES = [
  "ID",
  "ADDRESS",
  "EMAIL",
  "PASSWORD",
  "NAME",
  "CITY",
  "LONGITUDE",
  "STATE",
  "SOURCE",
  "BIRTH_DATE",
  "ZIP",
  "LATITUDE",
  "CREATED_AT",
];

const SANDBOX_VISIBLE_FIELD_NAMES = ["ID", "NAME", "EMAIL"];

// What the query metadata of People holds for a user whose sandbox card only
// selects ID, NAME and EMAIL: the backend drops every other column.
const SANDBOXED_PEOPLE_TABLE = createMockTable({
  id: 20,
  db_id: 1,
  display_name: "People",
  fields: PEOPLE_FIELD_NAMES.map((name, position) =>
    createMockField({
      id: 200 + position,
      name,
      display_name: `${name[0]}${name.slice(1).toLowerCase()}`,
      position,
      table_id: 20,
    }),
  ).filter(({ name }) => SANDBOX_VISIBLE_FIELD_NAMES.includes(name)),
});

const SANDBOXED_DATABASE = createMockDatabase({
  id: 1,
  tables: [TABLE, SANDBOXED_PEOPLE_TABLE],
});

interface SetupOpts {
  database?: Database;
  tableId?: TableId;
}

function setup({ database = DATABASE, tableId = TABLE.id }: SetupOpts = {}) {
  setupDatabaseEndpoints(database);
  // The backend leaves table fields out of the database metadata when the
  // request sets `skip_fields`, so the fields can only come from the table's
  // query metadata.
  fetchMock.get(`path:/api/database/${database.id}/metadata`, (call) => {
    const skipFields =
      new URL(call.url).searchParams.get("skip_fields") === "true";
    return skipFields
      ? {
          ...database,
          tables: database.tables?.map(
            ({ fields: _fields, ...table }) => table,
          ),
        }
      : database;
  });

  return renderWithProviders(
    <Route
      path="/reference/databases/:databaseId/tables/:tableId/fields"
      element={<FieldListContainer />}
    />,
    {
      withRouter: true,
      initialRoute: `/reference/databases/${database.id}/tables/${tableId}/fields`,
    },
  );
}

describe("FieldListContainer", () => {
  it("lists the fields of the table named by the route params", async () => {
    setup();

    expect(await screen.findAllByText("Fields in Orders")).not.toHaveLength(0);
    expect(await screen.findByText("Total")).toBeInTheDocument();
  });

  it("lists only the fields the table's query metadata returns, as for a column-restricting sandbox", async () => {
    setup({
      database: SANDBOXED_DATABASE,
      tableId: SANDBOXED_PEOPLE_TABLE.id,
    });

    expect(await screen.findAllByText("Fields in People")).not.toHaveLength(0);
    expect(await screen.findByText("Email")).toBeInTheDocument();
    const list = screen
      .getAllByRole("list")
      .find((element) => within(element).queryByText("Email"));
    if (list == null) {
      throw new Error("The field list did not render");
    }
    const items = within(list).getAllByRole("listitem");
    expect(items).toHaveLength(SANDBOX_VISIBLE_FIELD_NAMES.length);
    [
      ["Id", "ID"],
      ["Email", "EMAIL"],
      ["Name", "NAME"],
    ].forEach(([displayName, name], index) => {
      expect(within(items[index]).getByText(displayName)).toBeInTheDocument();
      expect(within(items[index]).getByText(name)).toBeInTheDocument();
    });
    expect(screen.queryByText("Total")).not.toBeInTheDocument();
  });
});

describe("reference table field pages", () => {
  const SAMPLE_DATABASE = createSampleDatabase();

  function setupRoutes() {
    // Registers `/api/database/:id/idfields` for this database id only.
    setupDatabaseEndpoints(SAMPLE_DATABASE);
    setupDatabaseMetadataEndpoint(SAMPLE_DATABASE);

    renderRoutes(getReferenceRoutes(), {
      initialRoute: `/reference/databases/${SAMPLE_DB_ID}/tables/${ORDERS_ID}/fields`,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
      }),
    });
  }

  // A row of the field list, found by the column name its display name input
  // uses as a placeholder.
  function getFieldRow(columnName: string) {
    const row = screen
      .getAllByRole("listitem")
      .find((item) => within(item).queryByPlaceholderText(columnName));
    if (row == null) {
      throw new Error(`No row for ${columnName}`);
    }
    return row;
  }

  function getIdFieldsRequestUrls() {
    return fetchMock.callHistory
      .calls()
      .map((call) => call.url)
      .filter((url) => url.includes("/idfields"));
  }

  async function expectFkTargetOptions() {
    const listbox = await screen.findByRole("listbox");
    for (const option of [
      "Orders → ID",
      "People → ID",
      "Products → ID",
      "Reviews → ID",
    ]) {
      expect(within(listbox).getByText(option)).toBeVisible();
    }
    return listbox;
  }

  async function chooseNoSemanticType(input: HTMLElement) {
    await userEvent.click(input);
    await userEvent.click(
      within(await screen.findByRole("listbox")).getByText("No semantic type"),
    );
  }

  it("changes the FK target and the semantic type of fields in the list and the detail view (metabase#55617, metabase#55618)", async () => {
    setupRoutes();

    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));

    // metabase#55618
    const targetInputs =
      await screen.findAllByPlaceholderText("Select a target");
    expect(targetInputs).toHaveLength(2);
    expect(targetInputs[0]).toHaveValue("People → ID");
    expect(targetInputs[1]).toHaveValue("Products → ID");
    expect(
      within(getFieldRow("USER_ID")).getByPlaceholderText("Select a target"),
    ).toBe(targetInputs[0]);
    expect(getIdFieldsRequestUrls()).not.toHaveLength(0);
    for (const url of getIdFieldsRequestUrls()) {
      expect(new URL(url).pathname).toBe(
        `/api/database/${SAMPLE_DB_ID}/idfields`,
      );
    }

    await userEvent.click(targetInputs[0]);
    const listbox = await expectFkTargetOptions();
    await userEvent.click(within(listbox).getByText("Reviews → ID"));

    await waitFor(() =>
      expect(
        within(getFieldRow("USER_ID")).getByPlaceholderText("Select a target"),
      ).toHaveValue("Reviews → ID"),
    );
    expect(
      within(getFieldRow("PRODUCT_ID")).getByPlaceholderText("Select a target"),
    ).toHaveValue("Products → ID");

    // metabase#55617
    const discountRow = getFieldRow("DISCOUNT");
    // The 7th field of the table, as in the Orders table of the sample db.
    expect(screen.getAllByPlaceholderText("Select a semantic type")[6]).toBe(
      within(discountRow).getByPlaceholderText("Select a semantic type"),
    );
    const discountType = within(discountRow).getByPlaceholderText(
      "Select a semantic type",
    );
    expect(discountType).toHaveValue("Discount");
    await chooseNoSemanticType(discountType);
    await waitFor(() =>
      expect(
        within(getFieldRow("DISCOUNT")).getByPlaceholderText(
          "Select a semantic type",
        ),
      ).toHaveValue("No semantic type"),
    );

    // field detail view
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
    await userEvent.click(await screen.findByRole("link", { name: /User ID/ }));

    // metabase#55618
    await userEvent.click(await screen.findByRole("button", { name: /Edit/ }));
    const targetInput = await screen.findByPlaceholderText("Select a target");
    expect(targetInput).toHaveValue("People → ID");
    await userEvent.click(targetInput);
    const detailListbox = await expectFkTargetOptions();
    await userEvent.click(within(detailListbox).getByText("Reviews → ID"));
    await waitFor(() =>
      expect(screen.getByPlaceholderText("Select a target")).toHaveValue(
        "Reviews → ID",
      ),
    );

    // metabase#55617
    const fieldType = screen.getByPlaceholderText("Select a semantic type");
    expect(fieldType).toHaveValue("Foreign Key");
    await chooseNoSemanticType(fieldType);
    await waitFor(() =>
      expect(screen.getByPlaceholderText("Select a semantic type")).toHaveValue(
        "No semantic type",
      ),
    );
  });
});
