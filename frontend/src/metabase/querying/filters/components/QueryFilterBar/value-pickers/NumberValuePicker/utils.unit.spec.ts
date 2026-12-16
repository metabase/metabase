import {
  getChangedValues,
  getSliderValues,
  isBinSelected,
  toNumber,
} from "./utils";

const HISTOGRAM = { min: 0, max: 100, step: 1, counts: [1, 2, 3, 4] };

const getSelectedBins = (operator: string, values: (number | null)[]) =>
  [
    { start: 0, end: 25, isLast: false },
    { start: 25, end: 50, isLast: false },
    { start: 50, end: 75, isLast: false },
    { start: 75, end: 100, isLast: true },
  ].map((bin) => isBinSelected(operator, values, bin));

describe("toNumber", () => {
  it.each([
    { value: 5, expected: 5 },
    { value: "2.5", expected: 2.5 },
    { value: "", expected: null },
    { value: "abc", expected: null },
  ])("reads $value as $expected", ({ value, expected }) => {
    expect(toNumber(value)).toBe(expected);
  });
});

describe("getSliderValues", () => {
  it("puts missing ends of a range at the ends of the data", () => {
    expect(getSliderValues("between", [], HISTOGRAM)).toEqual([0, 100]);
    expect(getSliderValues("between", [20, null], HISTOGRAM)).toEqual([
      20, 100,
    ]);
  });

  it("shows the last value of a filter with one thumb", () => {
    expect(getSliderValues("=", [20, 30], HISTOGRAM)).toEqual([30]);
    expect(getSliderValues(">", [], HISTOGRAM)).toEqual([0]);
  });
});

describe("getChangedValues", () => {
  it("replaces both ends of a range", () => {
    expect(getChangedValues("between", [10, 20], [15, 30])).toEqual([15, 30]);
  });

  it("replaces only the last value of a filter with one thumb", () => {
    expect(getChangedValues("=", [10, 20], [30])).toEqual([10, 30]);
    expect(getChangedValues(">", [], [30])).toEqual([30]);
  });
});

describe("isBinSelected", () => {
  it.each([
    {
      operator: "between",
      values: [30, 60],
      expected: [false, true, true, false],
    },
    { operator: "=", values: [30], expected: [false, true, false, false] },
    { operator: "=", values: [100], expected: [false, false, false, true] },
    { operator: "!=", values: [30], expected: [true, false, true, true] },
    { operator: ">", values: [50], expected: [false, false, true, true] },
    { operator: "<=", values: [50], expected: [true, true, false, false] },
    { operator: ">", values: [], expected: [false, false, false, false] },
    { operator: "between", values: [], expected: [true, true, true, true] },
  ])("$operator $values", ({ operator, values, expected }) => {
    expect(getSelectedBins(operator, values)).toEqual(expected);
  });
});
