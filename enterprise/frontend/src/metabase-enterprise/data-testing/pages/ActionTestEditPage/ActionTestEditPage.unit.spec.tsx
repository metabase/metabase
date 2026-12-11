import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupActionEndpoints,
  setupCollectionByIdEndpoint,
  setupCreateDataTestEndpoint,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupListTestFixturesEndpoint,
  setupUpdateDataTestEndpoint,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  createMockActionParameter,
  createMockActionTest,
  createMockCollection,
  createMockDataTestEmptyExpectation,
  createMockDataTestRowsData,
  createMockDatabase,
  createMockFieldSettings,
  createMockQueryAction,
} from "metabase-types/api/mocks";

import { ActionTestEditPage } from "./ActionTestEditPage";

const ACTION_ID = 1;
const TEST_ID = 2;
const CREATED_TEST_ID = 3;

const ORDER_ID_PARAMETER = createMockActionParameter({
  id: "order-id-param",
  slug: "order_id",
  name: "Order ID",
  type: "number/=",
});
const STATUS_PARAMETER = createMockActionParameter({
  id: "status-param",
  slug: "status",
  name: "Status",
  type: "string/=",
});
const HIDDEN_PARAMETER = createMockActionParameter({
  id: "updated-by-param",
  slug: "updated_by",
  name: "Updated by",
  type: "string/=",
});

const ACTION = createMockQueryAction({
  id: ACTION_ID,
  name: "Refund order",
  database_id: 1,
  can_write: true,
  parameters: [ORDER_ID_PARAMETER, STATUS_PARAMETER, HIDDEN_PARAMETER],
  visualization_settings: {
    fields: {
      [ORDER_ID_PARAMETER.id]: createMockFieldSettings({
        id: ORDER_ID_PARAMETER.id,
        title: "Order ID",
        fieldType: "number",
      }),
      [STATUS_PARAMETER.id]: createMockFieldSettings({
        id: STATUS_PARAMETER.id,
        title: "Status",
        fieldType: "string",
      }),
      [HIDDEN_PARAMETER.id]: createMockFieldSettings({
        id: HIDDEN_PARAMETER.id,
        title: "Updated by",
        hidden: true,
      }),
    },
  },
});

const TEST = createMockActionTest({
  id: TEST_ID,
  action_id: ACTION_ID,
  name: "Refund marks only that order",
  description: null,
  parameters: { order_id: 1 },
  inputs: [
    {
      table: { schema: "public", name: "orders" },
      ...createMockDataTestRowsData({
        columns: [{ name: "id", cast_type: "integer" }],
        rows: [{ id: 1 }],
      }),
    },
  ],
  expectations: [
    createMockDataTestEmptyExpectation({
      name: "Other orders stay paid",
      sql: "SELECT * FROM orders WHERE id <> 1 AND status = 'refunded'",
    }),
  ],
});

type SetupOpts = {
  initialRoute: string;
};

function setup({ initialRoute }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupDatabasesEndpoints([
    createMockDatabase({
      id: 1,
      native_permissions: "write",
      settings: { "database-enable-actions": true },
    }),
  ]);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection(ROOT_COLLECTION)],
  });
  setupActionEndpoints(ACTION);
  setupGetDataTestEndpoint("action", TEST);
  setupUpdateDataTestEndpoint("action", TEST);
  setupCreateDataTestEndpoint(
    "action",
    createMockActionTest({ id: CREATED_TEST_ID, action_id: ACTION_ID }),
  );
  setupListTestFixturesEndpoint([]);

  renderWithProviders(
    <>
      <Route
        path="/data-studio/actions/:actionId/tests/new"
        element={<ActionTestEditPage />}
      />
      <Route
        path="/data-studio/actions/:actionId/tests/:testId/edit"
        element={<ActionTestEditPage />}
      />
      <Route
        path="/data-studio/actions/:actionId/tests/:testId"
        element={<div>Test page</div>}
      />
    </>,
    { withRouter: true, withUndos: true, initialRoute },
  );
}

describe("ActionTestEditPage", () => {
  it("sets the values of the action's visible parameters", async () => {
    setup({
      initialRoute: Urls.dataTestEdit(
        Urls.dataStudioActionTest(ACTION_ID, TEST_ID),
      ),
    });

    const parameters = await screen.findByRole("region", {
      name: "Parameters",
    });
    expect(
      within(parameters).getByRole("switch", { name: "Order ID" }),
    ).toBeChecked();
    expect(within(parameters).getByLabelText("Value of Order ID")).toHaveValue(
      "1",
    );
    expect(
      within(parameters).getByRole("switch", { name: "Status" }),
    ).not.toBeChecked();
    expect(within(parameters).getByLabelText("Value of Status")).toBeDisabled();
    expect(
      within(parameters).queryByText("Updated by"),
    ).not.toBeInTheDocument();

    await userEvent.click(
      within(parameters).getByRole("switch", { name: "Status" }),
    );
    await userEvent.type(
      within(parameters).getByLabelText("Value of Status"),
      "refunded",
    );
    await userEvent.clear(
      within(parameters).getByLabelText("Value of Order ID"),
    );
    await userEvent.type(
      within(parameters).getByLabelText("Value of Order ID"),
      "7",
    );
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test page")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called(`path:/api/ee/action-test/${TEST_ID}`, {
        method: "PUT",
        body: {
          name: TEST.name,
          description: null,
          parameters: { order_id: 7, status: "refunded" },
          inputs: TEST.inputs,
          expectations: TEST.expectations,
        },
      }),
    ).toBe(true);
  });

  it("creates a test with the action's parameter values", async () => {
    setup({
      initialRoute: Urls.newDataTest(Urls.dataStudioActionTestList(ACTION_ID)),
    });

    await userEvent.type(
      await screen.findByTestId("data-test-name-input"),
      "Refund one",
    );
    await userEvent.type(screen.getByLabelText("Table"), "orders");
    const parameters = screen.getByRole("region", { name: "Parameters" });
    await userEvent.click(
      within(parameters).getByRole("switch", { name: "Order ID" }),
    );
    await userEvent.type(
      within(parameters).getByLabelText("Value of Order ID"),
      "7",
    );
    await userEvent.type(
      await screen.findByRole("textbox", { name: "Query of Output" }),
      "SELECT * FROM orders WHERE id <> 7 AND status = 'refunded'",
    );
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Test page")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/action-test", {
        method: "POST",
        body: {
          action_id: ACTION_ID,
          name: "Refund one",
          description: null,
          parameters: { order_id: 7 },
          inputs: [
            {
              table: { name: "orders" },
              format: "rows",
              columns: [{ name: "id", cast_type: "integer" }],
              rows: [],
            },
          ],
          expectations: [
            {
              type: "empty",
              name: "Output",
              sql: "SELECT * FROM orders WHERE id <> 7 AND status = 'refunded'",
            },
          ],
        },
      }),
    ).toBe(true);
  });

  it("offers only checks that query the tables, and no current time", async () => {
    setup({
      initialRoute: Urls.newDataTest(Urls.dataStudioActionTestList(ACTION_ID)),
    });

    const check = await screen.findByTestId("data-test-check");
    expect(within(check).queryByRole("radio")).not.toBeInTheDocument();
    expect(
      within(check).getByText("This query must return no rows"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("switch", { name: "Use a fixed current time" }),
    ).not.toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "Order ID" })).not.toBeChecked();
  });
});
