import { registerVisualizations } from "metabase/visualizations/register";
import {
  getComputedSettingsForSeries,
  getSensibleDisplays,
} from "metabase/viz-core";
import type { Series, VisualizationSettings } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockSingleSeries,
} from "metabase-types/api/mocks";

import { COHORT_TABLE_DEFINITION } from "./definition";

registerVisualizations();

const COLUMN_NAMES = [
  "__mb_cohort",
  "__mb_offset",
  "__mb_cohort_size",
  "__mb_retained",
];

type CreateSeriesOpts = {
  columnNames?: string[];
  settings?: VisualizationSettings;
};

const createSeries = ({
  columnNames = COLUMN_NAMES,
  settings = {},
}: CreateSeriesOpts = {}): Series => [
  createMockSingleSeries(
    createMockCard({ display: "cohort", visualization_settings: settings }),
    createMockDataset({
      data: createMockDatasetData({
        cols: columnNames.map((name) => createMockColumn({ name })),
        rows: [
          ["2026-01-04", 0, 10, 10],
          ["2026-01-04", 1, 10, 5],
        ],
      }),
    }),
  ),
];

describe("COHORT_TABLE_DEFINITION", () => {
  describe("checkRenderable", () => {
    it("accepts a result with the cohort columns", () => {
      expect(() =>
        COHORT_TABLE_DEFINITION.checkRenderable(createSeries(), {}),
      ).not.toThrow();
    });

    it("names the columns a result is missing", () => {
      const series = createSeries({
        columnNames: ["__mb_cohort", "__mb_retained"],
      });

      expect(() => COHORT_TABLE_DEFINITION.checkRenderable(series, {})).toThrow(
        "The cohort table needs these columns: __mb_offset, __mb_cohort_size",
      );
    });
  });

  it("isn't offered as a display for a result it can render", () => {
    expect(getSensibleDisplays(createSeries())).not.toContain("cohort");
  });

  describe("settings", () => {
    it("has a default for every setting", () => {
      expect(getComputedSettingsForSeries(createSeries())).toMatchObject({
        "cohort.value_format": "percent",
        "cohort.tooltip_columns": [],
        "cohort.color_scale": "table",
        "cohort.show_initial_count": true,
        "cohort.density": "loose",
        "cohort.period_unit": null,
      });
    });

    it("keeps stored values it knows", () => {
      const settings = {
        "cohort.value_format": "counts",
        "cohort.tooltip_columns": ["__mb_avg_events"],
        "cohort.color": "#F9D45C",
        "cohort.color_scale": "column",
        "cohort.show_initial_count": false,
        "cohort.density": "compact",
        "cohort.period_unit": "week",
      };

      expect(
        getComputedSettingsForSeries(createSeries({ settings })),
      ).toMatchObject(settings);
    });

    it("uses the default in place of a stored value it doesn't know", () => {
      const settings = {
        "cohort.value_format": "ratio",
        "cohort.tooltip_columns": [{ name: "__mb_avg_events" }],
        "cohort.color": "banana",
        "cohort.color_scale": "row",
        "cohort.show_initial_count": "hide",
        "cohort.density": "tiny",
        "cohort.period_unit": "fortnight",
      };
      const defaults = getComputedSettingsForSeries(createSeries());

      expect(
        getComputedSettingsForSeries(createSeries({ settings })),
      ).toMatchObject({
        "cohort.value_format": "percent",
        "cohort.tooltip_columns": [],
        "cohort.color": defaults["cohort.color"],
        "cohort.color_scale": "table",
        "cohort.show_initial_count": true,
        "cohort.density": "loose",
        "cohort.period_unit": null,
      });
    });
  });
});
