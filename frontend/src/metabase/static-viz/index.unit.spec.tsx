import type {
  Card,
  CardDisplayType,
  RawSeries,
  VisualizationSettings,
} from "metabase-types/api";
import type { ColorSettings } from "metabase-types/api/color-settings";
import { createMockCard } from "metabase-types/api/mocks/card";
import {
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks/dataset";
import { createMockTokenFeatures } from "metabase-types/api/mocks/settings";

import {
  INJECTED_COLOR,
  NESTED_IMAGE_COLOR,
  URL_PAINT,
} from "./lib/colors.unit.spec.fixtures";
import type { RenderChartOptions } from "./types";

import { renderChart } from "./index";

const INSTANCE_ACCENT_3 = "#ABCDEF";

const makeRawSeries = (colorName?: string): RawSeries<Card> => [
  {
    card: createMockCard({
      display: "bar",
      visualization_settings: {
        "graph.dimensions": ["Category"],
        "graph.metrics": ["Amount"],
        series_settings: {
          Amount: { color: "#EF8C8C", color_name: colorName },
        },
      },
    }),
    data: createMockDatasetData({
      cols: [
        createMockColumn({
          name: "Category",
          display_name: "Category",
          base_type: "type/Text",
        }),
        createMockColumn({
          name: "Amount",
          display_name: "Amount",
          base_type: "type/Integer",
          semantic_type: "type/Number",
        }),
      ],
      rows: [
        ["Soy", 20],
        ["Rye", 10],
      ],
    }),
  },
];

const makeOptions = (): RenderChartOptions => ({
  tokenFeatures: createMockTokenFeatures({ whitelabel: true }),
  applicationColors: { accent3: INSTANCE_ACCENT_3 },
  customFormatting: {},
  startOfWeek: null,
});

const getChartSvg = (colorName?: string) =>
  renderChart({
    rawSeries: makeRawSeries(colorName),
    dashcardSettings: {},
    options: makeOptions(),
  }).content;

describe("static viz chart colors", () => {
  it("paints a series recorded as a palette color with the instance's color", () => {
    expect(getChartSvg("accent3")).toContain(INSTANCE_ACCENT_3);
  });

  it("keeps the stored color of a series with no recorded palette color", () => {
    const svg = getChartSvg(undefined);

    expect(svg).toContain("#EF8C8C");
    expect(svg).not.toContain(INSTANCE_ACCENT_3);
  });
});

const remappedStackedRowSeries = (): RawSeries<Card> => [
  {
    card: createMockCard({
      display: "row",
      visualization_settings: {
        "graph.dimensions": ["team", "category_id"],
        "graph.metrics": ["sum"],
        "stackable.stack_type": "stacked",
      },
    }),
    data: createMockDatasetData({
      cols: [
        createMockColumn({
          name: "category_id",
          display_name: "Category ID",
          base_type: "type/Integer",
          semantic_type: "type/Category",
          remapped_to: "Category label",
        }),
        createMockColumn({
          name: "team",
          display_name: "Team",
          base_type: "type/Text",
        }),
        createMockColumn({
          name: "sum",
          display_name: "Sum",
          base_type: "type/Float",
          semantic_type: "type/Number",
        }),
        createMockColumn({
          name: "Category label",
          display_name: "Category label",
          base_type: "type/Text",
          remapped_from: "category_id",
        }),
      ],
      rows: [
        [1, "Team A", 10, "Type A"],
        [1, "Team B", 20, "Type A"],
        [2, "Team C", 30, "Type B"],
        [2, "Team D", 40, "Type B"],
      ],
    }),
  },
];

describe("static viz remapped row charts", () => {
  it("renders a stacked row chart with remapped category labels", () => {
    const { type, content } = renderChart({
      rawSeries: remappedStackedRowSeries(),
      dashcardSettings: {},
      options: makeOptions(),
    });

    expect(type).toBe("svg");
    expect(content).toContain("Type A");
    expect(content).toContain("Type B");
    expect(content).toContain("Team A");
  });
});

const CUSTOM_COLORS: ColorSettings = {
  brand: "#8A2BE2",
  filter: "#D2691E",
  summarize: "#228B22",
};

const CSS_ONLY_COLOR = /color-mix|var\(/;

const DISPLAYS: CardDisplayType[] = [
  "bar",
  "line",
  "area",
  "combo",
  "row",
  "scatter",
  "waterfall",
  "pie",
  "funnel",
  "treemap",
  "boxplot",
  "progress",
];

const makeDisplayRawSeries = (display: CardDisplayType): RawSeries<Card> =>
  makeRawSeries().map(({ data }) => ({
    card: createMockCard({ display }),
    data,
  }));

describe("static viz with custom brand, filter and summarize colors", () => {
  it.each(DISPLAYS)("renders %s chart in colors Batik can parse", (display) => {
    const { type, content } = renderChart({
      rawSeries: makeDisplayRawSeries(display),
      dashcardSettings: {},
      options: { ...makeOptions(), applicationColors: CUSTOM_COLORS },
    });

    expect(type).toBe("svg");
    expect(content).not.toMatch(CSS_ONLY_COLOR);
  });

  it("renders gauge in colors Batik can parse", () => {
    const { type, content } = renderChart({
      kind: "gauge",
      card: {
        visualization_settings: {
          "gauge.segments": [
            { min: 0, max: 50, color: "#ED6E6E", label: "" },
            { min: 50, max: 70, color: "#F9CF48", label: "" },
            { min: 70, max: 100, color: "#84BB4C", label: "" },
          ],
        },
      },
      data: {
        cols: [createMockColumn({ name: "75", base_type: "type/Integer" })],
        rows: [[75]],
      },
      tokenFeatures: makeOptions().tokenFeatures,
    });

    expect(type).toBe("svg");
    expect(content).not.toMatch(CSS_ONLY_COLOR);
  });
});

const PAYLOADS = [
  ["a nested data: image", NESTED_IMAGE_COLOR],
  ["an attribute break-out", INJECTED_COLOR],
  ["a url() paint", URL_PAINT],
];

const dimensionColumn = (name: string) =>
  createMockColumn({
    name,
    display_name: name,
    base_type: "type/Text",
  });

const metricColumn = (name: string) =>
  createMockColumn({
    name,
    display_name: name,
    base_type: "type/Integer",
    semantic_type: "type/Number",
  });

const getStaticSvg = (rawSeries: RawSeries<Card>) =>
  renderChart({ rawSeries, dashcardSettings: {}, options: makeOptions() })
    .content;

const expectNoInjectedPaint = (svg: string) => {
  expect(svg).toMatch(/^<svg/);
  expect(svg).not.toContain("<image");
  expect(svg).not.toMatch(/attacker\.example|INTERNAL_HOST/);
  expect(svg).not.toMatch(/(?:fill|stroke|color)\s*[=:]\s*["']?\s*url\(/);
};

describe("static viz colour settings", () => {
  it.each(PAYLOADS)(
    "renders a waterfall chart with colours set to %s without injected paint",
    (_label, payload) => {
      const svg = getStaticSvg([
        {
          card: createMockCard({
            display: "waterfall",
            visualization_settings: {
              "graph.dimensions": ["Category"],
              "graph.metrics": ["Amount"],
              "waterfall.increase_color": payload,
              "waterfall.decrease_color": payload,
              "waterfall.total_color": payload,
              "waterfall.show_total": true,
            },
          }),
          data: createMockDatasetData({
            cols: [dimensionColumn("Category"), metricColumn("Amount")],
            rows: [
              ["Soy", 20],
              ["Rye", -10],
            ],
          }),
        },
      ]);

      expectNoInjectedPaint(svg);
    },
  );

  it.each(PAYLOADS)(
    "renders a bar chart with series colours set to %s without injected paint",
    (_label, payload) => {
      const svg = getStaticSvg([
        {
          card: createMockCard({
            display: "bar",
            visualization_settings: {
              "graph.dimensions": ["Category"],
              "graph.metrics": ["Amount"],
              "graph.colors": [payload],
              series_settings: { Amount: { color: payload } },
            },
          }),
          data: createMockDatasetData({
            cols: [dimensionColumn("Category"), metricColumn("Amount")],
            rows: [
              ["Soy", 20],
              ["Rye", 10],
            ],
          }),
        },
      ]);

      expectNoInjectedPaint(svg);
    },
  );

  it.each(PAYLOADS)(
    "renders a sankey chart with colours set to %s without injected paint",
    (_label, payload) => {
      const svg = getStaticSvg([
        {
          card: createMockCard({
            display: "sankey",
            visualization_settings: {
              "sankey.source": "Source",
              "sankey.target": "Target",
              "sankey.value": "Amount",
              "sankey.edge_color":
                // Stored settings are not validated, so a card can hold any string
                payload as VisualizationSettings["sankey.edge_color"],
              "graph.other_category_color": payload,
            },
          }),
          data: createMockDatasetData({
            cols: [
              dimensionColumn("Source"),
              dimensionColumn("Target"),
              metricColumn("Amount"),
            ],
            rows: [
              ["Farm", "Mill", 20],
              ["Mill", "Bakery", 15],
            ],
          }),
        },
      ]);

      expectNoInjectedPaint(svg);
    },
  );
});
