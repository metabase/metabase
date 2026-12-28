import {
  deserializeBooleanParameterValue,
  deserializeNumberParameterValue,
  deserializeStringParameterValue,
  deserializeTemporalUnitParameterValue,
  serializeNumberParameterValue,
} from "./parsing";

describe("string parameters", () => {
  it.each([
    { value: ["abc"], expectedValue: ["abc"] },
    { value: ["a", "b", "", "c"], expectedValue: ["a", "b", "c"] },
    { value: [1, 2, 3], expectedValue: ["1", "2", "3"] },
    { value: [true, false], expectedValue: ["true", "false"] },
  ])("should deserialize $value", ({ value, expectedValue }) => {
    expect(deserializeStringParameterValue(value)).toEqual(expectedValue);
  });

  it.each([null, undefined, "", [""]])(
    "should ignore invalid value %s",
    (value) => {
      expect(deserializeStringParameterValue(value)).toEqual([]);
    },
  );
});

describe("number parameters", () => {
  it.each([
    { value: [0], expectedValue: [0] },
    { value: [1], expectedValue: [1] },
    { value: [-1], expectedValue: [-1] },
    { value: [10.1], expectedValue: [10.1] },
    { value: [-10.1], expectedValue: [-10.1] },
    { value: [10, 9007199254740993n], expectedValue: [10, "9007199254740993"] },
    { value: [10, 20], expectedValue: [10, 20] },
    { value: [10, null], expectedValue: [10, null] },
    { value: [null, 20], expectedValue: [null, 20] },
  ])("should serialize $value", ({ value, expectedValue }) => {
    expect(serializeNumberParameterValue(value)).toEqual(expectedValue);
  });

  describe.each(["number/=", "number/!=", "number/>=", "number/<="])(
    "%s",
    (type) => {
      it.each([
        { value: 1, expectedValue: [1] },
        { value: "1", expectedValue: [1] },
        { value: 1.5, expectedValue: [1.5] },
        { value: "1.5", expectedValue: [1.5] },
        {
          value: ["9007199254740993"],
          expectedValue: [9007199254740993n],
        },
      ])("should deserialize $value", ({ value, expectedValue }) => {
        expect(deserializeNumberParameterValue(type, value)).toEqual(
          expectedValue,
        );
      });
    },
  );

  describe.each(["number/=", "number/!="])("%s", (type) => {
    it.each([
      { value: [1, 2, 3], expectedValue: [1, 2, 3] },
      { value: ["1", "2", "3"], expectedValue: [1, 2, 3] },
      {
        value: ["9007199254740993", "9007199254740995"],
        expectedValue: [9007199254740993n, 9007199254740995n],
      },
      {
        value: [10, "9007199254740993"],
        expectedValue: [10, 9007199254740993n],
      },
    ])("should deserialize $value", ({ value, expectedValue }) => {
      expect(deserializeNumberParameterValue(type, value)).toEqual(
        expectedValue,
      );
    });
  });

  describe.each(["number/between"])("%s", (type) => {
    it.each([
      {
        value: [10, "9007199254740993"],
        expectedValue: [10, 9007199254740993n],
      },
      {
        value: ["9007199254740993", "9007199254740995"],
        expectedValue: [9007199254740993n, 9007199254740995n],
      },
      { value: [10, 20], expectedValue: [10, 20] },
      { value: [10, null], expectedValue: [10, null] },
      {
        value: ["9007199254740993", null],
        expectedValue: [9007199254740993n, null],
      },
      { value: [null, 20], expectedValue: [null, 20] },
      {
        value: [null, "9007199254740993"],
        expectedValue: [null, 9007199254740993n],
      },
    ])("should deserialize $value", ({ value, expectedValue }) => {
      expect(deserializeNumberParameterValue(type, value)).toEqual(
        expectedValue,
      );
    });
  });

  describe.each(["number/=", "number/!=", "number/>=", "number/<="])(
    "%s",
    (type) => {
      it.each([
        null,
        undefined,
        "",
        [""],
        ["abc"],
        NaN,
        [NaN],
        [true, false],
        [null, null],
      ])("should ignore invalid value %s", (value) => {
        expect(deserializeNumberParameterValue(type, value)).toEqual([]);
      });
    },
  );
});

describe("boolean parameters", () => {
  it.each([
    { value: true, expectedValue: [true] },
    { value: false, expectedValue: [false] },
    { value: [true, false], expectedValue: [true, false] },
    { value: "true", expectedValue: [true] },
    { value: "false", expectedValue: [false] },
    { value: ["true", "false"], expectedValue: [true, false] },
  ])("should deserialize $value", ({ value, expectedValue }) => {
    expect(deserializeBooleanParameterValue(value)).toEqual(expectedValue);
  });

  it.each([null, undefined, "", [""], ["abc"], 1, NaN, [NaN]])(
    "should ignore invalid value %s",
    (value) => {
      expect(deserializeBooleanParameterValue(value)).toEqual([]);
    },
  );
});

describe("temporal unit parameters", () => {
  it.each([
    { value: "day", expectedValue: "day" },
    { value: "year", expectedValue: "year" },
    { value: "day-of-year", expectedValue: "day-of-year" },
  ])("should deserialize $value", ({ value, expectedValue }) => {
    expect(deserializeTemporalUnitParameterValue(value)).toEqual(expectedValue);
  });

  it.each([null, undefined, "", [""], ["abc"], ["year"], 1, NaN, [NaN]])(
    "should ignore invalid value %s",
    (value) => {
      expect(deserializeTemporalUnitParameterValue(value)).toEqual(null);
    },
  );
});
