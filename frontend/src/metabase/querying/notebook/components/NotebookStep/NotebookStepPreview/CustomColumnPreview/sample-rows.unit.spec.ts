import type { RowValues } from "metabase-types/api";

import { sampleRowIndexes } from "./sample-rows";

const COUNT = 10;

describe("sampleRowIndexes", () => {
  it("returns every row in query order when there are no more rows than the count", () => {
    const rows = [
      [3, "b"],
      [1, "a"],
      [2, "b"],
    ];

    expect(sampleRowIndexes(rows, 1, COUNT)).toEqual([0, 1, 2]);
  });

  it("shows every outcome when there are fewer outcomes than the count, in query order", () => {
    const getOutcome = (index: number) => {
      if (index === 41) {
        return "rare";
      }
      return index % 2 === 0 ? "even" : "odd";
    };
    const rows = Array.from({ length: 60 }, (_, index) => [
      index,
      getOutcome(index),
    ]);

    const indexes = sampleRowIndexes(rows, 1, COUNT);

    expect(indexes).toHaveLength(COUNT);
    expect(new Set(indexes.map((index) => rows[index][1]))).toEqual(
      new Set(["even", "odd", "rare"]),
    );
    expect(indexes).toEqual([...indexes].sort((a, b) => a - b));
  });

  it("spreads a numeric result from its smallest to its largest value, with one empty result", () => {
    const rows: RowValues[] = Array.from({ length: 200 }, (_, index) => [
      index,
      index % 50 === 7 ? null : (index * 37) % 199,
    ]);
    const values = rows.map((row) => row[1]);
    const numbers = values.filter((value) => typeof value === "number");

    const indexes = sampleRowIndexes(rows, 1, COUNT);
    const shownValues = indexes.map((index) => values[index]);

    expect(indexes).toHaveLength(COUNT);
    expect(shownValues).toContain(Math.min(...numbers));
    expect(shownValues).toContain(Math.max(...numbers));
    expect(shownValues.filter((value) => value === null)).toHaveLength(1);
  });

  it("spreads over different values when one value fills most rows", () => {
    const rows: RowValues[] = [
      ...Array.from({ length: 187 }, (_, index) => [index, 0]),
      ...Array.from({ length: 12 }, (_, index) => [187 + index, index + 1]),
      [199, null],
    ];

    const shownValues = sampleRowIndexes(rows, 1, COUNT).map(
      (index) => rows[index][1],
    );

    expect(new Set(shownValues).size).toBe(COUNT);
    expect(shownValues).toEqual(expect.arrayContaining([0, 12, null]));
  });

  it("shows different outcomes of several calculated columns when there are more outcomes than the count", () => {
    const rows = Array.from({ length: 200 }, (_, index) => [
      index,
      `label ${index % 40}`,
      index % 3,
    ]);

    const indexes = sampleRowIndexes(rows, 1, COUNT);

    expect(indexes).toHaveLength(COUNT);
    const outcomes = indexes.map((index) =>
      JSON.stringify(rows[index].slice(1)),
    );
    expect(new Set(outcomes).size).toBe(COUNT);
  });

  it("picks the same rows in the same order for the same result", () => {
    const rows = Array.from({ length: 200 }, (_, index) => [
      1000 + index,
      (index * 7919) % 13,
      index % 5 === 0 ? null : `group ${index % 23}`,
    ]);

    const first = sampleRowIndexes(rows, 1, COUNT);
    const second = sampleRowIndexes(structuredClone(rows), 1, COUNT);

    expect(second).toEqual(first);
  });

  it("keeps composite keys in query order while it alternates the outcomes", () => {
    // order id and line number form the key, then price and a calculated discount
    const rows = Array.from({ length: 200 }, (_, index) => [
      Math.floor(index / 4) + 1,
      (index % 4) + 1,
      (index * 13) % 97,
      (index * 13) % 97 > 50 ? "discount" : "full price",
    ]);

    const keys = sampleRowIndexes(rows, 3, COUNT).map((index) =>
      rows[index].slice(0, 2),
    );

    // the sample alternates full price rows (0-3, 8) and discount rows (4-7, 12)
    expect(keys).toEqual([
      [1, 1],
      [1, 2],
      [1, 3],
      [1, 4],
      [2, 1],
      [2, 2],
      [2, 3],
      [2, 4],
      [3, 1],
      [4, 1],
    ]);
  });

  it("picks grouped rows without a key in query order, also repeated rows", () => {
    // a summarized source: a breakout, a count, and a calculated column, with repeated rows
    const rows = Array.from({ length: 120 }, (_, index) => [
      `2024-0${(index % 3) + 1}`,
      index % 6,
      index % 6 > 2 ? "high" : "low",
    ]);

    const indexes = sampleRowIndexes(rows, 2, COUNT);

    expect(rows[6]).toEqual(rows[0]);
    expect(indexes).toEqual([0, 1, 2, 3, 4, 5, 6, 7, 9, 10]);
  });
});
