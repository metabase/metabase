import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateDataTestEndpoint,
  setupGetDataTestEndpoint,
  setupListTestFixturesEndpoint,
  setupUpdateDataTestEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { DataTestColumn } from "metabase-types/api";
import {
  createMockDataTestEmptyExpectation,
  createMockDataTestRowsData,
} from "metabase-types/api/mocks";

import { MeasureTestEditPage } from "../../pages/MeasureTestEditPage";
import { SegmentTestEditPage } from "../../pages/SegmentTestEditPage";
import type { TableItemKind } from "../../table-items";
import {
  ITEM_ID,
  TABLE_ITEM_FIXTURES,
  TEST_ID,
  type TableItemFixture,
  type TableItemLocation,
  getItemUrl,
  setupTableItemEndpoints,
} from "../TableItemTestPage/tests/setup";

const CREATED_TEST_ID = 3;

const DEFAULT_CHECK_COLUMNS: Record<TableItemKind, DataTestColumn[]> = {
  segment: [{ name: "id", cast_type: "integer" }],
  measure: [{ name: "result", cast_type: "numeric" }],
};

function getExistingTest(fixture: TableItemFixture) {
  return {
    ...fixture.createTest({
      id: TEST_ID,
      name: "Refunds are excluded",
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
          name: "No refunds",
          sql: "SELECT * FROM {{output}} WHERE status = 'refunded'",
        }),
      ],
    }),
    description: "Only paid orders count",
    now: "2026-01-15T10:30:00Z",
  };
}

const EDIT_PAGES = {
  segment: SegmentTestEditPage,
  measure: MeasureTestEditPage,
};

type SetupOpts = {
  fixture: TableItemFixture;
  location: TableItemLocation;
  initialRoute?: string;
};

function setup({ fixture, location, initialRoute }: SetupOpts) {
  setupTableItemEndpoints(fixture);
  const existingTest = getExistingTest(fixture);
  setupGetDataTestEndpoint(fixture.kind, existingTest);
  setupUpdateDataTestEndpoint(fixture.kind, existingTest);
  setupListTestFixturesEndpoint([]);
  setupCreateDataTestEndpoint(
    fixture.kind,
    fixture.createTest({ id: CREATED_TEST_ID }),
  );
  setupGetDataTestEndpoint(
    fixture.kind,
    fixture.createTest({ id: CREATED_TEST_ID }),
  );
  const Page = EDIT_PAGES[fixture.kind];
  const itemPath = `${fixture.itemsPath}/:${fixture.itemIdParam}/tests`;
  const itemUrl = getItemUrl(fixture, location);

  const { router } = renderWithProviders(
    <>
      <Route
        path={`/data-studio/library/tables/:tableId/${itemPath}/new`}
        element={<Page />}
      />
      <Route
        path={`/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/${itemPath}/new`}
        element={<Page />}
      />
      <Route
        path={`/data-studio/library/tables/:tableId/${itemPath}/:testId/edit`}
        element={<Page />}
      />
      <Route
        path={`/data-studio/data/database/:databaseId/schema/:schemaId/table/:tableId/${itemPath}/:testId/edit`}
        element={<Page />}
      />
    </>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute:
        initialRoute ?? Urls.newDataTest(Urls.dataTestList(itemUrl)),
    },
  );
  return { router, itemUrl };
}

describe.each(TABLE_ITEM_FIXTURES)("$kind test editor", (fixture) => {
  it.each<TableItemLocation>(["published-table", "data-model"])(
    "creates a test in the %s and opens it there",
    async (location) => {
      const { router, itemUrl } = setup({ fixture, location });

      const header = await screen.findByTestId("data-test-editor-header");
      expect(
        await within(header).findByRole("link", { name: fixture.itemName }),
      ).toHaveAttribute("href", Urls.dataTestList(itemUrl));

      await userEvent.type(
        screen.getByTestId("data-test-name-input"),
        "Refunds",
      );
      await userEvent.type(screen.getByLabelText("Table"), "orders");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await screen.findByText("Test created");
      expect(router?.location.pathname).toBe(
        Urls.dataTest(itemUrl, CREATED_TEST_ID),
      );
      expect(
        fetchMock.callHistory.called(`path:/api/ee/${fixture.kind}-test`, {
          method: "POST",
          body: {
            [`${fixture.kind}_id`]: ITEM_ID,
            name: "Refunds",
            description: null,
            now: null,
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
                type: "equals",
                name: "Check 1",
                format: "rows",
                columns: DEFAULT_CHECK_COLUMNS[fixture.kind],
                rows: [],
              },
            ],
          },
        }),
      ).toBe(true);
    },
  );

  it("edits a test and keeps the fields that weren't changed", async () => {
    const itemUrl = getItemUrl(fixture, "published-table");
    const existingTest = getExistingTest(fixture);
    const { router } = setup({
      fixture,
      location: "published-table",
      initialRoute: Urls.dataTestEdit(Urls.dataTest(itemUrl, TEST_ID)),
    });

    const nameInput = await screen.findByTestId("data-test-name-input");
    expect(nameInput).toHaveValue("Refunds are excluded");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Refunds are dropped");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    await waitFor(() =>
      expect(router?.location.pathname).toBe(Urls.dataTest(itemUrl, TEST_ID)),
    );
    expect(
      fetchMock.callHistory.called(
        `path:/api/ee/${fixture.kind}-test/${TEST_ID}`,
        {
          method: "PUT",
          body: {
            name: "Refunds are dropped",
            description: "Only paid orders count",
            now: "2026-01-15T10:30:00Z",
            inputs: existingTest.inputs,
            expectations: existingTest.expectations,
          },
        },
      ),
    ).toBe(true);
  });
});
