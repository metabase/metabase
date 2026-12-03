import { act, renderHook } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { EChartsType } from "echarts/core";
import {
  type MutableRefObject,
  Suspense,
  createElement,
  useState,
  useTransition,
} from "react";

import { createMockChartContext } from "__support__/echarts";
import { render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type {
  RenderingContext,
  TreemapFormatters,
  TreemapTree,
} from "metabase/viz-core";

import { useLabelMeasurement } from "./use-label-measurement";

const renderingContext = createMockChartContext({
  measureText: () => 10,
});

const formatters = {
  value: (value: number) => String(value),
  percent: (ratio: number) => `${ratio * 100}%`,
};

const TREE: TreemapTree = [
  {
    rawName: "G",
    displayName: "G",
    value: 100,
    rowIndices: [0, 1],
    children: [
      { rawName: "Big", displayName: "Big", value: 98, rowIndices: [0] },
      { rawName: "Tiny", displayName: "Tiny", value: 2, rowIndices: [1] },
    ],
  },
];

// A echarts fake laid-out tree exposing exactly what `getTreemapLayoutNodes` gets
function createMockChartRef(
  layouts: Record<string, { width: number; height: number }>,
) {
  const fakeNodes = Object.entries(layouts).map(([id, rect]) => ({
    getId: () => id,
    getLayout: () => ({ x: 0, y: 0, ...rect }),
    children: id.includes("-") ? [] : [{}],
  }));
  // Unjustified type cast. FIXME
  const chart = {
    getModel: () => ({
      getSeriesByIndex: () => ({
        getRawData: () => ({
          tree: {
            root: {
              eachNode: (cb: (node: unknown) => void) => fakeNodes.forEach(cb),
            },
          },
        }),
      }),
    }),
  } as unknown as EChartsType;
  // Unjustified type cast. FIXME
  return { current: chart } as MutableRefObject<EChartsType | undefined>;
}

type HookOverrides = Partial<{
  viewRootId: string | null;
  renderingContext: RenderingContext;
  formatters: TreemapFormatters;
  showLeafLabels: boolean;
  showLeafValues: boolean;
  showParentValues: boolean;
  gridSize: { width: number; height: number };
}>;

function setup(initialProps: HookOverrides = {}) {
  const chartRef = createMockChartRef({
    "0": { width: 600, height: 400 },
    "0-0": { width: 400, height: 400 },
    "0-1": { width: 200, height: 400 },
  });

  return renderHook(
    (props: HookOverrides) =>
      useLabelMeasurement({
        chartRef,
        tree: TREE,
        formatters,
        renderingContext,
        viewRootId: null,
        showLeafLabels: true,
        showLeafValues: true,
        showParentValues: true,
        gridSize: undefined,
        ...props,
      }),
    { initialProps },
  );
}

describe("useLabelMeasurement", () => {
  it("shows labels measured by the visible chart while a settings change is suspended", async () => {
    const chartRef = createMockChartRef({ "0-0": { width: 400, height: 400 } });
    const renderingNextSettings = defer<void>();
    const nextSettingsReady = defer<void>();

    function Chart() {
      const [showLeafLabels, setShowLeafLabels] = useState(true);
      const [, startTransition] = useTransition();
      const { labelLayout, handleLabelMeasure } = useLabelMeasurement({
        chartRef,
        tree: TREE,
        formatters,
        renderingContext,
        viewRootId: null,
        showLeafLabels,
        showLeafValues: true,
        showParentValues: true,
      });

      if (!showLeafLabels) {
        renderingNextSettings.resolve();
        throw nextSettingsReady.promise;
      }

      return createElement(
        "div",
        null,
        createElement(
          "button",
          { onClick: () => startTransition(() => setShowLeafLabels(false)) },
          "Hide leaf labels",
        ),
        createElement(
          "button",
          { onClick: handleLabelMeasure },
          "Finish chart layout",
        ),
        labelLayout["0-0"]?.detail && labelLayout["0-0"].detail !== "none"
          ? "Big"
          : null,
      );
    }

    render(
      createElement(Suspense, { fallback: "Loading" }, createElement(Chart)),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Hide leaf labels" }),
    );
    await renderingNextSettings.promise;
    await userEvent.click(
      screen.getByRole("button", { name: "Finish chart layout" }),
    );

    expect(screen.getByText("Big")).toBeVisible();
  });

  it("starts with empty layout maps before the first measurement", () => {
    const { result } = setup();

    expect(result.current.labelLayout).toEqual({});
    expect(result.current.parentLabelLayout).toEqual({});
  });

  it("exposes the measured layouts after a finished-event measurement", () => {
    const { result } = setup();

    act(() => result.current.handleLabelMeasure());

    expect(result.current.labelLayout["0-0"]).toMatchObject({
      detail: expect.not.stringMatching("none"),
    });
    expect(result.current.labelLayout["0-1"]).toMatchObject({
      detail: expect.not.stringMatching("none"),
    });
    expect(result.current.parentLabelLayout["0"]).toMatchObject({
      showText: true,
    });
  });

  it("hides labels on zoomin and zoom out animations", () => {
    const { result, rerender } = setup();

    rerender({ viewRootId: "0" });
    expect(result.current.labelLayout).toEqual({});
    expect(result.current.parentLabelLayout).toEqual({});

    act(() => result.current.handleLabelMeasure());
    expect(result.current.labelLayout["0-0"]).toMatchObject({
      detail: expect.not.stringMatching("none"),
    });

    rerender({ viewRootId: null });
    expect(result.current.labelLayout).toEqual({});

    act(() => result.current.handleLabelMeasure());

    expect(result.current.labelLayout["0-1"]).toMatchObject({
      detail: expect.not.stringMatching("none"),
    });
  });

  it("becomes stale when gridSize changes and re-measures from the new size", () => {
    const { result, rerender } = setup();

    act(() => result.current.handleLabelMeasure());
    expect(result.current.labelLayout["0-0"]).toMatchObject({
      detail: expect.not.stringMatching("none"),
    });

    rerender({ gridSize: { width: 10, height: 10 } });
    expect(result.current.labelLayout).toEqual({});

    act(() => result.current.handleLabelMeasure());
    expect(result.current.labelLayout["0-0"]).toMatchObject({
      detail: expect.not.stringMatching("none"),
    });
  });

  it("reports no leaf labels when leaf labels are turned off so tooltips can show", () => {
    const { result } = setup({ showLeafLabels: false });

    act(() => result.current.handleLabelMeasure());

    expect(result.current.labelLayout["0-0"]).toMatchObject({ detail: "none" });
    expect(result.current.labelLayout["0-1"]).toMatchObject({ detail: "none" });
  });
});
