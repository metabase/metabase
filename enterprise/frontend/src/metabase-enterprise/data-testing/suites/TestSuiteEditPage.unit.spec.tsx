import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateTestSuiteEndpoint,
  setupCreateTestSuiteEndpointError,
  setupGetTestSuiteEndpoint,
  setupUpdateTestSuiteEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TestSuite } from "metabase-types/api";
import {
  createMockTestSuite,
  createMockTestSuiteMember,
} from "metabase-types/api/mocks";

import { TestSuiteEditPage } from "./TestSuiteEditPage";
import {
  PAID_ORDERS_TEST,
  REFUNDS_TEST,
  setupSuiteTestCatalog,
} from "./test-utils";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

type SetupOpts = {
  suite?: TestSuite;
};

function setup({ suite }: SetupOpts = {}) {
  setupSuiteTestCatalog();
  if (suite != null) {
    setupGetTestSuiteEndpoint(suite);
  }
  renderWithProviders(
    <>
      <Route
        path="/data-studio/test-suites/new"
        element={
          <>
            <TestSuiteEditPage />
            <UndoListing />
          </>
        }
      />
      <Route
        path="/data-studio/test-suites/:suiteId/edit"
        element={
          <>
            <TestSuiteEditPage />
            <UndoListing />
          </>
        }
      />
      <Route
        path="/data-studio/test-suites/:suiteId"
        element={<div>Suite page</div>}
      />
    </>,
    {
      withRouter: true,
      initialRoute:
        suite == null
          ? Urls.newDataStudioTestSuite()
          : Urls.dataStudioTestSuiteEdit(suite.id),
    },
  );
}

const SUITE = createMockTestSuite({
  id: 3,
  name: "Nightly smoke",
  members: [
    createMockTestSuiteMember({
      test_entity_id: PAID_ORDERS_TEST.entity_id,
      test_id: PAID_ORDERS_TEST.id,
      name: PAID_ORDERS_TEST.name,
      position: 0,
    }),
    createMockTestSuiteMember({
      test_entity_id: REFUNDS_TEST.entity_id,
      test_id: REFUNDS_TEST.id,
      name: REFUNDS_TEST.name,
      position: 1,
    }),
  ],
});

async function addTests(testNames: string[]) {
  await userEvent.click(screen.getByRole("button", { name: /Add tests/ }));
  for (const testName of testNames) {
    await userEvent.click(
      await screen.findByRole("checkbox", { name: new RegExp(testName) }),
    );
  }
  await userEvent.click(
    screen.getByRole("button", {
      name:
        testNames.length === 1 ? "Add 1 test" : `Add ${testNames.length} tests`,
    }),
  );
}

describe("TestSuiteEditPage", () => {
  beforeEach(() => {
    trackSimpleEvent.mockClear();
  });

  it("creates a suite with the picked tests in order and opens it", async () => {
    setup();
    setupCreateTestSuiteEndpoint(createMockTestSuite({ id: 9 }), {
      name: "Nightly smoke",
      description: null,
      members: [
        { test_type: "transform", test_entity_id: REFUNDS_TEST.entity_id },
        { test_type: "transform", test_entity_id: PAID_ORDERS_TEST.entity_id },
      ],
    });

    const saveButton = await screen.findByRole("button", { name: "Save" });
    expect(saveButton).toBeDisabled();
    await userEvent.type(screen.getByLabelText("Name"), "Nightly smoke");
    await addTests([REFUNDS_TEST.name]);
    await addTests([PAID_ORDERS_TEST.name]);
    await userEvent.click(saveButton);

    expect(await screen.findByText("Suite page")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls("path:/api/ee/test-suite", {
        method: "POST",
      }),
    ).toHaveLength(1);
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_created",
      target_id: 9,
      result: "success",
    });
  });

  it("names how many tests the picker will add", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: /Add tests/ }),
    );
    await userEvent.click(
      await screen.findByRole("checkbox", {
        name: new RegExp(PAID_ORDERS_TEST.name),
      }),
    );
    expect(
      screen.getByRole("button", { name: "Add 1 test" }),
    ).toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("checkbox", { name: new RegExp(REFUNDS_TEST.name) }),
    );
    expect(
      screen.getByRole("button", { name: "Add 2 tests" }),
    ).toBeInTheDocument();
  });

  it("saves an edited suite without the removed test", async () => {
    setup({ suite: SUITE });
    setupUpdateTestSuiteEndpoint(SUITE, {
      name: SUITE.name,
      members: [
        { test_type: "transform", test_entity_id: REFUNDS_TEST.entity_id },
      ],
    });

    expect(await screen.findByLabelText("Name")).toHaveValue(SUITE.name);
    await userEvent.click(screen.getAllByRole("button", { name: "Remove" })[0]);
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Suite page")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(`path:/api/ee/test-suite/${SUITE.id}`, {
        method: "PUT",
      }),
    ).toHaveLength(1);
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_updated",
      target_id: SUITE.id,
      result: "success",
    });
  });

  it("says why the suite wasn't saved and stays on the editor", async () => {
    setup();
    setupCreateTestSuiteEndpointError(400, {
      message: "A suite needs at least one test.",
    });

    await userEvent.type(await screen.findByLabelText("Name"), "Empty");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(
      await screen.findByText(
        "The suite wasn't saved: A suite needs at least one test.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText("Suite page")).not.toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_created",
      target_id: null,
      result: "failure",
    });
  });
});
