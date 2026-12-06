import { getNumberOr } from "./row-values";

describe("getNumberOr", () => {
  it("returns a number as it is", () => {
    expect(getNumberOr(42, null)).toBe(42);
  });

  it.each([
    { value: "20000000000000000", expected: 20000000000000000 },
    { value: "2E+16", expected: 20000000000000000 },
  ])("reads the numeric string $value as a number", ({ value, expected }) => {
    expect(getNumberOr(value, null)).toBe(expected);
  });

  it.each(["", " ", "abc", null])("returns the replacement for %p", (value) => {
    expect(getNumberOr(value, null)).toBeNull();
  });
});
