import userEvent from "@testing-library/user-event";

import { setupListTestFixturesEndpoint } from "__support__/server-mocks";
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
  fixtures: TestFixture[];
};

function setup({ fixtures }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupListTestFixturesEndpoint(fixtures);
  renderWithProviders(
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
    { withRouter: true, initialRoute: Urls.dataStudioTestFixtures() },
  );
}

const FIXTURES = [
  createMockTestFixture({
    id: 1,
    name: "Two orders",
    columns: [
      { name: "id", cast_type: "int" },
      { name: "total", cast_type: "decimal" },
    ],
    rows: [
      { id: 1, total: 10 },
      { id: 2, total: 25 },
    ],
  }),
  createMockTestFixture({ id: 2, name: "One person" }),
];

describe("TestFixtureListPage", () => {
  it("lists the fixtures with their column and row counts", async () => {
    setup({ fixtures: FIXTURES });

    const row = await screen.findByRole("row", { name: /Two orders/ });
    expect(within(row).getAllByText("2")).toHaveLength(2);
    expect(
      within(screen.getByRole("row", { name: /One person/ })).getAllByText("1"),
    ).toHaveLength(2);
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

  it("opens a fixture's page when its row is clicked", async () => {
    setup({ fixtures: FIXTURES });

    await userEvent.click(await screen.findByText("Two orders"));

    expect(await screen.findByText("Fixture page")).toBeInTheDocument();
  });

  it("says how to create a fixture when there are none", async () => {
    setup({ fixtures: [] });

    expect(await screen.findByText("No test fixtures yet")).toBeInTheDocument();
    expect(
      screen.getByText("Create test fixtures with git integration."),
    ).toBeInTheDocument();
  });
});
