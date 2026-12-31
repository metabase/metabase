import { normalizeNumber } from "./numbers";

describe("normalizeNumber", () => {
  it.each([
    [undefined, "1,234", "1234"],
    [undefined, "-1,234,567.5", "-1234567.5"],
    [".,", "1234.5", "1234.5"],
    [",.", "1.234", "1234"],
    [",.", "1.234,56", "1234.56"],
    [",.", "1,234", "1.234"],
    [", ", "1 234,5", "1234.5"],
    [", ", "1\u00a0234", "1234"],
    [".’", "1’234.5", "1234.5"],
    [".", "1234.5", "1234.5"],
    [".", "1,234.5", "1234.5"],
  ])("with separators %j reads %j as %j", (separators, text, expected) => {
    expect(normalizeNumber(text, separators)).toBe(expected);
  });

  it.each([
    [".,", "1,23"],
    [".,", "1, 234"],
    [".,", "$1,234"],
    [".,", "1.2.3"],
    [",.", "1.5"],
    [".", "1,23"],
    [".,", "Widget"],
    [".,", ""],
  ])("with separators %j keeps %j", (separators, text) => {
    expect(normalizeNumber(text, separators)).toBe(text);
  });
});
