import {
  hoverChartElement,
  waitForChartIdle,
} from "__support__/echarts-interaction";
import { waitFor } from "__support__/ui";
import { isWebkit } from "metabase/utils/browser";
import { registerVisualizations } from "metabase/visualizations/register";
import type { VisualizationDisplay } from "metabase-types/api";

import {
  createMetricColumn,
  createNativeColumn,
  createSeries,
  setupChart,
} from "./tests/test-utils";

jest.mock("metabase/utils/browser", () => ({
  ...jest.requireActual("metabase/utils/browser"),
  isWebkit: jest.fn(),
}));

registerVisualizations();

const YEAR = createNativeColumn("event_year", "type/Text");
const ORG = createNativeColumn("org", "type/Text");
const VAL = createMetricColumn({ name: "val", displayName: "Val" });

function multiSeriesLine() {
  return createSeries({
    cols: [YEAR, ORG, VAL],
    rows: [
      ["2023", "Alpha", 11],
      ["2024", "Alpha", 10],
      ["2025", "Alpha", 9],
      ["2023", "Beta", 5],
      ["2024", "Beta", 3],
      ["2025", "Beta", 6],
      ["2023", "Gamma", 15],
      ["2024", "Gamma", 12],
      ["2025", "Gamma", 14],
    ],
    settings: {
      "graph.dimensions": ["event_year", "org"],
      "graph.metrics": ["val"],
    },
  });
}

function singleSeries(display: VisualizationDisplay) {
  return createSeries({
    display,
    cols: [YEAR, VAL],
    rows: [
      ["2023", 11],
      ["2024", -4],
      ["2025", 9],
    ],
  });
}

function hasZrenderClipPath(element: Element) {
  return element.getAttribute("clip-path")?.startsWith("url(#zr") ?? false;
}

/** The groups that ECharts clips with one of its own clip paths */
function getClippedGroups(chartRoot: HTMLElement) {
  return Array.from(chartRoot.querySelectorAll("svg g")).filter(
    hasZrenderClipPath,
  );
}

/** The paths of the series lines, which ECharts draws with a width of 2 */
function getSeriesLines(chartRoot: HTMLElement) {
  return Array.from(
    chartRoot.querySelectorAll("svg path[fill='none'][stroke-width='2']"),
  );
}

function expectLinesClippedThemselves(chartRoot: HTMLElement) {
  expect(getClippedGroups(chartRoot)).toHaveLength(0);
  const lines = getSeriesLines(chartRoot);
  expect(lines).toHaveLength(3);
  lines.forEach((line) => expect(hasZrenderClipPath(line)).toBe(true));
}

describe("CartesianChart clip paths in WebKit (metabase#51383, metabase#84165)", () => {
  afterEach(() => {
    jest.mocked(isWebkit).mockReset();
  });

  it("clips the lines of a multi-series line chart, not their groups, in WebKit, before and after a hover", async () => {
    jest.mocked(isWebkit).mockReturnValue(true);
    const chartRoot = await setupChart({ rawSeries: [multiSeriesLine()] });
    await waitForChartIdle(chartRoot);

    await waitFor(() => expectLinesClippedThemselves(chartRoot));

    await hoverChartElement(chartRoot, { seriesIndex: 1, dataIndex: 1 });
    await waitForChartIdle(chartRoot);

    await waitFor(() => expectLinesClippedThemselves(chartRoot));
  });

  it("clips the series groups in other browsers", async () => {
    jest.mocked(isWebkit).mockReturnValue(false);
    const chartRoot = await setupChart({ rawSeries: [multiSeriesLine()] });
    await waitForChartIdle(chartRoot);

    expect(getClippedGroups(chartRoot)).toHaveLength(3);
    getSeriesLines(chartRoot).forEach((line) =>
      expect(hasZrenderClipPath(line)).toBe(false),
    );
  });

  it("keeps the groups of a waterfall chart clipped in WebKit (metabase#82032)", async () => {
    jest.mocked(isWebkit).mockReturnValue(true);
    const chartRoot = await setupChart({
      rawSeries: [singleSeries("waterfall")],
    });
    await waitForChartIdle(chartRoot);

    expect(getClippedGroups(chartRoot).length).toBeGreaterThan(0);
  });
});
