import fetchMock from "fetch-mock";

import {
  setupListTestFixturesEndpoint,
  setupListTestFixturesEndpointError,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import type { DataTestInput, TestFixture } from "metabase-types/api";
import {
  createMockDataTestFixtureData,
  createMockDataTestRowsData,
  createMockTestFixture,
} from "metabase-types/api/mocks";

import { DataTestInputsSection } from "./DataTestInputsSection";

type SetupOpts = {
  inputs: DataTestInput[];
  fixtures?: TestFixture[];
  fixturesStatus?: number;
};

function setup({ inputs, fixtures = [], fixturesStatus }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  if (fixturesStatus != null) {
    setupListTestFixturesEndpointError(fixturesStatus);
  } else {
    setupListTestFixturesEndpoint(fixtures);
  }
  renderWithProviders(
    <DataTestInputsSection
      description="The transform reads this test data instead of the real tables."
      inputs={inputs}
    />,
  );
}

const ORDERS_FIXTURE_INPUT: DataTestInput = {
  table: { schema: "public", name: "orders" },
  ...createMockDataTestFixtureData({ fixture_id: "fixture-entity-id" }),
};

describe("DataTestInputsSection", () => {
  it("shows a fixture input with the fixture's name and rows", async () => {
    setup({
      inputs: [ORDERS_FIXTURE_INPUT],
      fixtures: [
        createMockTestFixture({
          entity_id: "fixture-entity-id",
          name: "Two orders",
          columns: [{ name: "total", cast_type: "int" }],
          rows: [{ total: 10 }, { total: 25 }],
        }),
      ],
    });

    const card = screen.getByLabelText("public.orders");
    expect(
      await within(card).findByText("2 rows of test fixture Two orders"),
    ).toBeInTheDocument();
    expect(within(card).getByText("25")).toBeInTheDocument();
  });

  it("says a fixture is missing when no fixture has its entity id", async () => {
    setup({
      inputs: [ORDERS_FIXTURE_INPUT],
      fixtures: [createMockTestFixture({ entity_id: "another-entity-id" })],
    });

    expect(
      await within(screen.getByLabelText("public.orders")).findByText(
        "Missing test fixture fixture-entity-id",
      ),
    ).toBeInTheDocument();
  });

  it("names a fixture by its entity id when fixtures cannot be read", async () => {
    setup({ inputs: [ORDERS_FIXTURE_INPUT], fixturesStatus: 403 });

    expect(
      await within(screen.getByLabelText("public.orders")).findByText(
        "Rows of test fixture fixture-entity-id",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Missing test fixture fixture-entity-id"),
    ).not.toBeInTheDocument();
  });

  it("does not request fixtures when no input names one", () => {
    setup({
      inputs: [
        {
          table: { schema: "public", name: "orders" },
          ...createMockDataTestRowsData({ rows: [{ id: 1 }, { id: 2 }] }),
        },
      ],
    });

    expect(
      within(screen.getByLabelText("public.orders")).getByText("2 rows"),
    ).toBeInTheDocument();
    expect(fetchMock.callHistory.called("path:/api/ee/test-fixture")).toBe(
      false,
    );
  });
});
