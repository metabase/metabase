import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupDeleteTestSuiteEndpoint,
  setupDeleteTestSuiteEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { createMockTestSuite } from "metabase-types/api/mocks";

import { SuiteMenu } from "./SuiteEditActions";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

const SUITE = createMockTestSuite({ id: 4, name: "Nightly smoke" });

function setup() {
  renderWithProviders(
    <>
      <Route
        path="/data-studio/test-suites/:suiteId"
        element={
          <>
            <SuiteMenu suite={SUITE} />
            <UndoListing />
          </>
        }
      />
      <Route path="/data-studio/test-suites" element={<div>Suite list</div>} />
    </>,
    { withRouter: true, initialRoute: Urls.dataStudioTestSuite(SUITE.id) },
  );
}

async function deleteSuite() {
  await userEvent.click(screen.getByRole("button", { name: "Suite options" }));
  await userEvent.click(
    await screen.findByRole("menuitem", { name: /Delete suite/ }),
  );
  expect(
    await screen.findByText("The tests in it aren't deleted."),
  ).toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "Delete" }));
}

describe("SuiteMenu", () => {
  beforeEach(() => {
    trackSimpleEvent.mockClear();
  });

  it("links to the suite's editor", async () => {
    setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Suite options" }),
    );

    expect(
      await screen.findByRole("menuitem", { name: /Edit suite/ }),
    ).toHaveAttribute("href", Urls.dataStudioTestSuiteEdit(SUITE.id));
  });

  it("deletes the suite after confirming and goes to the list", async () => {
    setup();
    setupDeleteTestSuiteEndpoint(SUITE.id);

    await deleteSuite();

    expect(await screen.findByText("Suite list")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(`path:/api/ee/test-suite/${SUITE.id}`, {
        method: "DELETE",
      }),
    ).toHaveLength(1);
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_deleted",
      target_id: SUITE.id,
      result: "success",
    });
  });

  it("says why the suite wasn't deleted", async () => {
    setup();
    setupDeleteTestSuiteEndpointError(SUITE.id, 403, {
      message: "You don't have permissions to do that.",
    });

    await deleteSuite();

    expect(
      await screen.findByText(
        "The suite wasn't deleted: You don't have permissions to do that.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText("Suite list")).not.toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_deleted",
      target_id: SUITE.id,
      result: "failure",
    });
  });
});
