import userEvent from "@testing-library/user-event";
import { getInstanceByDom } from "echarts/core";
import fetchMock, { type CallLog } from "fetch-mock";

import { setupNativeQuerySnippetEndpoints } from "__support__/server-mocks";
import {
  act,
  fireEvent,
  mockGetBoundingClientRect,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { serializeCardForUrl } from "metabase/common/utils/card";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { DatasetColumn, RowValue } from "metabase-types/api";
import {
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { setup, waitForQueryToStart } from "./test-utils";

// The global mock of NativeQueryEditor has no run button. The question runs
// with the real editor's button, as a user does.
jest.unmock("metabase/querying/components/NativeQueryEditor");

registerVisualizations();

const SANKEY_QUERY = `
SELECT 'Social Media' AS source, 'Landing Page' AS target, 30000 AS metric
UNION ALL
SELECT 'Email Campaign', 'Landing Page', 20000
UNION ALL
SELECT 'Paid Search', 'Landing Page', 25000
UNION ALL
SELECT 'Landing Page', 'Signup Form', 60000
UNION ALL
SELECT 'Signup Form', 'Free Trial', 40000
UNION ALL
SELECT 'Signup Form', 'Abandoned Signup', 20000
UNION ALL
SELECT 'Free Trial', 'Onboarding', 30000
UNION ALL
SELECT 'Free Trial', 'Churned During Trial', 10000
UNION ALL
SELECT 'Onboarding', 'Active Users', 25000
UNION ALL
SELECT 'Onboarding', 'Churned After Onboarding', 5000
UNION ALL
SELECT 'Active Users', 'Paid Subscription', 20000
UNION ALL
SELECT 'Active Users', 'Cancelled Subscription', 5000;
`;

const SANKEY_ROWS: RowValue[][] = [
  ["Social Media", "Landing Page", 30000],
  ["Email Campaign", "Landing Page", 20000],
  ["Paid Search", "Landing Page", 25000],
  ["Landing Page", "Signup Form", 60000],
  ["Signup Form", "Free Trial", 40000],
  ["Signup Form", "Abandoned Signup", 20000],
  ["Free Trial", "Onboarding", 30000],
  ["Free Trial", "Churned During Trial", 10000],
  ["Onboarding", "Active Users", 25000],
  ["Onboarding", "Churned After Onboarding", 5000],
  ["Active Users", "Paid Subscription", 20000],
  ["Active Users", "Cancelled Subscription", 5000],
];

const SOURCE_EDGE_COLOR = "#509EE3";
const GRAY_EDGE_COLOR = "#81898e";
const EDGE_OPACITY = 0.2;
const ONBOARDING_NODE_COLOR = "#E75454";
const ACTIVE_USERS_COLOR = "#F7C41F";
const CHURNED_AFTER_ONBOARDING_COLOR = "#F2A86F";
// the edge from Onboarding to Active Users, in the order of the rows
const ONBOARDING_TO_ACTIVE_USERS_EDGE_INDEX = 8;

function createNativeColumn(name: string, baseType: string): DatasetColumn {
  return createMockColumn({
    name,
    display_name: name,
    source: "native",
    base_type: baseType,
    effective_type: baseType,
    field_ref: ["field", name, { "base-type": baseType }],
  });
}

const SANKEY_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createNativeColumn("SOURCE", "type/Text"),
      createNativeColumn("TARGET", "type/Text"),
      createNativeColumn("METRIC", "type/Integer"),
    ],
    rows: SANKEY_ROWS,
  }),
  row_count: SANKEY_ROWS.length,
});

const EMPTY_DATASET = createMockDataset({
  data: createMockDatasetData({ cols: [], rows: [] }),
  row_count: 0,
});

function getRequestBody(call: CallLog): unknown {
  return JSON.parse(String(call.options.body));
}

/** Reads a nested value of a request body, or undefined when it is missing */
function getIn(value: unknown, path: (string | number)[]): unknown {
  return path.reduce<unknown>(
    (current, key) =>
      current != null && typeof current === "object" && key in current
        ? Reflect.get(current, key)
        : undefined,
    value,
  );
}

const isSankeyQuery = (body: unknown) =>
  getIn(body, ["database"]) === SAMPLE_DB_ID &&
  getIn(body, ["stages", 0, "native"]) === SANKEY_QUERY;

/**
 * Opens the ad-hoc native question as a table and runs it, as
 * visitQuestionAdhoc does. POST /api/dataset returns the rows only for the
 * sankey query.
 */
async function setupSankeyQuestion() {
  const card = createMockUnsavedCard({
    display: "table",
    displayIsLocked: true,
    visualization_settings: {},
    dataset_query: Lib.toJsQuery(
      Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query: SANKEY_QUERY }),
    ),
  });
  // the real editor loads snippets for autocomplete
  setupNativeQuerySnippetEndpoints();
  await setup({
    card,
    database: createSampleDatabase(),
    initialRoute: `/question#${serializeCardForUrl(card, { includeDisplayIsLocked: true })}`,
    waitForLoad: false,
  });
  fetchMock.modifyRoute("dataset-post", {
    response: (call: CallLog) =>
      isSankeyQuery(getRequestBody(call)) ? SANKEY_DATASET : EMPTY_DATASET,
  });
  await waitForLoaderToBeRemoved();
  await waitForQueryToStart();
  const editor = await screen.findByTestId("native-query-editor-container");
  await userEvent.click(
    await within(editor).findByRole("button", { name: "Get Answer" }),
  );
  await waitFor(() =>
    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(1),
  );
  await act(() => fetchMock.callHistory.flush(true));
}

async function switchToSankey() {
  await userEvent.click(screen.getByTestId("viz-type-button"));
  const sidebar = await screen.findByTestId("chart-type-sidebar");
  await userEvent.click(within(sidebar).getByTestId("Sankey-button"));
}

const getChart = () => screen.findByTestId("chart-container");

function getSankeyEdges(chart: HTMLElement, color: string) {
  return chart.querySelectorAll(
    `path[fill='${color}'][fill-opacity='${EDGE_OPACITY}']`,
  );
}

type ChartStyle = { fill?: unknown; opacity?: unknown };
type ChartPoint = { x: number; y: number };

/**
 * The coordinates of a point that hits a chart element. zrender finds the
 * hovered element by geometry rather than by DOM target. Matching elements are
 * in the order zrender paints them, which is the order of the data.
 */
function getChartElementPoint(
  chart: HTMLElement,
  isTarget: (style: ChartStyle) => boolean,
  index = 0,
): ChartPoint {
  const zr = checkNotNull(getInstanceByDom(chart)).getZr();
  const element = checkNotNull(
    zr.storage
      .getDisplayList()
      .filter((element) => isTarget(element.style))
      .at(index),
  );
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
  throw new Error(`No point hits the chart element at ${index}`);
}

function hoverChartElement(
  chart: HTMLElement,
  isTarget: (style: ChartStyle) => boolean,
  index = 0,
) {
  const { x, y } = getChartElementPoint(chart, isTarget, index);
  // eslint-disable-next-line testing-library/no-node-access -- zrender listens on the chart's svg surface, which has no role
  fireEvent.mouseMove(checkNotNull(chart.querySelector("svg")), {
    clientX: x,
    clientY: y,
  });
}

function assertTooltipRow(
  tooltip: HTMLElement,
  { name, color, values }: { name: string; color: string; values: string[] },
) {
  // eslint-disable-next-line testing-library/no-node-access -- a tooltip row is a table row with no accessible name
  const row = checkNotNull(within(tooltip).getByText(name).closest("tr"));
  values.forEach((value) =>
    expect(within(row).getByText(value)).toBeInTheDocument(),
  );
  // eslint-disable-next-line testing-library/no-node-access -- the series color is a styled marker with no role or label
  expect(row.querySelector("td span")).toHaveClass(
    `marker-${color.replace("#", "")}`,
  );
}

/** `header` matches the whole header text */
/**
 * The tooltip renders in the shared overlay on the page body, fixed to the
 * viewport (metabase#51904) and stacked above overlays such as modals
 * (metabase#52732), not inside the chart.
 */
function assertTooltipPlacement(tooltip: HTMLElement) {
  // eslint-disable-next-line testing-library/no-node-access -- the overlay is a plain div with no role or label
  const overlay = tooltip.closest(".echarts-tooltip-container");
  expect(overlay).not.toBeNull();
  // eslint-disable-next-line testing-library/no-node-access -- the overlay must be a direct child of the page body
  expect(overlay?.parentElement).toBe(document.body);
  expect(overlay).toHaveStyle({ position: "fixed" });
  expect(overlay).toHaveStyle({
    zIndex: "calc(var(--mb-overlay-z-index) + 1)",
  });
  expect(screen.getByTestId("chart-container").contains(tooltip)).toBe(false);
}

async function assertOnboardingTooltip(header: RegExp) {
  // getBy fails unless exactly one tooltip is in the page
  const tooltip = await screen.findByTestId("echarts-tooltip");
  assertTooltipPlacement(tooltip);
  await waitFor(() =>
    expect(
      within(tooltip).getByTestId("echarts-tooltip-header"),
    ).toHaveTextContent(header),
  );
  assertTooltipRow(tooltip, {
    name: "Active Users",
    color: ACTIVE_USERS_COLOR,
    values: ["25,000", "83.33 %"],
  });
  assertTooltipRow(tooltip, {
    name: "Churned After Onboarding",
    color: CHURNED_AFTER_ONBOARDING_COLOR,
    values: ["5,000", "16.67 %"],
  });
  const footer = within(tooltip).getByTestId("echarts-tooltip-footer");
  expect(within(footer).getByText("Total")).toBeInTheDocument();
  expect(within(footer).getByText("30,000")).toBeInTheDocument();
  expect(within(footer).getByText("100 %")).toBeInTheDocument();
}

describe("QueryBuilder > sankey chart", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 800 });
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("should render sankey charts in query builder", async () => {
    await setupSankeyQuestion();
    await switchToSankey();

    // shows node labels
    const chart = await getChart();
    await waitFor(() =>
      expect(within(chart).getByText("Social Media")).toBeInTheDocument(),
    );

    await userEvent.click(screen.getByTestId("viz-settings-button"));
    const sidebar = await screen.findByTestId("chartsettings-sidebar");
    await userEvent.click(
      within(sidebar).getByRole("tab", { name: "Display" }),
    );

    // shows edges colored by their source by default
    expect(getSankeyEdges(chart, SOURCE_EDGE_COLOR).length).toBeGreaterThan(0);
    expect(getSankeyEdges(chart, GRAY_EDGE_COLOR)).toHaveLength(0);

    await userEvent.click(within(sidebar).getByText("Gray"));
    await waitFor(() =>
      expect(getSankeyEdges(chart, GRAY_EDGE_COLOR)).toHaveLength(
        SANKEY_ROWS.length,
      ),
    );
    expect(getSankeyEdges(chart, SOURCE_EDGE_COLOR)).toHaveLength(0);

    // no edge labels by default
    expect(within(chart).queryByText("60,000")).not.toBeInTheDocument();

    await userEvent.click(within(sidebar).getByLabelText("Show edge labels"));
    await waitFor(() =>
      expect(within(chart).getByText("60,000")).toBeInTheDocument(),
    );

    await userEvent.click(within(sidebar).getByText("Compact"));
    await waitFor(() =>
      expect(within(chart).getByText("60.0k")).toBeInTheDocument(),
    );
    expect(within(chart).queryByText("60,000")).not.toBeInTheDocument();

    // the tooltip of an edge
    hoverChartElement(
      chart,
      (style) =>
        style.fill === GRAY_EDGE_COLOR && style.opacity === EDGE_OPACITY,
      ONBOARDING_TO_ACTIVE_USERS_EDGE_INDEX,
    );
    await assertOnboardingTooltip(/^Onboarding → Active Users$/);

    // the tooltip of a node
    hoverChartElement(chart, (style) => style.fill === ONBOARDING_NODE_COLOR);
    await assertOnboardingTooltip(/^Onboarding$/);
  });
});
