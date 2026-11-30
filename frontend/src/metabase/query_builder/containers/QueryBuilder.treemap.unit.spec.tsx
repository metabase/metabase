import userEvent from "@testing-library/user-event";
import fetchMock, { type CallLog } from "fetch-mock";

import { setupNativeQuerySnippetEndpoints } from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { serializeCardForUrl } from "metabase/common/utils/card";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { DatasetColumn, RowValue } from "metabase-types/api";
import {
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import {
  clickChartElement,
  getChartElements,
  getElementLabel,
} from "./echarts.setup.spec";
import { setup, waitForQueryToStart } from "./test-utils";

// The global mock of NativeQueryEditor has no run button. This file runs a
// native question with the real editor's button, as a user does.
jest.unmock("metabase/querying/components/NativeQueryEditor");

registerVisualizations();

beforeAll(() => loadVisualizationComponents(["treemap", "table"]));

const TREEMAP_QUERY = `
SELECT 'Legumes' AS category, 'Chickpeas' AS item, 50 AS sales
UNION ALL SELECT 'Legumes', 'Lentils', 40
UNION ALL SELECT 'Legumes', 'Black Beans', 30
UNION ALL SELECT 'Grains', 'Quinoa', 35
UNION ALL SELECT 'Grains', 'Brown Rice', 45
UNION ALL SELECT 'Nuts', 'Almonds', 40
UNION ALL SELECT 'Nuts', 'Walnuts', 35;
`;

const TREEMAP_ROWS: RowValue[][] = [
  ["Legumes", "Chickpeas", 50],
  ["Legumes", "Lentils", 40],
  ["Legumes", "Black Beans", 30],
  ["Grains", "Quinoa", 35],
  ["Grains", "Brown Rice", 45],
  ["Nuts", "Almonds", 40],
  ["Nuts", "Walnuts", 35],
];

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

const TREEMAP_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createNativeColumn("CATEGORY", "type/Text"),
      createNativeColumn("ITEM", "type/Text"),
      createNativeColumn("SALES", "type/Integer"),
    ],
    rows: TREEMAP_ROWS,
  }),
  row_count: TREEMAP_ROWS.length,
});

const EMPTY_DATASET = createMockDataset({
  data: createMockDatasetData({ cols: [], rows: [] }),
  row_count: 0,
});

function getNativeQuery(call: CallLog): unknown {
  const body: unknown = JSON.parse(String(call.options.body));
  return body != null &&
    typeof body === "object" &&
    "stages" in body &&
    Array.isArray(body.stages)
    ? body.stages[0]?.native
    : undefined;
}

/** Opens the ad-hoc native question as a table and runs it, as a user does */
async function setupTreemapQuestion() {
  setupNativeQuerySnippetEndpoints();
  const card = createMockUnsavedCard({
    display: "table",
    displayIsLocked: true,
    dataset_query: Lib.toJsQuery(
      Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query: TREEMAP_QUERY }),
    ),
  });
  await setup({
    card,
    initialRoute: `/question#${serializeCardForUrl(card, { includeDisplayIsLocked: true })}`,
    waitForLoad: false,
    database: createSampleDatabase({ auto_run_queries: true }),
  });
  // answer only the run of this query
  fetchMock.modifyRoute("dataset-post", {
    response: (call: CallLog) =>
      getNativeQuery(call) === TREEMAP_QUERY ? TREEMAP_DATASET : EMPTY_DATASET,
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
  await screen.findByRole("columnheader", { name: "CATEGORY" });
}

const getChart = () => screen.findByTestId("chart-container");
const getSettingsSidebar = () => screen.getByTestId("chartsettings-sidebar");
const getBreadcrumb = () => screen.getByTestId("treemap-breadcrumb");

async function switchToTreemap() {
  await userEvent.click(
    within(screen.getByTestId("view-footer")).getByRole("button", {
      name: "Visualization",
    }),
  );
  const sidebar = await screen.findByTestId("chart-type-sidebar");
  const toggle = within(sidebar).queryByTestId("more-charts-toggle");
  if (toggle?.closest("[aria-expanded='false']")) {
    await userEvent.click(toggle);
  }
  await userEvent.click(within(sidebar).getByTestId("Treemap-button"));
}

/** The tile whose label starts with the name, such as a group header */
function getTile(chart: HTMLElement, name: string) {
  const tiles = getChartElements(
    chart,
    (element) =>
      element.type === "rect" &&
      getElementLabel(element)?.startsWith(`{name|${name}}`) === true,
  );
  expect(tiles).toHaveLength(1);
  return tiles[0];
}

describe("QueryBuilder > treemap", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 800 });
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("should render, configure and drill into a treemap", async () => {
    await setupTreemapQuestion();
    await switchToTreemap();

    // top-level groups and leaf tiles render
    const chart = await getChart();
    await waitFor(() => expect(chart).toHaveTextContent("Chickpeas"));
    for (const name of ["Legumes", "Grains", "Nuts", "Quinoa", "Walnuts"]) {
      expect(chart).toHaveTextContent(name);
    }

    // toggle leaf labels off and on
    await userEvent.click(
      within(await screen.findByTestId("Treemap-container")).getByLabelText(
        "gear icon",
      ),
    );
    await userEvent.click(
      within(getSettingsSidebar()).getByRole("tab", { name: "Display" }),
    );
    const showLeafLabels = within(getSettingsSidebar()).getByRole("switch", {
      name: "Show leaf labels",
    });
    await userEvent.click(showLeafLabels);
    await waitFor(() => expect(chart).not.toHaveTextContent("Chickpeas"));
    expect(chart).not.toHaveTextContent("Quinoa");
    expect(chart).toHaveTextContent("Legumes");
    expect(chart).toHaveTextContent("Grains");

    await userEvent.click(showLeafLabels);
    await waitFor(() => expect(chart).toHaveTextContent("Chickpeas"));

    // close the settings sidebar
    await userEvent.click(
      within(screen.getByTestId("sidebar-left")).getByRole("button", {
        name: "Done",
      }),
    );
    await waitFor(() =>
      expect(
        screen.queryByTestId("chartsettings-sidebar"),
      ).not.toBeInTheDocument(),
    );

    // the overview breadcrumb shows the grand total
    expect(getBreadcrumb()).toHaveTextContent("Total");
    expect(
      within(getBreadcrumb()).queryByRole("button"),
    ).not.toBeInTheDocument();

    // At the overview a click on a tile opens its group. Not the first group,
    // so a drill that always opens it cannot pass.
    clickChartElement(chart, getTile(chart, "Brown Rice"));
    expect(
      await within(getBreadcrumb()).findByRole("button", { name: "Grains" }),
    ).toBeInTheDocument();
    await waitFor(() => expect(chart).not.toHaveTextContent("Chickpeas"));
    expect(chart).toHaveTextContent("Quinoa");
    expect(chart).toHaveTextContent("Brown Rice");
    expect(chart).not.toHaveTextContent("Walnuts");

    // the back button returns to the overview
    await userEvent.click(
      within(getBreadcrumb()).getByRole("button", { name: "Grains" }),
    );
    await waitFor(() => expect(getBreadcrumb()).toHaveTextContent("Total"));
    await waitFor(() => expect(chart).toHaveTextContent("Chickpeas"));
    expect(chart).toHaveTextContent("Legumes");
    expect(chart).toHaveTextContent("Nuts");
  });
});
