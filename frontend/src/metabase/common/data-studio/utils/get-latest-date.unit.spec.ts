import { getLatestDate } from "./get-latest-date";

describe("getLatestDate", () => {
  it("compares timestamps as points in time, not as strings", () => {
    // 10:00 at UTC+05:00 is 05:00 UTC, earlier than 08:00 UTC, though the
    // string sorts later
    expect(
      getLatestDate(["2026-03-01T10:00:00+05:00", "2026-03-01T08:00:00Z"]),
    ).toBe("2026-03-01T08:00:00Z");
  });

  it("skips missing and unparseable values", () => {
    expect(
      getLatestDate([null, "2026-03-01T08:00:00Z", undefined, "not a date"]),
    ).toBe("2026-03-01T08:00:00Z");
  });

  it("returns undefined when there is no date", () => {
    expect(getLatestDate([])).toBeUndefined();
    expect(getLatestDate([null, undefined, ""])).toBeUndefined();
  });
});
