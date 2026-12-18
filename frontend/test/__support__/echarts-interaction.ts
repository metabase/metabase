import { color as echartsColor, getInstanceByDom } from "echarts/core";
import type GlobalModel from "echarts/types/src/model/Global";

import { fireEvent, screen, waitFor, within } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import { isObject } from "metabase-types/guards";

/**
 * A zrender element of a chart: "path" for line points and scatter bubbles,
 * "rect" for bars, "sector" for pie slices. A point or bubble matches its
 * color by stroke or fill.
 */
export type ChartElementTarget = {
  type: "path" | "rect" | "sector";
  color: string;
  /** The index of the element among the matching ones, from left to right */
  index?: number;
};

/** The chart root inside a container, or the container when it is the root */
export function getChartRoot(container: HTMLElement = document.body) {
  return container.dataset.testid === "chart-container"
    ? container
    : within(container).getByTestId("chart-container");
}

function getZr(chartRoot: HTMLElement) {
  return checkNotNull(getInstanceByDom(chartRoot)).getZr();
}

/** The SVG element that takes the mouse events of a chart */
export function getChartSurface(chartRoot: HTMLElement) {
  return checkNotNull(chartRoot.querySelector("svg"));
}

/** The red, green and blue of a color, or undefined when it is not a color */
function toRgb(color: string): string | undefined {
  // `parse` returns undefined for a value such as "none"
  const rgba: number[] | undefined = echartsColor.parse(color);
  return rgba?.slice(0, 3).join();
}

/**
 * ECharts restyles a hovered element with its color in another notation, and
 * fades the other series, so colors match by their red, green and blue.
 */
function isSameColor(value: unknown, color: string) {
  if (typeof value !== "string") {
    return false;
  }
  const rgb = toRgb(value);
  return rgb != null && rgb === toRgb(color);
}

function getMatchingElements(
  chartRoot: HTMLElement,
  { type, color }: ChartElementTarget,
) {
  return (
    getZr(chartRoot)
      .storage.getDisplayList()
      .filter(
        (element) =>
          element.type === type &&
          (isSameColor(element.style.fill, color) ||
            isSameColor(element.style.stroke, color)),
      )
      .map((element) => {
        const rect = element.getBoundingRect().clone();
        rect.applyTransform(element.getComputedTransform());
        return { element, rect };
      })
      // an element without area paints nothing
      .filter(({ rect }) => rect.width > 0 && rect.height > 0)
      .sort((a, b) => a.rect.x - b.rect.x)
  );
}

/** The number of chart elements of a type and color that paint something */
export function countChartElements(
  chartRoot: HTMLElement,
  target: Omit<ChartElementTarget, "index">,
) {
  return getMatchingElements(chartRoot, target).length;
}

/**
 * The coordinates of a point that hits a chart element. zrender finds the
 * hovered element by geometry rather than by DOM target.
 */
export function getChartElementPoint(
  chartRoot: HTMLElement,
  target: ChartElementTarget,
) {
  const zr = getZr(chartRoot);
  const { element, rect } = checkNotNull(
    getMatchingElements(chartRoot, target).at(target.index ?? 0),
  );
  const STEPS = 20;
  for (let i = 1; i < STEPS; i++) {
    for (let j = 1; j < STEPS; j++) {
      const x = rect.x + (rect.width * i) / STEPS;
      const y = rect.y + (rect.height * j) / STEPS;
      if (zr.handler.findHover(x, y).target === element) {
        return { x, y, rect };
      }
    }
  }
  throw new Error(`No point hits the ${target.type} at ${target.index ?? 0}`);
}

/** Waits until no chart element animates, so elements have their final style */
export async function waitForChartIdle(chartRoot: HTMLElement) {
  await waitFor(() =>
    expect(
      getZr(chartRoot)
        .storage.getDisplayList()
        .every((element) => element.animators.length === 0),
    ).toBe(true),
  );
}

/**
 * Whether the chart and every element around it take pointer events. A user
 * cannot hover a chart under an element with `pointer-events: none`, such as a
 * frame that is still resizing.
 */
function acceptsPointerEvents(chartRoot: HTMLElement) {
  for (
    let element: HTMLElement | null = chartRoot;
    element != null;
    element = element.parentElement
  ) {
    if (getComputedStyle(element).pointerEvents === "none") {
      return false;
    }
  }
  return true;
}

async function waitForPointerEvents(chartRoot: HTMLElement) {
  await waitFor(() => expect(acceptsPointerEvents(chartRoot)).toBe(true));
}

/** Moves the mouse away from every chart element, which hides the tooltip */
async function blurChart(chartRoot: HTMLElement) {
  fireEvent.mouseMove(getChartSurface(chartRoot), { clientX: 0, clientY: 0 });
  await waitFor(() => expect(queryShownTooltips()).toHaveLength(0));
  await waitForChartIdle(chartRoot);
}

/**
 * A data point of a series, by its position in the series data. Use it for
 * points that have no unique color, or on a time axis: the chart keeps its own
 * x values, so a date value given by the test can resolve to another pixel in
 * another time zone.
 */
export type SeriesPointTarget = {
  seriesIndex: number;
  dataIndex: number;
};

/** The pixel at the center of a point of a line series that the chart drew */
function getSeriesPointPosition(
  chartRoot: HTMLElement,
  { seriesIndex, dataIndex }: SeriesPointTarget,
) {
  const chart = checkNotNull(getInstanceByDom(chartRoot));
  // @ts-expect-error -- getModel is private in ECharts' public types
  const model: GlobalModel = chart.getModel();
  const series = model.getSeriesByIndex(seriesIndex);
  if (series == null) {
    throw new Error(`The chart has no series at ${seriesIndex}`);
  }
  // a line series keeps the centers of all its points in one flat list
  const points: unknown = series.getData().getLayout("points");
  const [x, y] =
    points instanceof Float32Array
      ? [points[dataIndex * 2], points[dataIndex * 2 + 1]]
      : [];
  if (!Number.isFinite(x) || !Number.isFinite(y)) {
    throw new Error(
      `The series at ${seriesIndex} has no line point at ${dataIndex}`,
    );
  }
  return { x, y };
}

function isSeriesPointTarget(
  target: ChartElementTarget | SeriesPointTarget,
): target is SeriesPointTarget {
  return "seriesIndex" in target;
}

/**
 * Moves the mouse over a chart element or a line point, as a user does, and
 * waits for the tooltip. It first moves the mouse away and waits until no
 * element animates. A move can miss when ECharts throttles the tooltip or the
 * chart lays itself out again, so the move is repeated until a tooltip shows.
 * Each try finds the element again, and the element can then be in its hovered
 * style, so colors match by their red, green and blue.
 */
export async function hoverChartElement(
  chartRoot: HTMLElement,
  target: ChartElementTarget | SeriesPointTarget,
) {
  await waitForPointerEvents(chartRoot);
  await blurChart(chartRoot);
  await waitFor(() => {
    // the chart can lay itself out again, so find the element on each try
    const { x, y } = isSeriesPointTarget(target)
      ? getSeriesPointPosition(chartRoot, target)
      : getChartElementPoint(chartRoot, target);
    fireEvent.mouseMove(getChartSurface(chartRoot), {
      clientX: x,
      clientY: y,
    });
    expect(queryShownTooltips()).toHaveLength(1);
  });
}

/** Clicks a chart element with the events of a real mouse click */
export function clickChartElement(
  chartRoot: HTMLElement,
  target: ChartElementTarget,
) {
  const { x, y } = getChartElementPoint(chartRoot, target);
  const surface = getChartSurface(chartRoot);
  const coords = { clientX: x, clientY: y };
  fireEvent.mouseMove(surface, coords);
  fireEvent.mouseDown(surface, coords);
  fireEvent.mouseUp(surface, coords);
  fireEvent.click(surface, coords);
}

function isTooltipShown(tooltip: HTMLElement) {
  // ECharts hides a tooltip by its root's inline style
  const root = tooltip.parentElement;
  return root?.style.visibility !== "hidden" && root?.style.display !== "none";
}

/** The ECharts tooltips that are shown, one at most */
export function queryShownTooltips() {
  return screen.queryAllByTestId("echarts-tooltip").filter(isTooltipShown);
}

function formatCell(cell: HTMLElement) {
  const marker = cell.querySelector("span[class*='marker-']");
  const markerClass = Array.from(marker?.classList ?? []).find((name) =>
    name.startsWith("marker-"),
  );
  return markerClass != null
    ? `#${markerClass.replace("marker-", "")}`
    : (cell.textContent ?? "");
}

function formatRow(row: HTMLElement) {
  return within(row)
    .getAllByRole("cell")
    .map(formatCell)
    .filter((text) => text !== "")
    .join(" | ");
}

type TooltipContent = {
  header: string | null;
  /** The rows as "marker color | name | value | other values" */
  rows: string[];
  footer: string | null;
};

/** What a tooltip shows: its header, rows and footer */
export function getTooltipContent(tooltip: HTMLElement): TooltipContent {
  const [body, foot] = within(tooltip).getAllByRole("rowgroup");
  return {
    header:
      within(tooltip).queryByTestId("echarts-tooltip-header")?.textContent ??
      null,
    rows: within(body).queryAllByRole("row").map(formatRow),
    footer: foot != null ? formatRow(within(foot).getByRole("row")) : null,
  };
}

/**
 * Checks where a tooltip renders. Its container is a direct child of the page
 * body, outside every chart, so a chart that clips its content cannot clip the
 * tooltip. The container is fixed, so the tooltip shows above the fold in the
 * Embedding SDK (metabase#51904), and it is one layer above overlays, so it
 * shows above charts in modals (metabase#52732). jsdom resolves no CSS
 * variables, so the z-index is checked as declared.
 */
function expectTooltipContainer(tooltip: HTMLElement) {
  const container = tooltip.closest<HTMLElement>(".echarts-tooltip-container");
  expect(container).not.toBeNull();
  expect(container?.parentElement).toBe(document.body);
  expect(container?.closest("[data-testid='chart-container']")).toBeNull();
  expect(container?.style.position).toBe("fixed");
  expect(getComputedStyle(checkNotNull(container)).position).toBe("fixed");
  expect(container?.style.zIndex).toBe("calc(var(--mb-overlay-z-index) + 1)");
}

/**
 * Waits for the one shown tooltip, checks where it renders and returns it.
 * Use it for tooltips that `expectTooltip` cannot describe.
 */
export async function findShownTooltip() {
  return waitFor(() => {
    const tooltips = queryShownTooltips();
    expect(tooltips).toHaveLength(1);
    const [tooltip] = tooltips;
    expectTooltipContainer(tooltip);
    return tooltip;
  });
}

/**
 * Waits until exactly one tooltip shows, with exactly this content, and checks
 * where it renders
 */
export async function expectTooltip(expected: Partial<TooltipContent>) {
  await waitFor(() => {
    const tooltips = queryShownTooltips();
    expect(tooltips).toHaveLength(1);
    const [tooltip] = tooltips;
    expectTooltipContainer(tooltip);
    expect(getTooltipContent(tooltip)).toEqual({
      header: null,
      footer: null,
      ...expected,
    });
  });
}

/**
 * The texts that the chart draws in its SVG, such as axis names and tick
 * labels. The HTML legend is not part of it.
 */
export function getChartTexts(chartRoot: HTMLElement) {
  return Array.from(
    chartRoot.querySelectorAll("text"),
    (text) => text.textContent?.trim() ?? "",
  );
}

/**
 * Where the chart's tooltip option places a tooltip of a size, for a pointer at
 * chart coordinates. jsdom has no layout for ECharts to place the element.
 */
export function getTooltipPlacement(
  chartRoot: HTMLElement,
  pointer: [x: number, y: number],
  contentSize: [width: number, height: number],
): [left: number, top: number] {
  const { tooltip } = checkNotNull(getInstanceByDom(chartRoot)).getOption();
  const [option] = Array.isArray(tooltip) ? tooltip : [tooltip];
  const position: unknown = isObject(option) ? option.position : undefined;
  if (typeof position !== "function") {
    throw new Error("The chart has no tooltip position function");
  }
  const placement: unknown = position(pointer, null, null, null, {
    contentSize,
  });
  if (
    !Array.isArray(placement) ||
    typeof placement[0] !== "number" ||
    typeof placement[1] !== "number"
  ) {
    throw new Error("The tooltip position function returned no coordinates");
  }
  return [placement[0], placement[1]];
}
