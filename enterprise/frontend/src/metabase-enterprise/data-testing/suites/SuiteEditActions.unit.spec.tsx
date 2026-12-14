import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupDeleteTestSuiteEndpoint,
  setupDeleteTestSuiteEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { UndoListing } from "metabase/common/components/UndoListing";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { createMockTestSuite } from "metabase-types/api/mocks";

import { NewSuiteButton, SuiteMenu } from "./SuiteEditActions";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

const SUITE = createMockTestSuite({ id: 4, name: "Nightly smoke" });

type SetupOpts = {
  gitSyncType?: "read-only" | "read-write";
};

function setup({ gitSyncType }: SetupOpts = {}) {
  renderWithProviders(
    <>
      <Route
        path="/data-studio/test-suites/:suiteId"
        element={
          <>
            <NewSuiteButton />
            <SuiteMenu suite={SUITE} />
            <UndoListing />
          </>
        }
      />
      <Route path="/data-studio/test-suites" element={<div>Suite list</div>} />
    </>,
    {
      withRouter: true,
      initialRoute: Urls.dataStudioTestSuite(SUITE.id),
      storeInitialState: createMockState({
        settings: mockSettings(
          gitSyncType === undefined
            ? {}
            : { "git-sync-enabled": true, "git-sync-type": gitSyncType },
        ),
      }),
    },
  );
}

async function deleteSuite() {
  await userEvent.click(screen.getByRole("button", { name: "Suite options" }));
  await userEvent.click(
    await screen.findByRole("menuitem", { name: /Delete suite/ }),
  );
  expect(
    await screen.findByText("The tests in this suite won’t be deleted."),
  ).toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "Delete" }));
}

describe("SuiteMenu", () => {
  beforeEach(() => {
    jest.mocked(trackSimpleEvent).mockClear();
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
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(screen.queryByText("Suite list")).not.toBeInTheDocument();
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_test_suite_deleted",
      target_id: SUITE.id,
      result: "failure",
    });
  });

  it("hides the editing actions when remote sync is read-only", () => {
    setup({ gitSyncType: "read-only" });

    expect(
      screen.queryByRole("button", { name: "Suite options" }),
    ).not.toBeInTheDocument();
    expect(screen.queryByText("New suite")).not.toBeInTheDocument();
  });

  it("shows the editing actions when remote sync is read-write", () => {
    setup({ gitSyncType: "read-write" });

    expect(
      screen.getByRole("button", { name: "Suite options" }),
    ).toBeInTheDocument();
    expect(screen.getByText("New suite")).toBeInTheDocument();
  });
});
