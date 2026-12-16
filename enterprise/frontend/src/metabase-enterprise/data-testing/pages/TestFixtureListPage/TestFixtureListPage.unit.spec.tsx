import userEvent from "@testing-library/user-event";

import {
  setupListTestFixturesEndpoint,
  setupListTestFixturesEndpointError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TestFixture } from "metabase-types/api";
import { createMockTestFixture } from "metabase-types/api/mocks";

import { TestFixtureListPage } from "./TestFixtureListPage";

type SetupOpts = {
  fixtures?: TestFixture[];
  errorStatus?: number;
  isRemoteSyncReadOnly?: boolean;
};

function setup({
  fixtures = [],
  errorStatus,
  isRemoteSyncReadOnly = false,
}: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  if (errorStatus === undefined) {
    setupListTestFixturesEndpoint(fixtures);
  } else {
    setupListTestFixturesEndpointError(errorStatus);
  }
  return renderWithProviders(
    <>
      <Route
        path="/data-studio/test-fixtures"
        element={<TestFixtureListPage />}
      />
      <Route
        path="/data-studio/test-fixtures/:fixtureId"
        element={<div>Fixture page</div>}
      />
    </>,
    {
      withRouter: true,
      initialRoute: Urls.dataStudioTestFixtures(),
      storeInitialState: createMockState({
        settings: mockSettings({
          "git-sync-enabled": isRemoteSyncReadOnly,
          "git-sync-type": isRemoteSyncReadOnly ? "read-only" : null,
        }),
      }),
    },
  );
}

const FIXTURES = [
  createMockTestFixture({
    id: 1,
    name: "Two orders",
    columns: [
      { name: "id", cast_type: "int" },
      { name: "total", cast_type: "decimal" },
      { name: "status", cast_type: "text" },
    ],
    rows: [
      { id: 1, total: 10, status: "paid" },
      { id: 2, total: 25, status: "open" },
    ],
  }),
  createMockTestFixture({ id: 2, name: "One person" }),
];

describe("TestFixtureListPage", () => {
  it("lists the fixtures with their column and row counts", async () => {
    setup({ fixtures: FIXTURES });

    const row = await screen.findByRole("row", { name: /Two orders/ });
    const cells = within(row).getAllByRole("gridcell");
    const headers = screen
      .getAllByRole("columnheader")
      .map((header) => header.textContent);
    expect(cells[headers.indexOf("Columns")]).toHaveTextContent("3");
    expect(cells[headers.indexOf("Rows")]).toHaveTextContent("2");
  });

  it("filters the fixtures by name", async () => {
    setup({ fixtures: FIXTURES });

    await userEvent.type(
      await screen.findByPlaceholderText("Search..."),
      "person",
    );

    expect(screen.getByText("One person")).toBeInTheDocument();
    expect(screen.queryByText("Two orders")).not.toBeInTheDocument();
  });

  it("shows an error when the fixtures fail to load", async () => {
    setup({ errorStatus: 500 });

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
  });

  it("opens a fixture's page when its row is clicked", async () => {
    const { router } = setup({ fixtures: FIXTURES });

    await userEvent.click(await screen.findByText("One person"));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(Urls.dataStudioTestFixture(2));
  });

  it("says how to create a fixture when there are none", async () => {
    setup({ fixtures: [] });

    expect(await screen.findByText("No test fixtures yet")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Create a test fixture with New, or with git integration.",
      ),
    ).toBeInTheDocument();
  });

  it("links to a new fixture", async () => {
    setup({ fixtures: FIXTURES });

    expect(await screen.findByRole("link", { name: /New/ })).toHaveAttribute(
      "href",
      "/data-studio/test-fixtures/new",
    );
  });

  it("offers no new fixture when synced content is read-only", async () => {
    setup({ fixtures: [], isRemoteSyncReadOnly: true });

    expect(
      await screen.findByText("Create test fixtures with git integration."),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /New/ })).not.toBeInTheDocument();
  });
});
