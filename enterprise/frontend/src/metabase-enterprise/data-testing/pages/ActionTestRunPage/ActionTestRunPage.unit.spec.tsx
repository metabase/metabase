import {
  setupActionEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGetDataTestEndpoint,
  setupGetDataTestRunEndpoint,
  setupGetDataTestRunEndpointWithError,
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
  createMockActionTest,
  createMockCollection,
  createMockDataTestRunDetail,
  createMockDatabase,
  createMockQueryAction,
} from "metabase-types/api/mocks";

import { ActionTestRunPage } from "./ActionTestRunPage";

const FAILED_RUN_ID = 8;

type SetupOpts = {
  runId?: number;
};

function setup({ runId = 7 }: SetupOpts = {}) {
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
  setupActionEndpoints(
    createMockQueryAction({ id: 1, name: "Refund order", database_id: 1 }),
  );
  setupGetDataTestEndpoint(
    "action",
    createMockActionTest({ id: 2, action_id: 1, name: "Refunds" }),
  );
  setupGetDataTestRunEndpoint(
    createMockDataTestRunDetail({
      id: 7,
      test_type: "action",
      test_id: 2,
      status: "failed",
      result: {
        status: "failed",
        tables: {},
        expectations: [
          {
            name: "no refunds",
            type: "empty",
            status: "failed",
            columns: [{ name: "refund_id", database_type: "integer" }],
            sample: [{ refund_id: 31 }],
            truncated: 0,
          },
        ],
      },
    }),
  );
  setupGetDataTestRunEndpointWithError(FAILED_RUN_ID, {
    status: 500,
    body: { message: "The run could not be loaded" },
  });

  renderWithProviders(
    <Route
      path="/data-studio/actions/:actionId/tests/:testId/runs/:runId"
      element={<ActionTestRunPage />}
    />,
    {
      withRouter: true,
      initialRoute: Urls.dataTestRun(
        Urls.dataStudioActionTest({ id: 1 }, 2),
        runId,
      ),
    },
  );
}

describe("ActionTestRunPage", () => {
  it("shows the stored result of a run of the action test", async () => {
    setup();

    const result = await screen.findByRole("region", { name: "Result" });
    const expectation = within(result).getByRole("group", {
      name: "no refunds",
    });
    expect(expectation).toHaveTextContent("Failed");
    expect(
      within(
        within(expectation).getByRole("row", { name: /Unexpected/ }),
      ).getByText("31"),
    ).toBeInTheDocument();
  });

  it("shows the error when the run can't be loaded", async () => {
    setup({ runId: FAILED_RUN_ID });

    expect(
      await screen.findByText("The run could not be loaded"),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("action-test-run")).not.toBeInTheDocument();
  });

  it("links back to the runs of the test and to the action", async () => {
    setup();

    const breadcrumbs = within(
      await screen.findByTestId("action-test-header"),
    ).getByTestId("data-studio-breadcrumbs");
    expect(
      await within(breadcrumbs).findByRole("link", { name: "Runs" }),
    ).toHaveAttribute(
      "href",
      "/data-studio/actions/1-refund-order/tests/2/runs",
    );
    const page = screen.getByTestId("data-test-run");
    expect(
      await within(page).findByRole("link", { name: "Refund order" }),
    ).toHaveAttribute("href", "/data-studio/actions/1-refund-order");
  });
});
