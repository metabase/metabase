import userEvent from "@testing-library/user-event";
import { Suspense, useState, useTransition } from "react";

import { render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type { HoveredObject } from "metabase/viz-core";

import ChartTooltip from "./ChartTooltip";

function createHover(label: string, left: number): HoveredObject {
  const element = document.createElement("div");
  jest
    .spyOn(element, "getBoundingClientRect")
    .mockReturnValue(new DOMRect(left, 10, 20, 25));
  return { element, value: label };
}

describe("ChartTooltip", () => {
  it.each(["leaves", "detaches"])(
    "keeps the committed position after a suspended hover when the pointer %s",
    async (action) => {
      const firstHover = createHover("First", 50);
      const nextHover = createHover("Next", 200);
      const renderingNextHover = defer<void>();
      const nextHoverReady = defer<void>();

      function SlowChartUpdate(): never {
        renderingNextHover.resolve();
        throw nextHoverReady.promise;
      }

      function Chart() {
        const [hovered, setHovered] = useState<HoveredObject | null>(
          firstHover,
        );
        const [, startTransition] = useTransition();
        return (
          <>
            <ChartTooltip hovered={hovered} settings={{}} />
            {hovered === nextHover && <SlowChartUpdate />}
            <button
              onClick={() => startTransition(() => setHovered(nextHover))}
            >
              Hover next point
            </button>
            <button
              onClick={() =>
                setHovered(
                  action === "leaves"
                    ? null
                    : {
                        element: document.createElement("div"),
                        value: "Detached",
                      },
                )
              }
            >
              End current hover
            </button>
          </>
        );
      }

      render(
        <Suspense fallback="Loading">
          <Chart />
        </Suspense>,
      );

      expect(screen.getByTestId("chart-tooltip-proxy")).toHaveStyle({
        left: "50px",
      });
      await userEvent.click(
        screen.getByRole("button", { name: "Hover next point" }),
      );
      await renderingNextHover.promise;
      await userEvent.click(
        screen.getByRole("button", { name: "End current hover" }),
      );

      expect(screen.getByTestId("chart-tooltip-proxy")).toHaveStyle({
        left: "50px",
      });
    },
  );

  it("follows a repositioned anchor when the chart rerenders without changing the hover", () => {
    const element = document.createElement("div");
    const measure = jest
      .spyOn(element, "getBoundingClientRect")
      .mockReturnValue(new DOMRect(50, 10, 20, 25));
    const hovered: HoveredObject = { element, value: "Point" };
    const settings = {};
    const { rerender } = render(
      <ChartTooltip hovered={hovered} settings={settings} />,
    );

    measure.mockReturnValue(new DOMRect(100, 10, 20, 25));
    rerender(<ChartTooltip hovered={hovered} settings={settings} />);

    expect(screen.getByTestId("chart-tooltip-proxy")).toHaveStyle({
      left: "100px",
    });
  });

  it("reuses the last committed position if ECharts detaches the hovered element", () => {
    const { rerender } = render(
      <ChartTooltip hovered={createHover("First", 50)} settings={{}} />,
    );

    const detachedHover = {
      element: document.createElement("div"),
      value: "Next",
    };
    rerender(<ChartTooltip hovered={detachedHover} settings={{}} />);

    expect(screen.getByTestId("chart-tooltip-proxy")).toHaveStyle({
      left: "50px",
    });
  });
});
