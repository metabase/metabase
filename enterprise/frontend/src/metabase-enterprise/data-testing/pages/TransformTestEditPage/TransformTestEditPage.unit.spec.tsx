import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupCreateDataTestEndpoint,
  setupCreateDataTestEndpointError,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupGetDataTestEndpointError,
  setupGetTransformEndpoint,
  setupListTestFixturesEndpoint,
  setupListTestFixturesEndpointError,
  setupUpdateDataTestEndpoint,
  setupUpdateDataTestEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import * as Analytics from "metabase/analytics";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { QueryTransformSource, TransformTest } from "metabase-types/api";
import {
  createMockCollection,
  createMockDataTestEqualsExpectation,
  createMockDataTestRowsData,
  createMockDatabase,
  createMockTestFixture,
  createMockTransform,
  createMockTransformTest,
} from "metabase-types/api/mocks";

import { TransformTestEditPage } from "./TransformTestEditPage";

const trackSimpleEvent = jest.mocked(Analytics.trackSimpleEvent);

const TRANSFORM_ID = 1;
const TEST_ID = 2;
const TEST_PATH = `path:/api/ee/transform-test/${TEST_ID}`;

const QUERY_SOURCE: QueryTransformSource = {
  type: "query",
  query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
};

const EXISTING_TEST = createMockTransformTest({
  id: TEST_ID,
  transform_id: TRANSFORM_ID,
  name: "Refunds are excluded",
  description: "Only paid orders count",
  now: "2026-01-15T10:30:00Z",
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
    createMockDataTestEqualsExpectation({
      name: "Output",
      columns: [{ name: "id", cast_type: "integer" }],
      rows: [{ id: 1 }],
    }),
  ],
});

type SetupOpts = {
  existingTest?: TransformTest;
  initialRoute: string;
  canWrite?: boolean;
  createdTest?: TransformTest;
  createError?: string;
  updatedTest?: TransformTest;
  updateError?: string;
  testStatus?: number;
  hasFixturesError?: boolean;
  refetchedTest?: Promise<TransformTest>;
};

function setup({
  initialRoute,
  canWrite = true,
  createdTest = createMockTransformTest({
    id: 3,
    transform_id: TRANSFORM_ID,
  }),
  createError,
  existingTest = EXISTING_TEST,
  updatedTest = existingTest,
  updateError,
  testStatus,
  hasFixturesError = false,
  refetchedTest,
}: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupDatabasesEndpoints([
    createMockDatabase({
      id: 1,
      transforms_permissions: canWrite ? "write" : "none",
    }),
  ]);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  setupGetTransformEndpoint(
    createMockTransform({
      id: TRANSFORM_ID,
      name: "Customer revenue",
      source: QUERY_SOURCE,
    }),
  );
  if (testStatus !== undefined) {
    setupGetDataTestEndpointError("transform", TEST_ID, {
      status: testStatus,
      body: { message: "Test unavailable" },
    });
  } else if (refetchedTest !== undefined) {
    setupGetDataTestEndpoint("transform", existingTest, { repeat: 1 });
    fetchMock.get(TEST_PATH, () => refetchedTest);
  } else {
    setupGetDataTestEndpoint("transform", existingTest);
  }
  if (updateError !== undefined) {
    setupUpdateDataTestEndpointError("transform", TEST_ID, {
      status: 400,
      body: { message: updateError },
    });
  } else {
    setupUpdateDataTestEndpoint("transform", updatedTest);
  }
  if (hasFixturesError) {
    setupListTestFixturesEndpointError(500);
  } else {
    setupListTestFixturesEndpoint([
      createMockTestFixture({ entity_id: "fixture-orders", name: "Orders" }),
    ]);
  }
  if (createError !== undefined) {
    setupCreateDataTestEndpointError("transform", {
      status: 400,
      body: { message: createError },
    });
  } else {
    setupCreateDataTestEndpoint("transform", createdTest);
  }

  const storeInitialState = createMockState({
    settings: mockSettings({ "system-timezone": "UTC" }),
  });

  return renderWithProviders(
    <>
      <Route
        path="/data-studio/transforms/:transformId/tests/new"
        element={<TransformTestEditPage />}
      />
      <Route
        path="/data-studio/transforms/:transformId/tests/:testId/edit"
        element={<TransformTestEditPage />}
      />
      <Route
        path="/data-studio/transforms/:transformId/tests/:testId"
        element={<div>Test page</div>}
      />
      <Route
        path="/data-studio/transforms/:transformId/tests"
        element={<div>Test list</div>}
      />
    </>,
    { withRouter: true, withUndos: true, initialRoute, storeInitialState },
  );
}

const NEW_TEST_URL = Urls.newDataTest(Urls.transformTestList(TRANSFORM_ID));
const EDIT_TEST_URL = Urls.dataTestEdit(
  Urls.transformTest(TRANSFORM_ID, TEST_ID),
);

const SAVED_TEST = { ...EXISTING_TEST, name: "Refunds are dropped" };

function getSaveButton() {
  return screen.getByRole("button", { name: "Save" });
}

async function saveNewName() {
  const nameInput = await screen.findByRole("textbox", { name: "Test name" });
  await userEvent.clear(nameInput);
  await userEvent.type(nameInput, SAVED_TEST.name);
  await userEvent.click(getSaveButton());
  expect(await screen.findByText("Test page")).toBeInTheDocument();
  await waitFor(() =>
    expect(
      fetchMock.callHistory.calls(TEST_PATH, { method: "GET" }),
    ).toHaveLength(2),
  );
}

describe("TransformTestEditPage", () => {
  afterEach(() => {
    trackSimpleEvent.mockClear();
  });

  it("creates a test from inline rows and opens it", async () => {
    setup({ initialRoute: NEW_TEST_URL });

    const header = await screen.findByTestId("data-test-editor-header");
    expect(within(header).getAllByText("New test")).not.toHaveLength(0);
    expect(getSaveButton()).toBeDisabled();

    await userEvent.type(
      screen.getByTestId("data-test-name-input"),
      "Paid orders only",
    );
    await userEvent.type(screen.getByLabelText("Table"), "orders");
    const input = screen.getByTestId("data-test-input");
    await userEvent.click(
      within(input).getByRole("button", { name: /Add row/ }),
    );
    await userEvent.type(within(input).getByLabelText("Row 1, id"), "1");

    const check = screen.getByTestId("data-test-check");
    await userEvent.click(
      within(check).getByRole("button", { name: /Add row/ }),
    );
    await userEvent.type(within(check).getByLabelText("Row 1, id"), "1");

    await userEvent.click(getSaveButton());

    expect(await screen.findByText("Test page")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/transform-test", {
        method: "POST",
        body: {
          transform_id: TRANSFORM_ID,
          name: "Paid orders only",
          description: null,
          now: null,
          inputs: [
            {
              table: { name: "orders" },
              format: "rows",
              columns: [{ name: "id", cast_type: "integer" }],
              rows: [{ id: 1 }],
            },
          ],
          expectations: [
            {
              type: "equals",
              name: "Check 1",
              format: "rows",
              columns: [{ name: "id", cast_type: "integer" }],
              rows: [{ id: 1 }],
            },
          ],
        },
      }),
    ).toBe(true);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_created",
      target_id: 3,
      result: "success",
      event_detail: "transform",
    });
  });

  it("creates a test from an SQL input and an 'equals a query' check", async () => {
    setup({ initialRoute: NEW_TEST_URL });

    await userEvent.type(
      await screen.findByTestId("data-test-name-input"),
      "From SQL",
    );
    await userEvent.type(screen.getByLabelText("Table"), "orders");
    await chooseFromMenu("Options of orders", /SQL query/);
    await userEvent.type(
      await screen.findByRole("textbox", { name: "Query of orders" }),
      "SELECT 1 AS id",
    );
    await chooseFromMenu(
      "Options of Check 1",
      /Must hold exactly the rows of a query/,
    );
    await userEvent.type(
      await screen.findByRole("textbox", { name: "Query of Check 1" }),
      "SELECT 2 AS id",
    );
    await userEvent.click(getSaveButton());

    expect(await screen.findByText("Test page")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/transform-test", {
        method: "POST",
        body: {
          transform_id: TRANSFORM_ID,
          name: "From SQL",
          description: null,
          now: null,
          inputs: [
            { table: { name: "orders" }, format: "sql", sql: "SELECT 1 AS id" },
          ],
          expectations: [
            {
              type: "equals",
              name: "Check 1",
              format: "sql",
              sql: "SELECT 2 AS id",
            },
          ],
        },
      }),
    ).toBe(true);
  });

  it("adds a check of the kind picked from the menu and removes it from its menu", async () => {
    setup({ initialRoute: NEW_TEST_URL });

    await userEvent.click(
      await screen.findByRole("button", { name: /Add check/ }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", {
        name: /This query must return no rows/,
      }),
    );

    const checks = screen.getAllByTestId("data-test-check");
    expect(checks).toHaveLength(2);
    const newCheck = checks[1];
    expect(
      within(newCheck).getByRole("textbox", { name: "Query of Check 2" }),
    ).toBeInTheDocument();
    expect(
      within(newCheck).getByText("This query must return no rows"),
    ).toBeInTheDocument();

    await userEvent.click(
      within(newCheck).getByRole("button", { name: "Options of Check 2" }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Remove check/ }),
    );

    expect(screen.getAllByTestId("data-test-check")).toHaveLength(1);
    expect(screen.queryByText("Check 2")).not.toBeInTheDocument();
  });

  it("explains why a test can't be saved yet", async () => {
    setup({ initialRoute: NEW_TEST_URL });

    await userEvent.type(
      await screen.findByTestId("data-test-name-input"),
      "Paid",
    );
    await userEvent.hover(getSaveButton());

    expect(
      await screen.findByText("Every input needs a table name."),
    ).toBeInTheDocument();
    expect(getSaveButton()).toBeDisabled();
  });

  it("feeds an input from a test fixture", async () => {
    setup({ initialRoute: NEW_TEST_URL });

    await userEvent.type(
      await screen.findByTestId("data-test-name-input"),
      "Paid",
    );
    await userEvent.type(screen.getByLabelText("Table"), "orders");
    await chooseFromMenu("Options of orders", /Test fixture/);
    await userEvent.click(screen.getByLabelText("Test fixture of orders"));
    await userEvent.click(
      await screen.findByRole("option", { name: "Orders" }),
    );
    await userEvent.click(getSaveButton());

    expect(await screen.findByText("Test page")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/transform-test", {
        method: "POST",
        body: {
          inputs: [
            {
              table: { name: "orders" },
              format: "fixture",
              fixture_id: "fixture-orders",
            },
          ],
        },
        matchPartialBody: true,
      }),
    ).toBe(true);
  });

  it("shows why the server refused a test and keeps the draft", async () => {
    setup({
      initialRoute: NEW_TEST_URL,
      createError: "Table orders doesn't exist",
    });

    await userEvent.type(
      await screen.findByTestId("data-test-name-input"),
      "Paid",
    );
    await userEvent.type(screen.getByLabelText("Table"), "orders");
    await userEvent.click(getSaveButton());

    expect(
      await screen.findByText("The test wasn't saved"),
    ).toBeInTheDocument();
    expect(screen.getByText("Table orders doesn't exist")).toBeInTheDocument();
    expect(screen.getByTestId("data-test-name-input")).toHaveValue("Paid");
    expect(trackSimpleEvent).toHaveBeenCalledWith(
      expect.objectContaining({
        event: "data_test_created",
        result: "failure",
      }),
    );
  });

  it("goes back to the test list when creating is cancelled", async () => {
    setup({ initialRoute: NEW_TEST_URL });

    await userEvent.click(
      await screen.findByRole("button", { name: "Cancel" }),
    );

    expect(await screen.findByText("Test list")).toBeInTheDocument();
  });

  it("edits a test and keeps the fields that weren't changed", async () => {
    setup({ initialRoute: EDIT_TEST_URL });

    const nameInput = await screen.findByTestId("data-test-name-input");
    expect(nameInput).toHaveValue("Refunds are excluded");
    expect(screen.getByRole("textbox", { name: "Description" })).toHaveValue(
      "Only paid orders count",
    );
    expect(screen.getByLabelText("Table")).toHaveValue("public.orders");
    expect(
      screen.getByRole("button", { name: "Current time" }),
    ).toHaveTextContent("Jan 15, 2026, 10:30:00");
    expect(screen.getByText("UTC")).toBeInTheDocument();

    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Refunds are dropped");
    await userEvent.click(getSaveButton());

    expect(await screen.findByText("Test page")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called(`path:/api/ee/transform-test/${TEST_ID}`, {
        method: "PUT",
        body: {
          name: "Refunds are dropped",
          description: "Only paid orders count",
          now: "2026-01-15T10:30:00Z",
          inputs: EXISTING_TEST.inputs,
          expectations: EXISTING_TEST.expectations,
        },
      }),
    ).toBe(true);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_updated",
      target_id: TEST_ID,
      result: "success",
      event_detail: "transform",
    });
  });

  it("shows why the server refused an edit and keeps the draft", async () => {
    setup({ initialRoute: EDIT_TEST_URL, updateError: "Name is taken" });

    const nameInput = await screen.findByTestId("data-test-name-input");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Refunds are dropped");
    await userEvent.click(getSaveButton());

    expect(await screen.findByText("Name is taken")).toBeInTheDocument();
    expect(screen.getByTestId("data-test-name-input")).toHaveValue(
      "Refunds are dropped",
    );
    expect(screen.queryByText("Test page")).not.toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledWith(
      expect.objectContaining({
        event: "data_test_updated",
        result: "failure",
      }),
    );
  });

  it("shows the error when the test can't be loaded", async () => {
    setup({ initialRoute: EDIT_TEST_URL, testStatus: 500 });

    expect(await screen.findByText("Test unavailable")).toBeInTheDocument();
    expect(
      screen.queryByTestId("data-test-name-input"),
    ).not.toBeInTheDocument();
  });

  it("says when a test fixture of the test no longer exists", async () => {
    setup({
      initialRoute: EDIT_TEST_URL,
      existingTest: {
        ...EXISTING_TEST,
        inputs: [
          {
            table: { schema: "public", name: "orders" },
            format: "fixture",
            fixture_id: "fixture-deleted",
          },
        ],
      },
    });

    expect(
      await screen.findByText(
        "This test fixture doesn't exist or you can't see it.",
      ),
    ).toBeInTheDocument();
  });

  it("says when the test fixtures can't be loaded", async () => {
    setup({ initialRoute: NEW_TEST_URL, hasFixturesError: true });

    await userEvent.type(await screen.findByLabelText("Table"), "orders");
    await chooseFromMenu("Options of orders", /Test fixture/);

    expect(
      await screen.findByText("Couldn't load the test fixtures"),
    ).toBeInTheDocument();
  });

  it("clears the fixed current time of a test", async () => {
    setup({ initialRoute: EDIT_TEST_URL });

    await userEvent.click(
      await screen.findByRole("button", { name: "Clear fixed time" }),
    );
    expect(
      screen.getByRole("button", { name: "Current time" }),
    ).toHaveTextContent("When the test runs");
    await userEvent.click(getSaveButton());

    await waitFor(() =>
      expect(
        fetchMock.callHistory.called(`path:/api/ee/transform-test/${TEST_ID}`, {
          method: "PUT",
          body: { now: null },
          matchPartialBody: true,
        }),
      ).toBe(true),
    );
  });

  it("re-opens the editor with the saved test while the refetch after a save is in flight", async () => {
    let releaseRefetch: (test: TransformTest) => void = () => undefined;
    const refetchedTest = new Promise<TransformTest>((resolve) => {
      releaseRefetch = resolve;
    });
    const { router } = setup({
      initialRoute: EDIT_TEST_URL,
      updatedTest: SAVED_TEST,
      refetchedTest,
    });

    await saveNewName();
    await act(async () => {
      await router?.navigate(EDIT_TEST_URL);
    });
    await waitFor(() =>
      expect(screen.queryByText("Test page")).not.toBeInTheDocument(),
    );
    await act(async () => {
      releaseRefetch(SAVED_TEST);
    });

    await waitFor(() =>
      expect(screen.getByTestId("data-test-name-input")).toHaveValue(
        SAVED_TEST.name,
      ),
    );
  });

  it("re-opens the editor with the saved test once the refetch after a save is done", async () => {
    const { router } = setup({
      initialRoute: EDIT_TEST_URL,
      updatedTest: SAVED_TEST,
      refetchedTest: Promise.resolve(SAVED_TEST),
    });

    await saveNewName();
    await act(async () => {
      await router?.navigate(EDIT_TEST_URL);
    });

    expect(await screen.findByTestId("data-test-name-input")).toHaveValue(
      SAVED_TEST.name,
    );
  });

  it("refuses to edit tests of a transform the user can't edit", async () => {
    setup({ initialRoute: NEW_TEST_URL, canWrite: false });

    expect(
      await screen.findByText("You can't edit tests here."),
    ).toBeInTheDocument();
    expect(
      screen.queryByTestId("data-test-name-input"),
    ).not.toBeInTheDocument();
  });
});

async function chooseFromMenu(buttonName: string, itemName: string | RegExp) {
  await userEvent.click(screen.getByRole("button", { name: buttonName }));
  await userEvent.click(
    await screen.findByRole("menuitem", { name: itemName }),
  );
}
