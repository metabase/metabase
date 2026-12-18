import { renderWithProviders, screen } from "__support__/ui";
import type { DashboardSketch } from "metabase/dashboard/dashboard-sketch";

import { DashboardParameterPanelSkeleton } from "./DashboardParameterPanelSkeleton";

const SKETCH: DashboardSketch = {
  title: "Xxxxx",
  isFixedWidth: true,
  hasLastEditInfo: true,
  tabs: [],
  parameters: [
    { id: "a", slug: "a", name: "Xxxx" },
    { id: "b", slug: "b", name: "Xxxxxxx" },
  ],
  cards: [],
};

type SetupOpts = {
  sketch?: DashboardSketch | null;
  hideParameters?: string;
};

function setup({ sketch = SKETCH, hideParameters }: SetupOpts = {}) {
  renderWithProviders(
    <DashboardParameterPanelSkeleton
      sketch={sketch}
      hideParameters={hideParameters}
    />,
  );
}

const getPlaceholders = () =>
  screen.getByTestId("dashboard-parameters-skeleton-filters").children;

describe("DashboardParameterPanelSkeleton", () => {
  it("draws one placeholder per header filter", () => {
    setup();

    expect(getPlaceholders()).toHaveLength(2);
  });

  it("leaves out filters the embedding hides", () => {
    setup({ hideParameters: "b" });

    expect(getPlaceholders()).toHaveLength(1);
  });

  it("draws nothing when every filter is hidden", () => {
    setup({ hideParameters: "a,b" });

    expect(
      screen.queryByTestId("dashboard-parameters-skeleton"),
    ).not.toBeInTheDocument();
  });

  it("draws nothing when the layout isn't known", () => {
    setup({ sketch: null });

    expect(
      screen.queryByTestId("dashboard-parameters-skeleton"),
    ).not.toBeInTheDocument();
  });
});
