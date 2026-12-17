import { getSmallMultiplesColumn } from "./small-multiples";

describe("getSmallMultiplesColumn", () => {
  it.each([
    { settings: { "small_multiples.column": "plan" }, expected: "plan" },
    { settings: { "small_multiples.column": "" }, expected: null },
    { settings: { "small_multiples.column": null }, expected: null },
    { settings: {}, expected: null },
    { settings: undefined, expected: null },
  ])("returns $expected for $settings", ({ settings, expected }) => {
    expect(getSmallMultiplesColumn(settings)).toBe(expected);
  });
});
