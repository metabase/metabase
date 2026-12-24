import { renderWithProviders, screen } from "__support__/ui";
import type { DashboardSketchCard } from "metabase/dashboard/dashboard-sketch";

import { DashboardGridSkeleton } from "./DashboardGridSkeleton";

type SetupOpts = {
  cards?: DashboardSketchCard[];
};

function setup({ cards = [] }: SetupOpts = {}) {
  renderWithProviders(
    <DashboardGridSkeleton cards={cards} isFixedWidth={true} />,
  );
}

const createSketchCard = (
  card: Partial<DashboardSketchCard> = {},
): DashboardSketchCard => ({
  tabId: null,
  col: 0,
  row: 0,
  size_x: 12,
  size_y: 6,
  kind: "chart",
  display: "bar",
  lines: ["Xxxxxx xx xxxxx"],
  ...card,
});

const getSkeletonCards = () =>
  screen.getByTestId("dashboard-grid-skeleton-cards").children;

describe("DashboardGridSkeleton", () => {
  it("tells assistive technology the dashboard is loading", () => {
    setup();

    expect(screen.getByRole("status")).toHaveTextContent("Loading...");
    expect(screen.getByTestId("loading-indicator")).toHaveAttribute(
      "aria-busy",
      "true",
    );
  });

  it("draws no cards until the dashboard's layout is known", () => {
    setup();

    expect(screen.getByTestId("dashboard-grid-skeleton")).toBeInTheDocument();
    expect(
      screen.queryByTestId("dashboard-grid-skeleton-cards"),
    ).not.toBeInTheDocument();
  });

  it("draws exactly the cards it is given", () => {
    setup({
      cards: [createSketchCard(), createSketchCard({ col: 12 })],
    });

    expect(getSkeletonCards()).toHaveLength(2);
  });

  it("draws a line for each line of a heading or text card", () => {
    setup({
      cards: [
        createSketchCard({ kind: "heading", lines: ["Xxx xxxxxxx xxxx"] }),
        createSketchCard({
          kind: "text",
          lines: ["Xxxx xxx", "Xxxx xxx", "Xxxx xxxxx"],
        }),
      ],
    });

    const textSkeletons = screen.getAllByTestId("dashboard-skeleton-text");
    expect(textSkeletons).toHaveLength(2);
    expect(textSkeletons[0].childElementCount).toBe(1);
    expect(textSkeletons[1].childElementCount).toBe(3);
  });
});
