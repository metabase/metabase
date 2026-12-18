import { renderWithProviders, screen } from "__support__/ui";
import type { DashboardSketch } from "metabase/dashboard/dashboard-sketch";

import { DashboardHeaderSkeleton } from "./DashboardHeaderSkeleton";

const createSketch = (
  sketch: Partial<DashboardSketch> = {},
): DashboardSketch => ({
  title: "Xxxxx xxxxxxxx",
  isFixedWidth: true,
  hasLastEditInfo: true,
  tabs: [],
  parameters: [],
  cards: [],
  ...sketch,
});

type SetupOpts = {
  sketch?: DashboardSketch | null;
  titled?: boolean;
};

function setup({ sketch = createSketch(), titled = true }: SetupOpts = {}) {
  renderWithProviders(
    <DashboardHeaderSkeleton sketch={sketch} titled={titled} />,
  );
}

describe("DashboardHeaderSkeleton", () => {
  it("draws the title and action buttons in a loading region", () => {
    setup();

    expect(screen.getByRole("status")).toHaveTextContent("Loading...");
    expect(
      screen.getByTestId("dashboard-header-skeleton-title"),
    ).toBeInTheDocument();
    expect(
      screen.getByTestId("dashboard-header-skeleton-actions").childElementCount,
    ).toBe(6);
  });

  it("keeps room for the last-edit label when the layout isn't known", () => {
    setup({ sketch: null });

    expect(
      screen.getByTestId("dashboard-header-skeleton-badges").childElementCount,
    ).toBe(1);
  });

  it("leaves out the last-edit label for a dashboard without an edit history", () => {
    setup({ sketch: createSketch({ hasLastEditInfo: false }) });

    expect(
      screen.getByTestId("dashboard-header-skeleton-badges").childElementCount,
    ).toBe(0);
  });

  it("leaves out the title where the dashboard isn't titled", () => {
    setup({ titled: false });

    expect(
      screen.queryByTestId("dashboard-header-skeleton-title"),
    ).not.toBeInTheDocument();
  });

  it("draws no tab row when the layout isn't known", () => {
    setup({ sketch: null });

    expect(
      screen.queryByTestId("dashboard-header-skeleton-tabs"),
    ).not.toBeInTheDocument();
  });

  it("draws no tab row for a dashboard with a single tab", () => {
    setup({ sketch: createSketch({ tabs: [{ id: 1, name: "Xxxx" }] }) });

    expect(
      screen.queryByTestId("dashboard-header-skeleton-tabs"),
    ).not.toBeInTheDocument();
  });

  it("draws one placeholder per tab", () => {
    setup({
      sketch: createSketch({
        tabs: [
          { id: 1, name: "Xxxx" },
          { id: 2, name: "Xxxxxx" },
          { id: 3, name: "Xxx" },
        ],
      }),
    });

    expect(
      screen.getByTestId("dashboard-header-skeleton-tabs").childElementCount,
    ).toBe(3);
  });
});
