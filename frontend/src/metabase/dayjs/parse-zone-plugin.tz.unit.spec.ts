import { dayjs } from "./index";

// A datetime string without an offset must behave as a zero-offset datetime in
// every client timezone, so date arithmetic does not drift into the day before.
describe("parse zone", () => {
  const NAIVE_DATETIME = "2019-11-05T04:00:00";

  it("keeps the time and the zone when no timezone is provided", () => {
    const parsed = dayjs.parseZone(NAIVE_DATETIME);

    expect(parsed.format("YYYY-MM-DD HH:mm:ss")).toBe("2019-11-05 04:00:00");
    expect(parsed.utcOffset()).toBe(0);
  });

  it("stays on the same calendar day when bucketing by day", () => {
    const parsed = dayjs.parseZone(NAIVE_DATETIME);

    expect(parsed.startOf("day").format("YYYY-MM-DD HH:mm:ss")).toBe(
      "2019-11-05 00:00:00",
    );
    expect(parsed.endOf("day").format("YYYY-MM-DD HH:mm:ss")).toBe(
      "2019-11-05 23:59:59",
    );
  });
});

describe("parse zone across daylight saving transitions", () => {
  it.each([
    { value: "2026-03-29T01:30:00+01:00", offset: 60 },
    { value: "2026-03-29T02:30:00+02:00", offset: 120 },
    { value: "2026-03-08T02:30:00-08:00", offset: -480 },
    { value: "2026-03-29T00:30:00-01:00", offset: -60 },
  ])(
    "reads $value as the instant its offset gives, even when the wall-clock time is skipped in the client timezone",
    ({ value, offset }) => {
      const parsed = dayjs.parseZone(value);

      expect(parsed.toISOString()).toBe(new Date(value).toISOString());
      expect(parsed.utcOffset()).toBe(offset);
    },
  );

  it.each([
    { value: "2026-03-08T11:00:00+02:00", wallClock: "2026-03-08 11:00" },
    { value: "2026-03-29T03:30:00+02:00", wallClock: "2026-03-29 03:30" },
    { value: "2026-10-25T02:30:00+01:00", wallClock: "2026-10-25 02:30" },
  ])(
    "keeps the wall-clock time of $value near a daylight saving transition",
    ({ value, wallClock }) => {
      const parsed = dayjs.parseZone(value);

      expect(parsed.format("YYYY-MM-DD HH:mm")).toBe(wallClock);
      expect(parsed.toISOString()).toBe(new Date(value).toISOString());
    },
  );
});
