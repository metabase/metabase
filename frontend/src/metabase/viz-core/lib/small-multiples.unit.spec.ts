import type {
  CardDisplayType,
  DatasetColumn,
  RawSeries,
  RowValues,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import {
  MAX_SMALL_MULTIPLES,
  getSmallMultiples,
  getSmallMultiplesNote,
  isSmallMultiplesCard,
} from "./small-multiples";

const PLAN = createMockColumn({ name: "plan", base_type: "type/Text" });
const WEEK = createMockColumn({ name: "week", base_type: "type/Date" });
const STATE = createMockColumn({ name: "state", base_type: "type/Text" });
const PEOPLE = createMockColumn({ name: "people", base_type: "type/Integer" });

const SETTINGS: VisualizationSettings = {
  "small_multiples.column": "plan",
  "graph.dimensions": ["week", "state"],
  "graph.metrics": ["people"],
};

const PRODUCT_ID = createMockColumn({
  name: "product_id",
  base_type: "type/Integer",
  remapped_to: "title",
});
const TITLE = createMockColumn({
  name: "title",
  base_type: "type/Text",
  remapped_from: "product_id",
});

type SetupOpts = {
  rows: RowValues[];
  untranslatedRows?: RowValues[];
  cols?: DatasetColumn[];
  settings?: VisualizationSettings;
  display?: CardDisplayType;
};

const createSeries = ({
  rows,
  untranslatedRows,
  cols = [PLAN, WEEK, STATE, PEOPLE],
  display = "bar",
}: SetupOpts): RawSeries => [
  {
    card: createMockCard({ display }),
    data: { ...createMockDatasetData({ cols, rows }), untranslatedRows },
  },
];

const setup = (opts: SetupOpts) =>
  getSmallMultiples(createSeries(opts), opts.settings ?? SETTINGS);

const getRows = (opts: SetupOpts) =>
  setup(opts)?.charts.map(({ series }) => series[0].data.rows);

describe("isSmallMultiplesCard", () => {
  it.each<{ display: CardDisplayType; column?: string; expected: boolean }>([
    { display: "bar", column: "plan", expected: true },
    { display: "combo", column: "plan", expected: true },
    { display: "bar", expected: false },
    { display: "pie", column: "plan", expected: false },
    { display: "scatter", column: "plan", expected: false },
  ])(
    "is $expected for a $display card whose column is $column",
    ({ display, column, expected }) => {
      const card = createMockCard({
        display,
        visualization_settings: { "small_multiples.column": column },
      });

      expect(isSmallMultiplesCard(card)).toBe(expected);
    },
  );

  it("is false for a card with no settings, as one opened from a URL can be", () => {
    expect(isSmallMultiplesCard({ display: "bar" })).toBe(false);
  });
});

describe("getSmallMultiples", () => {
  it("returns nothing when the settings name no column", () => {
    const multiples = setup({
      rows: [["Pro", "2026-01-05", "new", 3]],
      settings: { "graph.dimensions": ["week", "state"] },
    });

    expect(multiples).toBeNull();
  });

  it("returns nothing when the column isn't in the result", () => {
    const multiples = setup({
      rows: [["2026-01-05", "new", 3]],
      cols: [WEEK, STATE, PEOPLE],
    });

    expect(multiples).toBeNull();
  });

  it("returns nothing when the result has no rows", () => {
    expect(setup({ rows: [] })).toBeNull();
  });

  it.each<CardDisplayType>(["pie", "scatter", "row", "table"])(
    "returns nothing for a %s card",
    (display) => {
      expect(
        setup({ rows: [["Pro", "2026-01-05", "new", 3]], display }),
      ).toBeNull();
    },
  );

  it("returns nothing when the column is one of the chart's metrics", () => {
    const multiples = setup({
      rows: [["Pro", "2026-01-05", "new", 3]],
      settings: { ...SETTINGS, "small_multiples.column": "people" },
    });

    expect(multiples).toBeNull();
  });

  it("returns nothing for a card with several series", () => {
    const [single] = createSeries({ rows: [["Pro", "2026-01-05", "new", 3]] });

    expect(getSmallMultiples([single, single], SETTINGS)).toBeNull();
  });

  it("makes a chart per value of the column, in the order the values first appear", () => {
    const multiples = setup({
      rows: [
        ["Pro", "2026-01-05", "new", 3],
        ["Free", "2026-01-05", "new", 5],
        ["Pro", "2026-01-05", "dormant", 1],
      ],
    });

    expect(multiples?.column).toBe(PLAN);
    expect(multiples?.groupCount).toBe(2);
    expect(multiples?.charts.map(({ value }) => value)).toEqual([
      "Pro",
      "Free",
    ]);
    expect(multiples?.charts[0].series[0].data.rows).toEqual([
      ["Pro", "2026-01-05", "new", 3],
      ["Pro", "2026-01-05", "dormant", 1],
    ]);
  });

  describe("when the groups are the chart's series", () => {
    const setupStates = (settings: VisualizationSettings = {}) =>
      setup({
        cols: [WEEK, STATE, PEOPLE],
        rows: [
          ["2026-01-05", "dormant", -1],
          ["2026-01-05", "new", 3],
          ["2026-01-05", "returning", 5],
        ],
        settings: {
          ...SETTINGS,
          "small_multiples.column": "state",
          ...settings,
        },
      });

    const SERIES_SETTINGS: VisualizationSettings = {
      series_settings: { dormant: { title: "Went quiet" } },
      "graph.series_order": [
        { key: "new", name: "new", color: "", enabled: true },
        { key: "returning", name: "returning", color: "", enabled: false },
        { key: "dormant", name: "Went quiet", color: "", enabled: true },
      ],
    };

    it("follows the order and names of the series, without the hidden ones", () => {
      const multiples = setupStates(SERIES_SETTINGS);

      expect(
        multiples?.charts.map(({ value, label }) => [value, label]),
      ).toEqual([
        ["new", "new"],
        ["dormant", "Went quiet"],
      ]);
      expect(multiples?.groupCount).toBe(2);
    });

    it("puts groups that the series order lacks last", () => {
      const multiples = setupStates({
        "graph.series_order": [
          { key: "returning", name: "returning", color: "", enabled: true },
        ],
      });

      expect(multiples?.charts.map(({ value }) => value)).toEqual([
        "returning",
        "dormant",
        "new",
      ]);
    });

    it("ignores the series settings for groups of another column", () => {
      const multiples = setup({
        rows: [
          ["new", "2026-01-05", "new", 3],
          ["returning", "2026-01-05", "new", 5],
        ],
        settings: { ...SETTINGS, ...SERIES_SETTINGS },
      });

      expect(multiples?.charts.map(({ value }) => value)).toEqual([
        "new",
        "returning",
      ]);
    });
  });

  it("labels each chart as a legend would", () => {
    const multiples = setup({
      rows: [
        ["Pro", "2026-01-05", "new", 3],
        [null, "2026-01-05", "new", 5],
      ],
    });

    expect(multiples?.charts.map(({ label }) => label)).toEqual([
      "Pro",
      "(empty)",
    ]);
  });

  it("gives every chart a row for each date of the x-axis, in date order, without a metric value where it had none", () => {
    const rows = getRows({
      rows: [
        ["Pro", "2026-01-12", "new", 3],
        ["Pro", "2026-01-12", "dormant", 2],
        ["Free", "2026-01-19", "returning", 6],
        ["Free", "2026-01-05", "new", 5],
      ],
    });

    expect(rows).toEqual([
      [
        ["Pro", "2026-01-05", "new", null],
        ["Pro", "2026-01-12", "new", 3],
        ["Pro", "2026-01-12", "dormant", 2],
        ["Pro", "2026-01-19", "new", null],
      ],
      [
        ["Free", "2026-01-05", "new", 5],
        ["Free", "2026-01-12", "returning", null],
        ["Free", "2026-01-19", "returning", 6],
      ],
    ]);
  });

  it("orders a numeric x-axis by number", () => {
    const rows = getRows({
      rows: [
        ["Pro", 10, 3],
        ["Pro", 2, 4],
        ["Free", 7, 5],
      ],
      cols: [
        PLAN,
        createMockColumn({ name: "periods", base_type: "type/Integer" }),
        PEOPLE,
      ],
      settings: {
        "small_multiples.column": "plan",
        "graph.dimensions": ["periods"],
      },
    });

    expect(rows).toEqual([
      [
        ["Pro", 2, 4],
        ["Pro", 7, null],
        ["Pro", 10, 3],
      ],
      [
        ["Free", 2, null],
        ["Free", 7, 5],
        ["Free", 10, null],
      ],
    ]);
  });

  it("keeps the order the values first appear in on any other x-axis", () => {
    const rows = getRows({
      rows: [
        ["Pro", "Widget", 3],
        ["Pro", "Gadget", 4],
        ["Free", "Doohickey", 5],
      ],
      cols: [
        PLAN,
        createMockColumn({ name: "category", base_type: "type/Text" }),
        PEOPLE,
      ],
      settings: {
        "small_multiples.column": "plan",
        "graph.dimensions": ["category"],
      },
    });

    expect(rows).toEqual([
      [
        ["Pro", "Widget", 3],
        ["Pro", "Gadget", 4],
        ["Pro", "Doohickey", null],
      ],
      [
        ["Free", "Widget", null],
        ["Free", "Gadget", null],
        ["Free", "Doohickey", 5],
      ],
    ]);
  });

  it.each([
    { name: "has no x-axis column", dimensions: [] },
    { name: "is split by its x-axis column", dimensions: ["plan"] },
  ])("leaves the rows as they are when the chart $name", ({ dimensions }) => {
    const rows = getRows({
      rows: [
        ["Pro", "2026-01-12", "new", 3],
        ["Free", "2026-01-05", "new", 5],
      ],
      settings: {
        "small_multiples.column": "plan",
        "graph.dimensions": dimensions,
      },
    });

    expect(rows).toEqual([
      [["Pro", "2026-01-12", "new", 3]],
      [["Free", "2026-01-05", "new", 5]],
    ]);
  });

  it("makes no more charts than the limit, and counts every group", () => {
    const groupCount = MAX_SMALL_MULTIPLES + 3;
    const multiples = setup({
      rows: Array.from({ length: groupCount }, (_, index) => [
        `Plan ${index}`,
        "2026-01-05",
        "new",
        index,
      ]),
    });

    expect(multiples?.charts).toHaveLength(MAX_SMALL_MULTIPLES);
    expect(multiples?.charts.at(-1)?.value).toBe(
      `Plan ${MAX_SMALL_MULTIPLES - 1}`,
    );
    expect(multiples?.groupCount).toBe(groupCount);
  });

  describe("a column shown by the values of another column", () => {
    it("keeps the name of an x value in the row it adds for that value", () => {
      const rows = getRows({
        cols: [PLAN, PRODUCT_ID, PEOPLE, TITLE],
        settings: {
          "small_multiples.column": "plan",
          "graph.dimensions": ["product_id"],
          "graph.metrics": ["people"],
        },
        rows: [
          ["Pro", 1, 3, "Hat"],
          ["Pro", 2, 4, "Lamp"],
          ["Free", 1, 5, "Hat"],
        ],
      });

      expect(rows?.[1]).toEqual([
        ["Free", 1, 5, "Hat"],
        ["Free", 2, null, "Lamp"],
      ]);
    });

    it("labels each chart with the name of its group, and keeps the name in the rows it adds", () => {
      const multiples = setup({
        cols: [PRODUCT_ID, WEEK, PEOPLE, TITLE],
        settings: {
          "small_multiples.column": "product_id",
          "graph.dimensions": ["week"],
          "graph.metrics": ["people"],
        },
        rows: [
          [1, "2026-01-05", 3, "Hat"],
          [1, "2026-01-12", 4, "Hat"],
          [2, "2026-01-05", 5, "Lamp"],
        ],
      });

      expect(
        multiples?.charts.map(({ label, value }) => [label, value]),
      ).toEqual([
        ["Hat", 1],
        ["Lamp", 2],
      ]);
      expect(multiples?.charts[1].series[0].data.rows).toEqual([
        [2, "2026-01-05", 5, "Lamp"],
        [2, "2026-01-12", null, "Lamp"],
      ]);
    });
  });

  describe("a result with translated values", () => {
    it("splits the untranslated rows as it splits the rows, and adds the same rows to both", () => {
      const multiples = setup({
        untranslatedRows: [
          ["Pro", "2026-01-05", "new", 3],
          ["Free", "2026-01-05", "new", 5],
          ["Free", "2026-01-12", "new", 6],
        ],
        rows: [
          ["Profi", "2026-01-05", "neu", 3],
          ["Gratis", "2026-01-05", "neu", 5],
          ["Gratis", "2026-01-12", "neu", 6],
        ],
      });

      const [pro, free] = multiples?.charts ?? [];
      expect(pro.series[0].data).toMatchObject({
        rows: [
          ["Profi", "2026-01-05", "neu", 3],
          ["Profi", "2026-01-12", "neu", null],
        ],
        untranslatedRows: [
          ["Pro", "2026-01-05", "new", 3],
          ["Pro", "2026-01-12", "new", null],
        ],
      });
      expect(free.series[0].data.untranslatedRows).toEqual([
        ["Free", "2026-01-05", "new", 5],
        ["Free", "2026-01-12", "new", 6],
      ]);
    });

    it("shows the translated group, and keeps the value of the query for a filter", () => {
      const multiples = setup({
        untranslatedRows: [["Pro", "2026-01-05", "new", 3]],
        rows: [["Profi", "2026-01-05", "neu", 3]],
      });

      expect(multiples?.charts[0]).toMatchObject({
        label: "Profi",
        value: "Pro",
      });
    });

    it("keeps groups apart when their values translate to the same text", () => {
      const multiples = setup({
        untranslatedRows: [
          ["Pro", "2026-01-05", "new", 3],
          ["Plus", "2026-01-05", "new", 5],
        ],
        rows: [
          ["Premium", "2026-01-05", "neu", 3],
          ["Premium", "2026-01-05", "neu", 5],
        ],
      });

      expect(multiples?.charts.map(({ value }) => value)).toEqual([
        "Pro",
        "Plus",
      ]);
    });

    it("adds no untranslated rows to a result that has none", () => {
      const multiples = setup({ rows: [["Pro", "2026-01-05", "new", 3]] });

      expect(
        multiples?.charts[0].series[0].data.untranslatedRows,
      ).toBeUndefined();
    });
  });
});

describe("getSmallMultiplesNote", () => {
  it("says how many of the charts are drawn", () => {
    expect(getSmallMultiplesNote(12, 30)).toBe(
      "Showing the first 12 of 30 charts",
    );
  });
});
