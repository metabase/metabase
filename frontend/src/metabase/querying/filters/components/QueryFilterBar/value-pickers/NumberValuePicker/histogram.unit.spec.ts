import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import {
  createQuery,
  createQueryWithNumberFilter,
  findNumericColumn,
} from "../../../FilterPicker/test-utils";

import {
  HISTOGRAM_BIN_COUNT,
  getHistogramQuery,
  getRangeQuery,
  parseHistogramCounts,
  parseRange,
  roundToStep,
} from "./histogram";

const getDisplayNames = (query: Lib.Query, clauses: Lib.Clause[]) =>
  clauses.map((clause) => Lib.displayInfo(query, 0, clause).displayName);

describe("getRangeQuery", () => {
  it("asks for the min and the max of the column", () => {
    const query = createQuery();

    const rangeQuery = getRangeQuery(query, 0, findNumericColumn(query));

    expect(
      getDisplayNames(rangeQuery, Lib.aggregations(rangeQuery, 0)),
    ).toEqual(["Min of Total", "Max of Total"]);
    expect(Lib.breakouts(rangeQuery, 0)).toHaveLength(0);
  });

  it("keeps the filters", () => {
    const { query } = createQueryWithNumberFilter();

    const rangeQuery = getRangeQuery(query, 0, findNumericColumn(query));

    expect(getDisplayNames(rangeQuery, Lib.filters(rangeQuery, 0))).toEqual(
      getDisplayNames(query, Lib.filters(query, 0)),
    );
  });
});

describe("roundToStep", () => {
  it("rounds to the step without a float error", () => {
    expect(roundToStep(0.1 + 0.2, 0.1)).toBe(0.3);
    expect(roundToStep(12.34, 0.1)).toBe(12.3);
    expect(roundToStep(12.6, 1)).toBe(13);
  });
});

describe("parseRange", () => {
  it("rounds the range out to the step", () => {
    expect(parseRange([[8.9391, 159.349]], false)).toEqual({
      min: 8.9,
      max: 159.4,
      step: 0.1,
    });
  });

  it("uses a step of at least 1 for an integer column", () => {
    expect(parseRange([[0, 100]], true)).toEqual({ min: 0, max: 100, step: 1 });
    expect(parseRange([[1234, 5_000_000]], true)).toEqual({
      min: 1000,
      max: 5_000_000,
      step: 1000,
    });
  });

  it("returns nothing without two different numbers", () => {
    expect(parseRange([], false)).toBeNull();
    expect(parseRange([[null, null]], false)).toBeNull();
    expect(parseRange([[5, 5]], false)).toBeNull();
  });
});

describe("getHistogramQuery", () => {
  it("counts the rows by a bin of the column", () => {
    const query = createQuery();

    const histogramQuery = checkNotNull(
      getHistogramQuery(query, 0, findNumericColumn(query), {
        min: 0,
        max: 100,
        step: 1,
      }),
    );

    expect(Lib.expressions(histogramQuery, 0)).toHaveLength(1);
    expect(Lib.breakouts(histogramQuery, 0)).toHaveLength(1);
    expect(
      getDisplayNames(histogramQuery, Lib.aggregations(histogramQuery, 0)),
    ).toEqual(["Count"]);
  });
});

describe("parseHistogramCounts", () => {
  it("reads the count of each bin and fills the bins without rows", () => {
    const counts = parseHistogramCounts([
      [null, 4],
      [0, 5],
      [3, 2],
    ]);

    expect(counts).toHaveLength(HISTOGRAM_BIN_COUNT);
    expect(counts.slice(0, 5)).toEqual([5, 0, 0, 2, 0]);
  });

  it("puts the bins outside of the range into the nearest bin", () => {
    const counts = parseHistogramCounts([
      [-1, 4],
      [0, 5],
      [HISTOGRAM_BIN_COUNT - 1, 1],
      [HISTOGRAM_BIN_COUNT, 2],
    ]);

    expect(counts[0]).toBe(9);
    expect(counts.at(-1)).toBe(3);
  });
});
