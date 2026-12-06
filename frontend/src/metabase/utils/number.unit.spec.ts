import {
  compareNumberValues,
  multiplyDecimalString,
  parseNumber,
  parseNumberValue,
} from "./number";

describe("metabase/utils/number", () => {
  describe("parseNumberValue", () => {
    it("should return null for non-number values", () => {
      expect(parseNumberValue("")).toBeNull();
      expect(parseNumberValue(" ")).toBeNull();
      expect(parseNumberValue(" foo ")).toBeNull();
      expect(parseNumberValue(null)).toBeNull();
      expect(parseNumberValue("abc 123")).toBeNull();
    });

    it("should return null for numbers that are not finite", () => {
      expect(parseNumberValue("Infinity")).toBeNull();
      expect(parseNumberValue(Infinity)).toBeNull();
      expect(parseNumberValue("-Infinity")).toBeNull();
      expect(parseNumberValue(NaN)).toBeNull();
      expect(parseNumberValue("NaN")).toBeNull();
    });

    it("should return a value parsed as a float", () => {
      expect(parseNumberValue("123")).toBe(123);
      expect(parseNumberValue("123px")).toBe(123);
      expect(parseNumberValue("123.456")).toBe(123.456);
      expect(parseNumberValue("0")).toBe(0);
      expect(parseNumberValue(0)).toBe(0);
      expect(parseNumberValue(123)).toBe(123);
    });
  });

  describe("parseNumber", () => {
    it.each([
      { value: "", expectedValue: null },
      { value: " ", expectedValue: null },
      { value: "Infinity", expectedValue: null },
      { value: "-Infinity", expectedValue: null },
      { value: "NaN", expectedValue: null },
      { value: "0", expectedValue: 0 },
      { value: "10", expectedValue: 10 },
      { value: "-10", expectedValue: -10 },
      { value: "9007199254740993", expectedValue: 9007199254740993n },
      { value: "-9007199254740993", expectedValue: -9007199254740993n },
      { value: "10.1", expectedValue: 10.1 },
      { value: "-10.1", expectedValue: -10.1 },
      { value: "0.0000001", expectedValue: 1e-7 },
      {
        value: "12345678901234567890.1234567890",
        expectedValue: "12345678901234567890.1234567890",
      },
      {
        value: "-12345678901234567890.1234567890",
        expectedValue: "-12345678901234567890.1234567890",
      },
      {
        value: "+12345678901234567890.1234567890",
        expectedValue: "12345678901234567890.1234567890",
      },
      {
        value: "0.12345678901234567890",
        expectedValue: "0.12345678901234567890",
      },
      {
        value: ".12345678901234567890",
        expectedValue: "0.12345678901234567890",
      },
      {
        value: "12345678901234567890.",
        expectedValue: 12345678901234567890n,
      },
    ])('should parse "$value"', ({ value, expectedValue }) => {
      expect(parseNumber(value)).toBe(expectedValue);
    });
  });

  describe("compareNumberValues", () => {
    it("compares numbers, bigints, and large decimal strings accurately", () => {
      expect(
        compareNumberValues(
          "12345678901234567890.1234567890",
          "12345678901234567890.1234567891",
        ),
      ).toBe(-1);
      expect(
        compareNumberValues(
          "12345678901234567890.1234567891",
          "12345678901234567890.1234567890",
        ),
      ).toBe(1);
      expect(
        compareNumberValues(
          "12345678901234567890.1234567890",
          "12345678901234567890.123456789",
        ),
      ).toBe(0);
      expect(
        compareNumberValues(
          12345678901234567890n,
          "12345678901234567890.1234567890",
        ),
      ).toBe(-1);
      expect(
        compareNumberValues(
          "-12345678901234567891.5",
          "-12345678901234567890.5",
        ),
      ).toBe(-1);
      expect(compareNumberValues("9.5", "10.5")).toBe(-1);
    });
  });

  describe("multiplyDecimalString", () => {
    it("multiplies exact decimal strings without float rounding", () => {
      expect(
        multiplyDecimalString("12345678901234567890.1234567890", 2.5),
      ).toBe("30864197253086419725.3086419725");
      expect(
        multiplyDecimalString("-12345678901234567890.1234567890", 100),
      ).toBe("-1234567890123456789012.3456789");
      expect(multiplyDecimalString("12345678901234567890.1234567890", 0)).toBe(
        0,
      );
    });
  });
});
