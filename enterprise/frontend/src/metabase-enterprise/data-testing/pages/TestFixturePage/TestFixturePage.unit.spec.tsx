import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupGetTestFixtureEndpoint,
  setupGetTestFixtureEndpointError,
} from "__support__/server-mocks";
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

import { TestFixturePage } from "./TestFixturePage";

const FIXTURE = createMockTestFixture({
  id: 7,
  name: "Two orders",
  columns: [
    { name: "id", cast_type: "int" },
    { name: "total", cast_type: "decimal(10,2)" },
  ],
  rows: [
    { id: 1, total: 10.5 },
    { id: 2, total: 25 },
  ],
});

const FIXTURE_WITH_BLANKS = createMockTestFixture({
  ...FIXTURE,
  rows: [{ id: 1, total: null, note: "" }],
  columns: [...FIXTURE.columns, { name: "note", cast_type: "text" }],
});

type SetupOpts = {
  fixture?: TestFixture;
  initialRoute?: string;
};

function setup({
  fixture = FIXTURE,
  initialRoute = Urls.dataStudioTestFixture(FIXTURE.id),
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupGetTestFixtureEndpoint(fixture);
  setupGetTestFixtureEndpointError(99, 404, "Not found.");
  renderWithProviders(
    <Route
      path="/data-studio/test-fixtures/:fixtureId"
      element={<TestFixturePage />}
    />,
    { withRouter: true, initialRoute },
  );
}

describe("TestFixturePage", () => {
  it("shows the fixture's columns with their types in one grid", async () => {
    setup();

    const grid = await screen.findByRole("grid");
    expect(within(grid).getByText("total")).toBeInTheDocument();
    expect(within(grid).getByText("decimal(10,2)")).toBeInTheDocument();
    expect(screen.getAllByText("Two orders")).toHaveLength(2);
  });

  it("shows the fixture's rows", async () => {
    setup();

    const grid = await screen.findByRole("grid");
    expect(within(grid).getByText("10.5")).toBeInTheDocument();
    expect(within(grid).getByText("25")).toBeInTheDocument();
  });

  it("tells a null apart from empty text", async () => {
    setup({ fixture: FIXTURE_WITH_BLANKS });

    const grid = await screen.findByRole("grid");
    expect(within(grid).getByText("null")).toBeInTheDocument();
    expect(within(grid).getByText('""')).toBeInTheDocument();
  });

  it("says when the fixture has no rows", async () => {
    setup({ fixture: { ...FIXTURE, rows: [] } });

    expect(
      await screen.findByText("This fixture has no rows."),
    ).toBeInTheDocument();
  });

  it("offers the fixture as a CSV or JSON file", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: /Export/ }),
    );
    expect(
      await screen.findByRole("menuitem", { name: "CSV file" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("menuitem", { name: "JSON file" }),
    ).toBeInTheDocument();
  });

  it("links back to the fixture list", async () => {
    setup();

    expect(
      await screen.findByRole("link", { name: "Test fixtures" }),
    ).toHaveAttribute("href", "/data-studio/test-fixtures");
  });

  it("shows the error when the fixture cannot be loaded", async () => {
    setup({ initialRoute: Urls.dataStudioTestFixture(99) });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
  });

  it("says a fixture URL without a numeric id is not found", async () => {
    setup({ initialRoute: "/data-studio/test-fixtures/not-a-number" });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called("path:/api/ee/test-fixture/not-a-number"),
    ).toBe(false);
  });
});
