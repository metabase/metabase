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

type SetupOpts = {
  initialRoute?: string;
};

function setup({
  initialRoute = Urls.dataStudioTestFixture(FIXTURE.id),
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  setupGetTestFixtureEndpoint(FIXTURE);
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
  it("shows the fixture's columns with their types", async () => {
    setup();

    const columns = await screen.findByRole("region", { name: "Columns" });
    expect(within(columns).getByText("total")).toBeInTheDocument();
    expect(within(columns).getByText("decimal(10,2)")).toBeInTheDocument();
  });

  it("shows the fixture's rows", async () => {
    setup();

    const rows = await screen.findByRole("region", { name: "Rows" });
    expect(within(rows).getByText("2 rows")).toBeInTheDocument();
    expect(within(rows).getByText("10.5")).toBeInTheDocument();
    expect(within(rows).getByText("25")).toBeInTheDocument();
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
