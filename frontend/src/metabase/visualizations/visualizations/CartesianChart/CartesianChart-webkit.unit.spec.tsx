import {
  hoverChartElement,
  waitForChartIdle,
} from "__support__/echarts-interaction";
import { waitFor } from "__support__/ui";
import { isWebkit } from "metabase/utils/browser";
import { registerVisualizations } from "metabase/visualizations/register";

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

function waterfallSeries() {
  return createSeries({
    display: "waterfall",
    cols: [YEAR, VAL],
    rows: [
      ["2023", 11],
      ["2024", -4],
      ["2025", 9],
    ],
  });
}

/** The ids of the clip paths that elements of the chart reference */
function getClipPathReferences(chartRoot: HTMLElement) {
  return Array.from(chartRoot.querySelectorAll("svg [clip-path]"))
    .map((element) => element.getAttribute("clip-path") ?? "")
    .filter((reference) => reference.startsWith("url(#"))
    .map((reference) => reference.slice("url(#".length, -1));
}

function getClipPath(chartRoot: HTMLElement, id: string) {
  return Array.from(chartRoot.querySelectorAll("svg clipPath")).find(
    (clipPath) => clipPath.id === id,
  );
}

/**
 * Each series references a copy of a zrender clip path, with the same shape as
 * the clip path it copies.
 */
function expectSeriesClippedByCopies(chartRoot: HTMLElement) {
  const references = getClipPathReferences(chartRoot);
  expect(references).toHaveLength(3);
  references.forEach((id) => {
    expect(id).toMatch(/^mb-zr/);
    const copy = getClipPath(chartRoot, id);
    const source = getClipPath(chartRoot, id.slice("mb-".length));
    expect(copy?.innerHTML).toBeTruthy();
    expect(copy?.innerHTML).toBe(source?.innerHTML);
  });
}

describe("CartesianChart clip paths (metabase#51383, metabase#84165)", () => {
  afterEach(() => {
    jest.mocked(isWebkit).mockReset();
  });

  it("clips the series of a multi-series line chart with copies of zrender's clip paths in WebKit, before and after a hover", async () => {
    jest.mocked(isWebkit).mockReturnValue(true);
    const chartRoot = await setupChart({ rawSeries: [multiSeriesLine()] });
    await waitForChartIdle(chartRoot);

    await waitFor(() => expectSeriesClippedByCopies(chartRoot));

    await hoverChartElement(chartRoot, { seriesIndex: 1, dataIndex: 1 });
    await waitForChartIdle(chartRoot);

    await waitFor(() => expectSeriesClippedByCopies(chartRoot));
  });

  it("clips the series with zrender's own clip paths in other browsers", async () => {
    jest.mocked(isWebkit).mockReturnValue(false);
    const chartRoot = await setupChart({ rawSeries: [multiSeriesLine()] });
    await waitForChartIdle(chartRoot);

    const references = getClipPathReferences(chartRoot);
    expect(references).toHaveLength(3);
    references.forEach((id) => expect(id).toMatch(/^zr/));
  });

  it("keeps zrender's own clip paths on a waterfall chart in WebKit (metabase#82032)", async () => {
    jest.mocked(isWebkit).mockReturnValue(true);
    const chartRoot = await setupChart({ rawSeries: [waterfallSeries()] });
    await waitForChartIdle(chartRoot);

    const references = getClipPathReferences(chartRoot);
    expect(references.length).toBeGreaterThan(0);
    references.forEach((id) => expect(id).toMatch(/^zr/));
  });
});
