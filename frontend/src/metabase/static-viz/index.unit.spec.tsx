/* eslint-disable testing-library/render-result-naming-convention -- RenderChart returns an SVG string, not a testing-library render result */
import type { RawSeries } from "metabase-types/api";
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

import { RenderChart } from "./index";

// the entry's GraalVM environment shim can't be installed over jsdom
jest.mock("./mock-environment", () => ({}));
// a build-time alias that jest doesn't resolve
jest.mock("ee-overrides", () => undefined, { virtual: true });

const makeOptions = () => ({
  tokenFeatures: createMockTokenFeatures({ whitelabel: true }),
  applicationColors: {},
  customFormatting: {},
  startOfWeek: null,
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

const getStaticSvg = (rawSeries: RawSeries): string =>
  RenderChart(rawSeries, {}, makeOptions());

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
              "sankey.edge_color": payload,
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
