import Color from "color";

import type { DatasetData, RowValues } from "metabase-types/api";
import {
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import type { CohortCell, CohortGrid } from "./types";
import {
  getCellColors,
  getCellValue,
  getCohortColumnIndexes,
  getScaleMaxes,
  pivotCohorts,
} from "./utils";

const COLUMN_NAMES = [
  "cohort",
  "offset",
  "cohort_size",
  "retained",
  "avg_events",
];

const createData = (
  rows: RowValues[],
  columnNames: string[] = COLUMN_NAMES,
): DatasetData =>
  createMockDatasetData({
    cols: columnNames.map((name) => createMockColumn({ name })),
    rows,
  });

const JANUARY = "2026-01-05T00:00:00Z";
const FEBRUARY = "2026-02-02T00:00:00Z";

const TRIANGLE = createData([
  [JANUARY, 0, 10, 10, 4],
  [JANUARY, 1, 10, 5, 2.5],
  [JANUARY, 2, 10, 2, null],
  [FEBRUARY, 0, 20, 20, 3],
  [FEBRUARY, 1, 20, 4, 1],
]);

const EVENTS_TOOLTIP = {
  name: "avg_events",
  title: "Events per returning person",
};

const createCell = (opts: Partial<CohortCell> = {}): CohortCell => ({
  offset: 0,
  retained: 5,
  size: 10,
  details: [],
  ...opts,
});

const createGrid = (retainedByRow: (number | null)[][]): CohortGrid => ({
  offsets: retainedByRow[0].map((_retained, offset) => offset),
  rows: retainedByRow.map((retainedByOffset, rowIndex) => ({
    cohort: rowIndex,
    initialCount: 10,
    cells: new Map(
      retainedByOffset.flatMap((retained, offset) =>
        retained === null
          ? []
          : [[offset, createCell({ offset, retained, size: 10 })]],
      ),
    ),
  })),
});

describe("getCohortColumnIndexes", () => {
  it("finds the columns by name, wherever they are", () => {
    const { cols } = createData(
      [],
      ["retained", "extra", "cohort", "cohort_size", "offset"],
    );

    expect(getCohortColumnIndexes(cols)).toEqual({
      cohort: 2,
      offset: 4,
      cohort_size: 3,
      retained: 0,
    });
  });

  it.each(["cohort", "offset", "cohort_size", "retained"])(
    "gives nothing without the %s column",
    (missing) => {
      const { cols } = createData(
        [],
        COLUMN_NAMES.filter((name) => name !== missing),
      );

      expect(getCohortColumnIndexes(cols)).toBeNull();
    },
  );
});

describe("pivotCohorts", () => {
  it("makes a row per cohort, in the order the cohorts first appear", () => {
    const grid = pivotCohorts(TRIANGLE);

    expect(grid.rows.map((row) => row.cohort)).toEqual([JANUARY, FEBRUARY]);
    expect(grid.offsets).toEqual([0, 1, 2]);
  });

  it("gives each cell its count and the size it's a share of", () => {
    const [january] = pivotCohorts(TRIANGLE).rows;

    expect(january.cells.get(1)).toEqual({
      offset: 1,
      retained: 5,
      size: 10,
      details: [],
    });
  });

  it("has no cell for a period the result has no row for", () => {
    const [january, february] = pivotCohorts(TRIANGLE).rows;

    expect([...january.cells.keys()]).toEqual([0, 1, 2]);
    expect([...february.cells.keys()]).toEqual([0, 1]);
    expect(february.cells.has(2)).toBe(false);
  });

  it("takes the initial count from the first period, whatever the row order", () => {
    const shuffled = createData([
      [JANUARY, 2, 8, 2, null],
      [JANUARY, 0, 10, 10, null],
      [JANUARY, 1, 9, 5, null],
    ]);

    const { rows, offsets } = pivotCohorts(shuffled);

    expect(rows[0].initialCount).toBe(10);
    expect(offsets).toEqual([0, 1, 2]);
  });

  it("has no initial count for a cohort without its first period", () => {
    const data = createData([[JANUARY, 1, 9, 5, null]]);

    expect(pivotCohorts(data).rows[0].initialCount).toBeNull();
  });

  it("reads numbers the database sends as strings", () => {
    const data = createData([[JANUARY, "1", "10", "5", "2.5"]]);

    const [row] = pivotCohorts(data, [EVENTS_TOOLTIP]).rows;

    expect(row.cells.get(1)).toMatchObject({
      offset: 1,
      retained: 5,
      size: 10,
      details: [{ title: EVENTS_TOOLTIP.title, value: 2.5 }],
    });
  });

  it.each([
    ["no offset", [JANUARY, null, 10, 5, null]],
    ["no count", [JANUARY, 1, 10, null, null]],
    ["no size", [JANUARY, 1, null, 5, null]],
    ["an offset that isn't a number", [JANUARY, "later", 10, 5, null]],
  ])("leaves out a row with %s", (_description, row) => {
    const data = createData([[JANUARY, 0, 10, 10, null], row]);

    const { rows, offsets } = pivotCohorts(data);

    expect(offsets).toEqual([0]);
    expect([...rows[0].cells.keys()]).toEqual([0]);
  });

  it("gives nothing when a column is missing", () => {
    const data = createData(
      [[JANUARY, 0, 10]],
      ["cohort", "offset", "cohort_size"],
    );

    expect(pivotCohorts(data)).toEqual({ rows: [], offsets: [] });
  });

  describe("tooltip details", () => {
    it("gives a cell a line for each tooltip column, with its column", () => {
      const [january] = pivotCohorts(TRIANGLE, [EVENTS_TOOLTIP]).rows;

      expect(january.cells.get(1)?.details).toEqual([
        {
          title: EVENTS_TOOLTIP.title,
          value: 2.5,
          column: TRIANGLE.cols[4],
        },
      ]);
    });

    it("leaves out a line with no value, like an average over nobody", () => {
      const [january] = pivotCohorts(TRIANGLE, [EVENTS_TOOLTIP]).rows;

      expect(january.cells.get(2)?.details).toEqual([]);
    });

    it("ignores a tooltip column the result doesn't have", () => {
      const [january] = pivotCohorts(TRIANGLE, [
        { name: "avg_sessions", title: "Sessions per returning person" },
      ]).rows;

      expect(january.cells.get(0)?.details).toEqual([]);
    });
  });
});

describe("getCellValue", () => {
  it("gives the count", () => {
    expect(getCellValue(createCell({ retained: 5, size: 20 }), "counts")).toBe(
      5,
    );
  });

  it("gives the share of the cell's own size", () => {
    expect(getCellValue(createCell({ retained: 5, size: 20 }), "percent")).toBe(
      0.25,
    );
  });

  it("gives no share of an empty cohort", () => {
    expect(getCellValue(createCell({ retained: 0, size: 0 }), "percent")).toBe(
      0,
    );
  });
});

describe("getScaleMaxes", () => {
  const GRID = createGrid([
    [10, 6, 2],
    [10, 3, null],
  ]);

  it("shades percents against 100% across the table", () => {
    expect([...getScaleMaxes(GRID, "percent", "table")]).toEqual([
      [0, 1],
      [1, 1],
      [2, 1],
    ]);
  });

  it("shades counts against the largest count of the table", () => {
    expect([...getScaleMaxes(GRID, "counts", "table")]).toEqual([
      [0, 10],
      [1, 10],
      [2, 10],
    ]);
  });

  it("shades each column against its own largest percent", () => {
    expect([...getScaleMaxes(GRID, "percent", "column")]).toEqual([
      [0, 1],
      [1, 0.6],
      [2, 0.2],
    ]);
  });

  it("shades each column against its own largest count", () => {
    expect([...getScaleMaxes(GRID, "counts", "column")]).toEqual([
      [0, 10],
      [1, 6],
      [2, 2],
    ]);
  });

  it("has no maximum for a column where nobody came back", () => {
    const grid = createGrid([[10, 0]]);

    expect(getScaleMaxes(grid, "counts", "column").get(1)).toBe(0);
  });
});

describe("getCellColors", () => {
  const DARK = "#2D4E8A";
  const LIGHT = "#F9D45C";

  const getOpacity = (background: string) => Color(background).alpha();

  it("tints the base color more for a larger share of the maximum", () => {
    const low = getCellColors(1, 10, DARK);
    const high = getCellColors(9, 10, DARK);

    expect(getOpacity(low.background)).toBeLessThan(
      getOpacity(high.background),
    );
  });

  it("keeps a faint tint at zero, and the full color at the maximum", () => {
    expect(getOpacity(getCellColors(0, 10, DARK).background)).toBeCloseTo(0.06);
    expect(getOpacity(getCellColors(10, 10, DARK).background)).toBeCloseTo(1);
  });

  it("doesn't go past the full color above the maximum", () => {
    expect(getCellColors(15, 10, DARK)).toEqual(getCellColors(10, 10, DARK));
  });

  it("uses the faint tint when the maximum is zero", () => {
    expect(getCellColors(0, 0, DARK)).toEqual(getCellColors(0, 10, DARK));
  });

  it("uses light text only on a strong tint of a dark color", () => {
    expect(getCellColors(9, 10, DARK).isLightText).toBe(true);
    expect(getCellColors(2, 10, DARK).isLightText).toBe(false);
    expect(getCellColors(9, 10, LIGHT).isLightText).toBe(false);
  });
});
