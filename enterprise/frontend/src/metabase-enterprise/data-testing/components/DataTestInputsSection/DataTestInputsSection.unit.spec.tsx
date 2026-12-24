import fetchMock from "fetch-mock";

import {
  setupListTestFixturesEndpoint,
  setupListTestFixturesEndpointError,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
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
          id: 7,
          entity_id: "fixture-entity-id",
          name: "Two orders",
          columns: [{ name: "total", cast_type: "int" }],
          rows: [{ total: 10 }, { total: 25 }],
        }),
      ],
    });

    const card = screen.getByLabelText("public.orders");
    expect(
      await within(card).findByRole("link", { name: "Two orders" }),
    ).toHaveAttribute("href", "/data-studio/test-fixtures/7-two-orders");
    expect(
      within(card).getByText(/2 rows of test fixture/),
    ).toBeInTheDocument();
    expect(within(card).getByText("25")).toBeInTheDocument();
  });

  it("shows a rows input with its row count beside a fixture input", async () => {
    setup({
      inputs: [
        {
          table: { schema: "public", name: "people" },
          ...createMockDataTestRowsData({ rows: [{ id: 1 }, { id: 2 }] }),
        },
        ORDERS_FIXTURE_INPUT,
      ],
      fixtures: [
        createMockTestFixture({
          id: 7,
          entity_id: "fixture-entity-id",
          name: "Three orders",
          columns: [{ name: "total", cast_type: "int" }],
          rows: [{ total: 10 }, { total: 25 }, { total: 40 }],
        }),
      ],
    });

    const fixtureCard = screen.getByLabelText("public.orders");
    expect(
      await within(fixtureCard).findByRole("link", { name: "Three orders" }),
    ).toHaveAttribute("href", "/data-studio/test-fixtures/7-three-orders");
    expect(
      within(fixtureCard).getByText(/3 rows of test fixture/),
    ).toBeInTheDocument();
    expect(
      within(screen.getByLabelText("public.people")).getByText("2 rows"),
    ).toBeInTheDocument();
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

  it("says a fixture could not be loaded when the fixture list fails", async () => {
    setup({ inputs: [ORDERS_FIXTURE_INPUT], fixturesStatus: 500 });

    const card = screen.getByLabelText("public.orders");
    expect(within(card).getByText("Loading test fixture…")).toBeInTheDocument();
    expect(
      await within(card).findByText(
        "Couldn't load test fixture fixture-entity-id",
      ),
    ).toBeInTheDocument();
    expect(
      within(card).queryByText("Missing test fixture fixture-entity-id"),
    ).not.toBeInTheDocument();
  });

  it("does not request fixtures when no input names one", async () => {
    setup({
      inputs: [
        {
          table: { schema: "public", name: "orders" },
          ...createMockDataTestRowsData({ rows: [{ id: 1 }, { id: 2 }] }),
        },
        {
          table: { schema: "public", name: "people" },
          ...createMockDataTestRowsData({ rows: [{ id: 1 }] }),
        },
      ],
    });

    expect(
      within(screen.getByLabelText("public.orders")).getByText("2 rows"),
    ).toBeInTheDocument();
    await waitFor(() =>
      expect(
        within(screen.getByLabelText("public.people")).getByText("1 row"),
      ).toBeInTheDocument(),
    );
    expect(fetchMock.callHistory.called("path:/api/ee/test-fixture")).toBe(
      false,
    );
  });

  it("requests fixtures when an input names one", async () => {
    setup({ inputs: [ORDERS_FIXTURE_INPUT], fixtures: [] });

    await waitFor(() =>
      expect(fetchMock.callHistory.called("path:/api/ee/test-fixture")).toBe(
        true,
      ),
    );
  });

  it("groups the digits of a large row count", async () => {
    setup({
      inputs: [ORDERS_FIXTURE_INPUT],
      fixtures: [
        createMockTestFixture({
          entity_id: "fixture-entity-id",
          name: "Many orders",
          columns: [{ name: "id", cast_type: "integer" }],
          rows: Array.from({ length: 1500 }, (_, id) => ({ id })),
        }),
      ],
    });

    expect(
      await screen.findByRole("link", { name: "Many orders" }),
    ).toBeInTheDocument();
    expect(screen.getByText(/1,500 rows of test fixture/)).toBeInTheDocument();
  });
});
