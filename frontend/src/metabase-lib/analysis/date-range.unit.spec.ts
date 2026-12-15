import { parseDateRange } from "./date-range";

describe("parseDateRange", () => {
  it.each([
    ["a relative range", "past90days", { type: "relative", unit: "day" }],
    ["the current period", "thismonth", { type: "relative", unit: "month" }],
    ["a single day", "2026-01-02", { type: "specific", operator: "=" }],
    [
      "a range of days",
      "2026-01-02~2026-03-04",
      { type: "specific", operator: "between" },
    ],
    ["excluded days", "exclude-days-Mon", { type: "exclude" }],
  ])("reads %s", (_name, dateRange, value) => {
    expect(parseDateRange(dateRange)).toMatchObject(value);
  });

  it.each([
    ["a month", "2026-04"],
    ["a quarter", "Q2-2026"],
    ["anything that isn't a date range", "not a date range"],
  ])("rejects %s", (_name, dateRange) => {
    expect(parseDateRange(dateRange)).toBeUndefined();
  });
});
