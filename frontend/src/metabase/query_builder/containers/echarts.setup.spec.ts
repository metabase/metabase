import { type EChartsType, getInstanceByDom } from "echarts/core";

import { fireEvent, screen, within } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";

export type ChartPoint = { x: number; y: number };

/** An element echarts painted, such as a pie sector or a treemap tile */
export type ChartElement = ReturnType<
  ReturnType<EChartsType["getZr"]>["storage"]["getDisplayList"]
>[number];

type ChartElementMatcher = (element: ChartElement) => boolean;

function getZr(chart: HTMLElement) {
  return checkNotNull(getInstanceByDom(chart)).getZr();
}

/** The elements echarts painted, such as pie sectors and treemap tiles */
export function getChartElements(
  chart: HTMLElement,
  isTarget: ChartElementMatcher,
): ChartElement[] {
  return getZr(chart).storage.getDisplayList().filter(isTarget);
}

/** The fill of an element echarts painted */
export function getElementFill(element: ChartElement): unknown {
  const style: unknown = Reflect.get(element, "style");
  return style != null && typeof style === "object" && "fill" in style
    ? style.fill
    : undefined;
}

/** The text of the label echarts attached to an element */
export function getElementLabel(element: ChartElement): string | undefined {
  const label = element.getTextContent();
  return label?.style?.text;
}

/**
 * The coordinates of a point that hits a chart element. zrender finds the
 * hovered element by geometry rather than by DOM target.
 */
export function getChartElementPoint(
  chart: HTMLElement,
  element: ChartElement,
): ChartPoint {
  const zr = getZr(chart);
  const rect = element.getBoundingRect().clone();
  rect.applyTransform(element.getComputedTransform());
  const STEPS = 20;
  for (let i = 1; i < STEPS; i++) {
    for (let j = 1; j < STEPS; j++) {
      const x = rect.x + (rect.width * i) / STEPS;
      const y = rect.y + (rect.height * j) / STEPS;
      if (zr.handler.findHover(x, y).target === element) {
        return { x, y };
      }
    }
  }
  throw new Error("No point hits the chart element");
}

function getChartSurface(chart: HTMLElement) {
  // echarts draws on an svg with no role or label
  return checkNotNull(chart.querySelector("svg"));
}

export function hoverChartElement(chart: HTMLElement, element: ChartElement) {
  const { x, y } = getChartElementPoint(chart, element);
  fireEvent.mouseMove(getChartSurface(chart), { clientX: x, clientY: y });
}

export function clickChartElement(chart: HTMLElement, element: ChartElement) {
  const { x, y } = getChartElementPoint(chart, element);
  const surface = getChartSurface(chart);
  fireEvent.mouseMove(surface, { clientX: x, clientY: y });
  fireEvent.mouseDown(surface, { clientX: x, clientY: y });
  fireEvent.mouseUp(surface, { clientX: x, clientY: y });
  fireEvent.click(surface, { clientX: x, clientY: y });
}

/**
 * Finds the visible echarts tooltip and checks the container it renders in, as
 * the e2e tooltip helper does: a fixed container keeps the tooltip on screen in
 * embedded charts (metabase#51904), and its z-index keeps it above modals
 * (metabase#52732).
 */
export async function findEChartsTooltip(): Promise<HTMLElement> {
  const tooltip = await screen.findByTestId("echarts-tooltip");
  // the tooltip container is a plain div with no role or label
  const container = tooltip.closest<HTMLElement>(".echarts-tooltip-container");
  expect(container).not.toBeNull();
  expect(container?.style.position).toBe("fixed");
  expect(container?.style.zIndex).toBe("calc(var(--mb-overlay-z-index) + 1)");
  return tooltip;
}

export type TooltipRow = {
  name: string;
  value: string;
  secondaryValue?: string;
  color?: string;
};

/** Checks a row of an echarts tooltip, found by its name */
export function assertTooltipRow(
  tooltip: HTMLElement,
  { name, value, secondaryValue, color }: TooltipRow,
) {
  const rows = within(tooltip)
    .getAllByRole("row")
    .filter(
      (row) =>
        within(row).queryByRole("cell", { name: name }) != null &&
        within(row).queryByRole("cell", { name: value }) != null,
    );
  expect(rows).toHaveLength(1);
  const [row] = rows;
  if (secondaryValue != null) {
    expect(
      within(row).getByRole("cell", { name: secondaryValue }),
    ).toBeInTheDocument();
  }
  if (color != null) {
    // the series color is a styled marker with no role or label
    expect(row.querySelector("td span")).toHaveClass(
      `marker-${color.replace("#", "")}`,
    );
  }
}
