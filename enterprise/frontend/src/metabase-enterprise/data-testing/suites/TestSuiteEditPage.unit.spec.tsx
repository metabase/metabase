import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCreateTestSuiteEndpoint,
  setupCreateTestSuiteEndpointError,
  setupGetTestSuiteEndpoint,
  setupUpdateTestSuiteEndpoint,
  setupUpdateTestSuiteEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { UndoListing } from "metabase/common/components/UndoListing";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TestSuite } from "metabase-types/api";
import {
  createMockTestSuite,
  createMockTestSuiteMember,
  createMockUnavailableTestSuiteMember,
} from "metabase-types/api/mocks";

import { TestSuiteEditPage } from "./TestSuiteEditPage";
import {
  PAID_ORDERS_TEST,
  REFUNDS_TEST,
  setupSuiteTestCatalog,
} from "./test-utils";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

type SetupOpts = {
  suite?: TestSuite;
};

function setup({ suite }: SetupOpts = {}) {
  setupSuiteTestCatalog();
  if (suite !== undefined) {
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
        suite === undefined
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
      test_entity_id: PAID_ORDERS_TEST.test_entity_id,
      test_id: PAID_ORDERS_TEST.test_id,
      name: PAID_ORDERS_TEST.name,
      position: 0,
    }),
    createMockTestSuiteMember({
      test_entity_id: REFUNDS_TEST.test_entity_id,
      test_id: REFUNDS_TEST.test_id,
      name: REFUNDS_TEST.name,
      position: 1,
    }),
  ],
});

async function addTests(testNames: string[]) {
  for (const testName of testNames) {
    await userEvent.click(
      await screen.findByRole("checkbox", { name: new RegExp(testName) }),
    );
  }
}

describe("TestSuiteEditPage", () => {
  beforeEach(() => {
    jest.mocked(trackSimpleEvent).mockClear();
  });

  it("creates a suite with the picked tests in order and opens it", async () => {
    setup();
    setupCreateTestSuiteEndpoint(createMockTestSuite({ id: 9 }), {
      name: "Nightly smoke",
      description: null,
      members: [
        { test_type: "transform", test_entity_id: REFUNDS_TEST.test_entity_id },
        {
          test_type: "transform",
          test_entity_id: PAID_ORDERS_TEST.test_entity_id,
        },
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

  it("keeps the run order visible while filtering and clearing the catalog", async () => {
    setup();
    await addTests([PAID_ORDERS_TEST.name]);
    expect(screen.getByText("Run order (1 test)")).toBeInTheDocument();
    const search = screen.getByLabelText("Search tests");
    await userEvent.type(search, "refunds");
    expect(screen.getAllByRole("checkbox")).toHaveLength(1);
    expect(screen.getByText(PAID_ORDERS_TEST.name)).toBeInTheDocument();
    await userEvent.keyboard("{Escape}");
    expect(search).toHaveValue("");
    expect(
      screen.getByRole("checkbox", { name: /Keeps only paid orders/ }),
    ).toBeChecked();
  });

  it("saves an edited suite without the removed test", async () => {
    setup({ suite: SUITE });
    setupUpdateTestSuiteEndpoint(SUITE, {
      name: SUITE.name,
      description: null,
      members: [
        { test_type: "transform", test_entity_id: REFUNDS_TEST.test_entity_id },
      ],
    });

    expect(await screen.findByLabelText("Name")).toHaveValue(SUITE.name);
    await userEvent.click(screen.getAllByRole("button", { name: "Remove" })[0]);
    await userEvent.keyboard("{Control>}s{/Control}");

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
      message: `There is no transform test "${REFUNDS_TEST.test_entity_id}" that you can read.`,
    });

    await userEvent.type(await screen.findByLabelText("Name"), "Nightly");
    await addTests([REFUNDS_TEST.name]);
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(
      await screen.findByText(
        `The suite wasn't saved: There is no transform test "${REFUNDS_TEST.test_entity_id}" that you can read.`,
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

  it("saves an edited description", async () => {
    setup({ suite: SUITE });
    setupUpdateTestSuiteEndpoint(SUITE, {
      name: SUITE.name,
      description: "Runs every night",
      members: [
        {
          test_type: "transform",
          test_entity_id: PAID_ORDERS_TEST.test_entity_id,
        },
        { test_type: "transform", test_entity_id: REFUNDS_TEST.test_entity_id },
      ],
    });

    await userEvent.type(
      await screen.findByLabelText("Description"),
      "Runs every night",
    );
    await userEvent.keyboard("{Meta>}s{/Meta}");

    expect(await screen.findByText("Suite page")).toBeInTheDocument();
  });

  it("can uncheck a member in the catalog and add it back once", async () => {
    setup({ suite: SUITE });
    const checkbox = await screen.findByRole("checkbox", {
      name: /Keeps only paid orders/,
    });
    expect(checkbox).toBeChecked();
    await userEvent.click(checkbox);
    expect(checkbox).not.toBeChecked();
    expect(screen.getAllByRole("button", { name: "Remove" })).toHaveLength(1);
    await userEvent.click(checkbox);
    expect(screen.getAllByRole("button", { name: "Remove" })).toHaveLength(2);
  });

  it("names a member whose test is gone apart from one the reader can't see", async () => {
    setup({
      suite: {
        ...SUITE,
        members: [
          createMockUnavailableTestSuiteMember({
            test_entity_id: "deleted-test",
            status: "missing",
            position: 0,
          }),
          createMockUnavailableTestSuiteMember({
            test_entity_id: "hidden-test",
            status: "unreadable",
            position: 1,
          }),
        ],
      },
    });

    expect(await screen.findByText("Missing test")).toBeInTheDocument();
    expect(screen.getByText("A test you can't see")).toBeInTheDocument();
  });

  it("tracks a failed update", async () => {
    setup({ suite: SUITE });
    setupUpdateTestSuiteEndpointError(SUITE.id, 500, {});

    const name = await screen.findByLabelText("Name");
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    await userEvent.type(name, " updated");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));

    expect(
      await screen.findByText("The suite wasn't saved. Try again."),
    ).toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_updated",
      target_id: SUITE.id,
      result: "failure",
    });
  });

  it("removes a test with the keyboard", async () => {
    setup({ suite: SUITE });

    await screen.findByLabelText("Name");
    screen.getAllByRole("button", { name: "Remove" })[0].focus();
    await userEvent.keyboard("{Enter}");

    expect(screen.getAllByRole("button", { name: "Remove" })).toHaveLength(1);
    expect(
      screen.getByRole("checkbox", { name: /Keeps only paid orders/ }),
    ).not.toBeChecked();
  });

  it("removes a test with the space key", async () => {
    setup({ suite: SUITE });

    await screen.findByLabelText("Name");
    screen.getAllByRole("button", { name: "Remove" })[0].focus();
    await userEvent.keyboard(" ");

    expect(screen.getAllByRole("button", { name: "Remove" })).toHaveLength(1);
  });

  it("lets other keys reach app shortcuts while Remove has focus", async () => {
    const handleKeyDown = jest.fn((event: KeyboardEvent) => event.key);
    window.addEventListener("keydown", handleKeyDown);
    setup({ suite: SUITE });

    await screen.findByLabelText("Name");
    screen.getAllByRole("button", { name: "Remove" })[0].focus();
    await userEvent.keyboard("{Meta>}k{/Meta}");
    window.removeEventListener("keydown", handleKeyDown);

    expect(handleKeyDown.mock.results.map(({ value }) => value)).toContain("k");
    expect(screen.getAllByRole("button", { name: "Remove" })).toHaveLength(2);
  });
});
