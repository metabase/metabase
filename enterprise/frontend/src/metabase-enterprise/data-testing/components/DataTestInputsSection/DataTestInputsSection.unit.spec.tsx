import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import type { DataTestInput } from "metabase-types/api";
import {
  createMockDataTestFixtureData,
  createMockDataTestRowsData,
} from "metabase-types/api/mocks";

import { DataTestInputsSection } from "./DataTestInputsSection";

type SetupOpts = {
  inputs: DataTestInput[];
};

function setup({ inputs }: SetupOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 600 });
  renderWithProviders(
    <DataTestInputsSection
      description="The transform reads this test data instead of the real tables."
      inputs={inputs}
    />,
  );
}

describe("DataTestInputsSection", () => {
  it("shows a fixture input as a reference to its test fixture", () => {
    setup({
      inputs: [
        {
          table: { schema: "public", name: "orders" },
          ...createMockDataTestFixtureData({ fixture_id: "fixture-entity-id" }),
        },
      ],
    });

    expect(
      within(screen.getByLabelText("public.orders")).getByText(
        "Rows of test fixture fixture-entity-id",
      ),
    ).toBeInTheDocument();
  });

  it("shows a rows input with its row count beside a fixture input", () => {
    setup({
      inputs: [
        {
          table: { schema: "public", name: "orders" },
          ...createMockDataTestRowsData({ rows: [{ id: 1 }, { id: 2 }] }),
        },
        {
          table: { schema: "public", name: "people" },
          ...createMockDataTestFixtureData(),
        },
      ],
    });

    expect(
      within(screen.getByLabelText("public.orders")).getByText("2 rows"),
    ).toBeInTheDocument();
    expect(
      within(screen.getByLabelText("public.people")).getByText(
        "Rows of test fixture test-fixture-1",
      ),
    ).toBeInTheDocument();
  });
});
