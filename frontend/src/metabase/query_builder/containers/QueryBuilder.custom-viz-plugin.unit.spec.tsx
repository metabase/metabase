import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { screen, within } from "__support__/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import { visualizations } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  CustomVizDisplayType,
  CustomVizPluginRuntime,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCustomVizPluginRuntime,
  createMockDataset,
  createMockDatasetData,
  createMockNumericColumn,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createOrdersIdDatasetColumn,
  createOrdersTotalDatasetColumn,
} from "metabase-types/api/mocks/presets";

import { setup } from "./test-utils";

registerVisualizations();

type PluginSeries = { data: { cols: unknown[] } }[];

/**
 * The plugin bundle runs inside a near-membrane sandbox that jsdom cannot
 * host. The mock evaluates a bundle by its text: each bundle body below names
 * the plugin factory it stands for, and any other text is rejected, so a
 * bundle that is fetched from the wrong plugin URL cannot load.
 */
const BUNDLE_FACTORIES: Record<string, () => unknown> = {};

jest.mock("metabase-enterprise/custom_viz/sandbox", () => ({
  createPluginSandbox: async () => ({
    evaluate: (text: string) => {
      const factory = BUNDLE_FACTORIES[text];
      if (!factory) {
        throw new Error(`Unexpected bundle: ${text}`);
      }
      return factory;
    },
  }),
}));

function createSingleValuePluginFactory(name: string) {
  return () => ({
    getName: () => name,
    settings: {},
    checkRenderable: (series: PluginSeries) => {
      if (series[0].data.cols.length !== 1) {
        throw new Error("Query results should only have 1 column");
      }
    },
    VisualizationComponent: () => null,
    mount: (_component: unknown, container: Element) => {
      container.textContent = `${name} rendered successfully`;
      return { update: () => undefined, unmount: () => undefined };
    },
  });
}

function setupPlugins(
  plugins: { plugin: CustomVizPluginRuntime; bundle: string | number }[],
) {
  fetchMock.get(
    "path:/api/ee/custom-viz-plugin/list",
    plugins.map(({ plugin }) => plugin),
  );
  plugins.forEach(({ plugin, bundle }) => {
    if (typeof bundle === "string") {
      BUNDLE_FACTORIES[bundle] = createSingleValuePluginFactory(
        plugin.display_name,
      );
      fetchMock.get(`path:${plugin.bundle_url}`, {
        body: bundle,
        headers: { "Content-Type": "application/javascript" },
      });
    } else {
      fetchMock.get(`path:${plugin.bundle_url}`, {
        status: bundle,
        body: { error: "Bundle not available" },
      });
    }
  });
}

function createPlugin(id: number, identifier: string) {
  return createMockCustomVizPluginRuntime({
    id,
    identifier,
    display_name: identifier,
    bundle_url: `/api/ee/custom-viz-plugin/${id}/bundle`,
    bundle_hash: `${identifier}-hash`,
  });
}

const COUNT_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createMockNumericColumn({
        name: "count",
        display_name: "Count",
        source: "aggregation",
        field_ref: ["aggregation", 0],
      }),
    ],
    rows: [[18760]],
  }),
});

const MULTI_COLUMN_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [createOrdersIdDatasetColumn(), createOrdersTotalDatasetColumn()],
    rows: [
      [1, 39.72],
      [2, 117.03],
    ],
  }),
});

function createCustomVizCard(display: CustomVizDisplayType | "table") {
  return createMockCard({
    id: 1,
    name: "Custom viz question",
    display,
    dataset_query: Lib.toJsQuery(
      Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [{ type: "operator", operator: "count", args: [] }],
          },
        ],
      }),
    ),
  });
}

function setupQueryBuilder(
  card: ReturnType<typeof createCustomVizCard>,
  dataset = COUNT_DATASET,
) {
  return setup({
    card,
    dataset,
    withUndos: true,
    hasEnterprisePlugins: true,
    tokenFeatures: { "custom-viz": true, "custom-viz-available": true },
    settings: { "custom-viz-enabled": true },
  });
}

describe("query builder > custom visualization plugins", () => {
  afterEach(() => {
    for (const key of Object.keys(BUNDLE_FACTORIES)) {
      delete BUNDLE_FACTORIES[key];
    }
    for (const display of [...visualizations.keys()]) {
      if (display.startsWith("custom:")) {
        visualizations.delete(display);
      }
    }
    jest.restoreAllMocks();
  });

  it("falls back to the default visualization and shows a toast when the plugin bundle fails to load", async () => {
    jest.spyOn(console, "error").mockImplementation(() => undefined);
    const failing = createPlugin(11, "failing-viz");
    const other = createPlugin(12, "other-viz");
    setupPlugins([
      { plugin: other, bundle: "other-viz-bundle" },
      { plugin: failing, bundle: 503 },
    ]);

    await setupQueryBuilder(createCustomVizCard("custom:failing-viz"));

    const tableRoot = await screen.findByTestId("table-root");
    expect(screen.getByTestId("visualization-root")).toContainElement(
      tableRoot,
    );
    expect(
      await screen.findByText(
        'The "failing-viz" visualization is currently unavailable.',
      ),
    ).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls("path:/api/ee/custom-viz-plugin/11/bundle"),
    ).toHaveLength(1);
  });

  it("renders the error a plugin throws when it cannot render the data", async () => {
    const first = createPlugin(21, "first-viz");
    const multi = createPlugin(22, "multi-viz");
    setupPlugins([
      { plugin: first, bundle: "first-viz-bundle" },
      { plugin: multi, bundle: "multi-viz-bundle" },
    ]);

    await setupQueryBuilder(
      createCustomVizCard("custom:multi-viz"),
      MULTI_COLUMN_DATASET,
    );

    expect(
      await screen.findByText(/Query results should only have 1 column/),
    ).toBeInTheDocument();
  });

  it("renders a plugin that can render the data", async () => {
    const first = createPlugin(31, "first-ok-viz");
    const second = createPlugin(32, "second-ok-viz");
    setupPlugins([
      { plugin: first, bundle: "first-ok-viz-bundle" },
      { plugin: second, bundle: "second-ok-viz-bundle" },
    ]);

    await setupQueryBuilder(createCustomVizCard("custom:second-ok-viz"));

    expect(
      await screen.findByText("second-ok-viz rendered successfully"),
    ).toBeInTheDocument();
  });

  it("lists every installed plugin in the chart type sidebar", async () => {
    const first = createPlugin(41, "demo-viz");
    const second = createPlugin(42, "demo-viz-2");
    setupPlugins([
      { plugin: first, bundle: "demo-viz-bundle" },
      { plugin: second, bundle: "demo-viz-2-bundle" },
    ]);

    await setupQueryBuilder(createCustomVizCard("table"));

    await userEvent.click(screen.getByTestId("viz-type-button"));
    await userEvent.click(
      await screen.findByRole("button", { name: /Custom visualizations/ }),
    );

    const sidebar = screen.getByTestId("chart-type-sidebar");
    expect(within(sidebar).getByText("demo-viz")).toBeInTheDocument();
    expect(within(sidebar).getByText("demo-viz-2")).toBeInTheDocument();
    expect(
      within(sidebar).getByRole("img", { name: "demo-viz-2" }),
    ).toBeInTheDocument();
  });
});
