import Color from "color";

import {
  createMockColumnRangeFormattingSetting,
  createMockNumericColumn,
} from "metabase-types/api/mocks";

import {
  OPERATOR_FORMATTER_FACTORIES,
  compileFormatter,
  extent,
  isEmptyString,
  isNonEmptyString,
  makeCellBackgroundGetter,
} from "./table_format";

describe("compileFormatter", () => {
  it("should return a function, even for unsupported operators", () => {
    const formatter = compileFormatter({
      type: "single",
      // Unjustified type cast. FIXME
      operator: "this-non-existant-operator-is-used-for-testing" as never,
      value: null,
      color: "#ffffff",
      columns: [],
      highlight_row: false,
    });

    expect(formatter).toBeDefined();
  });

  it("properly ignores empty string searches for all text formatters", () => {
    const textFormatters = [
      "!=",
      "contains",
      "does-not-contain",
      "starts-with",
      "ends-with",
    ] as const;

    textFormatters.forEach((factoryName) => {
      const factory = OPERATOR_FORMATTER_FACTORIES[factoryName]("", "#fff");
      expect(factory("foo")).toBeNull();
      expect(factory("")).toBeNull();
      expect(factory(0)).toBeNull();
    });
  });

  it("properly detects not equal text", () => {
    const formatter = OPERATOR_FORMATTER_FACTORIES["!="]("foo", "#fff");

    expect(formatter("")).toBe("#fff");
    expect(formatter("bar")).toBe("#fff");
    expect(formatter(0)).toBe("#fff");

    expect(formatter("foo")).toBe(null);
  });

  it("properly detects not equal numbers", () => {
    const formatter = OPERATOR_FORMATTER_FACTORIES["!="](17, "#fff");

    expect(formatter("foo")).toBe("#fff");
    expect(formatter(0)).toBe("#fff");
    expect(formatter(16)).toBe("#fff");

    expect(formatter(17)).toBe(null);
  });

  it("properly detects contains text", () => {
    const formatter = OPERATOR_FORMATTER_FACTORIES.contains("foo", "#fff");

    expect(formatter("fooBar")).toBe("#fff");
    expect(formatter("Barfoo")).toBe("#fff");
    expect(formatter("bARfooBaz")).toBe("#fff");

    expect(formatter("")).toBe(null);
    expect(formatter("Foo")).toBe(null);
    expect(formatter("Foobar")).toBe(null);
    expect(formatter("not")).toBe(null);
  });

  it("properly detects does-not-contain text", () => {
    const formatter = OPERATOR_FORMATTER_FACTORIES["does-not-contain"](
      "foo",
      "#fff",
    );

    expect(formatter("Foo")).toBe("#fff");
    expect(formatter("Foobar")).toBe("#fff");
    expect(formatter("not")).toBe("#fff");

    expect(formatter("")).toBe(null);
    expect(formatter("fooBar")).toBe(null);
    expect(formatter("Barfoo")).toBe(null);
    expect(formatter("bARfooBaz")).toBe(null);
  });

  it("properly detects starts with text", () => {
    const formatter = OPERATOR_FORMATTER_FACTORIES["starts-with"](
      "foo",
      "#fff",
    );

    expect(formatter("fooBar")).toBe("#fff");
    expect(formatter("foo")).toBe("#fff");
    expect(formatter("fool")).toBe("#fff");

    expect(formatter("")).toBe(null);
    expect(formatter("Foo")).toBe(null);
    expect(formatter("Barfoo")).toBe(null);
    expect(formatter("bARfooBaz")).toBe(null);
  });

  it("properly detects ends with text", () => {
    const formatter = OPERATOR_FORMATTER_FACTORIES["ends-with"]("foo", "#fff");

    expect(formatter("Barfoo")).toBe("#fff");
    expect(formatter("foo")).toBe("#fff");
    expect(formatter("baz.foo")).toBe("#fff");

    expect(formatter("")).toBe(null);
    expect(formatter("fooBar")).toBe(null);
    expect(formatter("food")).toBe(null);
    expect(formatter("foo ")).toBe(null);
  });
});

describe("isNonEmptyString", () => {
  it("should return true for non-empty strings", () => {
    expect(isNonEmptyString("foo")).toBe(true);
  });

  it("should return false for any non-strings", () => {
    expect(isNonEmptyString(1)).toBe(false);
    expect(isNonEmptyString(null)).toBe(false);
    expect(isNonEmptyString(undefined)).toBe(false);
    expect(isNonEmptyString([])).toBe(false);
  });

  it("should return false for an empty string", () => {
    expect(isNonEmptyString("")).toBe(false);
  });
});

describe("isEmptyString", () => {
  it("should return false for non-empty strings", () => {
    expect(isEmptyString("foo")).toBe(false);
  });

  it("should return false for any non-strings", () => {
    expect(isEmptyString(1)).toBe(false);
    expect(isEmptyString(null)).toBe(false);
    expect(isEmptyString(undefined)).toBe(false);
    expect(isEmptyString([])).toBe(false);
  });

  it("should return true for an empty string", () => {
    expect(isEmptyString("")).toBe(true);
  });
});

describe("extent", () => {
  it("should correctly compute the extents for each column", () => {
    const rows = [
      [-12, 4, 8],
      [0, -3, 2],
      [-1, 0, 17],
    ];

    expect(extent(rows, 0)).toEqual([-12, 0]);
    expect(extent(rows, 1)).toEqual([-3, 4]);
    expect(extent(rows, 2)).toEqual([2, 17]);
  });

  it("should ignore null and undefined values", () => {
    expect(extent([[null], [1], [undefined]], 0)).toEqual([1, 1]);
  });
});

describe("compileFormatter with extreme ranges", () => {
  it("should handle color ranges with extreme numeric scales", () => {
    const formatter = compileFormatter(
      {
        type: "range",
        columns: ["value"],
        colors: ["#FFFFFF", "#88BF4D"],
        min_type: "custom",
        min_value: 0,
        max_type: "custom",
        max_value: 1000000000,
      },
      "value",
      { value: [0, 1000000000] },
    );

    [0, 1, 10, 100, 1000, 500000000, 1000000000].forEach((val) => {
      const color = formatter(val);
      expect(color).not.toBeNull();

      // Ensure the color can be parsed by Color library (no scientific notation issues)
      expect(() => Color(color ?? "")).not.toThrow();
    });
  });

  it("should clamp alpha values to prevent scientific notation", () => {
    const formatter = compileFormatter(
      {
        type: "range",
        columns: ["value"],
        colors: ["rgba(255, 255, 255, 0.0000001)", "rgba(255, 255, 255, 1)"], // Alpha below MIN_ALPHA threshold
        min_type: "custom",
        min_value: 0,
        max_type: "custom",
        max_value: 1000000,
      },
      "value",
      { value: [0, 1] },
    );

    [0, 1, 999999].forEach((val) => {
      const color = formatter(val);
      expect(color).not.toBeNull();
      expect(color).not.toMatch(/e[+-]\d+/i);
      const colorObject = Color(color ?? "");
      expect(colorObject.alpha()).toBeLessThan(0.75);
    });

    const colorMin = formatter(0);
    expect(colorMin).not.toBeNull();
    expect(colorMin).toBe("rgba(255, 255, 255, 0.000001)");

    const colorMax = formatter(1000000);
    expect(colorMax).not.toBeNull();
    expect(colorMax).toBe("rgba(255, 255, 255, 0.75)");
  });
});

describe("makeCellBackgroundGetter", () => {
  it("returns null when there are no formatting rules", () => {
    const getter = makeCellBackgroundGetter(
      [[1]],
      [createMockNumericColumn({ name: "score" })],
      [],
      false,
    );

    expect(getter(1, 0, "score")).toBeNull();
  });

  it("returns null when no formatting rule matches the cell", () => {
    const getter = makeCellBackgroundGetter(
      [[1]],
      [
        createMockNumericColumn({ name: "score" }),
        createMockNumericColumn({ name: "total" }),
      ],
      [createMockColumnRangeFormattingSetting({ columns: ["score"] })],
      false,
    );

    expect(getter(1, 0, "score")).not.toBeNull();
    expect(getter(1, 0, "total")).toBeNull();
  });

  it("saturates values outside custom bounds when there is one range rule (#77957)", () => {
    const getter = makeCellBackgroundGetter(
      [[-0.1], [0], [0.6], [0.8]],
      [createMockNumericColumn({ name: "score" })],
      [
        createMockColumnRangeFormattingSetting({
          columns: ["score"],
          colors: ["#ff0000", "#00ff00"],
          min_type: "custom",
          min_value: 0,
          max_type: "custom",
          max_value: 0.6,
        }),
      ],
      false,
    );

    expect(getter(-0.1, 0, "score")).toBe(getter(0, 1, "score"));
    expect(getter(0.8, 3, "score")).toBe(getter(0.6, 2, "score"));
  });

  it("saturates values when range rules target different columns (#77957)", () => {
    const getter = makeCellBackgroundGetter(
      [
        [0.6, 0.6],
        [0.8, 0.8],
      ],
      [
        createMockNumericColumn({ name: "score" }),
        createMockNumericColumn({ name: "total" }),
      ],
      [
        createMockColumnRangeFormattingSetting({
          columns: ["score"],
          min_type: "custom",
          min_value: 0,
          max_type: "custom",
          max_value: 0.6,
        }),
        createMockColumnRangeFormattingSetting({
          columns: ["total"],
          min_type: "custom",
          min_value: 0,
          max_type: "custom",
          max_value: 0.6,
        }),
      ],
      false,
    );

    expect(getter(0.8, 1, "score")).toBe(getter(0.6, 0, "score"));
    expect(getter(0.8, 1, "total")).toBe(getter(0.6, 0, "total"));
  });

  it("applies each range rule to values in its own range when ranges do not overlap (#75933)", () => {
    const getter = makeCellBackgroundGetter(
      [[-1000], [1000]],
      [createMockNumericColumn({ name: "score" })],
      [
        createMockColumnRangeFormattingSetting({
          columns: ["score"],
          colors: ["#ff0000", "#ffffff"],
          min_type: "custom",
          min_value: -1800,
          max_type: "custom",
          max_value: 0,
        }),
        createMockColumnRangeFormattingSetting({
          columns: ["score"],
          colors: ["#ffffff", "#00ff00"],
          min_type: "custom",
          min_value: 0,
          max_type: "custom",
          max_value: 1800,
        }),
      ],
      false,
    );

    const negativeColor = Color(getter(-1000, 0, "score") ?? "");
    const positiveColor = Color(getter(1000, 1, "score") ?? "");

    expect(negativeColor.red()).toBeGreaterThan(negativeColor.green());
    expect(positiveColor.green()).toBeGreaterThan(positiveColor.red());
  });
});
