import userEvent from "@testing-library/user-event";

import { screen, waitFor } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import {
  PUBLISHED_ORDERS_URL,
  setupMeasurePages,
} from "metabase/data-studio/measures/tests/setup";
import { CanAccessDataStudio } from "metabase/data-studio/route-guards";
import { Route } from "metabase/router";

import { getDataStudioTableRoutes } from "../routes";

describe("measure creation of a published table for a data analyst", () => {
  afterEach(async () => {
    await waitForRequestsToSettle();
  });

  it("opens the creation page from the New measure link", async () => {
    const { getPathname } = setupMeasurePages({
      isAdmin: false,
      isAnalyst: true,
      isPublished: true,
      initialRoute: `${PUBLISHED_ORDERS_URL}/measures`,
      routes: (
        <Route element={<CanAccessDataStudio />}>
          <Route path="data-studio/library">{getDataStudioTableRoutes()}</Route>
        </Route>
      ),
    });

    await userEvent.click(
      await screen.findByRole("link", { name: /New measure/ }),
    );
    await waitFor(() =>
      expect(getPathname()).toBe(`${PUBLISHED_ORDERS_URL}/measures/new`),
    );
  });
});
