import userEvent from "@testing-library/user-event";
import { getInstanceByDom } from "echarts/core";
import fetchMock, { type CallLog } from "fetch-mock";
import _ from "underscore";

import {
  act,
  fireEvent,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { serializeCardForUrl } from "metabase/common/utils/card";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Dataset,
  DatasetColumn,
  RowValue,
  TestStageWithSourceSpec,
  UnsavedCard,
} from "metabase-types/api";
import {
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
} from "metabase-types/api/mocks";
import { SAMPLE_DB_ID } from "metabase-types/api/mocks/presets";

import { setup, waitForQueryToStart } from "./test-utils";

export function createAggregationColumn(
  name: string,
  displayName: string,
  index: number,
  baseType = "type/BigInteger",
): DatasetColumn {
  return createMockColumn({
    name,
    display_name: displayName,
    source: "aggregation",
    base_type: baseType,
    effective_type: baseType,
    field_ref: ["aggregation", index],
  });
}

export function createDataset(
  cols: DatasetColumn[],
  rows: RowValue[][],
): Dataset {
  return createMockDataset({
    data: createMockDatasetData({ cols, rows }),
    row_count: rows.length,
  });
}

export const EMPTY_DATASET = createDataset([], []);

export function createStructuredQuery(stage: TestStageWithSourceSpec) {
  return Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, { stages: [stage] }),
  );
}

export function getRequestBody(call: CallLog): unknown {
  return JSON.parse(String(call.options.body));
}

/** Reads a nested value of a request body, or undefined when it is missing */
export function getIn(value: unknown, path: (string | number)[]): unknown {
  return path.reduce<unknown>(
    (current, key) =>
      current != null && typeof current === "object" && key in current
        ? Reflect.get(current, key)
        : undefined,
    value,
  );
}

export function getStage(body: unknown, path: (string | number)[]) {
  return getIn(body, ["stages", 0, ...path]);
}

function removeUuids(value: unknown): unknown {
  if (Array.isArray(value)) {
    return value.map(removeUuids);
  }
  if (typeof value === "object" && value !== null) {
    return Object.fromEntries(
      Object.entries(value)
        .filter(([key]) => key !== "lib/uuid")
        .map(([key, item]) => [key, removeUuids(item)]),
    );
  }
  return value;
}

/** The request runs the card's query: the same database and stages */
function isCardQuery(body: unknown, card: UnsavedCard) {
  return (
    getIn(body, ["database"]) === SAMPLE_DB_ID &&
    getIn(card.dataset_query, ["database"]) === SAMPLE_DB_ID &&
    _.isEqual(
      removeUuids(getIn(body, ["stages"])),
      removeUuids(getIn(card.dataset_query, ["stages"])),
    )
  );
}

interface AdhocQuestionOpts {
  card: UnsavedCard;
  matches: (body: unknown) => boolean;
  dataset: Dataset;
}

/**
 * Opens an ad-hoc question. POST /api/dataset returns the rows only for the
 * card's query that also `matches`, and no rows for any other query.
 */
export async function setupAdhocQuestion({
  card,
  matches,
  dataset,
}: AdhocQuestionOpts) {
  const result = await setup({
    card,
    // keeps the display the card asks for, as a locked display in the URL does
    initialRoute: `/question#${serializeCardForUrl(card, { includeDisplayIsLocked: true })}`,
    waitForLoad: false,
  });
  // the question runs from a timer after the loader is gone
  fetchMock.modifyRoute("dataset-post", {
    response: (call: CallLog) => {
      const body = getRequestBody(call);
      return isCardQuery(body, card) && matches(body) ? dataset : EMPTY_DATASET;
    },
  });
  await waitForLoaderToBeRemoved();
  await waitForQueryToStart();
  await waitFor(() =>
    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1),
  );
  await act(() => fetchMock.callHistory.flush(true));
  return result;
}

export const getChart = () => screen.findByTestId("chart-container");
export const getSettingsSidebar = () =>
  screen.getByTestId("chartsettings-sidebar");

export function getPathsWithFill(chart: HTMLElement, color: string) {
  return chart.querySelectorAll(`path[fill='${color}']`);
}

export function getDataLabels(chart: HTMLElement) {
  return Array.from(
    chart.querySelectorAll("text[paint-order='stroke']"),
    (text) => text.textContent ?? "",
  );
}

export async function openSettingsTab(name: string) {
  await userEvent.click(
    within(getSettingsSidebar()).getByRole("tab", { name }),
  );
}

export async function pickField(index: number, name: string) {
  const pickers =
    within(getSettingsSidebar()).getAllByPlaceholderText("Select a field");
  await userEvent.click(pickers[index]);
  await userEvent.click(await screen.findByRole("option", { name }));
}

export type ChartPoint = { x: number; y: number };

type ChartElementStyle = {
  fill?: unknown;
  opacity?: unknown;
  fillOpacity?: unknown;
  stroke?: unknown;
};

/** What a test can match a zrender element by */
export type ChartElementMatcher = (element: {
  type?: string;
  style: ChartElementStyle;
  shape?: unknown;
}) => boolean;

function getChartSurface(chart: HTMLElement) {
  return checkNotNull(chart.querySelector("svg"));
}

/** zrender elements that match, ordered from left to right */
export function getChartElements(
  chart: HTMLElement,
  isTarget: ChartElementMatcher,
) {
  const zr = checkNotNull(getInstanceByDom(chart)).getZr();
  return (
    zr.storage
      .getDisplayList()
      .filter((element) => isTarget(element))
      .map((element) => {
        const rect = element.getBoundingRect().clone();
        rect.applyTransform(element.getComputedTransform());
        return { element, rect };
      })
      // a bar without area paints nothing
      .filter(({ rect }) => rect.width > 0 && rect.height > 0)
      .sort((a, b) => a.rect.x - b.rect.x)
  );
}

/**
 * The coordinates of a point that hits a chart element. zrender finds the
 * hovered element by geometry rather than by DOM target. Matching elements are
 * ordered from left to right.
 */
export function getChartElementPoint(
  chart: HTMLElement,
  isTarget: ChartElementMatcher,
  index = 0,
): ChartPoint {
  const zr = checkNotNull(getInstanceByDom(chart)).getZr();
  const { element, rect } = checkNotNull(
    getChartElements(chart, isTarget).at(index),
  );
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
  throw new Error(`No point hits the chart element at ${index}`);
}

export function hoverChartPoint(chart: HTMLElement, { x, y }: ChartPoint) {
  fireEvent.mouseMove(getChartSurface(chart), { clientX: x, clientY: y });
}

export function clickChartPoint(chart: HTMLElement, { x, y }: ChartPoint) {
  const surface = getChartSurface(chart);
  fireEvent.mouseMove(surface, { clientX: x, clientY: y });
  fireEvent.mouseDown(surface, { clientX: x, clientY: y });
  fireEvent.mouseUp(surface, { clientX: x, clientY: y });
  fireEvent.click(surface, { clientX: x, clientY: y });
}

export function hoverChartElement(
  chart: HTMLElement,
  isTarget: ChartElementMatcher,
  index = 0,
) {
  hoverChartPoint(chart, getChartElementPoint(chart, isTarget, index));
}

export function getTooltip() {
  return screen.getByTestId("echarts-tooltip");
}

export function getTooltipHeader(tooltip: HTMLElement) {
  return within(tooltip).getByTestId("echarts-tooltip-header");
}

export function assertTooltipRow(
  tooltip: HTMLElement,
  { name, value, color }: { name: string; value: string; color?: string },
) {
  const nameCell = within(tooltip).getByText(name);
  // Testing Library matches text with its whitespace collapsed, as here
  const valueText = nameCell.nextElementSibling?.textContent ?? "";
  expect(valueText.replace(/\s+/g, " ").trim()).toBe(value);
  if (color) {
    const row = checkNotNull(nameCell.closest("tr"));
    expect(row.querySelector("td span")).toHaveClass(
      `marker-${color.replace("#", "")}`,
    );
  }
}

export const GOAL_LINE_DASH = "2,2";

export function getGoalLines(chart: HTMLElement) {
  return chart.querySelectorAll(`path[stroke-dasharray='${GOAL_LINE_DASH}']`);
}

export function getGoalLineMarkers(chart: HTMLElement) {
  return chart.querySelectorAll("path[fill-opacity='0']");
}

// the goal marker's hit area is a transparent circle
export const isGoalMarkerHitArea: ChartElementMatcher = ({ style }) =>
  style.opacity === 0;

export const withFill =
  (fill: string): ChartElementMatcher =>
  ({ style }) =>
    style.fill === fill;

/** A point of a series: a circle, or the diamond of a box plot mean */
export const isSymbol =
  (symbolType: "circle" | "diamond", fill?: string): ChartElementMatcher =>
  ({ style, shape }) =>
    getIn(shape, ["symbolType"]) === symbolType &&
    (fill == null || style.fill === fill);
