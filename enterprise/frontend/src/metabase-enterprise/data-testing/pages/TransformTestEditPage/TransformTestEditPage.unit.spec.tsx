import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupCreateDataTestEndpoint,
  setupCreateDataTestEndpointError,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupGetTransformEndpoint,
  setupListTestFixturesEndpoint,
  setupUpdateDataTestEndpoint,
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

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

const TRANSFORM_ID = 1;
const TEST_ID = 2;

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
  initialRoute: string;
  canWrite?: boolean;
  createdTest?: TransformTest;
  createError?: string;
};

function setup({
  initialRoute,
  canWrite = true,
  createdTest = createMockTransformTest({
    id: 3,
    transform_id: TRANSFORM_ID,
  }),
  createError,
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
  setupGetDataTestEndpoint("transform", EXISTING_TEST);
  setupUpdateDataTestEndpoint("transform", EXISTING_TEST);
  setupListTestFixturesEndpoint([
    createMockTestFixture({ entity_id: "fixture-orders", name: "Orders" }),
  ]);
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

  renderWithProviders(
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

function getSaveButton() {
  return screen.getByRole("button", { name: "Save" });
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

    await userEvent.type(screen.getByLabelText("Name"), "Paid orders only");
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
              name: "Output",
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

  it("explains why a test can't be saved yet", async () => {
    setup({ initialRoute: NEW_TEST_URL });

    await userEvent.type(await screen.findByLabelText("Name"), "Paid");
    await userEvent.hover(getSaveButton());

    expect(
      await screen.findByText("Every input needs a table name."),
    ).toBeInTheDocument();
    expect(getSaveButton()).toBeDisabled();
  });

  it("feeds an input from a test fixture", async () => {
    setup({ initialRoute: NEW_TEST_URL });

    await userEvent.type(await screen.findByLabelText("Name"), "Paid");
    await userEvent.type(screen.getByLabelText("Table"), "orders");
    await userEvent.click(screen.getByRole("radio", { name: "Test fixture" }));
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

    await userEvent.type(await screen.findByLabelText("Name"), "Paid");
    await userEvent.type(screen.getByLabelText("Table"), "orders");
    await userEvent.click(getSaveButton());

    expect(
      await screen.findByText("The test wasn't saved"),
    ).toBeInTheDocument();
    expect(screen.getByText("Table orders doesn't exist")).toBeInTheDocument();
    expect(screen.getByLabelText("Name")).toHaveValue("Paid");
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

    const nameInput = await screen.findByLabelText("Name");
    expect(nameInput).toHaveValue("Refunds are excluded");
    expect(screen.getByLabelText("Description")).toHaveValue(
      "Only paid orders count",
    );
    expect(screen.getByLabelText("Schema")).toHaveValue("public");
    expect(screen.getByText("In the UTC time zone.")).toBeInTheDocument();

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
  });

  it("clears the fixed current time of a test", async () => {
    setup({ initialRoute: EDIT_TEST_URL });

    await userEvent.click(
      await screen.findByRole("switch", { name: "Use a fixed current time" }),
    );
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

  it("refuses to edit tests of a transform the user can't edit", async () => {
    setup({ initialRoute: NEW_TEST_URL, canWrite: false });

    expect(
      await screen.findByText("You don't have permission to edit tests here."),
    ).toBeInTheDocument();
    expect(screen.queryByLabelText("Name")).not.toBeInTheDocument();
  });
});
