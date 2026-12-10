import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateDataTestEndpoint,
  setupGetDataTestEndpoint,
  setupListTestFixturesEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, within } from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";

import { MeasureTestEditPage } from "../../pages/MeasureTestEditPage";
import { SegmentTestEditPage } from "../../pages/SegmentTestEditPage";
import {
  ITEM_ID,
  TABLE_ITEM_FIXTURES,
  type TableItemFixture,
  type TableItemLocation,
  getItemUrl,
  setupTableItemEndpoints,
} from "../TableItemTestPage/tests/setup";

const CREATED_TEST_ID = 3;

const EDIT_PAGES = {
  segment: SegmentTestEditPage,
  measure: MeasureTestEditPage,
};

function setup(fixture: TableItemFixture, location: TableItemLocation) {
  setupTableItemEndpoints(fixture);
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
    </>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute: Urls.newDataTest(Urls.dataTestList(itemUrl)),
    },
  );
  return { router, itemUrl };
}

describe.each(TABLE_ITEM_FIXTURES)("$kind test editor", (fixture) => {
  it.each<TableItemLocation>(["published-table", "data-model"])(
    "creates a test in the %s and opens it there",
    async (location) => {
      const { router, itemUrl } = setup(fixture, location);

      const header = await screen.findByTestId("data-test-editor-header");
      expect(
        await within(header).findByRole("link", { name: fixture.itemName }),
      ).toHaveAttribute("href", Urls.dataTestList(itemUrl));

      await userEvent.type(screen.getByLabelText("Name"), "Refunds");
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
            now: null,
          },
          matchPartialBody: true,
        }),
      ).toBe(true);
    },
  );
});
